//! Android JNI callbacks for socket protection (`VpnService.protect`),
//! connection owner lookup (`ConnectivityManager.getConnectionOwnerUid` +
//! `/proc/net` fallback for API < 29), and `content://` URI opening.

use crate::logging::{emit_app_log, LogLevel};
use crate::state;
use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
use jni::{JNIEnv, JavaVM};
use parking_lot::RwLock;
#[cfg(target_os = "android")]
use std::io;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, OnceLock};
use std::time::Duration;

pub const IPPROTO_TCP: i32 = 6;
pub const IPPROTO_UDP: i32 = 17;

const UID_LOOKUP_DEADLINE: Duration = Duration::from_millis(100);

static JAVA_VM: OnceLock<JavaVM> = OnceLock::new();
static CONTENT_CLASS: OnceLock<GlobalRef> = OnceLock::new();
static CLASH_EXCEPTION_CLASS: OnceLock<GlobalRef> = OnceLock::new();
static UNIT_INSTANCE: OnceLock<GlobalRef> = OnceLock::new();

pub struct TunCallbackHandle {
    jvm: JavaVM,
    callback: Option<GlobalRef>,
}

impl Drop for TunCallbackHandle {
    fn drop(&mut self) {
        if let Some(cb) = self.callback.take() {
            // Ensure DeleteGlobalRef runs on an attached JVM thread so `jni`
            // never warns about dropping a GlobalRef in a detached thread.
            let _guard = self.jvm.attach_current_thread();
            drop(cb);
        }
    }
}

static TUN_CALLBACK: RwLock<Option<Arc<TunCallbackHandle>>> = RwLock::new(None);

pub fn init_jni_globals(env: &mut JNIEnv) -> jni::errors::Result<()> {
    let vm = env.get_java_vm()?;
    let _ = JAVA_VM.set(vm);

    let content_cls = env.find_class("io/github/meow/android/core/bridge/Content")?;
    let _ = CONTENT_CLASS.set(env.new_global_ref(content_cls)?);

    let exc_cls = env.find_class("io/github/meow/android/core/bridge/ClashException")?;
    let _ = CLASH_EXCEPTION_CLASS.set(env.new_global_ref(exc_cls)?);

    let unit_cls = env.find_class("kotlin/Unit")?;
    let unit_obj = env
        .get_static_field(unit_cls, "INSTANCE", "Lkotlin/Unit;")?
        .l()?;
    let _ = UNIT_INSTANCE.set(env.new_global_ref(unit_obj)?);

    Ok(())
}

pub fn java_vm() -> Option<&'static JavaVM> {
    JAVA_VM.get()
}

pub fn clear_pending_exception(env: &mut JNIEnv) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
}

/// Drop a `GlobalRef` on a guaranteed-attached JVM thread.
pub fn drop_global_ref(global: GlobalRef) {
    if let Some(vm) = java_vm() {
        let _guard = vm.attach_current_thread();
        drop(global);
    } else {
        drop(global);
    }
}

/// Complete a Kotlin `kotlinx.coroutines.CompletableDeferred<Unit>` from any thread.
pub fn complete_deferred(deferred: GlobalRef, error: Option<&str>) {
    let Some(vm) = java_vm() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread() else {
        return;
    };
    let _ = env.with_local_frame(8, |env| -> jni::errors::Result<()> {
        match error {
            None => {
                if let Some(unit) = UNIT_INSTANCE.get() {
                    let _ = env.call_method(
                        &deferred,
                        "complete",
                        "(Ljava/lang/Object;)Z",
                        &[JValue::Object(unit.as_obj())],
                    );
                }
            }
            Some(msg) => {
                if let Some(exc_cls) = CLASH_EXCEPTION_CLASS.get() {
                    let jmsg = env.new_string(msg)?;
                    let cls = <&JClass>::from(exc_cls.as_obj());
                    let exc = env.new_object(
                        cls,
                        "(Ljava/lang/String;)V",
                        &[JValue::Object(&jmsg)],
                    )?;
                    let _ = env.call_method(
                        &deferred,
                        "completeExceptionally",
                        "(Ljava/lang/Throwable;)Z",
                        &[JValue::Object(&exc)],
                    );
                }
            }
        }
        clear_pending_exception(env);
        Ok(())
    });
    // Explicitly drop while `env` (AttachGuard) is still attached.
    drop(deferred);
}

/// Report progress JSON to `FetchCallback.report(String)`.
pub fn fetch_callback_report(cb: &GlobalRef, status_json: &str) {
    let Some(vm) = java_vm() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread() else {
        return;
    };
    let _ = env.with_local_frame(8, |env| -> jni::errors::Result<()> {
        let jstr = env.new_string(status_json)?;
        let _ = env.call_method(
            cb,
            "report",
            "(Ljava/lang/String;)V",
            &[JValue::Object(&jstr)],
        );
        clear_pending_exception(env);
        Ok(())
    });
}

/// Finish `FetchCallback.complete(String?)`.
pub fn fetch_callback_complete(cb: GlobalRef, error: Option<&str>) {
    let Some(vm) = java_vm() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread() else {
        return;
    };
    let _ = env.with_local_frame(8, |env| -> jni::errors::Result<()> {
        match error {
            None => {
                let null = JObject::null();
                let _ = env.call_method(
                    &cb,
                    "complete",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&null)],
                );
            }
            Some(err) => {
                let jstr = env.new_string(err)?;
                let _ = env.call_method(
                    &cb,
                    "complete",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&jstr)],
                );
            }
        }
        clear_pending_exception(env);
        Ok(())
    });
    // Explicitly drop while `env` (AttachGuard) is still attached.
    drop(cb);
}

/// Deliver a JSON log event to `LogcatInterface.received(String): Boolean`.
/// Returns `false` if the receiver closed its channel or threw an exception.
pub fn logcat_deliver(cb: &GlobalRef, payload_json: &str) -> bool {
    let Some(vm) = java_vm() else {
        return false;
    };
    let Ok(mut env) = vm.attach_current_thread() else {
        return false;
    };
    let res = env.with_local_frame(8, |env| -> jni::errors::Result<bool> {
        let jstr = env.new_string(payload_json)?;
        let call = env.call_method(
            cb,
            "received",
            "(Ljava/lang/String;)Z",
            &[JValue::Object(&jstr)],
        );
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
            return Ok(false);
        }
        Ok(call.and_then(|v| v.z()).unwrap_or(false))
    });
    res.unwrap_or(false)
}

/// Open an Android `content://` URI via `Content.open(String): Int` returning a detached raw fd.
pub fn open_content_fd(url: &str) -> Result<i32, String> {
    let vm = java_vm().ok_or_else(|| "JavaVM not initialized".to_string())?;
    let cls_ref = CONTENT_CLASS
        .get()
        .ok_or_else(|| "Content class not cached".to_string())?;
    let mut env = vm
        .attach_current_thread()
        .map_err(|e| format!("JNI attach failed: {e}"))?;

    let result = env
        .with_local_frame(8, |env| -> Result<Result<i32, String>, jni::errors::Error> {
            let jurl = env.new_string(url)?;
            let cls = <&JClass>::from(cls_ref.as_obj());
            let call = env.call_static_method(
                cls,
                "open",
                "(Ljava/lang/String;)I",
                &[JValue::Object(&jurl)],
            );
            if env.exception_check().unwrap_or(false) {
                let msg = env
                    .exception_occurred()
                    .ok()
                    .and_then(|exc| {
                        let _ = env.exception_clear();
                        let res = env
                            .call_method(exc, "getMessage", "()Ljava/lang/String;", &[])
                            .ok()
                            .and_then(|v| v.l().ok())
                            .filter(|o| !o.is_null())
                            .and_then(|o| {
                                let s = JString::from(o);
                                env.get_string(&s).ok().map(String::from)
                            });
                        clear_pending_exception(env);
                        res
                    })
                    .unwrap_or_else(|| "unknown Content.open exception".to_string());
                return Ok(Err(msg));
            }
            let fd = match call.and_then(|v| v.i()) {
                Ok(fd) => fd,
                Err(e) => return Ok(Err(format!("Content.open failed: {e}"))),
            };
            if fd < 0 {
                Ok(Err("Content.open returned invalid fd".to_string()))
            } else {
                Ok(Ok(fd))
            }
        })
        .map_err(|e| format!("JNI frame failed: {e}"))?;
    result
}

/// Throw `ClashException(msg)` on the current JNI thread.
pub fn throw_clash_exception(env: &mut JNIEnv, msg: &str) {
    if let Some(cls_ref) = CLASH_EXCEPTION_CLASS.get() {
        let cls = <&JClass>::from(cls_ref.as_obj());
        let _ = env.throw_new(cls, msg);
    } else {
        let _ = env.throw_new("io/github/meow/android/core/bridge/ClashException", msg);
    }
}

// ---------------------------------------------------------------------------
// Socket protection + TunInterface lifecycle
// ---------------------------------------------------------------------------

impl TunCallbackHandle {
    #[cfg(target_os = "android")]
    fn mark_socket(&self, fd: i32) -> io::Result<()> {
        let Some(cb) = self.callback.as_ref() else {
            return Err(io::Error::other("TunInterface callback cleared"));
        };
        let mut env = self
            .jvm
            .attach_current_thread()
            .map_err(|e| io::Error::other(format!("markSocket attach failed: {e}")))?;
        let res = env.with_local_frame(4, |env| -> jni::errors::Result<bool> {
            let ok = env
                .call_method(cb, "markSocket", "(I)Z", &[JValue::Int(fd)])?
                .z()?;
            Ok(ok)
        });
        clear_pending_exception(&mut env);
        match res {
            Ok(true) => Ok(()),
            Ok(false) => Err(io::Error::other(format!(
                "VpnService.protect({fd}) returned false (VPN revoked or inactive)"
            ))),
            Err(e) => Err(io::Error::other(format!("markSocket({fd}) failed: {e}"))),
        }
    }

    fn on_tun_stopped(&self, reason: &str) {
        let Some(cb) = self.callback.as_ref() else {
            return;
        };
        let Ok(mut env) = self.jvm.attach_current_thread() else {
            return;
        };
        let _ = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
            let jreason = env.new_string(reason)?;
            let _ = env.call_method(
                cb,
                "onTunStopped",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&jreason)],
            );
            Ok(())
        });
        clear_pending_exception(&mut env);
    }

    fn query_socket_uid(&self, protocol: i32, source: SocketAddr, target: SocketAddr) -> i32 {
        let Some(cb) = self.callback.as_ref() else {
            return -1;
        };
        let Ok(mut env) = self.jvm.attach_current_thread() else {
            return -1;
        };
        let src_s = source.to_string();
        let dst_s = target.to_string();
        let res = env.with_local_frame(8, |env| -> jni::errors::Result<i32> {
            let jsrc = env.new_string(&src_s)?;
            let jdst = env.new_string(&dst_s)?;
            let uid = env
                .call_method(
                    cb,
                    "querySocketUid",
                    "(ILjava/lang/String;Ljava/lang/String;)I",
                    &[
                        JValue::Int(protocol),
                        JValue::Object(&jsrc),
                        JValue::Object(&jdst),
                    ],
                )?
                .i()?;
            Ok(uid)
        });
        clear_pending_exception(&mut env);
        res.unwrap_or(-1)
    }
}

#[cfg(target_os = "android")]
mod android_protect {
    use super::*;
    use std::os::fd::RawFd;

    struct DualProtector {
        handle: Arc<TunCallbackHandle>,
    }

    impl meow_common::SocketProtector for DualProtector {
        fn protect(&self, fd: RawFd) -> io::Result<()> {
            self.handle.mark_socket(fd)
        }
    }

    impl anytls_rs::util::socket_protect::SocketProtector for DualProtector {
        fn protect(&self, fd: RawFd) -> io::Result<()> {
            self.handle.mark_socket(fd)
        }
    }

    pub fn install_protector(handle: Arc<TunCallbackHandle>) {
        let p = Arc::new(DualProtector { handle });
        meow_common::set_socket_protector(Arc::clone(&p) as Arc<dyn meow_common::SocketProtector>);
        anytls_rs::util::socket_protect::set_socket_protector(
            p as Arc<dyn anytls_rs::util::socket_protect::SocketProtector>,
        );
    }

    pub fn clear_protector() {
        meow_common::clear_socket_protector();
        anytls_rs::util::socket_protect::clear_socket_protector();
    }
}

#[cfg(not(target_os = "android"))]
mod android_protect {
    use super::*;
    pub fn install_protector(_handle: Arc<TunCallbackHandle>) {}
    pub fn clear_protector() {}
}

pub fn install_tun_callback(env: &JNIEnv, cb: &JObject) -> Result<(), String> {
    let jvm = env
        .get_java_vm()
        .map_err(|e| format!("get_java_vm failed: {e}"))?;
    let global_cb = env
        .new_global_ref(cb)
        .map_err(|e| format!("new_global_ref failed: {e}"))?;
    let handle = Arc::new(TunCallbackHandle {
        jvm,
        callback: Some(global_cb),
    });
    *TUN_CALLBACK.write() = Some(Arc::clone(&handle));
    android_protect::install_protector(handle);
    emit_app_log(LogLevel::Debug, "[APP] Socket protector installed");
    Ok(())
}

pub fn clear_tun_callback() {
    android_protect::clear_protector();
    *TUN_CALLBACK.write() = None;
}

/// Notify Kotlin `TunModule` that the TUN loop exited unexpectedly (e.g., kernel
/// revoked the TUN fd) so `TunService` tears down cleanly instead of staying zombie.
pub fn notify_tun_stopped(reason: &str) {
    let cb = TUN_CALLBACK.read().clone();
    if let Some(handle) = cb {
        handle.on_tun_stopped(reason);
    }
}

/// Lookup owning `(uid, package_name)` for a TUN flow.
/// Uses `TunInterface.querySocketUid` on API >= 29 (ConnectivityManager) and
/// falls back to `/proc/net/{tcp,udp}{,6}` on older Android versions.
pub async fn lookup_owner(
    protocol: i32,
    source: SocketAddr,
    target: SocketAddr,
) -> Option<(u32, Option<String>)> {
    let sdk = state::global().sdk_version.load(std::sync::atomic::Ordering::Relaxed);
    let cb = TUN_CALLBACK.read().clone();

    let uid = if sdk >= 29 {
        let cb = cb?;
        let task = tokio::task::spawn_blocking(move || cb.query_socket_uid(protocol, source, target));
        match tokio::time::timeout(UID_LOOKUP_DEADLINE, task).await {
            Ok(Ok(uid)) if uid >= 0 => uid,
            _ => return None,
        }
    } else {
        let task = tokio::task::spawn_blocking(move || query_uid_from_procfs(protocol, source));
        match tokio::time::timeout(UID_LOOKUP_DEADLINE, task).await {
            Ok(Ok(uid)) if uid >= 0 => uid,
            _ => return None,
        }
    };

    let pkg = state::app_for_uid(uid);
    Some((uid as u32, pkg))
}

fn query_uid_from_procfs(protocol: i32, source: SocketAddr) -> i32 {
    let proto_name = match protocol {
        IPPROTO_TCP => "tcp",
        IPPROTO_UDP => "udp",
        _ => return -1,
    };
    let port_hex = format!("{:04X}", source.port());
    let ip_v6_bytes: [u8; 16] = match source.ip() {
        IpAddr::V4(v4) => v4.to_ipv6_mapped().octets(),
        IpAddr::V6(v6) => v6.octets(),
    };
    let v6_target = format!("{}:{port_hex}", format_proc_ip(&ip_v6_bytes));
    if let Some(uid) = scan_proc_net(&format!("/proc/net/{proto_name}6"), &v6_target) {
        return uid;
    }
    if let IpAddr::V4(v4) = source.ip() {
        let v4_target = format!("{}:{port_hex}", format_proc_ip(&v4.octets()));
        if let Some(uid) = scan_proc_net(&format!("/proc/net/{proto_name}"), &v4_target) {
            return uid;
        }
    }
    -1
}

fn format_proc_ip(octets: &[u8]) -> String {
    let mut out = String::with_capacity(octets.len() * 2);
    for chunk in octets.as_chunks::<4>().0 {
        let word = u32::from_be_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
        for b in word.to_ne_bytes() {
            use std::fmt::Write;
            let _ = write!(&mut out, "{b:02X}");
        }
    }
    out
}

fn scan_proc_net(path: &str, local_addr_hex: &str) -> Option<i32> {
    let content = std::fs::read_to_string(path).ok()?;
    for line in content.lines().skip(1) {
        let mut fields = line.split_whitespace();
        let _sl = fields.next()?;
        let local = fields.next()?;
        if !local.eq_ignore_ascii_case(local_addr_hex) {
            continue;
        }
        // Standard Linux /proc/net/{tcp,udp}: sl local rem st tx:rx tr:tm retrnsmt uid
        if let Some(uid_str) = fields.nth(5) {
            if let Ok(uid) = uid_str.parse::<i32>() {
                return Some(uid);
            }
        }
    }
    None
}
