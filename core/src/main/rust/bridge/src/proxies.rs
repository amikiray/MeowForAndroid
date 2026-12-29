//! Proxy group querying, sorting, subtitle extraction, selector switching,
//! and on-demand latency health checks for ClashForAndroid UI.

use crate::logging::{emit_app_log, LogLevel};
use crate::state;
use fancy_regex::Regex;
use meow_common::{AdapterType, Proxy, TunnelMode};
use serde::Serialize;
use std::collections::{BTreeMap, HashSet};
use std::sync::Arc;
use std::time::Duration;

const DEFAULT_HEALTH_CHECK_URL: &str = "http://www.gstatic.com/generate_204";
const HEALTH_CHECK_TIMEOUT: Duration = Duration::from_secs(5);
const HEALTH_CHECK_CONCURRENCY: usize = 8;
/// Sentinel delay matching ClashForAndroid's `ProxyViewState` contract:
/// values outside `0..Short.MAX_VALUE` render blank instead of `"0"`.
const DELAY_UNAVAILABLE: i32 = 0xFFFF;

#[derive(Serialize)]
pub struct ProxyDto {
    pub name: String,
    pub title: String,
    pub subtitle: String,
    #[serde(rename = "type")]
    pub kind: &'static str,
    pub delay: i32,
}

#[derive(Serialize)]
pub struct ProxyGroupDto {
    #[serde(rename = "type")]
    pub kind: &'static str,
    pub now: String,
    pub proxies: Vec<ProxyDto>,
}

pub fn adapter_type_to_kotlin(t: AdapterType) -> &'static str {
    match t {
        AdapterType::Direct => "Direct",
        AdapterType::Reject => "Reject",
        AdapterType::RejectDrop => "RejectDrop",
        AdapterType::Compatible => "Compatible",
        AdapterType::Pass | AdapterType::PassRule => "Pass",
        AdapterType::Shadowsocks => "Shadowsocks",
        AdapterType::Snell => "Snell",
        AdapterType::Socks5 => "Socks5",
        AdapterType::Http => "Http",
        AdapterType::Vmess => "Vmess",
        AdapterType::Vless => "Vless",
        AdapterType::Trojan => "Trojan",
        AdapterType::Hysteria2 => "Hysteria2",
        AdapterType::Tuic => "Tuic",
        AdapterType::WireGuard => "WireGuard",
        AdapterType::Tailscale => "Tailscale",
        AdapterType::Anytls => "AnyTLS",
        AdapterType::Masque => "Masque",
        AdapterType::TrustTunnel => "TrustTunnel",
        AdapterType::Dns => "Dns",
        AdapterType::Rematch => "Rematch",
        AdapterType::Relay => "Relay",
        AdapterType::Selector => "Selector",
        AdapterType::Fallback => "Fallback",
        AdapterType::UrlTest => "URLTest",
        AdapterType::LoadBalance => "LoadBalance",
        AdapterType::Unavailable => "Unknown",
    }
}

fn is_group_type(t: AdapterType) -> bool {
    matches!(
        t,
        AdapterType::Selector
            | AdapterType::UrlTest
            | AdapterType::Fallback
            | AdapterType::LoadBalance
            | AdapterType::Relay
    )
}

pub fn query_tunnel_mode_str() -> &'static str {
    let Some(tunnel) = state::current_tunnel() else {
        return "rule";
    };
    match tunnel.mode() {
        TunnelMode::Direct => "direct",
        TunnelMode::Global => "global",
        TunnelMode::Rule => "rule",
    }
}

pub fn query_group_names(exclude_not_selectable: bool) -> Vec<String> {
    let guard = state::global().engine.read();
    let Some(engine) = guard.as_ref() else {
        return Vec::new();
    };
    let mode = engine.tunnel.mode();
    if mode == TunnelMode::Direct {
        return Vec::new();
    }

    let route = engine.tunnel.route_snapshot();
    let mut result = Vec::new();
    let mut seen: HashSet<&str> = HashSet::new();

    if mode == TunnelMode::Global && route.proxies.contains_key("GLOBAL") {
        seen.insert("GLOBAL");
        result.push("GLOBAL".to_string());
    }

    // Preserve declared YAML order first, deduplicating any explicit GLOBAL entry.
    for name in &engine.group_order {
        if !seen.insert(name.as_str()) {
            continue;
        }
        if let Some(proxy) = route.proxies.get(name.as_str()) {
            let hidden = proxy.group_display().is_some_and(|d| d.hidden);
            if hidden {
                continue;
            }
            if is_group_type(proxy.adapter_type())
                && (!exclude_not_selectable || proxy.adapter_type() == AdapterType::Selector)
            {
                result.push(name.clone());
            }
        }
    }

    // Append any remaining non-hidden groups not listed in `group_order` in deterministic order.
    let mut extra: Vec<&str> = route
        .proxies
        .iter()
        .filter_map(|(name, proxy)| {
            let key = name.as_str();
            if key == "GLOBAL" || seen.contains(key) {
                return None;
            }
            if proxy.group_display().is_some_and(|d| d.hidden) {
                return None;
            }
            if is_group_type(proxy.adapter_type())
                && (!exclude_not_selectable || proxy.adapter_type() == AdapterType::Selector)
            {
                Some(key)
            } else {
                None
            }
        })
        .collect();
    extra.sort_unstable();
    for name in extra {
        result.push(name.to_string());
    }

    result
}

pub fn query_group(name: &str, sort_mode: &str) -> Option<ProxyGroupDto> {
    let tunnel = state::current_tunnel()?;
    let route = tunnel.route_snapshot();
    let group = route.proxies.get(name)?;
    if !is_group_type(group.adapter_type()) {
        return None;
    }

    let members = group.member_proxies().unwrap_or_default();
    let pattern = state::global().subtitle_pattern.read().clone();

    let mut proxies: Vec<ProxyDto> = members
        .into_iter()
        .map(|px| build_proxy_dto(px.as_ref(), pattern.as_deref()))
        .collect();

    match sort_mode {
        "Title" => proxies.sort_by(|a, b| a.title.cmp(&b.title)),
        "Delay" => proxies.sort_by_key(|p| {
            if p.delay <= 0 || p.delay >= DELAY_UNAVAILABLE {
                i32::MAX
            } else {
                p.delay
            }
        }),
        _ => {}
    }

    Some(ProxyGroupDto {
        kind: adapter_type_to_kotlin(group.adapter_type()),
        now: group.current().unwrap_or_default(),
        proxies,
    })
}

fn build_proxy_dto(px: &dyn Proxy, subtitle_pattern: Option<&Regex>) -> ProxyDto {
    let name = px.name().to_string();
    let kind = adapter_type_to_kotlin(px.adapter_type());
    let mut title = name.clone();
    let mut subtitle = kind.to_string();

    if !is_group_type(px.adapter_type()) {
        if let Some(re) = subtitle_pattern {
            if let Ok(Some(m)) = re.find(&name) {
                let mut t = String::with_capacity(name.len());
                t.push_str(&name[..m.start()]);
                t.push_str(&name[m.end()..]);
                title = t;
                subtitle = m.as_str().to_string();
            }
        }
    }

    ProxyDto {
        name,
        title: title.trim().to_string(),
        subtitle: subtitle.trim().to_string(),
        kind,
        delay: map_delay(px.last_delay()),
    }
}

fn map_delay(raw: u16) -> i32 {
    if raw == 0 {
        DELAY_UNAVAILABLE
    } else {
        i32::from(raw)
    }
}

pub fn patch_selector(selector: &str, target: &str) -> bool {
    let Some(tunnel) = state::current_tunnel() else {
        return false;
    };
    let route = tunnel.route_snapshot();
    let Some(proxy) = route.proxies.get(selector).cloned() else {
        return false;
    };
    if proxy.adapter_type() != AdapterType::Selector {
        return false;
    }
    let Some(sel) = proxy.selection() else {
        return false;
    };

    let ok = state::runtime()
        .block_on(sel.set(target))
        .is_ok();
    if !ok {
        return false;
    }

    emit_app_log(
        LogLevel::Info,
        format!("[APP] Patch selector {selector} -> {target}"),
    );

    // Close active connections traversing this selector group (matches CFA closeConnByGroup).
    let stats = tunnel.statistics();
    for conn in stats.active_connections() {
        if conn.chains.iter().any(|c| c.as_ref() == selector) {
            stats.close_connection(conn.id);
        }
    }
    true
}

pub async fn health_check_group(name: &str) {
    let Some(tunnel) = state::current_tunnel() else {
        return;
    };
    let cancel = state::current_health_cancel();
    let route = tunnel.route_snapshot();
    let Some(group) = route.proxies.get(name).cloned() else {
        return;
    };
    let Some(members) = group.member_proxies() else {
        return;
    };
    let url = group
        .test_url()
        .filter(|s| !s.is_empty())
        .unwrap_or(DEFAULT_HEALTH_CHECK_URL)
        .to_string();
    let expected = group.expected_status().map(str::to_string);

    let probes: Vec<(String, Arc<dyn Proxy>)> = members
        .into_iter()
        .map(|p| (p.name().to_string(), p))
        .collect();

    let work = meow_proxy::health::probe_many_bounded(
        probes,
        &url,
        expected.as_deref(),
        HEALTH_CHECK_TIMEOUT,
        HEALTH_CHECK_CONCURRENCY,
    );
    if let Some(cancel) = cancel {
        tokio::select! {
            _ = cancel.cancelled() => {}
            _ = work => {}
        }
    } else {
        let _ = work.await;
    }
}

pub fn health_check_all() {
    let Some(tunnel) = state::current_tunnel() else {
        return;
    };
    let cancel = state::current_health_cancel();
    let groups = query_group_names(false);
    let route = tunnel.route_snapshot();

    // Deduplicate proxies sharing the same (test_url, expected_status) across groups so
    // health_check_all does not multiply concurrent probes by the number of groups.
    type BatchKey = (String, Option<String>);
    type ProbeList = Vec<(String, Arc<dyn Proxy>)>;
    let mut batches: BTreeMap<BatchKey, ProbeList> = BTreeMap::new();
    let mut seen: HashSet<(String, Option<String>, String)> = HashSet::new();

    for group_name in groups {
        let Some(group) = route.proxies.get(group_name.as_str()) else {
            continue;
        };
        let Some(members) = group.member_proxies() else {
            continue;
        };
        let url = group
            .test_url()
            .filter(|s| !s.is_empty())
            .unwrap_or(DEFAULT_HEALTH_CHECK_URL)
            .to_string();
        let expected = group.expected_status().map(str::to_string);
        let entry = batches.entry((url.clone(), expected.clone())).or_default();
        for member in members {
            let pname = member.name().to_string();
            if seen.insert((url.clone(), expected.clone(), pname.clone())) {
                entry.push((pname, member));
            }
        }
    }

    if batches.is_empty() {
        return;
    }

    state::runtime().spawn(async move {
        let work = async {
            for ((url, expected), probes) in batches {
                let _ = meow_proxy::health::probe_many_bounded(
                    probes,
                    &url,
                    expected.as_deref(),
                    HEALTH_CHECK_TIMEOUT,
                    HEALTH_CHECK_CONCURRENCY,
                )
                .await;
            }
        };
        if let Some(cancel) = cancel {
            tokio::select! {
                _ = cancel.cancelled() => {}
                _ = work => {}
            }
        } else {
            work.await;
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn delay_zero_maps_to_cfa_unavailable_sentinel() {
        assert_eq!(map_delay(0), 0xFFFF);
        assert_eq!(map_delay(1), 1);
        assert_eq!(map_delay(128), 128);
        // CFA ProxyViewState checks `delay in 0..Short.MAX_VALUE`
        assert!(map_delay(0) > i32::from(i16::MAX));
    }
}
