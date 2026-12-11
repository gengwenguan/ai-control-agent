use std::ffi::CStr;
use std::fmt;

use tracing::field::{Field, Visit};
use tracing::{Event, Level, Subscriber};
use tracing_subscriber::filter::filter_fn;
use tracing_subscriber::layer::{Context, Layer, SubscriberExt};

/// The pinned SDK exposes these milestones through tracing. Keep it scoped to
/// the UDP worker, and write only our fixed labels, never SDK fields or spans.
pub fn attach() -> tracing::subscriber::DefaultGuard {
    let layer = HandshakeLog.with_filter(filter_fn(|meta| {
        meta.is_event()
            && *meta.level() == Level::DEBUG
            && matches!(
                meta.target(),
                "moq_tokio::server"
                    | "moq_tokio::quic::backend"
                    | "moq_tokio::quic::web::connect"
                    | "moq_tokio::quic::web::settings"
            )
    }));
    tracing::subscriber::set_default(tracing_subscriber::registry().with(layer))
}

pub fn record(stage: &CStr) {
    // Both strings are NUL-terminated and valid for this call.
    unsafe {
        android_log_sys::__android_log_write(
            android_log_sys::LogPriority::INFO as _,
            c"MoQHandshake".as_ptr(),
            stage.as_ptr(),
        );
    }
}

struct HandshakeLog;

impl<S: Subscriber> Layer<S> for HandshakeLog {
    fn on_event(&self, event: &Event<'_>, _: Context<'_, S>) {
        let target = event.metadata().target();
        let mut fields = Fields::default();
        event.record(&mut fields);
        let stage = match (target, fields.message.as_str()) {
            ("moq_tokio::quic::backend", "accepting") => c"quic_tls_negotiated",
            ("moq_tokio::quic::backend", "accepted") => c"quic_ready",
            ("moq_tokio::quic::web::settings", "received SETTINGS frame") => {
                c"http3_settings_received"
            }
            ("moq_tokio::quic::web::connect", "received CONNECT request") => {
                c"http3_connect_received"
            }
            ("moq_tokio::quic::web::connect", "sending CONNECT response") => {
                c"http3_connect_responding"
            }
            ("moq_tokio::server", "failed to accept session") => fields.error_stage,
            _ => return,
        };
        record(stage);
    }
}

struct Fields {
    message: String,
    error_stage: &'static CStr,
}

impl Default for Fields {
    fn default() -> Self {
        Self {
            message: String::new(),
            error_stage: c"transport_or_setup_failed",
        }
    }
}

impl Visit for Fields {
    fn record_debug(&mut self, field: &Field, value: &dyn fmt::Debug) {
        match field.name() {
            "message" => self.message = format!("{value:?}"),
            "err" => {
                let error = format!("{value:?}");
                self.error_stage = match error.as_str() {
                    err if err.contains("timed out") => c"transport_accept_timeout",
                    err if err.contains("certificate") => c"tls_certificate_error",
                    err if err.contains("ALPN") => c"tls_alpn_error",
                    err if err.contains("aborted by peer") => c"quic_aborted_by_peer",
                    err if err.starts_with("failed to establish QUIC connection") => {
                        c"quic_establish_failed"
                    }
                    err if err.starts_with("failed to receive WebTransport request") => {
                        c"http3_connect_failed"
                    }
                    _ => c"transport_or_setup_failed",
                };
            }
            _ => {}
        }
    }
}
