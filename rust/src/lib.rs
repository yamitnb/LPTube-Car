pub mod auth;
pub mod downloader;
pub mod innertube;
pub mod streamer;
pub mod updater;

use std::net::{IpAddr, Ipv4Addr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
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
use crate::updater::UpdateDownloadTracker;

struct CoreContext {
    runtime: Runtime,
    /// Primary Dual-Stack Happy Eyeballs client: works natively on IPv6-only 4G SIMs (Viettel/VinaPhone/MobiFone)
    /// AND respects Android Bionic `fwmarkd` cellular routing when Wi-Fi Dashcam is connected.
    http_dual: Client,
    /// Secondary IPv4-forced client: automatic fallback if a router has a blackholed IPv6 route.
    http_v4: Client,
    prefer_v4: AtomicBool,
    auth: AuthManager,
    streamer: StreamManager,
    downloader: DownloadTracker,
    update_downloader: UpdateDownloadTracker,
}

impl CoreContext {
    fn primary_http(&self) -> &Client {
        if self.prefer_v4.load(Ordering::Relaxed) {
            &self.http_v4
        } else {
            &self.http_dual
        }
    }

    fn alternate_http(&self) -> (&Client, bool) {
        let was_v4 = self.prefer_v4.load(Ordering::Relaxed);
        if was_v4 {
            (&self.http_dual, false)
        } else {
            (&self.http_v4, true)
        }
    }

    fn mark_preferred_v4(&self, use_v4: bool) {
        self.prefer_v4.store(use_v4, Ordering::Relaxed);
    }
}

static CORE: OnceLock<Result<CoreContext, String>> = OnceLock::new();

#[allow(deprecated)]
fn ensure_crypto_provider() {
    let _ = rustls::crypto::ring::default_provider().install_default();
}

fn build_dual_http_client() -> Result<Client, String> {
    ensure_crypto_provider();
    Client::builder()
        .connect_timeout(Duration::from_secs(6))
        .timeout(Duration::from_secs(20))
        .pool_idle_timeout(Duration::from_secs(60))
        .gzip(true)
        .build()
        .map_err(|e| format!("Lỗi khởi tạo rustls dual-stack client: {e}"))
}

fn build_ipv4_http_client() -> Result<Client, String> {
    ensure_crypto_provider();
    Client::builder()
        .local_address(IpAddr::V4(Ipv4Addr::UNSPECIFIED))
        .connect_timeout(Duration::from_secs(6))
        .timeout(Duration::from_secs(20))
        .pool_idle_timeout(Duration::from_secs(60))
        .gzip(true)
        .build()
        .or_else(|_| build_dual_http_client())
}

fn init_core_internal(storage_path: PathBuf) -> Result<&'static CoreContext, String> {
    let res = CORE.get_or_init(|| {
        ensure_crypto_provider();
        let runtime = Builder::new_multi_thread()
            .worker_threads(3)
            .thread_name("lptube-rust")
            .enable_all()
            .build()
            .map_err(|e| format!("Không thể khởi chạy Tokio runtime: {e}"))?;

        let http_dual = build_dual_http_client()?;
        let http_v4 = build_ipv4_http_client()?;

        Ok(CoreContext {
            runtime,
            http_dual,
            http_v4,
            prefer_v4: AtomicBool::new(false),
            auth: AuthManager::new(storage_path),
            streamer: StreamManager::new(),
            downloader: DownloadTracker::new(),
            update_downloader: UpdateDownloadTracker::new(),
        })
    });
    res.as_ref().map_err(|e| e.clone())
}

fn core() -> Result<&'static CoreContext, String> {
    match CORE.get() {
        Some(Ok(ctx)) => Ok(ctx),
        Some(Err(e)) => Err(e.clone()),
        None => Err("LPTube Rust Core chưa được khởi tạo (jniInit)".to_string()),
    }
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
    let resp = match init_core_internal(dir) {
        Ok(ctx) => json_ok(ctx.auth.get_status()),
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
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
        Ok(ctx) => ctx.runtime.block_on(async {
            match ctx.auth.start_device_flow(ctx.primary_http()).await {
                Ok(payload) => json_ok(payload),
                Err(_) => {
                    let (alt, is_v4) = ctx.alternate_http();
                    match ctx.auth.start_device_flow(alt).await {
                        Ok(payload) => {
                            ctx.mark_preferred_v4(is_v4);
                            json_ok(payload)
                        }
                        Err(e) => json_err(e),
                    }
                }
            }
        }),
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
            .block_on(ctx.auth.poll_device_token(ctx.primary_http(), &code))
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
            let http = ctx.primary_http();
            let tok = ctx.auth.valid_access_token(http).await;
            match innertube::search_youtube(http, tok.as_deref(), &q).await {
                Ok(items) => json_ok(items),
                Err(_) => {
                    let (alt, is_v4) = ctx.alternate_http();
                    match innertube::search_youtube(alt, tok.as_deref(), &q).await {
                        Ok(items) => {
                            ctx.mark_preferred_v4(is_v4);
                            json_ok(items)
                        }
                        Err(e) => json_err(e),
                    }
                }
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
            let http = ctx.primary_http();
            let tok = ctx.auth.valid_access_token(http).await;
            match innertube::fetch_feed(http, tok.as_deref(), &kind).await {
                Ok(items) => json_ok(items),
                Err(_) => {
                    let (alt, is_v4) = ctx.alternate_http();
                    match innertube::fetch_feed(alt, tok.as_deref(), &kind).await {
                        Ok(items) => {
                            ctx.mark_preferred_v4(is_v4);
                            json_ok(items)
                        }
                        Err(e) => json_err(e),
                    }
                }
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
    let max_h = if max_height <= 0 { 360 } else { max_height as u32 };

    let resp = match core() {
        Ok(ctx) => ctx.runtime.block_on(async {
            let http = ctx.primary_http();
            let tok = ctx.auth.valid_access_token(http).await;
            match innertube::resolve_playback_stream(http, tok.as_deref(), &vid, is_audio, max_h)
                .await
            {
                Ok(stream) => json_ok(stream),
                Err(_) => {
                    let (alt, is_v4) = ctx.alternate_http();
                    match innertube::resolve_playback_stream(
                        alt,
                        tok.as_deref(),
                        &vid,
                        is_audio,
                        max_h,
                    )
                    .await
                    {
                        Ok(stream) => {
                            ctx.mark_preferred_v4(is_v4);
                            json_ok(stream)
                        }
                        Err(e) => json_err(e),
                    }
                }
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
        Ok(ctx) => ctx.runtime.block_on(async {
            match ctx
                .streamer
                .open(ctx.primary_http(), u.clone(), ua.clone(), start, requested_length)
                .await
            {
                Ok((handle, length)) => json_ok(json!({
                    "handle": handle,
                    "length": length
                })),
                Err(_) => {
                    let (alt, is_v4) = ctx.alternate_http();
                    match ctx
                        .streamer
                        .open(alt, u, ua, start, requested_length)
                        .await
                    {
                        Ok((handle, length)) => {
                            ctx.mark_preferred_v4(is_v4);
                            json_ok(json!({
                                "handle": handle,
                                "length": length
                            }))
                        }
                        Err(e) => json_err(e),
                    }
                }
            }
        }),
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

    match ctx
        .runtime
        .block_on(ctx.streamer.read(ctx.primary_http(), handle, dst))
    {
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
            let http = ctx.primary_http();
            let tok = ctx.auth.valid_access_token(http).await;
            match innertube::resolve_download_stream(http, tok.as_deref(), &vid, is_audio, max_h)
                .await
            {
                Ok(stream) => json_ok(stream),
                Err(_) => {
                    let (alt, is_v4) = ctx.alternate_http();
                    match innertube::resolve_download_stream(
                        alt,
                        tok.as_deref(),
                        &vid,
                        is_audio,
                        max_h,
                    )
                    .await
                    {
                        Ok(stream) => {
                            ctx.mark_preferred_v4(is_v4);
                            json_ok(stream)
                        }
                        Err(e) => json_err(e),
                    }
                }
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
                    .download_to_file(ctx.primary_http(), &u, &ua, &dst, false),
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

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniCheckAppUpdate(
    mut env: JNIEnv,
    _class: JClass,
    repo_slug: JString,
) -> jstring {
    let repo = jstr_to_rust(&mut env, repo_slug);
    let resp = match core() {
        Ok(ctx) => ctx.runtime.block_on(async {
            match updater::fetch_latest_release(ctx.primary_http(), &repo).await {
                Ok(info) => json_ok(info),
                Err(_) => {
                    let (alt, is_v4) = ctx.alternate_http();
                    match updater::fetch_latest_release(alt, &repo).await {
                        Ok(info) => {
                            ctx.mark_preferred_v4(is_v4);
                            json_ok(info)
                        }
                        Err(e) => json_err(e),
                    }
                }
            }
        }),
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniDownloadAppUpdate(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    dest_path: JString,
) -> jstring {
    let u = jstr_to_rust(&mut env, url);
    let dst = PathBuf::from(jstr_to_rust(&mut env, dest_path));
    let resp = match core() {
        Ok(ctx) => match ctx.runtime.block_on(updater::download_apk_to_file(
            &u,
            &dst,
            &ctx.update_downloader,
        )) {
            Ok(bytes_written) => json_ok(json!({ "bytes": bytes_written })),
            Err(e) => json_err(e),
        },
        Err(e) => json_err(e),
    };
    rust_to_jstr(&mut env, &resp)
}

#[no_mangle]
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniGetUpdateProgress(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let resp = match core() {
        Ok(ctx) => {
            let (downloaded, total, percent) = ctx.update_downloader.progress();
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
pub extern "system" fn Java_com_lptube_car_rust_RustBridge_jniCancelAppUpdate(
    _env: JNIEnv,
    _class: JClass,
) {
    if let Ok(ctx) = core() {
        ctx.update_downloader.cancel();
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
            let resp = ctx.primary_http().get(&u).send().await.ok()?;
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
        let _dual = build_dual_http_client().unwrap();
        let _v4 = build_ipv4_http_client().unwrap();
    }

    #[tokio::test]
    #[ignore]
    async fn test_live_youtube_e2e() {
        let http = build_dual_http_client().unwrap();
        let streamer = StreamManager::new();

        println!("--- 1. Testing Home Feed ---");
        let home = innertube::fetch_feed(&http, None, "home").await.expect("home feed failed");
        assert!(!home.is_empty(), "Home feed returned 0 items");

        println!("--- 2. Testing V-Pop Official Music Video Search ---");
        let vpop = innertube::search_youtube(&http, None, "Sơn Tùng M-TP official mv")
            .await
            .expect("search failed");
        assert!(!vpop.is_empty(), "V-Pop search returned 0 items");

        let mut test_videos = Vec::new();
        if let Some(first_vpop) = vpop.iter().find(|x| x.item_type == "video" && !x.is_live) {
            test_videos.push(("VPOP_MV", first_vpop.id.clone(), first_vpop.title.clone()));
        }
        if let Some(first_home) = home.iter().find(|x| x.item_type == "video" && !x.is_live) {
            test_videos.push(("HOME_MIX", first_home.id.clone(), first_home.title.clone()));
        }

        for (tag, vid, title) in &test_videos {
            println!("--- 3. Testing Full Multi-MB (>3.5MB / EOF) Stream & Seek for [{tag}] {vid} ({title}) ---");
            let audio_stream = innertube::resolve_playback_stream(&http, None, vid, true, 360)
                .await
                .unwrap_or_else(|e| panic!("Audio resolve failed for {vid}: {e}"));
            let (handle, rem) = streamer
                .open(&http, audio_stream.primary_url.clone(), audio_stream.user_agent.clone(), 0, -1)
                .await
                .unwrap_or_else(|e| panic!("Audio stream open failed for {vid}: {e}"));
            assert!(rem > 1_500_000, "Expected song > 1.5 MB, got {rem}");

            // Stream up to 5 MB (10 chunks — well past the old 1,048,576 byte 403 wall!) or full EOF
            let target_audio_bytes = (rem as usize).min(5 * 1024 * 1024);
            let mut total_read = 0usize;
            let mut buf = vec![0u8; 32 * 1024];
            while total_read < target_audio_bytes {
                let n = streamer
                    .read(&http, handle, &mut buf)
                    .await
                    .unwrap_or_else(|e| panic!("Audio chunk read failed at {total_read} for {vid}: {e}"));
                if n == 0 {
                    break;
                }
                total_read += n;
            }
            streamer.close(handle);
            println!("  [Audio] cleanly streamed {total_read} / {rem} bytes (target={target_audio_bytes})!");
            assert_eq!(total_read, target_audio_bytes);

            // Test mid-track seeking at offset 1.5 MB
            let seek_offset = 1_500_000u64;
            if (rem as u64) > seek_offset + 600_000 {
                let (s_handle, _) = streamer
                    .open(&http, audio_stream.primary_url.clone(), audio_stream.user_agent.clone(), seek_offset, -1)
                    .await
                    .expect("Audio mid-track seek open failed");
                let mut seek_read = 0usize;
                while seek_read < 600 * 1024 {
                    let n = streamer.read(&http, s_handle, &mut buf).await.expect("Audio seek read failed");
                    if n == 0 { break; }
                    seek_read += n;
                }
                streamer.close(s_handle);
                println!("  [Audio Seek @1.5MB] cleanly streamed {seek_read} bytes!");
                assert!(seek_read >= 600 * 1024);
            }

            // Test 360p H.264 Video Mode well past 2.5 MB (5 chunks!)
            let video_stream = innertube::resolve_playback_stream(&http, None, vid, false, 360)
                .await
                .unwrap_or_else(|e| panic!("360p Video resolve failed for {vid}: {e}"));
            let (v_handle, v_rem) = streamer
                .open(&http, video_stream.primary_url.clone(), video_stream.user_agent.clone(), 0, -1)
                .await
                .unwrap_or_else(|e| panic!("360p stream open failed for {vid}: {e}"));
            let target_video_bytes = (v_rem as usize).min(2_621_440);
            let mut v_read = 0usize;
            while v_read < target_video_bytes {
                let n = streamer
                    .read(&http, v_handle, &mut buf)
                    .await
                    .unwrap_or_else(|e| panic!("360p video chunk read failed at {v_read} for {vid}: {e}"));
                if n == 0 { break; }
                v_read += n;
            }
            streamer.close(v_handle);
            println!("  [360p H.264 Video] cleanly streamed {v_read} / {v_rem} bytes!");
            assert_eq!(v_read, target_video_bytes);
        }
    }
}
