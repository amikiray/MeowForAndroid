//! Process-wide runtime and kernel state for the Android bridge.

use dashmap::DashMap;
use fancy_regex::Regex;
use meow_common::HealthCheckSpec;
use meow_config::proxy_provider::ProxyProvider;
use meow_config::proxy_provider_refresh::ProxyProviderRefreshSupervisor;
use meow_config::raw::RawProxyProvider;
use meow_config::rule_provider::RuleProvider;
use meow_config::rule_provider_refresh::RefreshSupervisor as RuleProviderRefreshSupervisor;
use meow_dns::Resolver;
use meow_listener::SnifferRuntime;
use meow_tunnel::Tunnel;
use parking_lot::{Mutex, RwLock};
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::Instant;
use tokio_util::sync::CancellationToken;

static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();

pub fn runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .max_blocking_threads(32)
            .enable_all()
            .build()
            .expect("failed to build tokio runtime")
    })
}

pub struct TrafficState {
    /// Cumulative totals carried over from prior `Tunnel` generations since the last `reset()`.
    carried_up: u64,
    carried_down: u64,
    /// Snapshot of the current `Tunnel` at the time of the last `reset()`, subtracted so
    /// `queryTotal` starts from 0 after each VPN session reset.
    base_up: u64,
    base_down: u64,
    /// Last sampled effective cumulative totals and timestamp for `queryNow` rate.
    last_up: u64,
    last_down: u64,
    last_at: Instant,
    /// Cached per-second speed (bytes/sec) updated whenever >= 500ms elapses.
    rate_up: u64,
    rate_down: u64,
}

impl TrafficState {
    fn new() -> Self {
        Self {
            carried_up: 0,
            carried_down: 0,
            base_up: 0,
            base_down: 0,
            last_up: 0,
            last_down: 0,
            last_at: Instant::now(),
            rate_up: 0,
            rate_down: 0,
        }
    }

    pub fn reset(&mut self, cur_up: u64, cur_down: u64) {
        self.carried_up = 0;
        self.carried_down = 0;
        self.base_up = cur_up;
        self.base_down = cur_down;
        self.last_up = 0;
        self.last_down = 0;
        self.last_at = Instant::now();
        self.rate_up = 0;
        self.rate_down = 0;
    }

    /// Preserve cumulative totals when swapping in a fresh `Tunnel` (whose stats start at 0).
    pub fn on_tunnel_replaced(&mut self, old_cur_up: u64, old_cur_down: u64) {
        let (tot_up, tot_down) = self.query_total(old_cur_up, old_cur_down);
        self.carried_up = tot_up;
        self.carried_down = tot_down;
        self.base_up = 0;
        self.base_down = 0;
    }

    pub fn query_total(&self, cur_up: u64, cur_down: u64) -> (u64, u64) {
        (
            self.carried_up
                .saturating_add(cur_up.saturating_sub(self.base_up)),
            self.carried_down
                .saturating_add(cur_down.saturating_sub(self.base_down)),
        )
    }

    pub fn query_now(&mut self, cur_up: u64, cur_down: u64) -> (u64, u64) {
        let (tot_up, tot_down) = self.query_total(cur_up, cur_down);
        let now = Instant::now();
        let elapsed = now.saturating_duration_since(self.last_at);
        let ms = elapsed.as_millis() as u64;
        if ms >= 500 {
            let du = tot_up.saturating_sub(self.last_up);
            let dd = tot_down.saturating_sub(self.last_down);
            self.rate_up = du.saturating_mul(1000) / ms;
            self.rate_down = dd.saturating_mul(1000) / ms;
            self.last_up = tot_up;
            self.last_down = tot_down;
            self.last_at = now;
        }
        (self.rate_up, self.rate_down)
    }
}

pub struct ActiveEngine {
    pub tunnel: Tunnel,
    pub resolver: Arc<Resolver>,
    pub sniffer: Arc<SnifferRuntime>,
    pub proxy_providers: Arc<DashMap<String, Arc<ProxyProvider>>>,
    pub rule_providers: Arc<RwLock<HashMap<String, Arc<RuleProvider>>>>,
    pub raw_proxy_providers: Option<HashMap<String, RawProxyProvider>>,
    pub health_specs: Vec<HealthCheckSpec>,
    pub group_order: Vec<String>,
    pub proxy_provider_refresh: Option<ProxyProviderRefreshSupervisor>,
    pub rule_provider_refresh: Option<RuleProviderRefreshSupervisor>,
    pub health_cancel: CancellationToken,
}

pub struct GlobalState {
    pub home_dir: RwLock<PathBuf>,
    pub version_name: RwLock<String>,
    pub sdk_version: AtomicI32,
    pub tz_offset_secs: AtomicI32,
    pub suspended: AtomicBool,
    pub engine_generation: AtomicU64,
    pub engine: RwLock<Option<ActiveEngine>>,
    pub subtitle_pattern: RwLock<Option<Arc<Regex>>>,
    pub installed_apps: RwLock<HashMap<i32, String>>,
    pub session_override: RwLock<String>,
    pub traffic: Mutex<TrafficState>,
    pub logcat_cancel: Mutex<Option<(u64, CancellationToken)>>,
    pub logcat_seq: AtomicU64,
}

static STATE: OnceLock<GlobalState> = OnceLock::new();

#[cfg(test)]
pub static TEST_ENGINE_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

pub fn global() -> &'static GlobalState {
    STATE.get_or_init(|| GlobalState {
        home_dir: RwLock::new(PathBuf::from(".")),
        version_name: RwLock::new(String::from("1.0.0")),
        sdk_version: AtomicI32::new(29),
        tz_offset_secs: AtomicI32::new(0),
        suspended: AtomicBool::new(false),
        engine_generation: AtomicU64::new(0),
        engine: RwLock::new(None),
        subtitle_pattern: RwLock::new(None),
        installed_apps: RwLock::new(HashMap::new()),
        session_override: RwLock::new(String::from("{}")),
        traffic: Mutex::new(TrafficState::new()),
        logcat_cancel: Mutex::new(None),
        logcat_seq: AtomicU64::new(0),
    })
}

pub fn next_engine_generation() -> u64 {
    global().engine_generation.fetch_add(1, Ordering::SeqCst) + 1
}

pub fn engine_generation() -> u64 {
    global().engine_generation.load(Ordering::SeqCst)
}

pub fn register_logcat_cancel(token: CancellationToken) -> u64 {
    let id = global().logcat_seq.fetch_add(1, Ordering::SeqCst) + 1;
    let prev = global().logcat_cancel.lock().replace((id, token));
    if let Some((_, old)) = prev {
        old.cancel();
    }
    id
}

pub fn cancel_logcat_if_matches(id: u64) {
    let mut guard = global().logcat_cancel.lock();
    if guard.as_ref().is_some_and(|(active_id, _)| *active_id == id) {
        if let Some((_, token)) = guard.take() {
            token.cancel();
        }
    }
}

/// Exact bit-packing contract expected by `io.github.meow.android.core.model.Traffic`
/// (ported from `core/src/main/cpp/bridge_helper.c`).
pub fn down_scale_traffic(value: u64) -> u64 {
    if value > 1024 * 1024 * 1024 {
        return ((value.saturating_mul(100) / 1024 / 1024 / 1024) & 0x3FFF_FFFF) | (3u64 << 30);
    }
    if value > 1024 * 1024 {
        return ((value.saturating_mul(100) / 1024 / 1024) & 0x3FFF_FFFF) | (2u64 << 30);
    }
    if value > 1024 {
        return ((value.saturating_mul(100) / 1024) & 0x3FFF_FFFF) | (1u64 << 30);
    }
    value & 0x3FFF_FFFF
}

pub fn pack_traffic(upload: u64, download: u64) -> i64 {
    ((down_scale_traffic(upload) << 32) | down_scale_traffic(download)) as i64
}

pub fn default_user_agent() -> String {
    let version = global().version_name.read();
    format!("MeowForAndroid/{version} clash.meta (Clash)")
}

pub fn current_tunnel() -> Option<Tunnel> {
    global().engine.read().as_ref().map(|e| e.tunnel.clone())
}

pub fn current_resolver() -> Option<Arc<Resolver>> {
    global()
        .engine
        .read()
        .as_ref()
        .map(|e| Arc::clone(&e.resolver))
}

pub fn current_sniffer() -> Option<Arc<SnifferRuntime>> {
    global()
        .engine
        .read()
        .as_ref()
        .map(|e| Arc::clone(&e.sniffer))
}

pub fn current_health_cancel() -> Option<CancellationToken> {
    global()
        .engine
        .read()
        .as_ref()
        .map(|e| e.health_cancel.clone())
}

pub fn set_suspended(suspended: bool) {
    // Acquire `engine.write()` before flipping `suspended` so `apply_patched_yaml`
    // cannot observe a stale suspend state while installing a new engine.
    let mut guard = global().engine.write();
    let prev = global().suspended.swap(suspended, Ordering::SeqCst);
    if prev == suspended {
        return;
    }
    let Some(engine) = guard.as_mut() else {
        return;
    };
    // `nativeSuspend` is invoked from a Kotlin coroutine thread (not a Tokio worker);
    // enter the bridge runtime so `reconcile_health_checks` and provider refresh
    // supervisors can call `tokio::spawn` without panicking with "no reactor running".
    let _enter = runtime().enter();
    if suspended {
        // Pause periodic health checks and provider refreshes to save battery in Doze/screen-off.
        engine.tunnel.reconcile_health_checks(&[]);
        engine.proxy_provider_refresh.take();
        engine.rule_provider_refresh.take();
    } else {
        engine.tunnel.reconcile_health_checks(&engine.health_specs);
        let p_sup = ProxyProviderRefreshSupervisor::default();
        p_sup.reconcile(&engine.proxy_providers, engine.raw_proxy_providers.as_ref());
        engine.proxy_provider_refresh = Some(p_sup);

        let r_sup = RuleProviderRefreshSupervisor::default();
        r_sup.reconcile(&engine.rule_providers);
        engine.rule_provider_refresh = Some(r_sup);
    }
}

pub fn update_installed_apps(uid_list: &str) {
    let mut map = HashMap::new();
    for item in uid_list.split(',') {
        if let Some((uid_str, pkg)) = item.split_once(':') {
            if let Ok(uid) = uid_str.trim().parse::<i32>() {
                map.insert(uid, pkg.to_string());
            }
        }
    }
    *global().installed_apps.write() = map;
}

pub fn app_for_uid(uid: i32) -> Option<String> {
    if uid < 0 {
        return None;
    }
    global().installed_apps.read().get(&uid).cloned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn down_scale_traffic_matches_c_reference() {
        assert_eq!(down_scale_traffic(0), 0);
        assert_eq!(down_scale_traffic(512), 512);
        assert_eq!(down_scale_traffic(2048), 200 | (1 << 30));
        assert_eq!(down_scale_traffic(2 * 1024 * 1024), 200 | (2 << 30));
        assert_eq!(down_scale_traffic(2 * 1024 * 1024 * 1024), 200 | (3 << 30));
    }

    #[test]
    fn installed_apps_parses_uid_pairs() {
        update_installed_apps("10123:com.example.a,10456:com.example.b,bad");
        assert_eq!(app_for_uid(10123).as_deref(), Some("com.example.a"));
        assert_eq!(app_for_uid(10456).as_deref(), Some("com.example.b"));
        assert_eq!(app_for_uid(-1), None);
    }

    #[test]
    fn traffic_state_carries_over_across_tunnel_replacement_and_resets() {
        let mut ts = TrafficState::new();
        assert_eq!(ts.query_total(100, 200), (100, 200));
        ts.on_tunnel_replaced(100, 200);
        // New tunnel starts at (0, 0), carried totals remain (100, 200).
        assert_eq!(ts.query_total(0, 0), (100, 200));
        assert_eq!(ts.query_total(50, 75), (150, 275));
        // Reset zeroes cumulative traffic even after subsequent tunnel replacement.
        ts.reset(50, 75);
        assert_eq!(ts.query_total(50, 75), (0, 0));
        ts.on_tunnel_replaced(50, 75);
        assert_eq!(ts.query_total(0, 0), (0, 0));
        assert_eq!(ts.query_total(10, 20), (10, 20));
    }

    #[test]
    fn set_suspended_toggle_from_non_tokio_thread_does_not_panic() {
        let _engine_guard = TEST_ENGINE_LOCK.blocking_lock();
        let yaml = r#"mode: rule
dns:
  enable: true
  nameserver: [223.5.5.5]
proxies: []
proxy-groups:
  - name: Auto
    type: url-test
    proxies: [DIRECT]
    url: http://www.gstatic.com/generate_204
    interval: 300
rules:
  - MATCH,Auto
"#;
        let cfg = runtime()
            .block_on(meow_config::load_config_from_str(yaml))
            .expect("load config");
        let health_specs = meow_config::extract_health_check_specs(
            cfg.raw.proxy_groups.as_deref().unwrap_or(&[]),
        );
        assert!(
            !health_specs.is_empty(),
            "test config must produce at least one HealthCheckSpec"
        );

        let tunnel = Tunnel::new_with_slot(Arc::clone(&cfg.dns.resolver_slot));
        tunnel.update_routing(cfg.proxies, cfg.rules, cfg.sub_rules, cfg.dialer_registry);
        let engine = ActiveEngine {
            tunnel,
            resolver: Arc::clone(&cfg.dns.resolver),
            sniffer: Arc::new(SnifferRuntime::new(cfg.sniffer)),
            proxy_providers: Arc::new(DashMap::new()),
            rule_providers: Arc::new(RwLock::new(HashMap::new())),
            raw_proxy_providers: None,
            health_specs,
            group_order: vec!["Auto".to_string()],
            proxy_provider_refresh: None,
            rule_provider_refresh: None,
            health_cancel: CancellationToken::new(),
        };
        let prev_engine = global().engine.write().replace(engine);
        global().suspended.store(false, Ordering::SeqCst);

        // Reproduce Android's SuspendModule calling nativeSuspend(true) -> nativeSuspend(false)
        // from a plain OS / Kotlin thread with no Tokio runtime entered.
        let handle = std::thread::spawn(|| {
            set_suspended(true);
            set_suspended(false);
            set_suspended(true);
        });
        handle
            .join()
            .expect("set_suspended from non-Tokio thread must not panic");

        // Clean up test state so health-check tasks are stopped.
        let test_engine = global().engine.write().take();
        if let Some(eng) = test_engine {
            let _enter = runtime().enter();
            eng.tunnel.reconcile_health_checks(&[]);
        }
        *global().engine.write() = prev_engine;
        global().suspended.store(false, Ordering::SeqCst);
    }

    #[test]
    fn logcat_unsubscribe_only_cancels_matching_subscription() {
        let tok1 = CancellationToken::new();
        let id1 = register_logcat_cancel(tok1.clone());
        let tok2 = CancellationToken::new();
        let id2 = register_logcat_cancel(tok2.clone());

        assert!(tok1.is_cancelled(), "replacing subscription must cancel previous");
        assert!(!tok2.is_cancelled());

        // Stale unsubscribe from subscriber 1 must NOT cancel subscriber 2.
        cancel_logcat_if_matches(id1);
        assert!(!tok2.is_cancelled());

        cancel_logcat_if_matches(id2);
        assert!(tok2.is_cancelled());
    }
}
