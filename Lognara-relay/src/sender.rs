//! Доставляет сохранённые тела core; удаляет только после успешного ACK.

use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use reqwest::header::{CONTENT_ENCODING, CONTENT_TYPE};
use reqwest::{Client, StatusCode, Url};
use tokio::time::{self, Instant, MissedTickBehavior};
use tokio_util::sync::CancellationToken;
use tracing::{error, warn};

use crate::config::Config;
use crate::heartbeat::Telemetry;
use crate::memory::{CODEC_WORKSPACE, Resources};
use crate::spool::Spool;

pub struct Sender {
    spool: Spool,
    core: Core,
    resources: Arc<Resources>,
    shutdown: CancellationToken,
    flush_interval: Duration,
    quarantine_after: Duration,
    batch_size: usize,
    replay_limit: usize,
}

impl Sender {
    pub fn new(
        config: &Config,
        spool: Spool,
        shutdown: CancellationToken,
        resources: Arc<Resources>,
        telemetry: Arc<Telemetry>,
    ) -> Self {
        Self {
            spool,
            core: Core {
                client: Client::builder()
                    .timeout(Duration::from_secs(30))
                    .build()
                    .expect("HTTP client builds"),
                url: config.core_url.clone(),
                token: config.core_token.clone(),
                telemetry,
            },
            resources,
            shutdown,
            flush_interval: config.flush_interval,
            quarantine_after: config.quarantine_after,
            batch_size: config.batch_size,
            replay_limit: config.sender_bytes().unwrap() - CODEC_WORKSPACE,
        }
    }

    pub async fn run(self) {
        let mut ticker = time::interval_at(Instant::now(), self.flush_interval);
        ticker.set_missed_tick_behavior(MissedTickBehavior::Delay);
        loop {
            let flush = tokio::select! {
                _ = self.shutdown.cancelled() => break,
                _ = ticker.tick() => true,
                _ = self.spool.changed() => self.spool.events() >= self.batch_size as u64,
            };
            if flush {
                tokio::select! {
                    _ = self.shutdown.cancelled() => break,
                    _ = self.flush() => {},
                }
            }
        }
        let _ = time::timeout(Duration::from_secs(5), self.flush()).await;
        self.spool.drain().await;
        if !self.spool.is_empty() {
            warn!(
                batches = self.spool.len(),
                "confirmed batches remain in spool"
            );
        }
    }

    async fn flush(&self) {
        let mut rejected = lognara_spool::Rejections::default();
        let mut backoff = Duration::from_millis(100);
        loop {
            let body = match self.spool.oldest_limited(self.replay_limit).await {
                Ok(body) => body,
                Err(error) => {
                    self.resources.set_ready(false);
                    error!(%error, "spool read failed; file retained, ingest paused");
                    return;
                }
            };
            self.resources.set_ready(self.spool.fits_replay_limit());
            let Some(body) = body else {
                return;
            };
            let body = Bytes::from(body);
            let status = self.core.deliver(body.clone()).await;
            if !status.is_some_and(|s| s.is_success()) {
                let mut archived = false;
                if rejected.record(status.map_or(0, |s| s.as_u16()), self.quarantine_after) {
                    match self.spool.quarantine(body).await {
                        Ok(path) => {
                            error!(file = %path.display(), ?status, "batch quarantined after repeated rejection");
                            archived = true;
                        }
                        Err(error) => error!(%error, ?status, "quarantine failed; retaining batch"),
                    }
                }
                if !archived {
                    if self.shutdown.is_cancelled() {
                        return;
                    }
                    time::sleep(backoff).await;
                    backoff = (backoff * 2).min(Duration::from_secs(10));
                    continue;
                }
            }
            rejected = Default::default();
            backoff = Duration::from_millis(100);
            if let Err(error) = self.spool.remove_oldest().await {
                self.resources.set_ready(false);
                error!(%error, "spool ACK failed; ingest paused");
                return;
            }
        }
    }
}

struct Core {
    client: Client,
    url: Url,
    token: String,
    telemetry: Arc<Telemetry>,
}
impl Core {
    async fn deliver(&self, body: Bytes) -> Option<StatusCode> {
        match self
            .client
            .post(self.url.clone())
            .bearer_auth(&self.token)
            .header(CONTENT_TYPE, "application/msgpack")
            .header(CONTENT_ENCODING, "zstd")
            .body(body)
            .send()
            .await
        {
            Ok(response) if response.status().is_success() => {
                self.telemetry.delivered();
                Some(response.status())
            }
            Ok(response) => {
                let status: StatusCode = response.status();
                warn!(%status, "core rejected batch; retained for retry");
                self.telemetry.failed();
                Some(status)
            }
            Err(error) => {
                warn!(%error, "core unavailable; batch retained");
                self.telemetry.failed();
                None
            }
        }
    }
}
