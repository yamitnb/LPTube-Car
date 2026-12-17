pub mod auth;
pub mod downloader;
pub mod innertube;
pub mod streamer;

use std::net::{IpAddr, Ipv4Addr};
use std::path::PathBuf;
use std::sync::OnceLock;
use std::time::Duration;

use jni::objects::{JByteArray, JClass, JObject, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;
use reqwest::Client;
use serde_json::json;
use tokio::runtime::{Builder, Runtime};

use crate::auth::AuthManager;
use crate::downloader::DownloadTracker;
use crate::streamer::StreamManager;

struct CoreContext {
    runtime: Runtime,
    http: Client,
    auth: AuthManager,
    streamer: StreamManager,
    downloader: DownloadTracker,
}

static CORE: OnceLock<CoreContext> = OnceLock::new();

#[allow(deprecated)]
fn ensure_crypto_provider() {
    let _ = rustls::crypto::ring::default_provider().install_default();
}

fn build_http_client() -> Client {
    ensure_crypto_provider();
    // Bind 0.0.0.0 (IPv4) first to avoid 25-second hangs on broken IPv6 APNs common on Car 4G SIM modems!
    Client::builder()
        .local_address(IpAddr::V4(Ipv4Addr::UNSPECIFIED))
        .connect_timeout(Duration::from_secs(8))
        .timeout(Duration::from_secs(20))
        .pool_idle_timeout(Duration::from_secs(60))
        .gzip(true)
        .build()
        .or_else(|_| {
            Client::builder()
                .connect_timeout(Duration::from_secs(8))
                .timeout(Duration::from_secs(20))
                .gzip(true)
                .build()
        })
        .expect("Failed to initialize rustls reqwest client")
}

fn init_core_internal(storage_path: PathBuf) -> &'static CoreContext {
    CORE.get_or_init(|| {
        ensure_crypto_provider();
        let runtime = Builder::new_multi_thread()
            .worker_threads(3)
            .thread_name("lptube-rust")
            .enable_all()
            .build()
            .expect("Failed to start Tokio runtime");

        CoreContext {
            runtime,
            http: build_http_client(),
            auth: AuthManager::new(storage_path),
            streamer: StreamManager::new(),
            downloader: DownloadTracker::new(),
        }
    })
}

fn core() -> Result<&'static CoreContext, String> {
    CORE.get()
        .ok_or_else(|| "LPTube Rust Core chưa được khởi tạo (jniInit)".to_string())
}

fn jstr_to_rust(env: &mut JNIEnv, s: JString) -> String {
    env.get_string(&s)
        .map(|js| js.into())
        .unwrap_or_default()
}

fn rust_to_jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn json_ok<T: serde::Serialize>(data: T) -> String {
    json!({
        "ok": true,
        "data": data
    })
    .to_string()
}

fn json_err(msg: impl AsRef<str>) -> String {
    json!({
        "ok": false,
        "error": msg.as_ref()
    })
    .to_string()
}

// ============================================================================
// JNI Exports for com.lptube.car.rust.RustBridge
// ============================================================================

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniInit(
    mut env: JNIEnv,
    _class: JClass,
    storage_dir: JString,
) -> jstring {
    let dir = PathBuf::from(jstr_to_rust(&mut env, storage_dir));
    let ctx = init_core_internal(dir);
    let status = ctx.auth.get_status();
    rust_to_jstr(&mut env, &json_ok(status))
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniGetAuthStatus(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let resp = match core() {
        Ok(ctx) => json_ok(ctx.auth.get_status()),
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniSetCustomOAuth(
    mut env: JNIEnv,
    _class: JClass,
    client_id: JString,
    client_secret: JString,
) -> jstring {
    let cid = jstr_to_rust(&mut env, client_id);
    let csec = jstr_to_rust(&mut env, client_secret);
    let resp = match core() {
        Ok(ctx) => {
            ctx.auth.set_custom_credentials(cid, csec);
            json_ok(true)
        }
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniStartGoogleLogin(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let resp = match core() {
        Ok(ctx) => match ctx.runtime.block_on(ctx.auth.start_device_flow(&ctx.http)) {
            Ok(payload) => json_ok(payload),
            Err(e) => json_err(e),
        },
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniPollGoogleLogin(
    mut env: JNIEnv,
    _class: JClass,
    device_code: JString,
) -> jstring {
    let code = jstr_to_rust(&mut env, device_code);
    let resp = match core() {
        Ok(ctx) => match ctx
            .runtime
            .block_on(ctx.auth.poll_device_token(&ctx.http, &code))
        {
            Ok(status) => json_ok(status),
            Err(e) => json_err(e),
        },
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniLogoutGoogle(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let resp = match core() {
        Ok(ctx) => json_ok(ctx.auth.logout()),
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniSearchYouTube(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
) -> jstring {
    let q = jstr_to_rust(&mut env, query);
    let resp = match core() {
        Ok(ctx) => ctx.runtime.block_on(async {
            let tok = ctx.auth.valid_access_token(&ctx.http).await;
            match innertube::search_youtube(&ctx.http, tok.as_deref(), &q).await {
                Ok(items) => json_ok(items),
                Err(e) => json_err(e),
            }
        }),
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniFetchYouTubeFeed(
    mut env: JNIEnv,
    _class: JClass,
    feed_kind: JString,
) -> jstring {
    let kind = jstr_to_rust(&mut env, feed_kind);
    let resp = match core() {
        Ok(ctx) => ctx.runtime.block_on(async {
            let tok = ctx.auth.valid_access_token(&ctx.http).await;
            match innertube::fetch_feed(&ctx.http, tok.as_deref(), &kind).await {
                Ok(items) => json_ok(items),
                Err(e) => json_err(e),
            }
        }),
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniResolveStream(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
    audio_only: jboolean,
    max_height: jint,
) -> jstring {
    let vid = jstr_to_rust(&mut env, video_id);
    let is_audio = audio_only == JNI_TRUE;
    let max_h = if max_height <= 0 { 720 } else { max_height as u32 };

    let resp = match core() {
        Ok(ctx) => ctx.runtime.block_on(async {
            let tok = ctx.auth.valid_access_token(&ctx.http).await;
            match innertube::resolve_playback_stream(&ctx.http, tok.as_deref(), &vid, is_audio, max_h)
                .await
            {
                Ok(stream) => json_ok(stream),
                Err(e) => json_err(e),
            }
        }),
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

/// Opens a chunked HTTP Range stream and returns JSON `{"ok": true, "data": {"handle": 1, "length": 12345}}`
#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniStreamOpen(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    user_agent: JString,
    start_offset: jlong,
    requested_length: jlong,
) -> jstring {
    let u = jstr_to_rust(&mut env, url);
    let ua = jstr_to_rust(&mut env, user_agent);
    let start = start_offset.max(0) as u64;

    let resp = match core() {
        Ok(ctx) => match ctx
            .runtime
            .block_on(ctx.streamer.open(&ctx.http, u, ua, start, requested_length))
        {
            Ok((handle, length)) => json_ok(json!({
                "handle": handle,
                "length": length
            })),
            Err(e) => json_err(e),
        },
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

/// Zero-copy read into a Java `DirectByteBuffer` for ExoPlayer's `RustHttpDataSource`.
/// Returns bytes read (`> 0`), `-1` on EOF (Media3 `C.RESULT_END_OF_INPUT`), or `-2` on error.
#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniStreamReadDirect(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    direct_buf: JObject,
    offset: jint,
    length: jint,
) -> jint {
    if length <= 0 {
        return 0;
    }
    let ctx = match core() {
        Ok(c) => c,
        Err(_) => return -2,
    };

    let ptr = match env.get_direct_buffer_address((&direct_buf).into()) {
        Ok(p) => p,
        Err(_) => return -2,
    };
    let cap = match env.get_direct_buffer_capacity((&direct_buf).into()) {
        Ok(c) => c,
        Err(_) => return -2,
    };

    let off = offset.max(0) as usize;
    let len = length as usize;
    if off.saturating_add(len) > cap {
        return -2;
    }

    // SAFETY: `ptr` points to a valid Java DirectByteBuffer of capacity `cap`,
    // and `off + len <= cap` is verified above while ExoPlayer's loader thread owns the buffer.
    let dst = unsafe { std::slice::from_raw_parts_mut(ptr.add(off), len) };

    match ctx.runtime.block_on(ctx.streamer.read(&ctx.http, handle, dst)) {
        Ok(0) => -1, // Media3 C.RESULT_END_OF_INPUT
        Ok(n) => n as jint,
        Err(_) => -2,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniStreamClose(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Ok(ctx) = core() {
        ctx.streamer.close(handle);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniResolveDownloadStream(
    mut env: JNIEnv,
    _class: JClass,
    video_id: JString,
    audio_only: jboolean,
    max_height: jint,
) -> jstring {
    let vid = jstr_to_rust(&mut env, video_id);
    let is_audio = audio_only == JNI_TRUE;
    let max_h = if max_height <= 0 { 720 } else { max_height as u32 };

    let resp = match core() {
        Ok(ctx) => ctx.runtime.block_on(async {
            let tok = ctx.auth.valid_access_token(&ctx.http).await;
            match innertube::resolve_download_stream(
                &ctx.http,
                tok.as_deref(),
                &vid,
                is_audio,
                max_h,
            )
            .await
            {
                Ok(stream) => json_ok(stream),
                Err(e) => json_err(e),
            }
        }),
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniDownloadToFile(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    user_agent: JString,
    dest_path: JString,
    reset_progress: jboolean,
) -> jstring {
    let u = jstr_to_rust(&mut env, url);
    let ua = jstr_to_rust(&mut env, user_agent);
    let dst = PathBuf::from(jstr_to_rust(&mut env, dest_path));
    let reset = reset_progress == JNI_TRUE;

    let resp = match core() {
        Ok(ctx) => {
            if reset {
                ctx.downloader.reset();
            }
            match ctx.runtime.block_on(
                ctx.downloader
                    .download_to_file(&ctx.http, &u, &ua, &dst, false),
            ) {
                Ok(bytes_written) => json_ok(json!({ "bytes": bytes_written })),
                Err(e) => json_err(e),
            }
        }
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniGetDownloadProgress(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let resp = match core() {
        Ok(ctx) => {
            let (downloaded, total, percent) = ctx.downloader.progress();
            json_ok(json!({
                "downloadedBytes": downloaded,
                "totalBytes": total,
                "percent": percent
            }))
        }
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniCancelDownload(
    _env: JNIEnv,
    _class: JClass,
) {
    if let Ok(ctx) = core() {
        ctx.downloader.cancel();
    }
}

/// Fetches small binary assets (such as 320x180 `mqdefault.jpg` thumbnails) over `rustls`
/// so Android 6.0 devices with expired system Root CAs still render every YouTube cover cleanly.
#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniFetchBytes<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    url: JString<'local>,
) -> JByteArray<'local> {
    let u = jstr_to_rust(&mut env, url);
    let bytes_opt = core().ok().and_then(|ctx| {
        ctx.runtime.block_on(async {
            let resp = ctx.http.get(&u).send().await.ok()?;
            if !resp.status().is_success() {
                return None;
            }
            resp.bytes().await.ok()
        })
    });

    match bytes_opt {
        Some(b) if b.len() <= 2 * 1024 * 1024 => env
            .byte_array_from_slice(&b)
            .unwrap_or_else(|_| JByteArray::default()),
        _ => JByteArray::default(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::encode_qr_matrix;
    use crate::innertube::parse_duration_str;
    use crate::streamer::parse_content_range_total;

    #[test]
    fn test_qr_code_generation() {
        let (size, bits) =
            encode_qr_matrix("https://www.google.com/device?user_code=LPTC-8492").unwrap();
        assert!(size >= 21);
        assert_eq!(bits.len(), size * size);
        assert!(bits.contains('1') && bits.contains('0'));
    }

    #[test]
    fn test_duration_parsing() {
        assert_eq!(parse_duration_str("04:20"), 260);
        assert_eq!(parse_duration_str("1:05:30"), 3930);
        assert_eq!(parse_duration_str("LIVE"), 0);
    }

    #[test]
    fn test_content_range_parsing() {
        assert_eq!(
            parse_content_range_total("bytes 0-524287/15928374"),
            Some(15928374)
        );
        assert_eq!(parse_content_range_total("bytes 0-100/*"), None);
    }

    #[test]
    fn test_rustls_client_initialization() {
        let _client = build_http_client();
    }
}
