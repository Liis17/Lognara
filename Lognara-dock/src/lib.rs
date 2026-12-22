//! lognara-dock: веб-интерфейс Lognara за nginx. Проверяет вход по htpasswd и passkey,
//! хранит сессии в SQLite и показывает логи core в реальном времени.

pub mod access;
pub mod account;
pub mod alerts;
pub mod api;
pub mod auth;
pub mod config;
pub mod core_client;
pub mod devices;
pub mod htpasswd;
pub mod infra;
pub mod issues;
pub mod live;
pub mod log_alerts;
pub mod mcp;
pub mod mcp_access;
pub mod oauth;
pub mod passkey;
pub mod patterns;
pub mod query;
pub mod series;
pub mod session;
pub mod store;
pub mod token_access;
pub mod version;

use std::io;

use tokio::net::TcpListener;
use tokio_util::sync::CancellationToken;

use crate::api::AppState;

/// Обслуживает HTTP на `listener`, пока не отменён `shutdown`.
pub async fn run(
    app: AppState,
    listener: TcpListener,
    shutdown: CancellationToken,
) -> io::Result<()> {
    let stop = app.shutdown.clone();
    tokio::spawn(issues::watch(app.clone()));
    tokio::spawn(alerts::watch(app.clone()));
    tokio::spawn(alerts::deliver(app.clone()));
    axum::serve(listener, api::router(app))
        .with_graceful_shutdown(async move {
            shutdown.cancelled().await;
            // SSE-потоки бесконечны: без отмены graceful shutdown ждал бы их вечно.
            stop.cancel();
        })
        .await
}
