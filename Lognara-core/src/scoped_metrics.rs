//! Индекс источников и серий по серверам; восстановление старого каталога до готовности core.
mod lookup;

use crate::{
    catalog::Catalog,
    definitions::{Definition, RuleSet},
    journal::Journal,
    model::StoredEvent,
    query::QueryError,
    series::Point,
};
use anyhow::Result;
use datafusion::arrow::array::{Array, RecordBatch, StringArray, TimestampNanosecondArray};
use parquet::arrow::{ProjectionMask, arrow_reader::ParquetRecordBatchReaderBuilder};
use rusqlite::{params, params_from_iter};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::File,
    path::Path,
};

pub type ScopedName = (String, String, String, String, String);

/// Фильтр узла из запроса; None - без ограничения. Узел точки: (relay_id, agent_id), agent 0 - неизвестен.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct NodeFilter {
    pub relay_id: Option<i64>,
    pub agent_id: Option<i64>,
}

impl NodeFilter {
    pub fn new(relay_id: Option<i64>, agent_id: Option<i64>) -> Result<Self, QueryError> {
        if [relay_id, agent_id].into_iter().flatten().any(|id| id <= 0) {
            return Err(QueryError::Invalid(
                "relay_id and agent_id must be positive".into(),
            ));
        }
        Ok(Self { relay_id, agent_id })
    }

    pub fn is_set(self) -> bool {
        self.relay_id.is_some() || self.agent_id.is_some()
    }

    fn matches(self, relay_id: i64, agent_id: i64) -> bool {
        self.relay_id.is_none_or(|id| id == relay_id)
            && self.agent_id.is_none_or(|id| id == agent_id)
    }
}

#[derive(Clone, Default)]
pub struct Metadata {
    pub sources: BTreeSet<(String, String)>,
    pub names: BTreeMap<ScopedName, (i64, i64)>,
    /// Имена по узлам; точки без relay_id сюда не попадают, поэтому под фильтр узла не подходят.
    pub nodes: BTreeMap<(i64, i64, ScopedName), (i64, i64)>,
}

#[derive(Serialize)]
pub struct Source {
    pub server: String,
    pub service: String,
}

impl Metadata {
    pub fn rows(&mut self, rows: &[StoredEvent]) {
        self.sources.extend(
            rows.iter()
                .map(|r| (r.source.server.clone(), r.source.service.clone())),
        );
    }

    pub fn point(&mut self, point: &Point) {
        if let Some(relay_id) = point.relay_id {
            let key = (
                relay_id,
                point.agent_id.unwrap_or(0),
                (
                    point.source.server.clone(),
                    point.source.service.clone(),
                    point.name.clone(),
                    point.origin.as_str().into(),
                    point.source.environment.clone().unwrap_or_default(),
                ),
            );
            self.nodes
                .entry(key)
                .and_modify(|(first, last)| {
                    *first = (*first).min(point.timestamp);
                    *last = (*last).max(point.timestamp);
                })
                .or_insert((point.timestamp, point.timestamp));
        }
        self.observe(
            point.source.server.clone(),
            point.source.service.clone(),
            point.name.clone(),
            point.origin.as_str().into(),
            point.source.environment.clone().unwrap_or_default(),
            point.timestamp,
        );
    }

    fn observe(
        &mut self,
        server: String,
        service: String,
        name: String,
        origin: String,
        environment: String,
        ts: i64,
    ) {
        self.sources.insert((server.clone(), service.clone()));
        self.names
            .entry((server, service, name, origin, environment))
            .and_modify(|(first, last)| {
                *first = (*first).min(ts);
                *last = (*last).max(ts);
            })
            .or_insert((ts, ts));
    }

    /// Срез по узлу: имена и источники, у которых есть точки узла из фильтра.
    pub fn for_node(&self, node: NodeFilter) -> Self {
        let mut view = Self::default();
        for ((relay_id, agent_id, scoped), (first, last)) in &self.nodes {
            if node.matches(*relay_id, *agent_id) {
                view.observe_range(scoped.clone(), *first, *last);
            }
        }
        view
    }

    fn observe_range(&mut self, scoped: ScopedName, first: i64, last: i64) {
        self.sources.insert((scoped.0.clone(), scoped.1.clone()));
        self.names
            .entry(scoped)
            .and_modify(|(seen_first, seen_last)| {
                *seen_first = (*seen_first).min(first);
                *seen_last = (*seen_last).max(last);
            })
            .or_insert((first, last));
    }

    /// Один запрос на весь запрошенный срез. Без фильтра callers используют глобальный каталог.
    pub fn load_nodes(catalog: &Catalog, node: NodeFilter) -> Result<Self> {
        let mut view = Self::default();
        view.read_nodes(catalog, node, |_| true)?;
        Ok(view)
    }

    fn read_nodes(
        &mut self,
        catalog: &Catalog,
        node: NodeFilter,
        wanted: impl Fn((&str, &str, &str)) -> bool,
    ) -> Result<()> {
        let predicate = match (node.relay_id, node.agent_id) {
            (Some(_), Some(_)) => " WHERE relay_id=? AND agent_id=?",
            (Some(_), None) => " WHERE relay_id=?",
            (None, Some(_)) => " WHERE agent_id=?",
            (None, None) => "",
        };
        let sql = format!(
            "SELECT server,service,name,origin,environment,first_seen,last_seen FROM series_nodes{predicate}"
        );
        let mut statement = catalog.connection.prepare_cached(&sql)?;
        let mut rows = statement.query(params_from_iter(
            [node.relay_id, node.agent_id].into_iter().flatten(),
        ))?;
        while let Some(row) = rows.next()? {
            let name = (
                row.get_ref(0)?.as_str()?,
                row.get_ref(1)?.as_str()?,
                row.get_ref(2)?.as_str()?,
            );
            if wanted(name) {
                self.observe_row(row)?;
            }
        }
        Ok(())
    }

    fn observe_row(&mut self, row: &rusqlite::Row<'_>) -> rusqlite::Result<()> {
        self.observe_range(
            (
                row.get(0)?,
                row.get(1)?,
                row.get(2)?,
                row.get(3)?,
                row.get(4)?,
            ),
            row.get(5)?,
            row.get(6)?,
        );
        Ok(())
    }

    pub fn save(&self, catalog: &Catalog) -> Result<()> {
        let tx = catalog.connection.unchecked_transaction()?;
        for (server, service) in &self.sources {
            tx.execute(
                "INSERT OR IGNORE INTO metric_sources VALUES(?1,?2)",
                params![server, service],
            )?;
        }
        for ((server, service, name, origin, environment), (first, last)) in &self.names {
            tx.execute("INSERT INTO scoped_series VALUES(?1,?2,?3,?4,?5,?6,?7)
                ON CONFLICT(server,service,name,origin,environment) DO UPDATE SET first_seen=MIN(first_seen,excluded.first_seen),last_seen=MAX(last_seen,excluded.last_seen)",
                params![server,service,name,origin,environment,first,last])?;
        }
        for ((relay_id, agent_id, (server, service, name, origin, environment)), (first, last)) in
            &self.nodes
        {
            tx.execute(
                "INSERT INTO series_nodes VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9)
                ON CONFLICT(relay_id,agent_id,server,service,name,origin,environment) DO UPDATE SET first_seen=MIN(first_seen,excluded.first_seen),last_seen=MAX(last_seen,excluded.last_seen)",
                params![relay_id, agent_id, server, service, name, origin, environment, first, last],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn load(catalog: &Catalog) -> Result<Self> {
        let mut result = Self::default();
        let mut statement = catalog
            .connection
            .prepare("SELECT server,service FROM metric_sources")?;
        for row in statement.query_map([], |r| Ok((r.get(0)?, r.get(1)?)))? {
            result.sources.insert(row?);
        }
        let mut statement = catalog.connection.prepare(
            "SELECT server,service,name,origin,environment,first_seen,last_seen FROM scoped_series",
        )?;
        for row in statement.query_map([], |r| {
            Ok((
                (r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?),
                (r.get(5)?, r.get(6)?),
            ))
        })? {
            let (key, value) = row?;
            result.names.insert(key, value);
        }
        Ok(result)
    }

    pub fn merge(&mut self, other: &Self) {
        self.sources.extend(other.sources.iter().cloned());
        for ((server, service, name, origin, env), (first, last)) in &other.names {
            self.observe(
                server.clone(),
                service.clone(),
                name.clone(),
                origin.clone(),
                env.clone(),
                *first,
            );
            self.observe(
                server.clone(),
                service.clone(),
                name.clone(),
                origin.clone(),
                env.clone(),
                *last,
            );
        }
    }

    fn batch(&mut self, batch: &RecordBatch, metrics: bool) -> Result<()> {
        let strings = |name: &str| -> Result<&StringArray> {
            batch
                .column_by_name(name)
                .and_then(|a| a.as_any().downcast_ref())
                .ok_or_else(|| anyhow::anyhow!("missing {name}"))
        };
        let servers = strings("server")?;
        let services = strings("service")?;
        for row in 0..batch.num_rows() {
            let server = servers.value(row).to_owned();
            let service = services.value(row).to_owned();
            self.sources.insert((server.clone(), service.clone()));
            if metrics {
                let env = strings("environment")?;
                let ts = batch
                    .column_by_name("timestamp")
                    .and_then(|a| a.as_any().downcast_ref::<TimestampNanosecondArray>())
                    .ok_or_else(|| anyhow::anyhow!("missing timestamp"))?;
                self.observe(
                    server,
                    service,
                    strings("name")?.value(row).into(),
                    strings("origin")?.value(row).into(),
                    if env.is_null(row) {
                        String::new()
                    } else {
                        env.value(row).into()
                    },
                    ts.value(row),
                );
            }
        }
        Ok(())
    }
}

fn backfill_file(catalog: &Catalog, root: &Path, path: &str, metrics: bool) -> Result<()> {
    let done: bool = catalog.connection.query_row(
        "SELECT EXISTS(SELECT 1 FROM metrics_backfill WHERE path=?1)",
        [path],
        |r| r.get(0),
    )?;
    if done {
        return Ok(());
    }
    let builder = ParquetRecordBatchReaderBuilder::try_new(File::open(root.join(path))?)?;
    let columns = if metrics {
        vec![
            "server",
            "service",
            "name",
            "origin",
            "environment",
            "timestamp",
        ]
    } else {
        vec!["server", "service"]
    };
    let indices = columns
        .iter()
        .map(|name| builder.schema().index_of(name))
        .collect::<std::result::Result<Vec<_>, _>>()?;
    let mask = ProjectionMask::roots(builder.parquet_schema(), indices);
    // Bounded batches; progress is durable per file. Replaying an unfinished file is idempotent.
    for batch in builder
        .with_projection(mask)
        .with_batch_size(4096)
        .build()?
    {
        let mut metadata = Metadata::default();
        metadata.batch(&batch?, metrics)?;
        metadata.save(catalog)?;
    }
    catalog
        .connection
        .execute("INSERT INTO metrics_backfill VALUES(?1)", [path])?;
    Ok(())
}

pub fn heartbeat_sources(journal: &Journal, metadata: &mut Metadata) -> Result<()> {
    for agent in journal.access.list_agents()? {
        if let Some(source) = agent.heartbeat.as_ref().and_then(|h| h.get("source"))
            && let (Some(server), Some(service)) = (
                source.get("server").and_then(|v| v.as_str()),
                source.get("service").and_then(|v| v.as_str()),
            )
        {
            metadata.sources.insert((server.into(), service.into()));
        }
    }
    Ok(())
}

pub fn migrate(journal: &Journal) -> Result<()> {
    let catalog = journal.catalog.lock().unwrap();
    let done: bool = catalog.connection.query_row(
        "SELECT EXISTS(SELECT 1 FROM metrics_migration)",
        [],
        |r| r.get(0),
    )?;
    if done {
        return Ok(());
    }
    for segment in catalog.segments("ready")? {
        backfill_file(
            &catalog,
            &journal.config.data_dir,
            &format!("{}/logs.parquet", segment.path),
            false,
        )?;
    }
    for file in catalog.series_files("ready")? {
        backfill_file(&catalog, &journal.config.data_dir, &file.path, true)?;
    }
    let mut metadata = Metadata::load(&catalog)?;
    heartbeat_sources(journal, &mut metadata)?;
    {
        let wal = journal.wal.lock().unwrap();
        let (mut position, _, _) = catalog.progress()?;
        while let Some(receipt) = wal.after(position) {
            let body = wal.read(&receipt)?;
            let batch = crate::wire::decode_with_budget(
                &body,
                journal.config.max_decoded_bytes,
                journal.config.max_model_bytes,
            )?;
            for group in batch.groups {
                metadata
                    .sources
                    .insert((group.source.server, group.source.service));
            }
            position = receipt.end();
        }
    }
    metadata.save(&catalog)?;
    let mut statement = catalog
        .connection
        .prepare("SELECT body FROM legacy_series_definitions")?;
    let legacy = statement
        .query_map([], |r| r.get::<_, String>(0))?
        .collect::<std::result::Result<Vec<_>, _>>()?;
    let mut definitions = vec![];
    for json in legacy {
        let original: Definition = serde_json::from_str(&json)?;
        for (server, service) in &metadata.sources {
            if service == &original.service {
                let mut copy = original.clone();
                copy.server = server.clone();
                copy.legacy_rule_id = Some(original.id.to_string());
                copy.id = uuid::Uuid::new_v4();
                definitions.push(copy);
            }
        }
    }
    RuleSet::load(&definitions)?;
    let tx = catalog.connection.unchecked_transaction()?;
    for d in definitions {
        tx.execute(
            "INSERT INTO series_definitions VALUES(?1,?2,?3,?4,?5)",
            params![
                d.id.to_string(),
                d.server,
                d.service,
                d.name,
                serde_json::to_string(&d)?
            ],
        )?;
    }
    tx.execute_batch(
        "DROP TABLE legacy_series_definitions; INSERT INTO metrics_migration VALUES(1);",
    )?;
    tx.commit()?;
    Ok(())
}

/// Открытый сегмент в метаданных запроса; с фильтром узла берутся только его точки.
pub fn merge_active(metadata: &mut Metadata, scoped: &Metadata, node: NodeFilter) {
    if node.is_set() {
        metadata.merge(&scoped.for_node(node));
    } else {
        metadata.merge(scoped);
    }
}

pub async fn sources(
    core: std::sync::Arc<crate::storage::Core>,
    node: NodeFilter,
) -> Result<Vec<Source>, crate::query::QueryError> {
    let snapshot = core.snapshot();
    let mut metadata = tokio::task::spawn_blocking(move || -> Result<Metadata> {
        if node.is_set() {
            let catalog = core.journal.catalog.lock().unwrap();
            return Metadata::load_nodes(&catalog, node);
        }
        let mut heartbeat = Metadata::default();
        heartbeat_sources(&core.journal, &mut heartbeat)?;
        let catalog = core.journal.catalog.lock().unwrap();
        heartbeat.save(&catalog)?;
        let sources = catalog.connection.prepare("SELECT server,service FROM metric_sources UNION SELECT server,service FROM series_definitions")?
            .query_map([], |r| Ok((r.get(0)?,r.get(1)?)))?.collect::<Result<BTreeSet<_>,_>>()?;
        Ok(Metadata { sources, ..Default::default() })
    })
    .await
    .map_err(|e| crate::query::QueryError::Storage(e.into()))??;
    if let Some(active) = &snapshot.active {
        merge_active(&mut metadata, &active.scoped, node);
    }
    Ok(metadata
        .sources
        .into_iter()
        .map(|(server, service)| Source { server, service })
        .collect())
}

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq, Eq, PartialOrd, Ord)]
#[serde(deny_unknown_fields)]
pub struct MetricKey {
    pub server: String,
    pub service: String,
    pub name: String,
    pub origin: String,
}
#[derive(Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct LookupRequest {
    pub keys: BTreeSet<MetricKey>,
    #[serde(default)]
    pub relay_id: Option<i64>,
    #[serde(default)]
    pub agent_id: Option<i64>,
}
#[derive(Clone, Default)]
pub struct Selection {
    pub server: Option<String>,
    pub service: Option<String>,
    pub keys: Option<BTreeSet<MetricKey>>,
    pub node: NodeFilter,
}
impl Selection {
    fn includes_source(&self, server: &str, service: &str) -> bool {
        self.server.as_deref().is_none_or(|s| s == server)
            && self.service.as_deref().is_none_or(|s| s == service)
    }
}
pub async fn list(
    core: std::sync::Arc<crate::storage::Core>,
) -> Result<crate::series_query::ListResponse, crate::query::QueryError> {
    selected(core, Selection::default()).await
}
pub async fn selected(
    core: std::sync::Arc<crate::storage::Core>,
    selection: Selection,
) -> Result<crate::series_query::ListResponse, crate::query::QueryError> {
    use crate::{
        model::format_timestamp,
        series_query::{ListResponse, Metric},
    };
    let snapshot = core.snapshot();
    if selection.keys.as_ref().is_some_and(BTreeSet::is_empty) {
        return Ok(ListResponse { metrics: vec![] });
    }
    let (metadata, definitions, selection) = tokio::task::spawn_blocking(move || -> Result<_> {
        let wanted = selection.keys.as_ref().map(lookup::Wanted::new);
        // Снимок уже получен. Сохраняем один захват каталога для всех порций обоих запросов.
        let (mut metadata, definitions) = {
            let catalog = core.journal.catalog.lock().unwrap();
            if let Some(wanted) = &wanted {
                wanted.read(&catalog, selection.node)?
            } else {
                full_metadata(&catalog, &selection)?
            }
        };
        if let Some(active) = &snapshot.active {
            if let Some(wanted) = wanted {
                wanted.merge_active(&mut metadata, &active.scoped, selection.node);
            } else {
                merge_active(&mut metadata, &active.scoped, selection.node);
            }
        }
        Ok((metadata, definitions, selection))
    })
    .await
    .map_err(|e| crate::query::QueryError::Storage(e.into()))??;
    let mut metrics: BTreeMap<(String, String, String, String), Metric> = BTreeMap::new();
    let mut ranges: BTreeMap<(String, String, String, String), (i64, i64)> = BTreeMap::new();
    for ((server, service, name, origin, environment), (first, last)) in metadata.names {
        if !selection.includes_source(&server, &service) {
            continue;
        }
        let item = metrics
            .entry((
                server.clone(),
                service.clone(),
                name.clone(),
                origin.clone(),
            ))
            .or_insert_with(|| Metric {
                server: Some(server),
                service,
                name,
                origin,
                first_seen: Some(format_timestamp(first)),
                last_seen: Some(format_timestamp(last)),
                definition: None,
                environments: vec![],
            });
        let range = ranges
            .entry((
                item.server.clone().unwrap(),
                item.service.clone(),
                item.name.clone(),
                item.origin.clone(),
            ))
            .or_insert((first, last));
        range.0 = range.0.min(first);
        range.1 = range.1.max(last);
        item.first_seen = Some(format_timestamp(range.0));
        item.last_seen = Some(format_timestamp(range.1));
        if !environment.is_empty() {
            item.environments.push(environment);
        }
    }
    for definition in definitions {
        if !selection.includes_source(&definition.server, &definition.service) {
            continue;
        }
        let origin = if definition.rule.is_some() {
            "rule"
        } else if definition.kind == crate::definitions::Kind::Gauge {
            "gauge"
        } else {
            "counter"
        };
        let mut found = false;
        let start = (
            definition.server.clone(),
            definition.service.clone(),
            definition.name.clone(),
            String::new(),
        );
        // В BTreeMap все origin одной точной тройки смежны, включая пустую строку.
        for ((server, service, name, _), metric) in metrics.range_mut(start..) {
            if (server, service, name)
                != (&definition.server, &definition.service, &definition.name)
            {
                break;
            }
            metric.definition = Some(definition.clone());
            found = true;
        }
        // С фильтром узла определение без точек узла не выдаётся: иначе имя метрики уходит из скоупа.
        if !found && !selection.node.is_set() {
            metrics.insert(
                (
                    definition.server.clone(),
                    definition.service.clone(),
                    definition.name.clone(),
                    origin.into(),
                ),
                Metric {
                    server: Some(definition.server.clone()),
                    service: definition.service.clone(),
                    name: definition.name.clone(),
                    origin: origin.into(),
                    first_seen: None,
                    last_seen: None,
                    environments: vec![],
                    definition: Some(definition),
                },
            );
        }
    }
    Ok(ListResponse {
        metrics: metrics
            .into_values()
            .filter(|m| {
                selection.keys.as_ref().is_none_or(|keys| {
                    keys.contains(&MetricKey {
                        server: m.server.clone().unwrap_or_default(),
                        service: m.service.clone(),
                        name: m.name.clone(),
                        origin: m.origin.clone(),
                    })
                })
            })
            .collect(),
    })
}

/// Полный каталог для GET; отсутствие узла означает глобальные серии, в том числе старые.
fn full_metadata(catalog: &Catalog, selection: &Selection) -> Result<(Metadata, Vec<Definition>)> {
    let metadata = if selection.node.is_set() {
        Metadata::load_nodes(catalog, selection.node)?
    } else {
        let mut metadata = Metadata::default();
        let mut statement = catalog.connection.prepare("SELECT server,service,name,origin,environment,first_seen,last_seen FROM scoped_series WHERE (?1 IS NULL OR server=?1) AND (?2 IS NULL OR service=?2)")?;
        let mut rows = statement.query(params![selection.server, selection.service])?;
        while let Some(row) = rows.next()? {
            let key = (
                row.get(0)?,
                row.get(1)?,
                row.get(2)?,
                row.get(3)?,
                row.get(4)?,
            );
            metadata.names.insert(key, (row.get(5)?, row.get(6)?));
        }
        metadata
    };
    let mut definitions = Vec::new();
    let mut statement = catalog.connection.prepare("SELECT body FROM series_definitions WHERE (?1 IS NULL OR server=?1) AND (?2 IS NULL OR service=?2)")?;
    let mut rows = statement.query(params![selection.server, selection.service])?;
    while let Some(row) = rows.next()? {
        definitions.push(serde_json::from_str(row.get_ref(0)?.as_str()?)?);
    }
    Ok((metadata, definitions))
}
