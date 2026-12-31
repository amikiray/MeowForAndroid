//! Rust JNI bridge (`libbridge.so`) implementing all 29 native methods of
//! `io.github.meow.android.core.bridge.Bridge` directly on top of `meow-rs`
//! and `meow-lwip`.

mod config_mgr;
mod http_inbound;
mod logging;
mod protect;
mod proxies;
mod state;
mod tun2socks;

use crate::config_mgr::OverrideSlot;
use crate::logging::{emit_app_log, emit_app_log_unfiltered, LogLevel};
use jni::objects::{JByteArray, JObject, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE, JNI_VERSION_1_6};
use jni::{JNIEnv, JavaVM};
use std::ffi::c_void;
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use tokio_util::sync::CancellationToken;

#[cfg(target_os = "android")]
#[global_allocator]
static GLOBAL: mimalloc::MiMalloc = mimalloc::MiMalloc;

#[cfg(target_os = "android")]
mod android_compat {
    use libc::{c_int, c_void, ifaddrs};
    use std::sync::OnceLock;

    type GetIfAddrsFn = unsafe extern "C" fn(*mut *mut ifaddrs) -> c_int;
    type FreeIfAddrsFn = unsafe extern "C" fn(*mut ifaddrs);

    struct IfAddrsFns {
        getifaddrs: Option<GetIfAddrsFn>,
        freeifaddrs: Option<FreeIfAddrsFn>,
    }

    fn fns() -> &'static IfAddrsFns {
        static FNS: OnceLock<IfAddrsFns> = OnceLock::new();
        FNS.get_or_init(|| unsafe {
            // Open Bionic's libc.so explicitly so dlsym never resolves back to
            // our own shim symbol.
            let handle = libc::dlopen(c"libc.so".as_ptr(), libc::RTLD_LAZY);
            if handle.is_null() {
                return IfAddrsFns {
                    getifaddrs: None,
                    freeifaddrs: None,
                };
            }
            let get_ptr = libc::dlsym(handle, c"getifaddrs".as_ptr());
            let free_ptr = libc::dlsym(handle, c"freeifaddrs".as_ptr());
            if get_ptr.is_null() || free_ptr.is_null() {
                return IfAddrsFns {
                    getifaddrs: None,
                    freeifaddrs: None,
                };
            }
            IfAddrsFns {
                getifaddrs: Some(std::mem::transmute::<*mut c_void, GetIfAddrsFn>(get_ptr)),
                freeifaddrs: Some(std::mem::transmute::<*mut c_void, FreeIfAddrsFn>(free_ptr)),
            }
        })
    }

    /// Compatibility shim for Android API 21–23 where Bionic lacks `getifaddrs` /
    /// `freeifaddrs` (added in API 24 `LIBC_N`). Delegates to Bionic on API 24+
    /// and returns `ENOSYS` on API 21–23 so `libbridge.so` loads cleanly under
    /// `minSdk = 21` and `meow_common::HostAddrCache` degrades gracefully.
    #[no_mangle]
    pub unsafe extern "C" fn getifaddrs(ifap: *mut *mut ifaddrs) -> c_int {
        if let Some(f) = fns().getifaddrs {
            f(ifap)
        } else {
            if !ifap.is_null() {
                *ifap = std::ptr::null_mut();
            }
            *libc::__errno() = libc::ENOSYS;
            -1
        }
    }

    #[no_mangle]
    pub unsafe extern "C" fn freeifaddrs(ifa: *mut ifaddrs) {
        if let Some(f) = fns().freeifaddrs {
            f(ifa);
        }
    }
}

fn get_string(env: &mut JNIEnv, s: &JString) -> String {
    if s.is_null() {
        return String::new();
    }
    env.get_string(s).map(String::from).unwrap_or_default()
}

fn new_jstring(env: &JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn JNI_OnLoad(vm: JavaVM, _reserved: *mut c_void) -> jint {
    std::panic::set_hook(Box::new(|info| {
        emit_app_log_unfiltered(LogLevel::Error, format!("[APP] PANIC: {info}"));
    }));

    logging::init_logging();

    let Ok(mut env) = vm.get_env() else {
        return jni::sys::JNI_ERR;
    };
    if let Err(e) = protect::init_jni_globals(&mut env) {
        emit_app_log(LogLevel::Error, format!("[APP] JNI_OnLoad init failed: {e}"));
        return jni::sys::JNI_ERR;
    }

    JNI_VERSION_1_6
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeInit(
    mut env: JNIEnv,
    _thiz: JObject,
    home: JString,
    version_name: JString,
    sdk_version: jint,
) {
    let home_str = get_string(&mut env, &home);
    let version = get_string(&mut env, &version_name);

    let home_path = PathBuf::from(&home_str);
    let _ = std::fs::create_dir_all(&home_path);

    *state::global().home_dir.write() = home_path.clone();
    *state::global().version_name.write() = version.clone();
    state::global()
        .sdk_version
        .store(sdk_version, Ordering::SeqCst);

    meow_common::home_dir::set_home_dir(home_path);
    // Include MeowForAndroid + clash.meta + Clash tokens so subscription servers return
    // Clash/Mihomo YAML rather than V2Ray base64 or rejection pages.
    meow_common::set_global_ua(Some(&state::default_user_agent()));
    // Imported Android subscriptions commonly use Mihomo `#ProxyGroup` routing tags on
    // encrypted DNS URLs; unknown fragments remain TLS SNI.
    meow_config::dns_parser::enable_mihomo_proxy_tags();

    emit_app_log(
        LogLevel::Info,
        format!("[APP] Meow core initialized (home={home_str}, version={version}, sdk={sdk_version})"),
    );

    let gen = state::next_engine_generation();
    if let Err(e) = state::runtime().block_on(config_mgr::load_default(gen)) {
        emit_app_log(
            LogLevel::Warning,
            format!("[APP] Initial default config load failed: {e}"),
        );
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeReset(
    _env: JNIEnv,
    _thiz: JObject,
) {
    let gen = state::next_engine_generation();
    if let Some(cancel) = state::current_health_cancel() {
        cancel.cancel();
    }
    if let Some(tunnel) = state::current_tunnel() {
        tunnel.statistics().close_all_connections();
        tunnel.close_all_udp_sessions();
        let (up, down) = tunnel.statistics().snapshot();
        state::global()
            .traffic
            .lock()
            .reset(up.max(0) as u64, down.max(0) as u64);
    } else {
        state::global().traffic.lock().reset(0, 0);
    }

    if let Err(e) = state::runtime().block_on(config_mgr::load_default(gen)) {
        emit_app_log(LogLevel::Warning, format!("[APP] Reset load_default failed: {e}"));
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeForceGc(
    _env: JNIEnv,
    _thiz: JObject,
) {
    emit_app_log(LogLevel::Debug, "[APP] Force memory reclaim requested");
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeSuspend(
    _env: JNIEnv,
    _thiz: JObject,
    suspended: jboolean,
) {
    state::set_suspended(suspended != JNI_FALSE);
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeQueryTunnelState(
    env: JNIEnv,
    _thiz: JObject,
) -> jstring {
    let mode = proxies::query_tunnel_mode_str();
    let json = format!(r#"{{"mode":"{mode}"}}"#);
    new_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeQueryTrafficNow(
    _env: JNIEnv,
    _thiz: JObject,
) -> jlong {
    let (cur_up, cur_down) = state::current_tunnel()
        .map(|t| t.statistics().snapshot())
        .unwrap_or((0, 0));
    let (up, down) = state::global()
        .traffic
        .lock()
        .query_now(cur_up.max(0) as u64, cur_down.max(0) as u64);
    state::pack_traffic(up, down)
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeQueryTrafficTotal(
    _env: JNIEnv,
    _thiz: JObject,
) -> jlong {
    let (cur_up, cur_down) = state::current_tunnel()
        .map(|t| t.statistics().snapshot())
        .unwrap_or((0, 0));
    let (up, down) = state::global()
        .traffic
        .lock()
        .query_total(cur_up.max(0) as u64, cur_down.max(0) as u64);
    state::pack_traffic(up, down)
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeNotifyDnsChanged(
    mut env: JNIEnv,
    _thiz: JObject,
    dns_list: JString,
) {
    let list = get_string(&mut env, &dns_list);
    let servers: Vec<SocketAddr> = list
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .filter_map(|entry| {
            if let Ok(sa) = entry.parse::<SocketAddr>() {
                Some(sa)
            } else if let Ok(ip) = entry.parse::<IpAddr>() {
                Some(SocketAddr::new(ip, 53))
            } else {
                meow_dns::parse_system_nameserver_token(entry)
            }
        })
        .collect();

    meow_dns::update_system_nameservers(Some(servers));
    if let Some(resolver) = state::current_resolver() {
        resolver.clear_cache();
    }
    if let Some(tunnel) = state::current_tunnel() {
        // Drop stale UDP NAT sockets bound to the previous network interface after Wi-Fi/5G switch.
        tunnel.close_all_udp_sessions();
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeNotifyTimeZoneChanged(
    mut env: JNIEnv,
    _thiz: JObject,
    name: JString,
    offset: jint,
) {
    let tz_name = get_string(&mut env, &name);
    state::global()
        .tz_offset_secs
        .store(offset, Ordering::Relaxed);
    emit_app_log(
        LogLevel::Debug,
        format!("[APP] TimeZone updated: {tz_name} ({offset}s)"),
    );
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeNotifyInstalledAppChanged(
    mut env: JNIEnv,
    _thiz: JObject,
    uid_list: JString,
) {
    let list = get_string(&mut env, &uid_list);
    state::update_installed_apps(&list);
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeStartTun(
    mut env: JNIEnv,
    _thiz: JObject,
    fd: jint,
    gateway: JString,
    _portal: JString,
    dns: JString,
    cb: JObject,
) {
    let gateway_str = get_string(&mut env, &gateway);
    let dns_str = get_string(&mut env, &dns);
    // Stop any prior TUN session BEFORE installing the new callback so an old
    // session exiting cannot invoke `onTunStopped` on the new session's callback.
    tun2socks::stop();
    if let Err(e) = protect::install_tun_callback(&env, &cb) {
        if fd >= 0 {
            unsafe {
                libc::close(fd);
            }
        }
        let msg = format!("install TunInterface callback failed: {e}");
        emit_app_log(LogLevel::Error, format!("[APP] {msg}"));
        protect::throw_clash_exception(&mut env, &msg);
        return;
    }
    if let Err(e) = tun2socks::start(fd, &gateway_str, &dns_str) {
        let msg = format!("startTun failed: {e}");
        emit_app_log(LogLevel::Error, format!("[APP] {msg}"));
        protect::clear_tun_callback();
        protect::throw_clash_exception(&mut env, &msg);
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeStopTun(
    _env: JNIEnv,
    _thiz: JObject,
) {
    tun2socks::stop();
    protect::clear_tun_callback();
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeStartHttp(
    mut env: JNIEnv,
    _thiz: JObject,
    listen_at: JString,
) -> jstring {
    let listen = get_string(&mut env, &listen_at);
    match http_inbound::start(&listen) {
        Some(actual) => new_jstring(&env, &actual),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeStopHttp(
    _env: JNIEnv,
    _thiz: JObject,
) {
    http_inbound::stop();
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeQueryGroupNames(
    env: JNIEnv,
    _thiz: JObject,
    exclude_not_selectable: jboolean,
) -> jstring {
    let names = proxies::query_group_names(exclude_not_selectable != JNI_FALSE);
    let json = serde_json::to_string(&names).unwrap_or_else(|_| "[]".to_string());
    new_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeQueryGroup(
    mut env: JNIEnv,
    _thiz: JObject,
    name: JString,
    sort: JString,
) -> jstring {
    let group_name = get_string(&mut env, &name);
    let sort_mode = get_string(&mut env, &sort);
    match proxies::query_group(&group_name, &sort_mode) {
        Some(dto) => {
            let json = serde_json::to_string(&dto).unwrap_or_else(|_| "null".to_string());
            new_jstring(&env, &json)
        }
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeHealthCheck(
    mut env: JNIEnv,
    _thiz: JObject,
    completable: JObject,
    name: JString,
) {
    let group_name = get_string(&mut env, &name);
    let Ok(deferred) = env.new_global_ref(completable) else {
        return;
    };
    state::runtime().spawn(async move {
        proxies::health_check_group(&group_name).await;
        protect::complete_deferred(deferred, None);
    });
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeHealthCheckAll(
    _env: JNIEnv,
    _thiz: JObject,
) {
    proxies::health_check_all();
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativePatchSelector(
    mut env: JNIEnv,
    _thiz: JObject,
    selector: JString,
    name: JString,
) -> jboolean {
    let sel = get_string(&mut env, &selector);
    let target = get_string(&mut env, &name);
    if proxies::patch_selector(&sel, &target) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeFetchAndValid(
    mut env: JNIEnv,
    _thiz: JObject,
    callback: JObject,
    path: JString,
    url: JString,
    force: jboolean,
) {
    let path_str = get_string(&mut env, &path);
    let url_str = get_string(&mut env, &url);
    let force_bool = force != JNI_FALSE;
    let Ok(cb_ref) = env.new_global_ref(callback) else {
        return;
    };
    state::runtime().spawn(async move {
        let profile_dir = PathBuf::from(&path_str);
        let res = config_mgr::fetch_and_valid(&profile_dir, &url_str, force_bool, |status_json| {
            protect::fetch_callback_report(&cb_ref, status_json);
        })
        .await;
        match res {
            Ok(()) => protect::fetch_callback_complete(cb_ref, None),
            Err(e) => protect::fetch_callback_complete(cb_ref, Some(&format!("{e:#}"))),
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeLoad(
    mut env: JNIEnv,
    _thiz: JObject,
    completable: JObject,
    path: JString,
) {
    let path_str = get_string(&mut env, &path);
    let Ok(deferred) = env.new_global_ref(completable) else {
        return;
    };
    let gen = state::next_engine_generation();
    state::runtime().spawn(async move {
        let profile_dir = PathBuf::from(&path_str);
        match config_mgr::load_profile(&profile_dir, gen).await {
            Ok(()) => protect::complete_deferred(deferred, None),
            Err(e) => {
                let msg = format!("{e:#}");
                emit_app_log(LogLevel::Error, format!("[APP] Load {path_str}: {msg}"));
                protect::complete_deferred(deferred, Some(&msg));
            }
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeQueryProviders(
    env: JNIEnv,
    _thiz: JObject,
) -> jstring {
    let providers = config_mgr::query_providers();
    let json = serde_json::to_string(&providers).unwrap_or_else(|_| "[]".to_string());
    new_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeUpdateProvider(
    mut env: JNIEnv,
    _thiz: JObject,
    completable: JObject,
    provider_type: JString,
    name: JString,
) {
    let kind = get_string(&mut env, &provider_type);
    let prov_name = get_string(&mut env, &name);
    let Ok(deferred) = env.new_global_ref(completable) else {
        return;
    };
    state::runtime().spawn(async move {
        match config_mgr::update_provider(&kind, &prov_name).await {
            Ok(()) => protect::complete_deferred(deferred, None),
            Err(e) => protect::complete_deferred(deferred, Some(&format!("{e:#}"))),
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeReadOverride(
    env: JNIEnv,
    _thiz: JObject,
    slot: jint,
) -> jstring {
    let content = config_mgr::read_override(OverrideSlot::from_i32(slot));
    new_jstring(&env, &content)
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeWriteOverride(
    mut env: JNIEnv,
    _thiz: JObject,
    slot: jint,
    content: JString,
) {
    let text = get_string(&mut env, &content);
    config_mgr::write_override(OverrideSlot::from_i32(slot), &text);
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeClearOverride(
    _env: JNIEnv,
    _thiz: JObject,
    slot: jint,
) {
    config_mgr::clear_override(OverrideSlot::from_i32(slot));
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeInstallSideloadGeoip(
    mut env: JNIEnv,
    _thiz: JObject,
    data: JByteArray,
) {
    if data.is_null() {
        if let Err(e) = config_mgr::install_sideload_geoip(None) {
            protect::throw_clash_exception(&mut env, &format!("{e:#}"));
        }
        return;
    }
    let Ok(bytes) = env.convert_byte_array(data) else {
        protect::throw_clash_exception(&mut env, "failed to read sideload geoip byte array");
        return;
    };
    if let Err(e) = config_mgr::install_sideload_geoip(Some(&bytes)) {
        protect::throw_clash_exception(&mut env, &format!("{e:#}"));
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeQueryConfiguration(
    env: JNIEnv,
    _thiz: JObject,
) -> jstring {
    new_jstring(&env, "{}")
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeSubscribeLogcat(
    env: JNIEnv,
    _thiz: JObject,
    callback: JObject,
) -> jlong {
    let Ok(cb_ref) = env.new_global_ref(callback) else {
        return 0;
    };
    let cancel = CancellationToken::new();
    let task_cancel = cancel.clone();
    let sub_id = state::register_logcat_cancel(cancel);

    let mut rx = logging::subscribe();
    state::runtime().spawn(async move {
        loop {
            let recv = tokio::select! {
                biased;
                _ = task_cancel.cancelled() => break,
                r = rx.recv() => r,
            };
            match recv {
                Ok(event) => {
                    let Ok(json) = serde_json::to_string(&event) else {
                        continue;
                    };
                    if !protect::logcat_deliver(&cb_ref, &json) {
                        break;
                    }
                }
                Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => continue,
                Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
            }
        }
        protect::drop_global_ref(cb_ref);
    });
    emit_app_log(
        LogLevel::Info,
        format!("[APP] Logcat level: {}", logging::current_log_level_str()),
    );
    sub_id as jlong
}

#[no_mangle]
pub extern "system" fn Java_io_github_meow_android_core_bridge_Bridge_nativeUnsubscribeLogcat(
    _env: JNIEnv,
    _thiz: JObject,
    sub_id: jlong,
) {
    if sub_id > 0 {
        state::cancel_logcat_if_matches(sub_id as u64);
    }
}
