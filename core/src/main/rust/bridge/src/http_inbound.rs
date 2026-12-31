//! Inbound proxy listeners for Android:
//! 1. Ephemeral loopback HTTP proxy used by Android 10+ `VpnService.Builder.setHttpProxy`
//!    (`Bridge.nativeStartHttp` / `nativeStopHttp`).
//! 2. Config-driven `port` / `socks-port` / `mixed-port` listeners supporting both
//!    non-VPN proxy-only mode (`ClashService`) and LAN sharing (`allow-lan`).

use crate::logging::{emit_app_log, LogLevel};
use crate::state;
use meow_common::AuthConfig;
use meow_config::{ListenerConfig, ListenerSpec};
use meow_listener::{MixedListener, SnifferRuntime};
use meow_tunnel::Tunnel;
use parking_lot::Mutex;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use tokio::net::TcpListener;
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;

struct HttpServerHandle {
    cancel: CancellationToken,
    task: JoinHandle<()>,
}

struct ConfigListenerSet {
    cancel: CancellationToken,
    tasks: Vec<JoinHandle<()>>,
}

static HTTP_SERVER: Mutex<Option<HttpServerHandle>> = Mutex::new(None);
static CONFIG_LISTENERS: tokio::sync::Mutex<Option<ConfigListenerSet>> =
    tokio::sync::Mutex::const_new(None);

const LISTENER_SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(2);

pub fn start(listen_at: &str) -> Option<String> {
    stop();

    let addr_str = listen_at.to_string();
    let rt = state::runtime();
    let bound = rt.block_on(async move {
        let listener = TcpListener::bind(&addr_str).await.ok()?;
        let local_addr: SocketAddr = listener.local_addr().ok()?;
        let cancel = CancellationToken::new();
        let task_cancel = cancel.clone();
        let in_port = local_addr.port();

        let task = tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = task_cancel.cancelled() => break,
                    res = listener.accept() => {
                        let (stream, peer) = match res {
                            Ok(accepted) => accepted,
                            Err(e) => {
                                // Never kill the Android VpnService system HTTP proxy on a
                                // transient accept error (e.g. EMFILE / ECONNABORTED).
                                emit_app_log(
                                    LogLevel::Warning,
                                    format!("[APP] Local HTTP proxy accept error: {e}"),
                                );
                                tokio::select! {
                                    _ = task_cancel.cancelled() => break,
                                    _ = tokio::time::sleep(Duration::from_millis(50)) => continue,
                                }
                            }
                        };
                        let Some(tunnel) = state::current_tunnel() else {
                            drop(stream);
                            continue;
                        };
                        let sniffer = state::current_sniffer();
                        tokio::spawn(async move {
                            meow_listener::http_proxy::handle_http(
                                &tunnel,
                                stream,
                                peer,
                                sniffer.as_deref(),
                                None,
                                "android-http",
                                in_port,
                                None,
                            )
                            .await;
                        });
                    }
                }
            }
        });

        Some((local_addr.to_string(), HttpServerHandle { cancel, task }))
    });

    let Some((actual_addr, handle)) = bound else {
        emit_app_log(
            LogLevel::Warning,
            format!("[APP] Failed to bind local HTTP proxy at {listen_at}"),
        );
        return None;
    };

    *HTTP_SERVER.lock() = Some(handle);
    emit_app_log(
        LogLevel::Info,
        format!("[APP] Local HTTP proxy listening at {actual_addr}"),
    );
    Some(actual_addr)
}

pub fn stop() {
    let Some(mut handle) = HTTP_SERVER.lock().take() else {
        return;
    };
    handle.cancel.cancel();
    if tokio::runtime::Handle::try_current().is_ok() {
        handle.task.abort();
        return;
    }
    state::runtime().block_on(async move {
        if tokio::time::timeout(Duration::from_millis(500), &mut handle.task)
            .await
            .is_err()
        {
            handle.task.abort();
            let _ = tokio::time::timeout(Duration::from_millis(200), handle.task).await;
        }
    });
}

/// Stop all active config-driven (`port`/`socks-port`/`mixed-port`) listeners and
/// wait until their `TcpListener` sockets have been dropped so ports can be rebound.
#[cfg(test)]
pub async fn stop_config_listeners() {
    let mut guard = CONFIG_LISTENERS.lock().await;
    stop_locked(&mut guard).await;
}

/// Replace active config-driven listeners with those declared in `config`
/// (`port`, `socks-port`, `mixed-port`, respecting `allow-lan`, `bind-address`,
/// `authentication`, and `lan-allowed-ips`/`lan-disallowed-ips`).
pub async fn start_config_listeners(
    tunnel: &Tunnel,
    listeners: &ListenerConfig,
    auth: &Arc<AuthConfig>,
    sniffer: &Arc<SnifferRuntime>,
) {
    let mut guard = CONFIG_LISTENERS.lock().await;
    stop_locked(&mut guard).await;

    let cancel = CancellationToken::new();
    let mut tasks = Vec::new();

    for nl in &listeners.named {
        if nl.port == 0 {
            continue;
        }
        if !matches!(
            nl.spec,
            ListenerSpec::Mixed | ListenerSpec::Http | ListenerSpec::Socks5
        ) {
            continue;
        }
        let ip: IpAddr = match nl.listen.as_str() {
            "*" | "" => IpAddr::V4(Ipv4Addr::UNSPECIFIED),
            other => match other.parse() {
                Ok(ip) => ip,
                Err(e) => {
                    emit_app_log(
                        LogLevel::Warning,
                        format!("[APP] Listener '{}' invalid bind '{}': {e}", nl.name, other),
                    );
                    continue;
                }
            },
        };
        let addr = SocketAddr::new(ip, nl.port);
        let socket = match TcpListener::bind(addr).await {
            Ok(s) => s,
            Err(e) => {
                emit_app_log(
                    LogLevel::Warning,
                    format!("[APP] Failed to bind listener '{}' on {addr}: {e}", nl.name),
                );
                continue;
            }
        };
        let bound = socket.local_addr().unwrap_or(addr);
        let listener = MixedListener::new(tunnel.clone(), bound, nl.name.clone())
            .with_sniffer(Arc::clone(sniffer))
            .with_auth(Arc::clone(auth))
            .with_lan_acl_slot(Arc::clone(&listeners.lan_acl_slot))
            .with_client_acl(nl.client_acl.clone())
            .with_max_connections(nl.max_connections)
            .with_tcp_keepalive(listeners.tcp_keepalive)
            .with_route_override(nl.route_override.clone());

        emit_app_log(
            LogLevel::Info,
            format!("[APP] Proxy listener '{}' listening at {bound}", nl.name),
        );

        let task_cancel = cancel.clone();
        let name = nl.name.clone();
        let task = tokio::spawn(async move {
            tokio::select! {
                _ = task_cancel.cancelled() => {}
                res = listener.run_on(socket) => {
                    if let Err(e) = res {
                        emit_app_log(
                            LogLevel::Warning,
                            format!("[APP] Proxy listener '{name}' exited: {e}"),
                        );
                    }
                }
            }
        });
        tasks.push(task);
    }

    if !tasks.is_empty() {
        *guard = Some(ConfigListenerSet { cancel, tasks });
    }
}

async fn stop_locked(slot: &mut Option<ConfigListenerSet>) {
    let Some(set) = slot.take() else {
        return;
    };
    set.cancel.cancel();
    for task in set.tasks {
        let _ = tokio::time::timeout(LISTENER_SHUTDOWN_TIMEOUT, task).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn config_listeners_bind_reload_and_release_port() {
        let _engine_guard = state::TEST_ENGINE_LOCK.lock().await;
        // Pick an ephemeral free port, release it, then let ConfigListeners bind and rebind it.
        let probe = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = probe.local_addr().unwrap().port();
        drop(probe);

        let yaml = format!(
            "mode: rule\nmixed-port: {port}\nallow-lan: false\ndns:\n  enable: true\n  nameserver: [223.5.5.5]\nproxies: []\nproxy-groups: []\nrules:\n  - MATCH,DIRECT\n"
        );
        let cfg = meow_config::load_config_from_str(&yaml).await.unwrap();
        let tunnel = Tunnel::new_with_slot(Arc::clone(&cfg.dns.resolver_slot));

        assert_eq!(cfg.listeners.named.len(), 1);
        let sniffer = Arc::new(SnifferRuntime::new(cfg.sniffer));
        start_config_listeners(&tunnel, &cfg.listeners, &cfg.auth, &sniffer).await;
        // Port must be actively bound by the mixed listener.
        assert!(
            TcpListener::bind(("127.0.0.1", port)).await.is_err(),
            "port {port} should be held by config listener"
        );

        // Reloading on the exact same port must cleanly release and rebind without EADDRINUSE.
        start_config_listeners(&tunnel, &cfg.listeners, &cfg.auth, &sniffer).await;
        assert!(
            TcpListener::bind(("127.0.0.1", port)).await.is_err(),
            "port {port} should remain held after reload"
        );

        stop_config_listeners().await;
        // Port must be free again immediately after stop_config_listeners().
        let rebound = TcpListener::bind(("127.0.0.1", port)).await;
        assert!(rebound.is_ok(), "port {port} should be released after stop");
    }
}
