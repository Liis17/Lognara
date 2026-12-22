//! Раздельные резервы приёма, накопленных моделей и отправки.

use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use tokio::sync::OwnedSemaphorePermit;
use tokio::sync::Semaphore;

use crate::config::Config;

pub const MAX_BODY: usize = 64 << 20;
pub const MAX_DECODED: usize = 256 << 20;
/// Общий RAM процесса или контейнера, MB; из него вычитается `RUNTIME_RESERVE`.
pub const DEFAULT_MEMORY_MB: usize = 2048;
pub const MIN_MEMORY_MB: usize = 2048;
/// Память runtime, стеков и аллокатора вне резервов приёма, моделей и отправки.
pub const RUNTIME_RESERVE: usize = 256 << 20;
pub const DEFAULT_MODEL: usize = 256 << 20;
pub const DEFAULT_BUFFER: usize = 256 << 20;
pub const CODEC_WORKSPACE: usize = 128 << 20;

pub async fn run_blocking<T: Send + 'static>(
    permit: OwnedSemaphorePermit,
    work: impl FnOnce() -> T + Send + 'static,
) -> Result<T, tokio::task::JoinError> {
    tokio::task::spawn_blocking(move || {
        let _permit = permit;
        work()
    })
    .await
}

pub struct Resources {
    // 128 KiB из runtime reserve. Один ключ всегда попадает под одну блокировку.
    pub(crate) recent: [Mutex<VecDeque<crate::agents::Hash>>; 16],
    pub slots: Arc<Semaphore>,
    pub buffered: Arc<Pool>,
    pub model_limit: usize,
    pub body_limit: usize,
    pub decoded_limit: usize,
    pub core_model_limit: usize,
    ready: AtomicBool,
    accepting: AtomicBool,
    concurrency: usize,
}

impl Resources {
    pub fn new(config: &Config) -> Arc<Self> {
        Arc::new(Self {
            recent: std::array::from_fn(|_| Mutex::new(VecDeque::with_capacity(256))),
            slots: Arc::new(Semaphore::new(config.max_ingest_concurrency)),
            buffered: Pool::new(config.max_buffer_bytes),
            model_limit: config.max_model_bytes,
            body_limit: config.core_max_body_bytes,
            decoded_limit: config.core_max_decoded_bytes,
            core_model_limit: config.core_max_model_bytes,
            ready: AtomicBool::new(true),
            accepting: AtomicBool::new(true),
            concurrency: config.max_ingest_concurrency,
        })
    }

    pub fn ready(&self) -> bool {
        self.accepting.load(Ordering::Acquire) && self.ready.load(Ordering::Acquire)
    }

    pub fn set_ready(&self, ready: bool) {
        self.ready.store(ready, Ordering::Release);
    }

    pub fn stop(&self) {
        self.accepting.store(false, Ordering::Release);
    }

    /// После остановки HTTP ждём также работников отменённых запросов.
    pub async fn drain(&self) {
        self.stop();
        let _all = self
            .slots
            .clone()
            .acquire_many_owned(self.concurrency as u32)
            .await;
    }
}

#[derive(Debug)]
pub struct Pool {
    limit: usize,
    used: Mutex<usize>,
}

#[derive(Debug, PartialEq)]
pub enum ReserveError {
    TooLarge,
    Full,
}

impl Pool {
    pub fn new(limit: usize) -> Arc<Self> {
        Arc::new(Self {
            limit,
            used: Mutex::new(0),
        })
    }

    pub fn reserve(self: &Arc<Self>, bytes: usize) -> Result<Reservation, ReserveError> {
        if bytes > self.limit {
            return Err(ReserveError::TooLarge);
        }
        let mut used = self.used.lock().unwrap();
        if bytes > self.limit - *used {
            return Err(ReserveError::Full);
        }
        *used += bytes;
        Ok(Reservation {
            pool: self.clone(),
            bytes,
        })
    }

    #[cfg(test)]
    pub fn used(&self) -> usize {
        *self.used.lock().unwrap()
    }
}

#[derive(Debug)]
pub struct Reservation {
    pool: Arc<Pool>,
    bytes: usize,
}

impl Drop for Reservation {
    fn drop(&mut self) {
        *self.pool.used.lock().unwrap() -= self.bytes;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reservations_release_capacity_and_distinguish_permanent_overflow() {
        let pool = Pool::new(100);
        let first = pool.reserve(60).unwrap();
        assert!(matches!(pool.reserve(50), Err(ReserveError::Full)));
        assert!(matches!(pool.reserve(101), Err(ReserveError::TooLarge)));
        drop(first);
        assert!(pool.reserve(100).is_ok());
        assert_eq!(pool.used(), 0);
    }

    #[tokio::test]
    async fn cancelled_awaiter_keeps_worker_reservation_until_completion() {
        let slots = Arc::new(Semaphore::new(1));
        let permit = slots.clone().try_acquire_owned().unwrap();
        let (started, begun) = tokio::sync::oneshot::channel();
        let (release, wait) = std::sync::mpsc::channel();
        let request = tokio::spawn(run_blocking(permit, move || {
            started.send(()).unwrap();
            wait.recv().unwrap();
        }));
        begun.await.unwrap();
        request.abort();
        let _ = request.await;
        assert!(slots.clone().try_acquire_owned().is_err());
        release.send(()).unwrap();
        let permit = tokio::time::timeout(std::time::Duration::from_secs(1), slots.acquire_owned())
            .await
            .unwrap()
            .unwrap();
        drop(permit);
    }

    #[tokio::test]
    async fn shutdown_closes_admission_and_waits_for_a_detached_worker() {
        let config = Config::from_lookup(|name| match name {
            "LOGNARA_CORE_URL" => Some("http://localhost/v1/batches".into()),
            "LOGNARA_CORE_TOKEN" => Some("secret".into()),
            _ => None,
        })
        .unwrap();
        let resources = Resources::new(&config);
        let permit = resources.slots.clone().try_acquire_owned().unwrap();
        let (started, begun) = tokio::sync::oneshot::channel();
        let (release, wait) = std::sync::mpsc::channel();
        let request = tokio::spawn(run_blocking(permit, move || {
            started.send(()).unwrap();
            wait.recv().unwrap();
        }));
        begun.await.unwrap();
        request.abort();
        let _ = request.await;
        let draining = resources.clone();
        let mut drain = tokio::spawn(async move { draining.drain().await });
        assert!(
            tokio::time::timeout(std::time::Duration::from_millis(10), &mut drain)
                .await
                .is_err()
        );
        assert!(!resources.ready());
        release.send(()).unwrap();
        tokio::time::timeout(std::time::Duration::from_secs(1), drain)
            .await
            .unwrap()
            .unwrap();
        resources.set_ready(true);
        assert!(!resources.ready(), "shutdown must keep admission closed");
    }
}
