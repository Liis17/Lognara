//! Сквозные тесты: relay принимает пачки агентов по HTTP и доставляет события в фейковый core.

use std::io;
use std::net::SocketAddr;
use std::path::Path;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use axum::Router;
use axum::body::Bytes;
use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::routing::{get, post};
use lognara_relay::agent_wire::{Batch, Payload, Record};
use lognara_relay::config::Config;
use lognara_relay::core_wire::{self, AgentHash, CoreBatch, Group, LogLevel, Source};
use lognara_relay::normalize;
use lognara_relay::spool::Spool;
use reqwest::Url;
use sha2::{Digest, Sha256};
use tokio::net::TcpListener;
use tokio::sync::mpsc;
use tokio::task::JoinHandle;
use tokio::time::{sleep, timeout};
use tokio_util::sync::CancellationToken;

const WAIT: Duration = Duration::from_secs(5);

#[tokio::test]
async fn accepted_batch_is_on_disk_before_first_flush() {
    let core = fake_core().await;
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    let directory = tempfile::tempdir().unwrap();
    let mut cfg = config(&core, directory.path());
    cfg.flush_interval = Duration::from_secs(60);
    let relay = start_relay(cfg).await;
    assert_eq!(
        send(&relay, &agent_batch("api", &["confirmed"])).await,
        StatusCode::ACCEPTED
    );
    assert!(
        spooled(directory.path()) > 0,
        "202 must follow durable commit"
    );
    relay.stop().await;
}
const TOKEN: &str = "secret";
const AGENT_TOKEN: &str = "relay-secret";
const BATCH_HEADERS: [(&str, &str); 3] = [
    ("authorization", "Bearer relay-secret"),
    ("content-type", "application/msgpack"),
    ("content-encoding", "zstd"),
];

/// Отвечает статусом `status`; на 200 складывает принятые пачки в канал.
struct FakeCore {
    url: Url,
    batches: mpsc::UnboundedReceiver<CoreBatch>,
    requests: Arc<AtomicUsize>,
    status: Arc<Mutex<StatusCode>>,
    bodies: Arc<Mutex<Vec<Bytes>>>,
    delay_ms: Arc<AtomicUsize>,
    agents: Arc<Mutex<(StatusCode, Vec<String>)>>,
    agent_requests: Arc<AtomicUsize>,
    heartbeats: Arc<Mutex<Vec<serde_json::Value>>>,
}

#[derive(Clone)]
struct CoreState {
    batches: mpsc::UnboundedSender<CoreBatch>,
    requests: Arc<AtomicUsize>,
    status: Arc<Mutex<StatusCode>>,
    bodies: Arc<Mutex<Vec<Bytes>>>,
    delay_ms: Arc<AtomicUsize>,
    agents: Arc<Mutex<(StatusCode, Vec<String>)>>,
    agent_requests: Arc<AtomicUsize>,
    heartbeats: Arc<Mutex<Vec<serde_json::Value>>>,
}

fn token_hash(token: &str) -> String {
    Sha256::digest(token.as_bytes())
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

impl FakeCore {
    fn respond(&self, status: StatusCode) {
        *self.status.lock().unwrap() = status;
    }

    fn requests(&self) -> usize {
        self.requests.load(Ordering::SeqCst)
    }

    /// Токены агентов, которые core отдаёт в `GET /v1/agents`.
    fn set_agents(&self, tokens: &[&str]) {
        self.agents.lock().unwrap().1 = tokens.iter().map(|token| token_hash(token)).collect();
    }

    fn respond_agents(&self, status: StatusCode) {
        self.agents.lock().unwrap().0 = status;
    }

    async fn next_batch(&mut self) -> CoreBatch {
        timeout(WAIT, self.batches.recv())
            .await
            .expect("core received no batch")
            .unwrap()
    }
}

async fn fake_core() -> FakeCore {
    let (batches, receiver) = mpsc::unbounded_channel();
    let state = CoreState {
        batches,
        requests: Arc::default(),
        status: Arc::new(Mutex::new(StatusCode::OK)),
        bodies: Arc::default(),
        delay_ms: Arc::default(),
        agents: Arc::new(Mutex::new((StatusCode::OK, vec![token_hash(AGENT_TOKEN)]))),
        agent_requests: Arc::default(),
        heartbeats: Arc::default(),
    };
    let requests = state.requests.clone();
    let status = state.status.clone();
    let bodies = state.bodies.clone();
    let delay_ms = state.delay_ms.clone();
    let agents = state.agents.clone();
    let agent_requests = state.agent_requests.clone();
    let heartbeats = state.heartbeats.clone();
    let app = Router::new()
        .route("/v1/batches", post(receive))
        .route("/v1/agents", get(list_agents))
        .route("/v1/heartbeat", post(heartbeat))
        .with_state(state);

    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/v1/batches", listener.local_addr().unwrap());
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    FakeCore {
        url: url.parse().unwrap(),
        batches: receiver,
        requests,
        status,
        bodies,
        delay_ms,
        agents,
        agent_requests,
        heartbeats,
    }
}

async fn heartbeat(
    State(state): State<CoreState>,
    headers: HeaderMap,
    axum::Json(body): axum::Json<serde_json::Value>,
) -> StatusCode {
    assert_eq!(headers["authorization"], format!("Bearer {TOKEN}"));
    state.heartbeats.lock().unwrap().push(body);
    StatusCode::NO_CONTENT
}

async fn list_agents(
    State(state): State<CoreState>,
    headers: HeaderMap,
) -> (StatusCode, axum::Json<serde_json::Value>) {
    state.agent_requests.fetch_add(1, Ordering::SeqCst);
    assert_eq!(headers["authorization"], format!("Bearer {TOKEN}"));
    let (status, hashes) = state.agents.lock().unwrap().clone();
    (status, axum::Json(serde_json::json!({ "agents": hashes })))
}

async fn receive(State(state): State<CoreState>, headers: HeaderMap, body: Bytes) -> StatusCode {
    // Статус читается до учёта запроса, чтобы тест мог сменить его, дождавшись счётчика.
    let status = *state.status.lock().unwrap();
    state.bodies.lock().unwrap().push(body.clone());
    state.requests.fetch_add(1, Ordering::SeqCst);
    let delay = state.delay_ms.load(Ordering::SeqCst);
    if delay > 0 {
        sleep(Duration::from_millis(delay as u64)).await;
    }
    if status != StatusCode::OK {
        return status;
    }

    assert_eq!(headers["authorization"], format!("Bearer {TOKEN}"));
    assert_eq!(headers["content-type"], "application/msgpack");
    assert_eq!(headers["content-encoding"], "zstd");
    state.batches.send(decode(&body)).unwrap();
    StatusCode::OK
}

fn decode(body: &[u8]) -> CoreBatch {
    let packed = zstd::decode_all(body).unwrap();
    rmp_serde::from_slice(&packed).unwrap()
}

struct Relay {
    addr: SocketAddr,
    shutdown: CancellationToken,
    task: JoinHandle<io::Result<()>>,
}

impl Relay {
    async fn stop(self) {
        self.shutdown.cancel();
        timeout(WAIT + Duration::from_secs(2), self.task)
            .await
            .expect("relay did not stop")
            .unwrap()
            .unwrap();
    }
}

fn config(core: &FakeCore, spool_dir: &Path) -> Config {
    Config {
        core_url: core.url.clone(),
        core_token: TOKEN.into(),
        flush_interval: Duration::from_millis(100),
        batch_size: 1000,
        max_buffer: 10_000,
        listen_addr: "127.0.0.1:0".parse().unwrap(),
        spool_dir: spool_dir.to_owned(),
        spool_max_bytes: u64::MAX,
        core_max_body_bytes: 64 << 20,
        core_max_decoded_bytes: 256 << 20,
        core_max_model_bytes: 256 << 20,
        memory_mb: 2048,
        max_model_bytes: 256 << 20,
        max_buffer_bytes: 256 << 20,
        max_ingest_concurrency: 1,
        heartbeat_interval: Duration::from_millis(100),
        quarantine_after: Duration::from_secs(300),
    }
}

async fn start_relay(config: Config) -> Relay {
    let spool = Spool::open(&config.spool_dir, config.spool_max_bytes)
        .await
        .unwrap();
    let listener = TcpListener::bind(config.listen_addr).await.unwrap();
    let addr = listener.local_addr().unwrap();
    let shutdown = CancellationToken::new();
    let task = tokio::spawn(lognara_relay::run(
        config,
        listener,
        spool,
        shutdown.clone(),
    ));

    Relay {
        addr,
        shutdown,
        task,
    }
}

fn source(service: &str) -> Source {
    Source {
        environment: Some("production".into()),
        server: "eu-prod-01".into(),
        backend: "barkcloud".into(),
        service: service.into(),
        service_instance: Some(format!("{service}-1")),
    }
}

fn record(message: &str) -> Record {
    Record {
        received_at: 1,
        origin: None,
        payload: Payload::Text(message.into()),
    }
}

/// Пачка агента сервиса `service` с текстовыми записями.
fn agent_batch(service: &str, messages: &[&str]) -> Batch {
    let source = source(service);
    Batch {
        service: source.service,
        server: source.server,
        backend: source.backend,
        environment: source.environment,
        service_instance: source.service_instance,
        sent_at: 2,
        dropped: 0,
        records: messages.iter().map(|message| record(message)).collect(),
    }
}

/// Отправляет пачку так же, как агент.
async fn send(relay: &Relay, batch: &Batch) -> StatusCode {
    let packed = rmp_serde::to_vec_named(batch).unwrap();
    let body = zstd::encode_all(packed.as_slice(), 3).unwrap();
    post_body(relay, &BATCH_HEADERS, body).await
}

async fn post_body(relay: &Relay, headers: &[(&str, &str)], body: Vec<u8>) -> StatusCode {
    let mut request = reqwest::Client::new().post(format!("http://{}/v1/batches", relay.addr));
    for (name, value) in headers {
        request = request.header(*name, *value);
    }
    request.body(body).send().await.unwrap().status()
}

fn messages(group: &Group) -> Vec<&str> {
    group
        .events
        .iter()
        .map(|event| event.message.as_str())
        .collect()
}

/// Сколько пачек лежит в spool.
fn spooled(dir: &Path) -> usize {
    std::fs::read_dir(dir)
        .unwrap()
        .map(|item| {
            let path = item.unwrap().path();
            if path.extension().is_some_and(|ext| ext == "batch") {
                1
            } else if path.extension().is_some_and(|ext| ext == "group") {
                std::fs::read_dir(path).unwrap().count()
            } else {
                0
            }
        })
        .sum()
}

async fn eventually(condition: impl Fn() -> bool) {
    timeout(WAIT, async {
        while !condition() {
            sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("condition was not met in time");
}

#[tokio::test]
async fn groups_events_by_source_on_interval() {
    let mut core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    let mut config = config(&core, spool.path());
    config.flush_interval = Duration::from_millis(500);
    let relay = start_relay(config).await;

    let mut api = agent_batch("api", &["a1", "a2"]);
    api.dropped = 3;
    assert_eq!(send(&relay, &api).await, StatusCode::ACCEPTED);
    assert_eq!(
        send(&relay, &agent_batch("worker", &["w1"])).await,
        StatusCode::ACCEPTED
    );
    assert_eq!(
        send(&relay, &agent_batch("api", &["a3"])).await,
        StatusCode::ACCEPTED
    );

    let first = core.next_batch().await;
    assert_eq!(first.groups[0].source, source("api"));
    assert_eq!(first.groups[0].dropped, 3);
    assert_eq!(messages(&first.groups[0]), ["a1", "a2"]);
    let worker = core.next_batch().await;
    assert_eq!(worker.groups[0].source, source("worker"));
    assert_eq!(messages(&worker.groups[0]), ["w1"]);
    assert_eq!(worker.groups[0].events[0].level, LogLevel::Unknown);
    assert_eq!(worker.groups[0].events[0].ingested_at, 1);
    assert_eq!(messages(&core.next_batch().await.groups[0]), ["a3"]);
    eventually(|| spooled(spool.path()) == 0).await;
}

#[tokio::test]
async fn sends_early_when_batch_size_is_reached() {
    let mut core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    let mut config = config(&core, spool.path());
    config.flush_interval = Duration::from_secs(60);
    config.batch_size = 3;
    let relay = start_relay(config).await;

    assert_eq!(
        send(&relay, &agent_batch("api", &["1", "2", "3"])).await,
        StatusCode::ACCEPTED
    );

    let batch = core.next_batch().await;
    assert_eq!(messages(&batch.groups[0]), ["1", "2", "3"]);
}

fn agent_hash(token: &str) -> AgentHash {
    AgentHash(Sha256::digest(token.as_bytes()).into())
}

#[tokio::test]
async fn same_source_from_different_agents_is_not_merged() {
    let mut core = fake_core().await;
    core.set_agents(&[AGENT_TOKEN, "second-agent"]);
    let spool = tempfile::tempdir().unwrap();
    let relay = start_relay(config(&core, spool.path())).await;

    assert_eq!(
        send(&relay, &agent_batch("api", &["first"])).await,
        StatusCode::ACCEPTED
    );
    assert_eq!(
        send_as(&relay, "second-agent", &agent_batch("api", &["second"])).await,
        StatusCode::ACCEPTED
    );

    let first = core.next_batch().await;
    assert_eq!(first.groups.len(), 1);
    assert_eq!(first.groups[0].source, source("api"));
    assert_eq!(first.groups[0].agent, Some(agent_hash(AGENT_TOKEN)));
    assert_eq!(messages(&first.groups[0]), ["first"]);
    let second = core.next_batch().await;
    assert_eq!(second.groups.len(), 1);
    assert_eq!(second.groups[0].source, source("api"));
    assert_eq!(second.groups[0].agent, Some(agent_hash("second-agent")));
    assert_eq!(messages(&second.groups[0]), ["second"]);
    eventually(|| spooled(spool.path()) == 0).await;
    relay.stop().await;
}

#[tokio::test]
async fn spools_while_core_is_down_and_sends_oldest_first() {
    let mut core = fake_core().await;
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    let spool = tempfile::tempdir().unwrap();
    let relay = start_relay(config(&core, spool.path())).await;

    send(&relay, &agent_batch("api", &["old"])).await;
    eventually(|| spooled(spool.path()) == 1).await;
    send(&relay, &agent_batch("api", &["new"])).await;
    eventually(|| spooled(spool.path()) == 2).await;

    core.respond(StatusCode::OK);
    assert_eq!(messages(&core.next_batch().await.groups[0]), ["old"]);
    assert_eq!(messages(&core.next_batch().await.groups[0]), ["new"]);
    eventually(|| spooled(spool.path()) == 0).await;
}

#[tokio::test]
async fn delivers_spool_left_from_previous_run_first() {
    let mut core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    let leftover = CoreBatch {
        dropped: 4,
        groups: vec![Group {
            source: source("api"),
            dropped: 0,
            events: vec![normalize::event(record("leftover"))],
            // Запись spool до появления поля agent.
            agent: None,
        }],
    };
    let mut previous = Spool::open(spool.path(), u64::MAX).await.unwrap();
    previous
        .push(&core_wire::encode(&leftover), 1)
        .await
        .unwrap();
    drop(previous);

    let mut config = config(&core, spool.path());
    config.flush_interval = Duration::from_millis(500);
    let relay = start_relay(config).await;
    send(&relay, &agent_batch("api", &["fresh"])).await;

    assert_eq!(core.next_batch().await, leftover);
    assert_eq!(messages(&core.next_batch().await.groups[0]), ["fresh"]);
    eventually(|| spooled(spool.path()) == 0).await;
}

#[tokio::test]
async fn keeps_events_in_spool_on_shutdown_when_core_is_down() {
    for started_delivery in [false, true] {
        let core = fake_core().await;
        core.respond(StatusCode::SERVICE_UNAVAILABLE);
        let spool = tempfile::tempdir().unwrap();
        let mut config = config(&core, spool.path());
        config.flush_interval = Duration::from_secs(60);
        if started_delivery {
            config.batch_size = 1;
        }
        let relay = start_relay(config).await;

        assert_eq!(
            send(&relay, &agent_batch("api", &["late"])).await,
            StatusCode::ACCEPTED
        );
        if started_delivery {
            eventually(|| core.requests() >= 1).await;
        }
        relay.stop().await;

        // Первый тик sender и финальная отправка при shutdown могут оба обратиться к core.
        assert!(core.requests() >= if started_delivery { 2 } else { 1 });
        let saved = Spool::open(spool.path(), u64::MAX).await.unwrap();
        assert_eq!(saved.len(), 1);
        let body = saved.oldest().await.unwrap().unwrap();
        assert!(
            core.bodies
                .lock()
                .unwrap()
                .iter()
                .all(|request| request.as_ref() == body.as_slice())
        );
        let batch = decode(&body);
        assert_eq!(messages(&batch.groups[0]), ["late"]);
    }
}

#[tokio::test]
async fn split_batches_survive_spool_restart_with_identical_retry_bytes() {
    let mut core = fake_core().await;
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    let spool = tempfile::tempdir().unwrap();
    let mut cfg = config(&core, spool.path());
    cfg.core_max_decoded_bytes = 900;
    let relay = start_relay(cfg.clone()).await;
    let messages: Vec<_> = (0..6)
        .map(|id| format!("{id} {}", "x".repeat(350)))
        .collect();
    let refs: Vec<_> = messages.iter().map(String::as_str).collect();
    assert_eq!(
        send(&relay, &agent_batch("api", &refs)).await,
        StatusCode::ACCEPTED
    );
    eventually(|| spooled(spool.path()) == 6).await;
    relay.stop().await;
    let failed_body = core.bodies.lock().unwrap()[0].clone();
    let saved = Spool::open(spool.path(), u64::MAX).await.unwrap();
    assert_eq!(
        saved.oldest().await.unwrap().unwrap().as_slice(),
        &failed_body[..]
    );
    drop(saved);
    core.respond(StatusCode::OK);
    let restarted = start_relay(cfg).await;
    let mut restored = vec![];
    for _ in 0..6 {
        let batch = core.next_batch().await;
        assert!(rmp_serde::to_vec_named(&batch).unwrap().len() <= 900);
        restored.extend(
            batch
                .groups
                .into_iter()
                .flat_map(|group| group.events)
                .map(|event| event.message),
        );
    }
    assert_eq!(restored, messages);
    assert!(
        core.bodies
            .lock()
            .unwrap()
            .iter()
            .filter(|body| **body == failed_body)
            .count()
            >= 2
    );
    restarted.stop().await;
}

#[tokio::test]
async fn quarantine_preserves_exact_core_body_and_unblocks_sender() {
    let mut core = fake_core().await;
    core.respond(StatusCode::BAD_REQUEST);
    let spool = tempfile::tempdir().unwrap();
    let mut cfg = config(&core, spool.path());
    cfg.batch_size = 1;
    cfg.quarantine_after = Duration::ZERO;
    let relay = start_relay(cfg).await;
    assert_eq!(
        send(&relay, &agent_batch("api", &["bad"])).await,
        StatusCode::ACCEPTED
    );
    eventually(|| core.requests() == 1).await;
    let start = tokio::time::Instant::now();
    assert_eq!(
        send(&relay, &agent_batch("api", &["next"])).await,
        StatusCode::ACCEPTED
    );
    eventually(|| core.requests() >= 6 && spooled(spool.path()) == 1).await;
    assert!(start.elapsed() >= Duration::from_secs(2));
    core.respond(StatusCode::OK);
    assert_eq!(messages(&core.next_batch().await.groups[0]), ["next"]);
    let file = std::fs::read_dir(spool.path().join("quarantine"))
        .unwrap()
        .next()
        .unwrap()
        .unwrap();
    assert_eq!(
        std::fs::read(file.path()).unwrap(),
        core.bodies.lock().unwrap()[0].to_vec()
    );
}

#[tokio::test]
async fn retains_batch_rejected_by_core() {
    let mut core = fake_core().await;
    core.respond(StatusCode::BAD_REQUEST);
    let spool = tempfile::tempdir().unwrap();
    let relay = start_relay(config(&core, spool.path())).await;

    send(&relay, &agent_batch("api", &["rejected"])).await;
    eventually(|| core.requests() >= 2).await;
    assert_eq!(spooled(spool.path()), 1);
    core.respond(StatusCode::OK);
    send(&relay, &agent_batch("api", &["accepted"])).await;

    assert_eq!(messages(&core.next_batch().await.groups[0]), ["rejected"]);
    assert_eq!(messages(&core.next_batch().await.groups[0]), ["accepted"]);
    eventually(|| spooled(spool.path()) == 0).await;
}

#[tokio::test]
async fn rejects_unauthenticated_batches_without_delivering_or_spooling() {
    let mut core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    let mut cfg = config(&core, spool.path());
    cfg.flush_interval = Duration::from_secs(60);
    cfg.batch_size = 1;
    let relay = start_relay(cfg).await;
    let mut rejected = agent_batch("api", &["rejected"]);
    rejected.dropped = 17;
    let packed = rmp_serde::to_vec_named(&rejected).unwrap();
    let body = zstd::encode_all(packed.as_slice(), 3).unwrap();

    let response = reqwest::Client::new()
        .post(format!("http://{}/v1/batches", relay.addr))
        .header("content-type", "application/msgpack")
        .header("content-encoding", "zstd")
        .body(body.clone())
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::UNAUTHORIZED);
    assert_eq!(response.headers()["www-authenticate"], "Bearer");

    send(&relay, &agent_batch("api", &["accepted"])).await;
    let accepted = core.next_batch().await;
    assert_eq!(messages(&accepted.groups[0]), ["accepted"]);
    assert_eq!(accepted.dropped, 0);
    assert_eq!(accepted.groups[0].dropped, 0);
    relay.stop().await;
    // Shutdown может прервать ожидание ACK уже принятой пачки. Допустим только
    // повтор тех же байтов; отказ авторизации не должен появиться среди них.
    let accepted_requests = core.requests();
    assert!(accepted_requests >= 1);
    {
        let bodies = core.bodies.lock().unwrap();
        assert_eq!(bodies.len(), accepted_requests);
        assert!(bodies.iter().all(|body| body == &bodies[0]));
    }
    eventually(|| spooled(spool.path()) == 0).await;

    // При недоступном core отказ тоже не должен создавать spool на остановке.
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    let relay = start_relay(config(&core, spool.path())).await;
    assert_eq!(
        post_body(&relay, &BATCH_HEADERS[1..], body).await,
        StatusCode::UNAUTHORIZED
    );
    relay.stop().await;
    assert_eq!(core.requests(), accepted_requests);
    eventually(|| spooled(spool.path()) == 0).await;
}

async fn send_as(relay: &Relay, token: &str, batch: &Batch) -> StatusCode {
    let body = zstd::encode_all(&rmp_serde::to_vec_named(batch).unwrap()[..], 3).unwrap();
    let bearer = format!("Bearer {token}");
    let headers = [
        ("authorization", bearer.as_str()),
        BATCH_HEADERS[1],
        BATCH_HEADERS[2],
    ];
    post_body(relay, &headers, body).await
}

#[tokio::test]
async fn unknown_agent_token_is_rejected_without_spooling_or_delivery() {
    let core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    let relay = start_relay(config(&core, spool.path())).await;
    let batch = agent_batch("api", &["rejected"]);
    // Токен для core и произвольный токен не дают доступа к приёму.
    for token in [TOKEN, "lna_unknown", "RELAY-SECRET"] {
        assert_eq!(
            send_as(&relay, token, &batch).await,
            StatusCode::UNAUTHORIZED,
            "{token}"
        );
    }
    assert_eq!(send(&relay, &batch).await, StatusCode::ACCEPTED);
    relay.stop().await;
}

#[tokio::test]
async fn agent_list_is_cached_in_spool_dir_and_used_while_core_is_down() {
    let core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    let relay = start_relay(config(&core, spool.path())).await;
    eventually(|| spool.path().join(".agents").is_file()).await;
    relay.stop().await;

    // Кеш не мешает очереди и не считается пачкой.
    core.respond_agents(StatusCode::SERVICE_UNAVAILABLE);
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    let relay = start_relay(config(&core, spool.path())).await;
    assert_eq!(
        send(&relay, &agent_batch("api", &["from cache"])).await,
        StatusCode::ACCEPTED
    );
    assert_eq!(
        send_as(&relay, "other", &agent_batch("api", &["no"])).await,
        StatusCode::UNAUTHORIZED
    );
    relay.stop().await;
    assert!(spooled(spool.path()) > 0);

    // Без кеша и без core список пуст, поэтому агенты не принимаются.
    let empty = tempfile::tempdir().unwrap();
    let relay = start_relay(config(&core, empty.path())).await;
    assert_eq!(
        send(&relay, &agent_batch("api", &["no cache"])).await,
        StatusCode::UNAUTHORIZED
    );
    relay.stop().await;
    assert_eq!(spooled(empty.path()), 0);
}

#[tokio::test]
async fn startup_sync_replaces_cached_list_before_serving() {
    let core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    start_relay(config(&core, spool.path())).await.stop().await;

    core.set_agents(&["new-agent"]);
    let relay = start_relay(config(&core, spool.path())).await;
    assert_eq!(
        send(&relay, &agent_batch("api", &["revoked"])).await,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        send_as(&relay, "new-agent", &agent_batch("api", &["added"])).await,
        StatusCode::ACCEPTED
    );
    relay.stop().await;
}

#[tokio::test]
async fn background_sync_adds_and_revokes_agents_without_restart() {
    let core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    let relay = start_relay(config(&core, spool.path())).await;
    let batch = agent_batch("api", &["x"]);
    assert_eq!(
        send_as(&relay, "late-agent", &batch).await,
        StatusCode::UNAUTHORIZED
    );

    core.set_agents(&[AGENT_TOKEN, "late-agent"]);
    timeout(Duration::from_secs(25), async {
        while send_as(&relay, "late-agent", &batch).await != StatusCode::ACCEPTED {
            sleep(Duration::from_millis(100)).await;
        }
    })
    .await
    .expect("added agent was not accepted after background sync");

    core.set_agents(&["late-agent"]);
    timeout(Duration::from_secs(25), async {
        while send(&relay, &batch).await != StatusCode::UNAUTHORIZED {
            sleep(Duration::from_millis(100)).await;
        }
    })
    .await
    .expect("revoked agent was still accepted after background sync");
    assert!(core.agent_requests.load(Ordering::SeqCst) >= 3);
    relay.stop().await;
}

#[tokio::test]
async fn rejects_invalid_requests_and_overflow() {
    let core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    let mut config = config(&core, spool.path());
    config.flush_interval = Duration::from_secs(60);
    config.max_buffer = 2;
    config.batch_size = 2;
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    let relay = start_relay(config).await;

    let text = [
        ("authorization", "Bearer relay-secret"),
        ("content-type", "text/plain"),
        ("content-encoding", "zstd"),
    ];
    assert_eq!(
        post_body(&relay, &text, b"hi".to_vec()).await,
        StatusCode::UNSUPPORTED_MEDIA_TYPE
    );
    assert_eq!(
        post_body(&relay, &BATCH_HEADERS[..1], b"hi".to_vec()).await,
        StatusCode::UNSUPPORTED_MEDIA_TYPE
    );
    assert_eq!(
        post_body(&relay, &BATCH_HEADERS, b"not zstd".to_vec()).await,
        StatusCode::BAD_REQUEST
    );

    assert_eq!(
        send(&relay, &agent_batch("api", &["1", "2"])).await,
        StatusCode::ACCEPTED
    );
    assert_eq!(
        send(&relay, &agent_batch("api", &["3"])).await,
        StatusCode::SERVICE_UNAVAILABLE
    );
}

#[tokio::test]
async fn shutdown_cancels_delivery_and_spools_all_remaining_parts_with_identical_bytes() {
    let mut core = fake_core().await;
    core.delay_ms.store(30_000, Ordering::SeqCst);
    let directory = tempfile::tempdir().unwrap();
    let mut cfg = config(&core, directory.path());
    cfg.batch_size = 1;
    cfg.core_max_decoded_bytes = 900;
    let relay = start_relay(cfg.clone()).await;
    let expected = [
        "one", "two", "three", "four", "five", "six", "seven", "eight",
    ];
    assert_eq!(
        send(&relay, &agent_batch("api", &expected)).await,
        StatusCode::ACCEPTED
    );
    eventually(|| core.requests() > 0).await;
    let original = core.bodies.lock().unwrap()[0].clone();
    relay.stop().await;
    assert!(spooled(directory.path()) > 1);
    assert_eq!(core.bodies.lock().unwrap()[1], original);

    core.delay_ms.store(0, Ordering::SeqCst);
    let relay = start_relay(cfg).await;
    let mut received = Vec::new();
    while received.len() < expected.len() {
        let batch = core.next_batch().await;
        for group in batch.groups {
            received.extend(group.events.into_iter().map(|event| event.message));
        }
    }
    assert_eq!(received, expected);
    assert_eq!(core.bodies.lock().unwrap()[2], original);
    eventually(|| spooled(directory.path()) == 0).await;
    relay.stop().await;
}

#[tokio::test]
async fn empty_batches_are_rejected_without_delivery_or_spooling() {
    let core = fake_core().await;
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    let directory = tempfile::tempdir().unwrap();
    let relay = start_relay(config(&core, directory.path())).await;
    let mut batch = agent_batch("api", &[]);
    for dropped in [0, 7] {
        batch.dropped = dropped;
        assert_eq!(send(&relay, &batch).await, StatusCode::BAD_REQUEST);
    }
    relay.stop().await;
    assert_eq!(core.requests(), 0);
    assert_eq!(spooled(directory.path()), 0);
}

#[tokio::test]
async fn oversized_spool_stops_ingest_and_resumes_after_file_is_repaired() {
    let mut core = fake_core().await;
    let directory = tempfile::tempdir().unwrap();
    let file = directory.path().join("00000000000000000000-1.batch");
    std::fs::File::create(&file)
        .unwrap()
        .set_len((3 << 20) + 1)
        .unwrap();
    let mut cfg = config(&core, directory.path());
    cfg.core_max_body_bytes = 1 << 20;
    cfg.core_max_decoded_bytes = 1 << 20;
    let relay = start_relay(cfg.clone()).await;
    timeout(WAIT, async {
        loop {
            if post_body(&relay, &BATCH_HEADERS, b"invalid".to_vec()).await
                == StatusCode::SERVICE_UNAVAILABLE
            {
                break;
            }
            sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(core.requests(), 0);
    assert!(file.exists());
    assert_eq!(std::fs::metadata(&file).unwrap().len(), (3 << 20) + 1);
    let fixed = CoreBatch {
        dropped: 0,
        groups: vec![Group {
            source: source("api"),
            dropped: 0,
            events: vec![normalize::event(record("repaired"))],
            agent: None,
        }],
    };
    relay.stop().await;
    std::fs::write(&file, core_wire::encode(&fixed)).unwrap();
    let relay = start_relay(cfg).await;
    assert_eq!(messages(&core.next_batch().await.groups[0]), ["repaired"]);
    assert_eq!(
        send(&relay, &agent_batch("api", &["new"])).await,
        StatusCode::ACCEPTED
    );
    assert_eq!(messages(&core.next_batch().await.groups[0]), ["new"]);
    relay.stop().await;
}

struct ProcessRelay(std::process::Child);
impl Drop for ProcessRelay {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}
async fn process_relay(dir: &Path, core: &Url, addr: SocketAddr) -> ProcessRelay {
    let process = ProcessRelay(
        std::process::Command::new(env!("CARGO_BIN_EXE_lognara-relay"))
            .env("LOGNARA_CORE_URL", core.as_str())
            .env("LOGNARA_CORE_TOKEN", TOKEN)
            .env("LOGNARA_SPOOL_DIR", dir)
            .env("LOGNARA_LISTEN_ADDR", addr.to_string())
            .env("LOGNARA_BATCH_SIZE", "1")
            .env("LOGNARA_FLUSH_INTERVAL_MS", "100")
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .spawn()
            .unwrap(),
    );
    timeout(WAIT, async {
        loop {
            if reqwest::get(format!("http://{addr}/v1/batches"))
                .await
                .is_ok()
            {
                break;
            }
            sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("relay process did not listen");
    process
}
#[tokio::test]
async fn sigkill_after_202_restores_confirmed_relay_parts_with_identical_bytes() {
    let mut core = fake_core().await;
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    let dir = tempfile::tempdir().unwrap();
    let socket = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = socket.local_addr().unwrap();
    drop(socket);
    let process = process_relay(dir.path(), &core.url, addr).await;
    let batch = agent_batch("api", &["one", "two", "three"]);
    let body = zstd::encode_all(&rmp_serde::to_vec_named(&batch).unwrap()[..], 3).unwrap();
    let response = reqwest::Client::new()
        .post(format!("http://{addr}/v1/batches"))
        .bearer_auth("relay-secret")
        .header("content-type", "application/msgpack")
        .header("content-encoding", "zstd")
        .body(body)
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::ACCEPTED);
    eventually(|| core.requests() > 0).await;
    let original = core.bodies.lock().unwrap()[0].clone();
    drop(process);
    assert!(spooled(dir.path()) > 0);
    core.respond(StatusCode::OK);
    let _restarted = process_relay(dir.path(), &core.url, addr).await;
    let delivered = core.next_batch().await;
    assert_eq!(messages(&delivered.groups[0]), ["one", "two", "three"]);
    assert!(
        core.bodies
            .lock()
            .unwrap()
            .iter()
            .skip(1)
            .any(|body| *body == original)
    );
}

#[tokio::test]
async fn provenance_survives_durable_relay_restart_and_reaches_core_attributes() {
    use lognara_relay::agent_wire::Origin;
    let mut core = fake_core().await;
    let spool = tempfile::tempdir().unwrap();
    let mut cfg = config(&core, spool.path());
    cfg.flush_interval = Duration::from_secs(60);
    let relay = start_relay(cfg.clone()).await;
    let mut batch = agent_batch("api", &["file payload", "stream payload"]);
    batch.records[0].origin = Some(Origin {
        source: "access".into(),
        path: Some("/var/log/app/access.log".into()),
        stream: None,
        offset: 10,
        end: 24,
        fragment: 1,
        continued: true,
    });
    batch.records[1].origin = Some(Origin {
        source: "errors".into(),
        path: None,
        stream: Some("stderr".into()),
        offset: 0,
        end: 15,
        fragment: 0,
        continued: false,
    });
    assert_eq!(send(&relay, &batch).await, StatusCode::ACCEPTED);
    // Отмена handler не подтверждает downstream; сохранённая группа должна пережить restart.
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    relay.stop().await;
    assert!(spooled(spool.path()) > 0);
    while core.batches.try_recv().is_ok() {}
    core.respond(StatusCode::OK);
    cfg.flush_interval = Duration::from_millis(20);
    let relay = start_relay(cfg).await;
    let received = core.next_batch().await;
    let events = &received.groups[0].events;
    assert_eq!(
        messages(&received.groups[0]),
        ["file payload", "stream payload"]
    );
    assert_eq!(events[0].attributes["lognara.source"], "access");
    assert_eq!(
        events[0].attributes["log.file.path"],
        "/var/log/app/access.log"
    );
    assert_eq!(events[0].attributes["log.origin.offset"], 10);
    assert_eq!(events[0].attributes["log.origin.end"], 24);
    assert_eq!(events[0].attributes["log.fragment.index"], 1);
    assert_eq!(events[0].attributes["log.fragment.continued"], true);
    assert_eq!(events[1].attributes["log.stream"], "stderr");
    eventually(|| spooled(spool.path()) == 0).await;
    relay.stop().await;
}

fn agent_report() -> serde_json::Value {
    serde_json::json!({
        "version": "9.9.9",
        "source": {"environment": "production", "server": "eu-prod-01", "backend": "barkcloud", "service": "api", "service_instance": null},
        "spool": {"used_bytes": 5, "limit_bytes": 100, "records": 1},
        "last_record_ms_ago": 1500, "last_delivery_ms_ago": 200, "last_failure_ms_ago": null,
        "delivery_failures": 0,
        "added_by_newer_agent": true
    })
}

async fn post_heartbeat(relay: &Relay, token: &str, body: String) -> StatusCode {
    reqwest::Client::new()
        .post(format!("http://{}/v1/heartbeat", relay.addr))
        .header("authorization", format!("Bearer {token}"))
        .body(body)
        .send()
        .await
        .unwrap()
        .status()
}

#[tokio::test]
async fn forwards_agent_heartbeats_and_own_telemetry_to_core() {
    let core = fake_core().await;
    core.respond(StatusCode::SERVICE_UNAVAILABLE);
    let directory = tempfile::tempdir().unwrap();
    let relay = start_relay(config(&core, directory.path())).await;
    let report = agent_report().to_string();
    assert_eq!(
        post_heartbeat(&relay, "unknown", report.clone()).await,
        StatusCode::UNAUTHORIZED
    );
    let mut unnamed = agent_report();
    unnamed["version"] = "".into();
    for bad in [
        "not json".to_owned(),
        unnamed.to_string(),
        "x".repeat(65 << 10),
    ] {
        assert_ne!(
            post_heartbeat(&relay, AGENT_TOKEN, bad).await,
            StatusCode::NO_CONTENT
        );
    }
    assert_eq!(
        post_heartbeat(&relay, AGENT_TOKEN, report).await,
        StatusCode::NO_CONTENT
    );
    assert_eq!(
        send(&relay, &agent_batch("api", &["one", "two"])).await,
        StatusCode::ACCEPTED
    );
    eventually(|| core.requests() > 0).await;
    let hash = token_hash(AGENT_TOKEN);
    let forwarded = || {
        core.heartbeats
            .lock()
            .unwrap()
            .iter()
            .rev()
            .find(|body| {
                body["agents"]
                    .as_array()
                    .is_some_and(|agents| !agents.is_empty())
                    && body["relay"]["delivery_failures"].as_u64() > Some(0)
            })
            .cloned()
    };
    eventually(|| forwarded().is_some()).await;
    let body = forwarded().unwrap();
    let agent = &body["agents"][0];
    assert_eq!(agent["token_sha256"], hash);
    assert!(agent["heartbeat_ms_ago"].as_u64().unwrap() < 5000);
    assert_eq!(agent["telemetry"]["version"], "9.9.9");
    assert_eq!(agent["telemetry"]["source"]["server"], "eu-prod-01");
    assert!(agent["telemetry"].get("added_by_newer_agent").is_none());
    let own = &body["relay"];
    assert_eq!(own["version"], env!("CARGO_PKG_VERSION"));
    assert!(own["spool"]["used_bytes"].as_u64().unwrap() > 0);
    assert_eq!(own["spool"]["records"], 2);
    assert!(own["last_ingest_ms_ago"].as_u64().is_some());
    assert!(own["last_delivery_ms_ago"].is_null());
    assert!(own["last_failure_ms_ago"].as_u64().is_some());
    let rates: f64 = core
        .heartbeats
        .lock()
        .unwrap()
        .iter()
        .map(|body| body["relay"]["events_per_second"].as_f64().unwrap())
        .sum();
    assert!(rates > 0.0);

    core.respond(StatusCode::OK);
    relay.stop().await;
}
