//! Configuration loading, override merging, subscription/provider fetching,
//! GeoIP sideloading, and provider management for ClashForAndroid.

use crate::http_inbound;
use crate::logging::{emit_app_log, set_log_level, LogLevel};
use crate::protect;
use crate::state::{self, ActiveEngine};
use anyhow::{anyhow, Context, Result};
use dashmap::DashMap;
use fancy_regex::{Regex, RegexBuilder};
use meow_config::proxy_provider_refresh::ProxyProviderRefreshSupervisor;
use meow_config::rule_provider::ProviderType;
use meow_config::rule_provider_refresh::RefreshSupervisor as RuleProviderRefreshSupervisor;
use meow_listener::SnifferRuntime;
use meow_tunnel::Tunnel;
use parking_lot::RwLock;
use serde::Serialize;
use serde_json::{Map, Value};
use std::fs::{self, File};
use std::io::Read;
use std::os::fd::FromRawFd;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio_util::sync::CancellationToken;
use url::Url;

const MAX_CONTENT_BYTES: u64 = 32 * 1024 * 1024;
const PROVIDER_FETCH_TIMEOUT: Duration = Duration::from_secs(30);
const PROVIDER_TOTAL_TIMEOUT: Duration = Duration::from_secs(120);
const SUBTITLE_REGEX_BACKTRACK_LIMIT: usize = 10_000;
const SUBTITLE_REGEX_SIZE_LIMIT: usize = 256 * 1024;

/// Serializes engine load/reset transitions and dry-run config validation so
/// process-global kernel state (`global_ua`, listeners, `ActiveEngine`) cannot
/// be interleaved or overwritten by an older load completing out of order.
static ENGINE_LIFECYCLE_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

const DEFAULT_PERSIST_OVERRIDE: &str =
    r#"{"dns":{"enable": false}, "redir-port": 0, "tproxy-port": 0}"#;
const DEFAULT_SESSION_OVERRIDE: &str = "{}";

const DEFAULT_NAMESERVERS: &[&str] = &[
    "223.5.5.5",
    "114.114.114.114",
    "1.1.1.1",
    "8.8.8.8",
];

const DEFAULT_FAKE_IP_FILTER: &[&str] = &[
    "*.lan",
    "*.local",
    "*.localhost",
    "time.*.com",
    "time.*.gov",
    "time.*.edu.cn",
    "time.*.apple.com",
    "ntp.*.com",
    "*.ntp.org.cn",
    "+.pool.ntp.org",
    "stun.*.*",
    "stun.*.*.*",
    "+.msftconnecttest.com",
    "+.msftncsi.com",
    "localhost.ptlogin2.qq.com",
];

const MINIMAL_DEFAULT_CONFIG: &str = r#"mode: rule
log-level: info
allow-lan: false
dns:
  enable: true
  enhanced-mode: fake-ip
  fake-ip-range: 28.0.0.0/8
  default-nameserver:
    - 223.5.5.5
    - 1.1.1.1
  nameserver:
    - 223.5.5.5
    - 1.1.1.1
    - system
proxies: []
proxy-groups: []
rules:
  - MATCH,DIRECT
"#;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OverrideSlot {
    Persist = 0,
    Session = 1,
}

impl OverrideSlot {
    pub fn from_i32(v: i32) -> Self {
        match v {
            1 => Self::Session,
            _ => Self::Persist,
        }
    }
}

fn override_persist_path() -> PathBuf {
    state::global().home_dir.read().join("override.json")
}

pub fn read_override(slot: OverrideSlot) -> String {
    match slot {
        OverrideSlot::Persist => fs::read_to_string(override_persist_path())
            .unwrap_or_else(|_| DEFAULT_PERSIST_OVERRIDE.to_string()),
        OverrideSlot::Session => state::global().session_override.read().clone(),
    }
}

fn write_file_atomic(dest: &Path, bytes: &[u8]) -> Result<()> {
    static TMP_SEQ: AtomicU64 = AtomicU64::new(0);
    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)?;
    }
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let pid = std::process::id();
    let file_name = dest
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("file");
    let tmp = dest.with_file_name(format!(".{file_name}.{pid}.{seq}.tmp"));
    if let Err(e) = fs::write(&tmp, bytes) {
        let _ = fs::remove_file(&tmp);
        return Err(e.into());
    }
    if let Err(e) = fs::rename(&tmp, dest) {
        let _ = fs::remove_file(&tmp);
        return Err(e.into());
    }
    Ok(())
}

pub fn write_override(slot: OverrideSlot, content: &str) {
    match slot {
        OverrideSlot::Persist => {
            let path = override_persist_path();
            if let Err(e) = write_file_atomic(&path, content.as_bytes()) {
                emit_app_log(
                    LogLevel::Warning,
                    format!("[APP] Failed to write persist override: {e}"),
                );
            }
        }
        OverrideSlot::Session => {
            *state::global().session_override.write() = content.to_string();
        }
    }
}

pub fn clear_override(slot: OverrideSlot) {
    match slot {
        OverrideSlot::Persist => {
            let _ = fs::remove_file(override_persist_path());
        }
        OverrideSlot::Session => {
            *state::global().session_override.write() = DEFAULT_SESSION_OVERRIDE.to_string();
        }
    }
}

/// Keys whose override value represents a full user-supplied map (empty `{}` clears
/// the profile's map; non-empty replaces it rather than unioning with profile entries).
fn is_replace_map_key(path: &[&str], key: &str) -> bool {
    (path.is_empty() && key == "hosts") || (path == ["dns"] && key == "nameserver-policy")
}

/// Deep-merge JSON override object `patch` onto `base` (skipping `null` fields,
/// matching ClashForAndroid's `ConfigurationOverride` partial serialization).
/// Atomic map overrides (`hosts`, `dns.nameserver-policy`) replace rather than merge.
pub fn deep_merge_override(base: &mut Value, patch: &Value) {
    deep_merge_override_at(base, patch, &[]);
}

fn deep_merge_override_at(base: &mut Value, patch: &Value, path: &[&str]) {
    match (base, patch) {
        (Value::Object(base_map), Value::Object(patch_map)) => {
            for (k, v) in patch_map {
                if v.is_null() {
                    continue;
                }
                if is_replace_map_key(path, k) && v.is_object() {
                    base_map.insert(k.clone(), v.clone());
                    continue;
                }
                match (base_map.get_mut(k), v) {
                    (Some(existing @ Value::Object(_)), Value::Object(_)) => {
                        let mut next_path = Vec::with_capacity(path.len() + 1);
                        next_path.extend_from_slice(path);
                        next_path.push(k.as_str());
                        deep_merge_override_at(existing, v, &next_path);
                    }
                    _ => {
                        base_map.insert(k.clone(), v.clone());
                    }
                }
            }
        }
        (target, replacement) if !replacement.is_null() => {
            *target = replacement.clone();
        }
        _ => {}
    }
}

/// Strip out-of-range integer port values from an override JSON object so a corrupt or
/// malformed port override cannot brick profile loading.
fn sanitize_override_value(ov: &mut Value) {
    let Some(map) = ov.as_object_mut() else {
        return;
    };
    for key in ["port", "socks-port", "mixed-port", "redir-port", "tproxy-port"] {
        let invalid = map
            .get(key)
            .and_then(Value::as_i64)
            .is_some_and(|p| !(0..=65535).contains(&p));
        if invalid {
            emit_app_log(
                LogLevel::Warning,
                format!("[APP] Ignoring out-of-range override '{key}'"),
            );
            map.remove(key);
        }
    }
}

fn yaml_options() -> serde_saphyr::Options {
    serde_saphyr::options! {
        strict_booleans: true,
        reject_unsupported_tags: true,
        ignore_binary_tag_for_string: true,
        non_finite_float_policy: serde_saphyr::NonFiniteFloatPolicy::PassThrough,
        budget: serde_saphyr::budget! { max_depth: meow_common::yaml::MAX_DEPTH },
    }
}

fn parse_yaml_doc(raw_yaml: &str) -> Result<Value> {
    let parsed = meow_common::yaml::run_on_parse_stack(raw_yaml, |doc| {
        serde_saphyr::from_str_with_options::<Value>(doc, yaml_options())
    })
    .map_err(|e| anyhow!("spawn YAML parse thread: {e}"))?;
    parsed.context("parsing config.yaml")
}

fn serialize_yaml_doc(doc: &Value) -> Result<String> {
    serde_saphyr::to_string_with_options(
        doc,
        serde_saphyr::ser_options! {
            folded_wrap_chars: usize::MAX,
        },
    )
    .context("serializing patched YAML")
}

/// Normalize provider path safely under `<profile_dir>/providers/...`
/// (equivalent to CFA `common.ResolveAsRoot`).
pub fn resolve_provider_path(profile_dir: &Path, raw_path: &str) -> PathBuf {
    let mut clean = PathBuf::new();
    for comp in Path::new(raw_path).components() {
        if let Component::Normal(seg) = comp {
            clean.push(seg);
        }
    }
    if clean.as_os_str().is_empty() {
        clean.push("provider.yaml");
    }
    profile_dir.join("providers").join(clean)
}

pub struct PatchedConfig {
    pub yaml: String,
    pub subtitle_pattern: Option<Regex>,
    pub provider_entries: Vec<(String, String, PathBuf)>,
    pub group_order: Vec<String>,
}

/// Parse `<profile_dir>/config.yaml`, apply Persist + Session overrides,
/// normalize CFA extensions (`clash-for-android`, `dhcp://`, provider paths,
/// default DNS, bootstrap nameservers), and serialize clean YAML for `meow-config`.
pub fn unmarshal_and_patch(profile_dir: &Path) -> Result<PatchedConfig> {
    let config_path = profile_dir.join("config.yaml");
    let raw_yaml = fs::read_to_string(&config_path)
        .with_context(|| format!("reading {}", config_path.display()))?;

    let persist = read_override(OverrideSlot::Persist);
    let session = read_override(OverrideSlot::Session);
    patch_yaml_str(&raw_yaml, profile_dir, &persist, &session)
}

pub fn patch_yaml_str(
    raw_yaml: &str,
    profile_dir: &Path,
    persist_json: &str,
    session_json: &str,
) -> Result<PatchedConfig> {
    let mut doc: Value = parse_yaml_doc(raw_yaml)?;
    if !doc.is_object() {
        doc = Value::Object(Map::new());
    }

    if let Ok(mut ov) = serde_json::from_str::<Value>(persist_json) {
        sanitize_override_value(&mut ov);
        deep_merge_override(&mut doc, &ov);
    }
    if let Ok(mut ov) = serde_json::from_str::<Value>(session_json) {
        sanitize_override_value(&mut ov);
        deep_merge_override(&mut doc, &ov);
    }

    let root = doc
        .as_object_mut()
        .ok_or_else(|| anyhow!("config root must be a YAML mapping"))?;

    // Extract CFA-specific extension block before handing YAML to meow-config.
    let mut append_system_dns = false;
    let mut subtitle_pattern_str = String::new();
    if let Some(Value::Object(cfa)) = root.remove("clash-for-android") {
        if let Some(b) = cfa.get("append-system-dns").and_then(Value::as_bool) {
            append_system_dns = b;
        }
        if let Some(pat) = cfa.get("ui-subtitle-pattern").and_then(Value::as_str) {
            subtitle_pattern_str = pat.to_string();
        }
    }

    let subtitle_pattern = if subtitle_pattern_str.is_empty() {
        None
    } else {
        Some(
            RegexBuilder::new(&subtitle_pattern_str)
                .backtrack_limit(SUBTITLE_REGEX_BACKTRACK_LIMIT)
                .delegate_size_limit(SUBTITLE_REGEX_SIZE_LIMIT)
                .build()
                .map_err(|e| anyhow!("compile ui-subtitle-pattern: {e}"))?,
        )
    };

    // Strip desktop/kernel-managed keys; keep `port`/`socks-port`/`mixed-port` so
    // non-VPN mode (`ClashService`) and `allow-lan` LAN sharing work cleanly.
    for key in [
        "interface-name",
        "external-ui",
        "external-ui-url",
        "external-ui-name",
        "external-controller",
        "external-controller-tls",
        "external-controller-unix",
        "external-controller-pipe",
        "redir-port",
        "tproxy-port",
        "tun",
        "experimental",
        "listeners",
    ] {
        root.remove(key);
    }

    // Profile flags: CFA stores selections in its Room database, keeps fake-ip persistence on.
    let profile = root
        .entry("profile")
        .or_insert_with(|| Value::Object(Map::new()));
    if let Value::Object(p) = profile {
        p.insert("store-selected".into(), Value::Bool(false));
        p.insert("store-fake-ip".into(), Value::Bool(true));
    }

    // DNS patching (mirrors CFA config/process.go + meow-rs strictness compatibility).
    patch_dns(root, &mut append_system_dns);

    // Rewrite proxy-providers & rule-providers paths inside `<profile_dir>/providers/`.
    // Inline providers have no local file; HTTP providers omitting `path:` get a deterministic
    // sandboxed cache path under `<profile_dir>/providers/` so they never escape to `home_dir`.
    let mut provider_entries = Vec::new();
    for section in ["proxy-providers", "rule-providers"] {
        if let Some(Value::Object(providers)) = root.get_mut(section) {
            for (name, val) in providers.iter_mut() {
                let Some(obj) = val.as_object_mut() else {
                    continue;
                };
                let ptype = obj
                    .get("type")
                    .and_then(Value::as_str)
                    .unwrap_or_default()
                    .to_ascii_lowercase();
                if ptype == "inline" {
                    continue;
                }
                let raw_path = obj
                    .get("path")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_string);
                let url = obj
                    .get("url")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_string);

                let resolved = match raw_path {
                    Some(p) => Some(resolve_provider_path(profile_dir, &p)),
                    None if ptype == "http" || url.is_some() => {
                        let safe_name: String = name
                            .chars()
                            .map(|c| {
                                if c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.' {
                                    c
                                } else {
                                    '_'
                                }
                            })
                            .collect();
                        let fallback = format!("{section}_{safe_name}.yaml");
                        Some(resolve_provider_path(profile_dir, &fallback))
                    }
                    None => None,
                };

                if let Some(resolved) = resolved {
                    let resolved_str = resolved.to_string_lossy().to_string();
                    obj.insert("path".into(), Value::String(resolved_str));
                    if let Some(u) = url {
                        provider_entries.push((name.clone(), u, resolved));
                    }
                }
            }
        }
    }

    // Validate that the profile contains at least one proxy or proxy-provider.
    let has_proxies = root
        .get("proxies")
        .and_then(Value::as_array)
        .is_some_and(|a| !a.is_empty());
    let has_providers = root
        .get("proxy-providers")
        .and_then(Value::as_object)
        .is_some_and(|m| !m.is_empty());
    if !has_proxies && !has_providers {
        return Err(anyhow!(
            "profile does not contain `proxies` or `proxy-providers`"
        ));
    }

    // Preserve declared proxy-group order for UI display.
    let group_order = root
        .get("proxy-groups")
        .and_then(Value::as_array)
        .map(|groups| {
            groups
                .iter()
                .filter_map(|g| g.get("name").and_then(Value::as_str).map(str::to_string))
                .collect()
        })
        .unwrap_or_default();

    // Ensure `strict: false` unless explicitly set so legacy Clash configs aren't
    // blocked on minor unknown keys.
    if !root.contains_key("strict") {
        root.insert("strict".into(), Value::Bool(false));
    }

    // Default `global-ua` to our Clash-compatible Android User-Agent when the profile
    // does not specify one, because `meow_config::load_config_from_str` resets global UA
    // from `raw.global_ua` on every load.
    let has_global_ua = root
        .get("global-ua")
        .and_then(Value::as_str)
        .is_some_and(|s| !s.trim().is_empty());
    if !has_global_ua {
        root.insert("global-ua".into(), Value::String(state::default_user_agent()));
    }

    let yaml = serialize_yaml_doc(&doc)?;
    Ok(PatchedConfig {
        yaml,
        subtitle_pattern,
        provider_entries,
        group_order,
    })
}

fn patch_dns(root: &mut Map<String, Value>, append_system_dns: &mut bool) {
    let dns_enabled = root
        .get("dns")
        .and_then(Value::as_object)
        .and_then(|d| d.get("enable"))
        .and_then(Value::as_bool)
        .unwrap_or(false);

    if !dns_enabled {
        let mut dns = Map::new();
        dns.insert("enable".into(), Value::Bool(true));
        dns.insert("use-hosts".into(), Value::Bool(true));
        dns.insert("enhanced-mode".into(), Value::String("fake-ip".into()));
        dns.insert(
            "fake-ip-range".into(),
            Value::String("28.0.0.0/8".into()),
        );
        let ns: Vec<Value> = DEFAULT_NAMESERVERS
            .iter()
            .map(|s| Value::String((*s).to_string()))
            .collect();
        dns.insert("default-nameserver".into(), Value::Array(ns.clone()));
        dns.insert("nameserver".into(), Value::Array(ns));
        dns.insert(
            "fake-ip-filter".into(),
            Value::Array(
                DEFAULT_FAKE_IP_FILTER
                    .iter()
                    .map(|s| Value::String((*s).to_string()))
                    .collect(),
            ),
        );
        root.insert("dns".into(), Value::Object(dns));
        *append_system_dns = true;
    }

    if let Some(Value::Object(dns)) = root.get_mut("dns") {
        // In-process DNS via tun2socks: do not bind a loopback UDP socket.
        dns.insert("listen".into(), Value::String(String::new()));

        // CFA OverrideSettings writes `enhanced-mode: normal` when disabled; `meow-config`
        // represents normal mode by omitting `enhanced-mode` (otherwise warns or errors in strict mode).
        if dns
            .get("enhanced-mode")
            .and_then(Value::as_str)
            .is_some_and(|m| m.eq_ignore_ascii_case("normal"))
        {
            dns.remove("enhanced-mode");
        }

        // Rewrite CFA's `dhcp://...` placeholder into meow-rs's `system` upstream.
        for key in ["nameserver", "fallback", "default-nameserver"] {
            if let Some(Value::Array(list)) = dns.get_mut(key) {
                for item in list.iter_mut() {
                    if let Some(s) = item.as_str() {
                        if s.starts_with("dhcp://") {
                            *item = Value::String("system".into());
                        }
                    }
                }
            }
        }

        if *append_system_dns {
            let list = dns
                .entry("nameserver")
                .or_insert_with(|| Value::Array(Vec::new()));
            if let Value::Array(arr) = list {
                if !arr.iter().any(|v| v.as_str() == Some("system")) {
                    arr.push(Value::String("system".into()));
                }
            }
        }

        // Guarantee `default-nameserver` is populated with IP literals so DoH/DoT
        // hostname upstreams in legacy profiles never hit meow-rs's Class A missing-bootstrap error.
        let default_empty = match dns.get("default-nameserver") {
            Some(Value::Array(a)) => a.is_empty(),
            _ => true,
        };
        if default_empty {
            dns.insert(
                "default-nameserver".into(),
                Value::Array(
                    DEFAULT_NAMESERVERS
                        .iter()
                        .map(|s| Value::String((*s).to_string()))
                        .collect(),
                ),
            );
        }
    }
}

pub async fn load_profile(profile_dir: &Path, expected_gen: u64) -> Result<()> {
    if state::engine_generation() != expected_gen {
        return Ok(());
    }
    let patched = unmarshal_and_patch(profile_dir)?;
    apply_patched_yaml(
        &patched.yaml,
        Some(profile_dir),
        patched.group_order,
        patched.subtitle_pattern,
        expected_gen,
    )
    .await
}

pub async fn load_default(expected_gen: u64) -> Result<()> {
    apply_patched_yaml(MINIMAL_DEFAULT_CONFIG, None, Vec::new(), None, expected_gen).await
}

async fn parse_and_build_config(
    yaml: &str,
    cache_dir: Option<&Path>,
) -> Result<meow_config::Config> {
    let raw = meow_config::parse_raw_yaml(yaml)?;
    meow_config::build_config(raw, cache_dir).await
}

async fn apply_patched_yaml(
    yaml: &str,
    cache_dir: Option<&Path>,
    group_order: Vec<String>,
    subtitle_pattern: Option<Regex>,
    expected_gen: u64,
) -> Result<()> {
    let _lifecycle = ENGINE_LIFECYCLE_LOCK.lock().await;
    if state::engine_generation() != expected_gen {
        return Ok(());
    }

    let prev_ua = meow_common::global_ua();
    let config = match parse_and_build_config(yaml, cache_dir).await {
        Ok(cfg) => cfg,
        Err(e) => {
            meow_common::set_global_ua(prev_ua.as_deref());
            return Err(e);
        }
    };

    // A reset or newer load arrived while `build_config` was awaiting:
    // restore prior global UA and discard this stale generation completely.
    if state::engine_generation() != expected_gen {
        meow_common::set_global_ua(prev_ua.as_deref());
        return Ok(());
    }

    let health_specs = meow_config::extract_health_check_specs_with_default(
        config.raw.proxy_groups.as_deref().unwrap_or(&[]),
        config.general.health_check_lazy,
    );
    let proxy_providers: Arc<DashMap<String, Arc<meow_config::proxy_provider::ProxyProvider>>> =
        Arc::new(config.proxy_providers.into_iter().collect());
    let rule_providers = Arc::new(RwLock::new(config.rule_providers));
    let raw_proxy_providers = config.raw.proxy_providers.clone();
    let sniffer = Arc::new(SnifferRuntime::new(config.sniffer.clone()));
    let keepalive = meow_config::resolve_outbound_tcp_keepalive(&config.raw).ok();

    // Build a fresh `Tunnel` per full profile load so `dialer_registry` and
    // `dns_outbound_cell` (one-shot `OnceLock`s on `Tunnel`) always match the
    // newly loaded providers and `type: dns` leaves without stale handles.
    let tunnel = Tunnel::new_with_policy(
        Arc::clone(&config.dns.resolver_slot),
        config.direct_policy.clone(),
    );
    tunnel.set_selection_backing(Arc::clone(&config.selection));
    tunnel.set_tailscale_registry(Arc::clone(meow_common::global_tailscale_registry()));
    tunnel.set_dialer_registry(config.provider_dialer_registry.clone());
    tunnel.set_dns_outbound_cell(Arc::clone(&config.provider_dns_cell));
    tunnel.set_mode(config.general.mode);
    tunnel.set_connection_notes(config.general.connection_notes);
    tunnel.set_tcp_idle_timeout(config.general.tcp_idle_timeout);
    tunnel.update_routing_with_https(
        config.proxies,
        config.rules,
        config.sub_rules,
        config.dialer_registry,
        config.https,
    );

    let new_resolver = Arc::clone(&config.dns.resolver);
    let tunnel_for_listeners = tunnel.clone();
    let old_engine = {
        // Hold `engine.write()` while checking `engine_generation`, applying process
        // globals, reading `suspended`, and installing the new engine so neither a
        // newer load/reset nor `state::set_suspended()` can interleave with commit.
        let mut engine_guard = state::global().engine.write();
        if state::engine_generation() != expected_gen {
            meow_common::set_global_ua(prev_ua.as_deref());
            return Ok(());
        }

        // Claim persistent fake-IP ownership for this committed generation before
        // retiring the previous resolver (candidate builds stay unclaimed).
        new_resolver.activate_fake_ip_persistence();

        // Preserve Android's Clash-compatible User-Agent when a minimal/default config omits `global-ua`.
        if config
            .raw
            .global_ua
            .as_deref()
            .is_none_or(|s| s.trim().is_empty())
        {
            meow_common::set_global_ua(Some(&state::default_user_agent()));
        }

        set_log_level(LogLevel::from_config_str(&config.general.log_level));
        meow_common::dial::set_tcp_concurrent(config.general.tcp_concurrent);
        if let Some(ka) = keepalive {
            meow_common::set_outbound_tcp_keepalive(ka);
        }
        meow_proxy::health::set_unified_delay(config.raw.unified_delay.unwrap_or(false));

        // Install HostResolver so outbound proxy dials never loop through libc getaddrinfo.
        meow_common::set_host_resolver(Arc::new(
            meow_dns::ResolverHostHook::new_with_proxy_resolver(
                Arc::clone(&config.dns.resolver),
                config.dns.proxy_resolver.clone(),
            ),
        ));

        // Wire `dns.respect-rules` so rule-routed DNS upstreams can dial through the live tunnel.
        if let Some(cell) = &config.dns.respect_rules_cell {
            meow_tunnel::rules_dialer::publish(
                cell,
                &tunnel,
                config.dns.respect_rules_bootstrap.clone(),
            );
        }
        tunnel.spawn_background_tasks();

        let suspended = state::global().suspended.load(Ordering::SeqCst);
        let (p_sup, r_sup) = if suspended {
            (None, None)
        } else {
            tunnel.reconcile_health_checks(&health_specs);
            let ps = ProxyProviderRefreshSupervisor::default();
            ps.reconcile(&proxy_providers, raw_proxy_providers.as_ref());
            let rs = RuleProviderRefreshSupervisor::default();
            rs.reconcile(&rule_providers);
            (Some(ps), Some(rs))
        };

        let new_engine = ActiveEngine {
            tunnel,
            resolver: Arc::clone(&config.dns.resolver),
            sniffer: Arc::clone(&sniffer),
            proxy_providers: Arc::clone(&proxy_providers),
            rule_providers: Arc::clone(&rule_providers),
            raw_proxy_providers,
            health_specs,
            group_order,
            proxy_provider_refresh: p_sup,
            rule_provider_refresh: r_sup,
            health_cancel: CancellationToken::new(),
        };
        engine_guard.replace(new_engine)
    };

    if let Some(old) = old_engine {
        old.health_cancel.cancel();
        let (up, down) = old.tunnel.statistics().snapshot();
        state::global()
            .traffic
            .lock()
            .on_tunnel_replaced(up.max(0) as u64, down.max(0) as u64);
        old.tunnel.reconcile_health_checks(&[]);
        old.tunnel.statistics().close_all_connections();
        old.tunnel.close_all_udp_sessions();
        old.resolver
            .retire_replaced_fake_ip(Some(new_resolver.as_ref()));
    }

    // Commit staged Tailscale nodes into the global registry immediately after
    // the engine swap, shut down retired nodes, and eagerly start non-`on-demand`
    // nodes asynchronously.
    let ts_registry = tunnel_for_listeners.tailscale_registry();
    let retired_ts = config.tailscale_nodes.commit_into(ts_registry);
    let eager_ts: Vec<_> = ts_registry
        .list_summaries()
        .into_iter()
        .filter_map(|s| ts_registry.get(&s.name))
        .filter(|n| !n.is_on_demand())
        .collect();
    if !retired_ts.is_empty() || !eager_ts.is_empty() {
        tokio::spawn(async move {
            for old in retired_ts {
                old.shutdown().await;
            }
            for node in eager_ts {
                if let Err(e) = node.start_background().await {
                    emit_app_log(
                        LogLevel::Warning,
                        format!(
                            "[APP] Tailscale '{}' background startup deferred: {e}",
                            node.name()
                        ),
                    );
                }
            }
        });
    }

    // Reconcile config-driven proxy listeners (`port`/`socks-port`/`mixed-port`):
    // stops prior listeners before binding new ports; `load_default()` stops all.
    http_inbound::start_config_listeners(
        &tunnel_for_listeners,
        &config.listeners,
        &config.auth,
        &sniffer,
    )
    .await;

    meow_config::proxy_provider::spawn_deferred_initial_fetches(&proxy_providers);
    *state::global().subtitle_pattern.write() = subtitle_pattern.map(Arc::new);
    Ok(())
}

// ---------------------------------------------------------------------------
// Fetch & validate profiles (HTTP/HTTPS + Android content://)
// ---------------------------------------------------------------------------

#[derive(Serialize)]
struct FetchStatusJson<'a> {
    action: &'a str,
    args: Vec<String>,
    progress: i32,
    max: i32,
}

async fn fetch_to_file(url_str: &str, dest: &Path, allow_content: bool) -> Result<()> {
    let parsed = Url::parse(url_str).with_context(|| format!("invalid url: {url_str}"))?;
    let bytes = match parsed.scheme() {
        "http" | "https" => meow_config::internal_http::fetch_direct(url_str)
            .await
            .map_err(|e| anyhow!("fetch {url_str}: {e}"))?,
        "content" => {
            if !allow_content {
                return Err(anyhow!(
                    "content:// scheme is not permitted for provider URLs"
                ));
            }
            let u = url_str.to_string();
            tokio::task::spawn_blocking(move || -> Result<Vec<u8>> {
                let fd = protect::open_content_fd(&u).map_err(|e| anyhow!(e))?;
                // SAFETY: `Content.open` returns a freshly detached fd owned by us.
                let file = unsafe { File::from_raw_fd(fd) };
                let mut buf = Vec::new();
                file.take(MAX_CONTENT_BYTES + 1).read_to_end(&mut buf)?;
                if buf.len() as u64 > MAX_CONTENT_BYTES {
                    return Err(anyhow!(
                        "content:// payload exceeds {} MiB limit",
                        MAX_CONTENT_BYTES / (1024 * 1024)
                    ));
                }
                Ok(buf)
            })
            .await??
        }
        other => return Err(anyhow!("unsupported scheme '{other}' in {url_str}")),
    };

    write_file_atomic(dest, &bytes)?;
    Ok(())
}

pub async fn fetch_and_valid<F>(
    profile_dir: &Path,
    url: &str,
    force: bool,
    report: F,
) -> Result<()>
where
    F: Fn(&str),
{
    let config_path = profile_dir.join("config.yaml");
    let needs_fetch = !url.trim().is_empty()
        && (force
            || !config_path.exists()
            || fs::metadata(&config_path)
                .map(|m| m.len() == 0)
                .unwrap_or(true));
    if needs_fetch {
        let host = Url::parse(url)
            .ok()
            .and_then(|u| u.host_str().map(str::to_string))
            .unwrap_or_default();
        let status = serde_json::to_string(&FetchStatusJson {
            action: "FetchConfiguration",
            args: vec![host],
            progress: -1,
            max: -1,
        })?;
        report(&status);
        fetch_to_file(url, &config_path, true).await?;
    } else if !config_path.exists() {
        return Err(anyhow!("missing config.yaml and no source URL provided"));
    }

    let patched = unmarshal_and_patch(profile_dir)?;
    let total = patched.provider_entries.len() as i32;
    let deadline = Instant::now() + PROVIDER_TOTAL_TIMEOUT;
    for (idx, (name, prov_url, prov_path)) in patched.provider_entries.iter().enumerate() {
        let status = serde_json::to_string(&FetchStatusJson {
            action: "FetchProviders",
            args: vec![name.clone()],
            progress: idx as i32,
            max: total,
        })?;
        report(&status);

        if force || !prov_path.exists() {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                emit_app_log(
                    LogLevel::Warning,
                    format!("[APP] Skipping remaining provider prefetches after {PROVIDER_TOTAL_TIMEOUT:?} budget"),
                );
                break;
            }
            let per_timeout = remaining.min(PROVIDER_FETCH_TIMEOUT);
            match tokio::time::timeout(per_timeout, fetch_to_file(prov_url, prov_path, false)).await
            {
                Ok(Ok(())) => {}
                Ok(Err(e)) => {
                    emit_app_log(
                        LogLevel::Warning,
                        format!("[APP] Prefetch provider '{name}' failed: {e}"),
                    );
                }
                Err(_) => {
                    emit_app_log(
                        LogLevel::Warning,
                        format!("[APP] Prefetch provider '{name}' timed out after {per_timeout:?}"),
                    );
                }
            }
        }
    }

    let status = serde_json::to_string(&FetchStatusJson {
        action: "Verifying",
        args: Vec::new(),
        progress: 0xFFFF,
        max: 0xFFFF,
    })?;
    report(&status);

    // Dry-run parse & build under the lifecycle lock so restoring `global_ua`
    // cannot race a concurrent `load_profile` / `load_default`.
    let _lifecycle = ENGINE_LIFECYCLE_LOCK.lock().await;
    let prev_ua = meow_common::global_ua();
    let res = parse_and_build_config(&patched.yaml, Some(profile_dir)).await;
    meow_common::set_global_ua(prev_ua.as_deref());
    let _cfg = res?;
    Ok(())
}

// ---------------------------------------------------------------------------
// Providers listing & manual update
// ---------------------------------------------------------------------------

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProviderDto {
    pub name: String,
    pub vehicle_type: &'static str,
    #[serde(rename = "type")]
    pub kind: &'static str,
    pub updated_at: i64,
}

pub fn query_providers() -> Vec<ProviderDto> {
    let guard = state::global().engine.read();
    let Some(engine) = guard.as_ref() else {
        return Vec::new();
    };
    let mut out = Vec::new();

    for entry in engine.proxy_providers.iter() {
        let p = entry.value();
        let vehicle = match p.vehicle_type {
            "HTTP" | "http" => "HTTP",
            "File" | "file" => "File",
            "Inline" | "inline" => "Inline",
            _ => "Compatible",
        };
        out.push(ProviderDto {
            name: p.name.clone(),
            vehicle_type: vehicle,
            kind: "Proxy",
            updated_at: (p.updated_at_secs() as i64).saturating_mul(1000),
        });
    }

    for entry in engine.rule_providers.read().values() {
        let vehicle = match entry.provider_type {
            ProviderType::Http => "HTTP",
            ProviderType::File => "File",
            ProviderType::Inline => "Inline",
        };
        out.push(ProviderDto {
            name: entry.name.clone(),
            vehicle_type: vehicle,
            kind: "Rule",
            updated_at: (entry.updated_at_secs() as i64).saturating_mul(1000),
        });
    }

    out
}

pub async fn update_provider(kind: &str, name: &str) -> Result<()> {
    let (proxy_prov, rule_prov) = {
        let guard = state::global().engine.read();
        let Some(engine) = guard.as_ref() else {
            return Err(anyhow!("engine not loaded"));
        };
        match kind {
            "Proxy" => (
                engine.proxy_providers.get(name).map(|p| Arc::clone(p.value())),
                None,
            ),
            "Rule" => (
                None,
                engine.rule_providers.read().get(name).cloned(),
            ),
            _ => return Err(anyhow!("unknown provider type: {kind}")),
        }
    };

    if let Some(p) = proxy_prov {
        p.refresh().await.map_err(|e| anyhow!(e))?;
        return Ok(());
    }
    if let Some(r) = rule_prov {
        r.refresh().await?;
        return Ok(());
    }
    Err(anyhow!("{kind} provider '{name}' not found"))
}

// ---------------------------------------------------------------------------
// Sideload GeoIP MMDB installation
// ---------------------------------------------------------------------------

pub fn install_sideload_geoip(data: Option<&[u8]>) -> Result<()> {
    let home = state::global().home_dir.read().clone();
    let active_mmdb = home.join("Country.mmdb");
    let default_mmdb = home.join("Country.mmdb.default");
    let sideload_marker = home.join("Country.mmdb.sideload");

    match data {
        None => {
            let _ = fs::remove_file(&sideload_marker);
            if default_mmdb.exists() {
                // Atomic temp-file + rename prevents SIGBUS on any live mmap reader.
                let bytes = fs::read(&default_mmdb)
                    .with_context(|| "reading default Country.mmdb")?;
                write_file_atomic(&active_mmdb, &bytes)
                    .with_context(|| "restoring default Country.mmdb")?;
            }
            Ok(())
        }
        Some(bytes) => {
            maxminddb::Reader::from_source(bytes.to_vec())
                .map_err(|e| anyhow!("load sideload geoip mmdb: {e}"))?;
            write_file_atomic(&active_mmdb, bytes)?;
            let _ = fs::write(&sideload_marker, b"1");
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn deep_merge_preserves_unspecified_keys() {
        let mut base: Value = serde_json::json!({
            "mode": "rule",
            "dns": {"enable": true, "ipv6": false, "nameserver": ["8.8.8.8"]}
        });
        let patch: Value = serde_json::json!({
            "mode": "global",
            "dns": {"ipv6": true, "listen": null}
        });
        deep_merge_override(&mut base, &patch);
        assert_eq!(base["mode"], "global");
        assert_eq!(base["dns"]["enable"], true);
        assert_eq!(base["dns"]["ipv6"], true);
        assert_eq!(base["dns"]["nameserver"][0], "8.8.8.8");
    }

    #[test]
    fn patch_yaml_rewrites_dhcp_providers_and_strips_listeners() {
        let yaml = r#"
port: 7890
external-controller: 127.0.0.1:9090
dns:
  enable: true
  nameserver:
    - https://dns.google/dns-query
    - dhcp://system-dns
proxies:
  - name: demo
    type: ss
    server: 1.2.3.4
    port: 8388
    cipher: aes-256-gcm
    password: secret
proxy-groups:
  - name: Proxy
    type: select
    proxies: [demo]
proxy-providers:
  sub:
    type: http
    url: https://example.com/sub.yaml
    path: ../../etc/passwd
rules:
  - MATCH,Proxy
"#;
        let patched = patch_yaml_str(
            yaml,
            Path::new("/data/profile1"),
            r#"{"clash-for-android":{"append-system-dns":true,"ui-subtitle-pattern":"\\[.*\\]"}}"#,
            "{}",
        )
        .unwrap();

        let out: Value = serde_saphyr::from_str(&patched.yaml).unwrap();
        // `port` is preserved for non-VPN ClashService / LAN sharing; desktop controller is stripped.
        assert_eq!(out["port"], 7890);
        assert!(out.get("external-controller").is_none());
        assert!(out.get("clash-for-android").is_none());
        assert_eq!(out["dns"]["nameserver"][1], "system");
        assert!(out["dns"]["default-nameserver"].as_array().unwrap().len() >= 2);
        assert_eq!(
            out["proxy-providers"]["sub"]["path"],
            "/data/profile1/providers/etc/passwd"
        );
        assert!(patched.subtitle_pattern.is_some());
        assert_eq!(patched.group_order, vec!["Proxy"]);
    }

    #[test]
    fn patch_yaml_normalizes_normal_dns_and_pathless_http_providers() {
        let yaml = r#"
dns:
  enable: true
  enhanced-mode: normal
  nameserver: [223.5.5.5]
proxies:
  - name: demo
    type: direct
proxy-providers:
  no_path_sub:
    type: http
    url: https://example.com/nodes.yaml
rule-providers:
  inline_rules:
    type: inline
    behavior: domain
    payload:
      - '+.example.com'
rules:
  - MATCH,DIRECT
"#;
        let patched = patch_yaml_str(yaml, Path::new("/data/p2"), "{}", "{}").unwrap();
        let out: Value = serde_saphyr::from_str(&patched.yaml).unwrap();
        assert!(out["dns"].get("enhanced-mode").is_none());
        assert_eq!(
            out["proxy-providers"]["no_path_sub"]["path"],
            "/data/p2/providers/proxy-providers_no_path_sub.yaml"
        );
        assert!(out["rule-providers"]["inline_rules"].get("path").is_none());
        assert_eq!(patched.provider_entries.len(), 1);
    }

    #[tokio::test]
    async fn trusttunnel_h2_and_h3_profiles_compile_and_parse() {
        let _engine_guard = state::TEST_ENGINE_LOCK.lock().await;
        let yaml = r#"
mode: rule
dns:
  enable: true
  nameserver: [223.5.5.5]
proxies:
  - name: tt-h2
    type: trusttunnel
    server: 198.51.100.10
    port: 443
    username: alice
    password: secret
    sni: example.com
  - name: tt-h3
    type: trusttunnel
    server: 198.51.100.11
    port: 443
    username: alice
    password: secret
    sni: example.com
    quic: true
proxy-groups:
  - name: Proxy
    type: select
    proxies: [tt-h2, tt-h3]
rules:
  - MATCH,Proxy
"#;
        let cfg = meow_config::load_config_from_str(yaml).await.unwrap();
        assert!(cfg.proxies.contains_key("tt-h2"));
        assert!(cfg.proxies.contains_key("tt-h3"));
    }

    #[tokio::test]
    async fn minimal_default_config_parses_with_dns_enabled() {
        let _engine_guard = state::TEST_ENGINE_LOCK.lock().await;
        let cfg = meow_config::load_config_from_str(MINIMAL_DEFAULT_CONFIG)
            .await
            .unwrap();
        assert!(cfg.dns.enabled);
    }

    #[tokio::test]
    async fn patched_cfa_config_loads_into_meow_engine() {
        let _engine_guard = state::TEST_ENGINE_LOCK.lock().await;
        let yaml = r#"
mode: rule
port: 0
dns:
  enable: false
proxies:
  - name: "HK [0.5x]"
    type: ss
    server: 198.51.100.1
    port: 8388
    cipher: aes-256-gcm
    password: secret
    udp: true
  - name: "JP [1.0x]"
    type: vless
    server: 198.51.100.2
    port: 443
    uuid: b831381d-6324-4d53-ad4f-8cda48b30811
    tls: true
    servername: example.com
proxy-groups:
  - name: Proxy
    type: select
    proxies:
      - "HK [0.5x]"
      - "JP [1.0x]"
      - DIRECT
rules:
  - DOMAIN-SUFFIX,google.com,Proxy
  - MATCH,DIRECT
"#;
        let patched = patch_yaml_str(
            yaml,
            Path::new("/tmp/cfa-test-profile"),
            r#"{"dns":{"enable":false},"clash-for-android":{"ui-subtitle-pattern":"\\[[^\\]]+\\]"}}"#,
            r#"{"mode":"global"}"#,
        )
        .unwrap();

        let gen = state::next_engine_generation();
        apply_patched_yaml(
            &patched.yaml,
            None,
            patched.group_order,
            patched.subtitle_pattern,
            gen,
        )
            .await
            .unwrap();

        assert_eq!(crate::proxies::query_tunnel_mode_str(), "global");
        let names = crate::proxies::query_group_names(false);
        assert!(names.contains(&"GLOBAL".to_string()));
        assert!(names.contains(&"Proxy".to_string()));

        let group = crate::proxies::query_group("Proxy", "Default").unwrap();
        assert_eq!(group.kind, "Selector");
        assert_eq!(group.proxies.len(), 3);
        assert_eq!(group.proxies[0].title, "HK");
        assert_eq!(group.proxies[0].subtitle, "[0.5x]");
        assert_eq!(group.proxies[0].kind, "Shadowsocks");
        assert_eq!(group.proxies[1].kind, "Vless");

        // Reloading back to default config swaps the Tunnel cleanly with no stale state.
        let gen2 = state::next_engine_generation();
        load_default(gen2).await.unwrap();
        assert_eq!(crate::proxies::query_tunnel_mode_str(), "rule");
        assert!(crate::proxies::query_group("Proxy", "Default").is_none());
    }

    #[tokio::test]
    async fn direct_policy_and_v033_kernel_features_load_cleanly() {
        let _engine_guard = state::TEST_ENGINE_LOCK.lock().await;
        let yaml = r#"
mode: rule
allow-inbound-loopback: true
disallow-inbound-private: true
dns:
  enable: true
  nameserver: [223.5.5.5]
proxies:
  - name: anytls-pool
    type: anytls
    server: 198.51.100.20
    port: 443
    password: secret
    sni: example.com
    idle-session-check-interval: 30
    idle-session-timeout: 30
    min-idle-session: 1
    disable-reuse: false
  - name: wg-dns
    type: wireguard
    server: 198.51.100.21
    port: 51820
    ip: 10.66.0.2
    private-key: AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
    public-key: BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
    udp: true
    remote-dns-resolve: true
    dns: [10.66.0.1]
proxy-groups:
  - name: Auto
    type: url-test
    proxies: [anytls-pool, wg-dns]
    url: http://198.51.100.20:8080/health
    chain-url: https://www.gstatic.com/generate_204
    interval: 300
rules:
  - MATCH,Auto
"#;
        let patched = patch_yaml_str(yaml, Path::new("/tmp/cfa-v033-test"), "{}", "{}").unwrap();
        let gen = state::next_engine_generation();
        apply_patched_yaml(
            &patched.yaml,
            None,
            patched.group_order,
            patched.subtitle_pattern,
            gen,
        )
            .await
            .unwrap();

        let tunnel = state::current_tunnel().expect("active tunnel");
        assert!(tunnel.allow_inbound_loopback());
        assert!(tunnel.disallow_inbound_private());
        let route = tunnel.route_snapshot();
        assert!(route.proxies.contains_key("anytls-pool"));
        assert!(route.proxies.contains_key("wg-dns"));
        assert_eq!(
            route.proxies["Auto"].chain_url(),
            Some("https://www.gstatic.com/generate_204")
        );
        // Default User-Agent is preserved across config load and load_default().
        assert_eq!(
            meow_common::global_ua().as_deref(),
            Some(state::default_user_agent().as_str())
        );

        let gen2 = state::next_engine_generation();
        load_default(gen2).await.unwrap();
        assert_eq!(
            meow_common::global_ua().as_deref(),
            Some(state::default_user_agent().as_str())
        );
    }

    #[tokio::test]
    async fn respect_rules_and_global_ua_override_wire_correctly() {
        let _engine_guard = state::TEST_ENGINE_LOCK.lock().await;
        let yaml = r#"
mode: rule
global-ua: CustomUA/1.0
unified-delay: true
tcp-concurrent: false
dns:
  enable: true
  respect-rules: true
  proxy-server-nameserver: [223.5.5.5]
  default-nameserver: [223.5.5.5]
  nameserver: [8.8.8.8]
proxies:
  - name: demo
    type: direct
proxy-groups:
  - name: Proxy
    type: select
    proxies: [demo]
rules:
  - MATCH,Proxy
"#;
        let patched = patch_yaml_str(yaml, Path::new("/tmp/cfa-respect-rules"), "{}", "{}").unwrap();
        let cfg = meow_config::load_config_from_str(&patched.yaml).await.unwrap();
        assert!(
            cfg.dns.respect_rules_cell.is_some(),
            "respect-rules: true must produce a respect_rules_cell"
        );

        let gen = state::next_engine_generation();
        apply_patched_yaml(
            &patched.yaml,
            None,
            patched.group_order,
            patched.subtitle_pattern,
            gen,
        )
            .await
            .unwrap();
        assert_eq!(meow_common::global_ua().as_deref(), Some("CustomUA/1.0"));
        assert!(meow_proxy::health::unified_delay());
        assert!(!meow_common::dial::tcp_concurrent());

        let gen2 = state::next_engine_generation();
        load_default(gen2).await.unwrap();
        assert_eq!(
            meow_common::global_ua().as_deref(),
            Some(state::default_user_agent().as_str())
        );
        assert!(!meow_proxy::health::unified_delay());
        assert!(meow_common::dial::tcp_concurrent());
    }

    #[test]
    fn strict_booleans_and_depth_budget_protect_yaml_patch() {
        // YAML 1.1 `NO` (Norway) must remain a string rather than turning into `false`.
        let yaml = r#"
mode: rule
dns:
  enable: true
  nameserver: [223.5.5.5]
  fallback-filter:
    geoip: true
    geoip-code: NO
proxies:
  - name: NO
    type: direct
proxy-groups:
  - name: Proxy
    type: select
    proxies: [NO]
rules:
  - MATCH,Proxy
"#;
        let patched = patch_yaml_str(yaml, Path::new("/tmp/cfa-strict"), "{}", "{}").unwrap();
        let out: Value = parse_yaml_doc(&patched.yaml).unwrap();
        assert_eq!(out["dns"]["fallback-filter"]["geoip-code"], "NO");
        assert_eq!(out["proxies"][0]["name"], "NO");

        // Excessively nested YAML must fail cleanly with an error, never stack-overflow.
        let deep = format!("{}{}", "[".repeat(64), "]".repeat(64));
        assert!(patch_yaml_str(&deep, Path::new("/tmp/cfa-deep"), "{}", "{}").is_err());
    }

    #[test]
    fn override_replaces_hosts_and_nameserver_policy_and_drops_invalid_ports() {
        let mut base: Value = serde_json::json!({
            "hosts": {"a.example": "1.1.1.1"},
            "dns": {
                "enable": true,
                "nameserver-policy": {"+.cn": "223.5.5.5"}
            }
        });
        let mut ov: Value = serde_json::json!({
            "port": 70000,
            "socks-port": -1,
            "mixed-port": 7890,
            "hosts": {},
            "dns": {"nameserver-policy": {"+.internal": "10.0.0.1"}}
        });
        sanitize_override_value(&mut ov);
        deep_merge_override(&mut base, &ov);

        assert!(base.get("port").is_none());
        assert!(base.get("socks-port").is_none());
        assert_eq!(base["mixed-port"], 7890);
        assert_eq!(base["hosts"], serde_json::json!({}));
        assert_eq!(
            base["dns"]["nameserver-policy"],
            serde_json::json!({"+.internal": "10.0.0.1"})
        );
    }

    #[tokio::test]
    async fn provider_fetch_rejects_content_scheme_and_stale_load_is_discarded() {
        let err = fetch_to_file(
            "content://io.github.meow.android.files/document/secret",
            Path::new("/tmp/unused"),
            false,
        )
        .await
        .unwrap_err();
        assert!(err.to_string().contains("content://"));

        let _engine_guard = state::TEST_ENGINE_LOCK.lock().await;
        let gen1 = state::next_engine_generation();
        load_default(gen1).await.unwrap();
        let stale_gen = gen1;
        let _gen2 = state::next_engine_generation();
        // Applying a profile with an outdated generation must be a no-op.
        let yaml = "mode: global\ndns:\n  enable: true\n  nameserver: [223.5.5.5]\nproxies:\n  - name: p\n    type: direct\nrules:\n  - MATCH,DIRECT\n";
        apply_patched_yaml(yaml, None, Vec::new(), None, stale_gen)
            .await
            .unwrap();
        assert_eq!(crate::proxies::query_tunnel_mode_str(), "rule");
    }

    #[tokio::test]
    async fn v034_tuic_tailscale_lazy_health_and_file_providers_load_cleanly() {
        let _engine_guard = state::TEST_ENGINE_LOCK.lock().await;
        let tmp_dir = std::env::temp_dir().join(format!(
            "meow-android-v034-test-{}",
            std::process::id()
        ));
        let providers_dir = tmp_dir.join("providers");
        let _ = fs::remove_dir_all(&tmp_dir);
        fs::create_dir_all(&providers_dir).unwrap();

        fs::write(
            providers_dir.join("nodes.yaml"),
            "proxies:\n  - name: file-ss\n    type: ss\n    server: 198.51.100.41\n    port: 8388\n    cipher: aes-256-gcm\n    password: secret\n",
        )
        .unwrap();
        fs::write(
            providers_dir.join("domains.yaml"),
            "payload:\n  - '+.example.org'\n",
        )
        .unwrap();

        let yaml = r#"
mode: rule
health-check-lazy: false
dns:
  enable: true
  nameserver: [223.5.5.5]
proxies:
  - name: tuic-node
    type: tuic
    server: 198.51.100.40
    port: 443
    uuid: b831381d-6324-4d53-ad4f-8cda48b30811
    password: secret
    sni: example.com
    udp-relay-mode: native
  - name: ts-node
    type: tailscale
    on-demand: true
proxy-providers:
  local-nodes:
    type: file
    path: ./nodes.yaml
rule-providers:
  local-domains:
    type: file
    behavior: domain
    path: ./domains.yaml
proxy-groups:
  - name: Proxy
    type: select
    proxies: [tuic-node, ts-node]
    use: [local-nodes]
  - name: Auto
    type: url-test
    proxies: [tuic-node]
    url: http://198.51.100.40/generate_204
    interval: 300
rules:
  - RULE-SET,local-domains,Proxy
  - MATCH,Auto
"#;
        fs::write(tmp_dir.join("config.yaml"), yaml).unwrap();

        let gen = state::next_engine_generation();
        load_profile(&tmp_dir, gen).await.unwrap();

        let group = crate::proxies::query_group("Proxy", "Default").expect("Proxy group");
        let kinds: std::collections::HashMap<&str, &str> = group
            .proxies
            .iter()
            .map(|p| (p.name.as_str(), p.kind))
            .collect();
        assert_eq!(kinds.get("tuic-node"), Some(&"Tuic"));
        assert_eq!(kinds.get("ts-node"), Some(&"Tailscale"));
        assert_eq!(kinds.get("file-ss"), Some(&"Shadowsocks"));

        let providers = query_providers();
        assert!(providers
            .iter()
            .any(|p| p.name == "local-nodes" && p.vehicle_type == "File" && p.kind == "Proxy" && p.updated_at > 0));
        assert!(providers
            .iter()
            .any(|p| p.name == "local-domains" && p.vehicle_type == "File" && p.kind == "Rule" && p.updated_at > 0));

        // Global `health-check-lazy: false` must propagate to extracted specs.
        {
            let guard = state::global().engine.read();
            let eng = guard.as_ref().expect("active engine");
            assert!(
                eng.health_specs
                    .iter()
                    .any(|s| s.group_name == "Auto" && !s.lazy),
                "global health-check-lazy: false must override default lazy=true"
            );
            assert!(
                eng.tunnel.tailscale_registry().get("ts-node").is_some(),
                "tailscale node must be committed to tunnel registry"
            );
        }

        // Loading default config must retire previously committed Tailscale nodes cleanly.
        let gen2 = state::next_engine_generation();
        load_default(gen2).await.unwrap();
        assert!(
            state::current_tunnel()
                .expect("default tunnel")
                .tailscale_registry()
                .get("ts-node")
                .is_none(),
            "load_default must retire previous Tailscale nodes"
        );

        let _ = fs::remove_dir_all(&tmp_dir);
    }

    #[tokio::test]
    async fn b7e9378_xhttp_h3_fake_ip_rule_and_mihomo_dns_proxy_tags_load_cleanly() {
        let _engine_guard = state::TEST_ENGINE_LOCK.lock().await;
        meow_config::dns_parser::enable_mihomo_proxy_tags();

        let yaml = r#"
mode: rule
dns:
  enable: true
  enhanced-mode: fake-ip
  fake-ip-filter-mode: rule
  fake-ip-filter:
    - DOMAIN,real.example,real-ip
    - MATCH,fake-ip
  default-nameserver: [223.5.5.5]
  nameserver:
    - https://1.1.1.1/dns-query#Proxy
proxies:
  - name: direct-custom
    type: direct
  - name: vless-xhttp-h3
    type: vless
    server: 198.51.100.50
    port: 443
    uuid: b831381d-6324-4d53-ad4f-8cda48b30811
    tls: true
    servername: example.com
    network: xhttp
    alpn: [h3]
    xhttp-opts:
      path: /xhttp
proxy-groups:
  - name: Proxy
    type: select
    proxies: [vless-xhttp-h3, direct-custom]
rules:
  - MATCH,Proxy
"#;
        let patched = patch_yaml_str(yaml, Path::new("/tmp/cfa-b7e9378-test"), "{}", "{}").unwrap();
        let gen = state::next_engine_generation();
        apply_patched_yaml(
            &patched.yaml,
            None,
            patched.group_order,
            patched.subtitle_pattern,
            gen,
        )
        .await
        .unwrap();

        let group = crate::proxies::query_group("Proxy", "Default").expect("Proxy group");
        let kinds: std::collections::HashMap<&str, &str> = group
            .proxies
            .iter()
            .map(|p| (p.name.as_str(), p.kind))
            .collect();
        assert_eq!(kinds.get("vless-xhttp-h3"), Some(&"Vless"));
        assert_eq!(kinds.get("direct-custom"), Some(&"Direct"));

        let resolver = state::current_resolver().expect("active resolver");
        assert!(!resolver.fake_ip_active_for("real.example"));
        assert!(resolver.fake_ip_active_for("other.example"));

        let gen2 = state::next_engine_generation();
        load_default(gen2).await.unwrap();
    }
}
