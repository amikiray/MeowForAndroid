//! Logging bridge: forwards `tracing` events to Android logcat and to active
//! `LogcatInterface` subscribers as ClashForAndroid-compatible JSON payloads.

use parking_lot::RwLock;
use serde::Serialize;
use std::fmt;
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::{Once, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::sync::broadcast;
use tracing::field::{Field, Visit};
use tracing::{Event, Level, Subscriber};
use tracing_subscriber::layer::{Context, Layer};
use tracing_subscriber::prelude::*;

#[cfg(target_os = "android")]
const LOG_TAG: &str = "MeowCore";

/// Matches `LogMessage.Level` in Kotlin (`debug` | `info` | `warning` | `error` | `silent`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
#[repr(u8)]
pub enum LogLevel {
    Debug = 0,
    Info = 1,
    Warning = 2,
    Error = 3,
    Silent = 4,
}

impl LogLevel {
    pub fn from_config_str(s: &str) -> Self {
        match s.to_ascii_lowercase().as_str() {
            "debug" => Self::Debug,
            "info" => Self::Info,
            "warning" | "warn" => Self::Warning,
            "error" => Self::Error,
            "silent" => Self::Silent,
            _ => Self::Info,
        }
    }

    pub fn from_tracing(level: &Level) -> Self {
        match *level {
            Level::ERROR => Self::Error,
            Level::WARN => Self::Warning,
            Level::INFO => Self::Info,
            Level::DEBUG | Level::TRACE => Self::Debug,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Debug => "debug",
            Self::Info => "info",
            Self::Warning => "warning",
            Self::Error => "error",
            Self::Silent => "silent",
        }
    }

    fn from_u8(v: u8) -> Self {
        match v {
            0 => Self::Debug,
            1 => Self::Info,
            2 => Self::Warning,
            3 => Self::Error,
            _ => Self::Silent,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct LogEvent {
    pub level: &'static str,
    pub message: String,
    pub time: i64,
}

static MIN_LEVEL: AtomicU8 = AtomicU8::new(LogLevel::Info as u8);
static LOG_TX: OnceLock<broadcast::Sender<LogEvent>> = OnceLock::new();
static LEVEL_NAME: RwLock<&'static str> = RwLock::new("info");

pub fn set_log_level(level: LogLevel) {
    MIN_LEVEL.store(level as u8, Ordering::Relaxed);
    *LEVEL_NAME.write() = level.as_str();
}

pub fn current_log_level() -> LogLevel {
    LogLevel::from_u8(MIN_LEVEL.load(Ordering::Relaxed))
}

pub fn current_log_level_str() -> &'static str {
    *LEVEL_NAME.read()
}

pub fn subscribe() -> broadcast::Receiver<LogEvent> {
    sender().subscribe()
}

fn sender() -> &'static broadcast::Sender<LogEvent> {
    LOG_TX.get_or_init(|| {
        let (tx, _rx) = broadcast::channel(256);
        tx
    })
}

pub fn emit_app_log(level: LogLevel, message: impl Into<String>) {
    let min = current_log_level();
    if min == LogLevel::Silent || level < min {
        return;
    }
    emit_app_log_unfiltered(level, message);
}

pub fn emit_app_log_unfiltered(level: LogLevel, message: impl Into<String>) {
    let msg = message.into();
    android_log(level, &msg);
    let event = LogEvent {
        level: level.as_str(),
        message: msg,
        time: now_millis(),
    };
    let _ = sender().send(event);
}

pub fn init_logging() {
    static INIT: Once = Once::new();
    INIT.call_once(|| {
        let _ = tracing_subscriber::registry().with(BridgeLogLayer).try_init();
    });
}

fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(target_os = "android")]
fn android_log(level: LogLevel, msg: &str) {
    use std::ffi::CString;

    // Android log priorities from <android/log.h>
    const ANDROID_LOG_DEBUG: libc::c_int = 3;
    const ANDROID_LOG_INFO: libc::c_int = 4;
    const ANDROID_LOG_WARN: libc::c_int = 5;
    const ANDROID_LOG_ERROR: libc::c_int = 6;

    extern "C" {
        fn __android_log_write(
            prio: libc::c_int,
            tag: *const libc::c_char,
            text: *const libc::c_char,
        ) -> libc::c_int;
    }

    let prio = match level {
        LogLevel::Debug => ANDROID_LOG_DEBUG,
        LogLevel::Info => ANDROID_LOG_INFO,
        LogLevel::Warning => ANDROID_LOG_WARN,
        LogLevel::Error => ANDROID_LOG_ERROR,
        LogLevel::Silent => return,
    };

    let Ok(tag) = CString::new(LOG_TAG) else {
        return;
    };
    let sanitized = msg.replace('\0', " ");
    if let Ok(text) = CString::new(sanitized) {
        unsafe {
            __android_log_write(prio, tag.as_ptr(), text.as_ptr());
        }
    }
}

#[cfg(not(target_os = "android"))]
fn android_log(_level: LogLevel, _msg: &str) {}

struct MessageVisitor {
    message: Option<String>,
    fields: Vec<String>,
}

impl MessageVisitor {
    fn new() -> Self {
        Self {
            message: None,
            fields: Vec::new(),
        }
    }

    fn finish(self) -> String {
        match (self.message, self.fields.is_empty()) {
            (Some(msg), true) => msg,
            (Some(msg), false) => format!("{msg} ({})", self.fields.join(", ")),
            (None, false) => self.fields.join(", "),
            (None, true) => String::new(),
        }
    }
}

impl Visit for MessageVisitor {
    fn record_debug(&mut self, field: &Field, value: &dyn fmt::Debug) {
        if field.name() == "message" {
            self.message = Some(format!("{value:?}"));
        } else {
            self.fields.push(format!("{}={value:?}", field.name()));
        }
    }

    fn record_str(&mut self, field: &Field, value: &str) {
        if field.name() == "message" {
            self.message = Some(value.to_string());
        } else {
            self.fields.push(format!("{}={value}", field.name()));
        }
    }
}

struct BridgeLogLayer;

impl<S: Subscriber> Layer<S> for BridgeLogLayer {
    fn enabled(&self, metadata: &tracing::Metadata<'_>, _ctx: Context<'_, S>) -> bool {
        let min = current_log_level();
        min != LogLevel::Silent && LogLevel::from_tracing(metadata.level()) >= min
    }

    fn on_event(&self, event: &Event<'_>, _ctx: Context<'_, S>) {
        let min = current_log_level();
        let severity = LogLevel::from_tracing(event.metadata().level());
        if min == LogLevel::Silent || severity < min {
            return;
        }

        let mut visitor = MessageVisitor::new();
        event.record(&mut visitor);
        let payload = visitor.finish();
        if payload.is_empty() {
            return;
        }

        android_log(severity, &payload);
        let _ = sender().send(LogEvent {
            level: severity.as_str(),
            message: payload,
            time: now_millis(),
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn emit_app_log_respects_min_level_and_silent() {
        let prev = current_log_level();
        let mut rx = subscribe();

        set_log_level(LogLevel::Warning);
        emit_app_log(LogLevel::Info, "[APP] filtered info");
        assert!(rx.try_recv().is_err());

        emit_app_log(LogLevel::Warning, "[APP] visible warning");
        let ev = rx.try_recv().expect("warning should pass");
        assert_eq!(ev.level, "warning");

        set_log_level(LogLevel::Silent);
        emit_app_log(LogLevel::Error, "[APP] filtered under silent");
        assert!(rx.try_recv().is_err());

        set_log_level(prev);
    }
}
