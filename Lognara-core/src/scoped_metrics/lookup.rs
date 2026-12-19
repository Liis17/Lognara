//! Читаем все origin и environment только запрошенных троек. Фильтр по origin применяется
//! после объединения с активным сегментом и определениями: иначе появляется ложная серия.
use super::{Catalog, Definition, Metadata, MetricKey, NodeFilter};
use anyhow::Result;
use rusqlite::ToSql;
use std::collections::BTreeSet;

type Triple<'a> = (&'a str, &'a str, &'a str);
/// 3 × 256 + 2 (relay, agent) укладывается даже в исторический лимит SQLite в 999 параметров.
const BATCH: usize = 256;

pub(super) struct Wanted<'a>(Vec<Triple<'a>>);

impl<'a> Wanted<'a> {
    pub(super) fn new(keys: &'a BTreeSet<MetricKey>) -> Self {
        // MetricKey отсортирован по (server,service,name,origin), смежные origin дают одну тройку.
        let mut names: Vec<_> = keys
            .iter()
            .map(|k| (k.server.as_str(), k.service.as_str(), k.name.as_str()))
            .collect();
        names.dedup();
        Self(names)
    }

    pub(super) fn read(
        &self,
        catalog: &Catalog,
        node: NodeFilter,
    ) -> Result<(Metadata, Vec<Definition>)> {
        let mut metadata = Metadata::default();
        let mut definitions = Vec::new();
        let one_side = node.relay_id.is_some() != node.agent_id.is_some();
        if one_side {
            // Без второго префикса индекса поиск по тройке повторял бы обход узла для каждого имени.
            metadata.read_nodes(catalog, node, |name| self.0.binary_search(&name).is_ok())?;
        }
        for batch in self.0.chunks(BATCH) {
            let rows = std::iter::repeat_n("(?,?,?)", batch.len())
                .collect::<Vec<_>>()
                .join(",");
            let prefix = format!("WITH wanted(server,service,name) AS (VALUES {rows})");
            let mut args: Vec<&dyn ToSql> = Vec::with_capacity(batch.len() * 3 + 2);
            for (server, service, name) in batch {
                args.extend([server as &dyn ToSql, service, name]);
            }

            // CROSS JOIN держит короткий список ключей внешним циклом; значения всегда параметры.
            let sql = format!(
                "{prefix} SELECT d.body FROM wanted CROSS JOIN series_definitions d USING(server,service,name)"
            );
            let mut statement = catalog.connection.prepare_cached(&sql)?;
            let mut rows = statement.query(args.as_slice())?;
            while let Some(row) = rows.next()? {
                definitions.push(serde_json::from_str(row.get_ref(0)?.as_str()?)?);
            }

            if !one_side {
                let table = if let (Some(relay), Some(agent)) = (&node.relay_id, &node.agent_id) {
                    args.extend([relay as &dyn ToSql, agent]);
                    "series_nodes d USING(server,service,name) WHERE d.relay_id=? AND d.agent_id=?"
                } else {
                    "scoped_series d USING(server,service,name)"
                };
                let sql = format!(
                    "{prefix} SELECT d.server,d.service,d.name,d.origin,d.environment,d.first_seen,d.last_seen FROM wanted CROSS JOIN {table}"
                );
                let mut statement = catalog.connection.prepare_cached(&sql)?;
                let mut rows = statement.query(args.as_slice())?;
                while let Some(row) = rows.next()? {
                    metadata.observe_row(row)?;
                }
            }
        }
        Ok((metadata, definitions))
    }

    pub(super) fn merge_active(&self, into: &mut Metadata, active: &Metadata, node: NodeFilter) {
        if node.is_set() {
            // Один обход по всем ключам запроса, а не новый обход на каждый пакет SQLite.
            for ((relay, agent, key), &(first, last)) in &active.nodes {
                if node.matches(*relay, *agent)
                    && self
                        .0
                        .binary_search(&(key.0.as_str(), key.1.as_str(), key.2.as_str()))
                        .is_ok()
                {
                    into.observe_range(key.clone(), first, last);
                }
            }
        } else {
            for &(server, service, name) in &self.0 {
                let start = (
                    server.to_owned(),
                    service.to_owned(),
                    name.to_owned(),
                    String::new(),
                    String::new(),
                );
                for (key, &(first, last)) in active.names.range(start..) {
                    if (key.0.as_str(), key.1.as_str(), key.2.as_str()) != (server, service, name) {
                        break;
                    }
                    into.observe_range(key.clone(), first, last);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn relay_lookup_includes_unknown_agents_and_merges_seal_overlap() {
        let tmp = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(&tmp.path().join("catalog.sqlite")).unwrap();
        let key = (
            "srv".to_owned(),
            "api".to_owned(),
            "t".to_owned(),
            "gauge".to_owned(),
            "prod".to_owned(),
        );
        let mut cold = Metadata::default();
        cold.nodes.insert((7, 0, key.clone()), (20, 40));
        cold.nodes.insert((8, 13, key.clone()), (10, 50));
        cold.save(&catalog).unwrap();
        let mut hot = Metadata::default();
        hot.nodes.insert((7, 0, key.clone()), (30, 45));
        let keys = [MetricKey {
            server: "srv".into(),
            service: "api".into(),
            name: "t".into(),
            origin: "gauge".into(),
        }]
        .into_iter()
        .collect();
        let wanted = Wanted::new(&keys);
        for (node, range) in [
            (NodeFilter::new(Some(7), None).unwrap(), Some((20, 45))),
            (NodeFilter::new(None, Some(13)).unwrap(), Some((10, 50))),
            (NodeFilter::new(Some(7), Some(13)).unwrap(), None),
        ] {
            let (mut rows, _) = wanted.read(&catalog, node).unwrap();
            wanted.merge_active(&mut rows, &hot, node);
            assert_eq!(rows.names.get(&key).copied(), range);
            assert_eq!(rows.names.len(), usize::from(range.is_some()));
        }
    }
}
