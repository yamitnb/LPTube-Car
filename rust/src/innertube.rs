use std::sync::RwLock;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use reqwest::{header, Client};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::auth::{extract_yt_text, TV_USER_AGENT};

static CACHED_VISITOR_DATA: RwLock<Option<(String, u64)>> = RwLock::new(None);

/// Fetches and caches a fresh YouTube `visitorData` session token for 30 minutes so
/// `ANDROID` and `IOS` streams stay valid from 0 bytes all the way to EOF without 1 MB throttling.
async fn get_or_fetch_visitor_data(http: &Client) -> Option<String> {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);

    if let Ok(guard) = CACHED_VISITOR_DATA.read() {
        if let Some((ref tok, exp)) = *guard {
            if now < exp && !tok.is_empty() {
                return Some(tok.clone());
            }
        }
    }

    let body = json!({
        "context": {
            "client": {
                "clientName": "WEB",
                "clientVersion": "2.20250120.01.00",
                "hl": "vi",
                "gl": "VN"
            }
        }
    });

    let resp = http
        .post("https://www.youtube.com/youtubei/v1/guide?prettyPrint=false")
        .header(header::USER_AGENT, WEB_DESKTOP_UA)
        .header(header::COOKIE, "SOCS=CAISAiAD")
        .timeout(Duration::from_millis(2500))
        .json(&body)
        .send()
        .await
        .ok()?;

    let val: Value = resp.json().await.ok()?;
    let vd = val
        .pointer("/responseContext/visitorData")
        .and_then(|x| x.as_str())?
        .trim()
        .to_string();

    if vd.is_empty() {
        return None;
    }

    if let Ok(mut guard) = CACHED_VISITOR_DATA.write() {
        *guard = Some((vd.clone(), now + 1800));
    }
    Some(vd)
}

const WEB_DESKTOP_UA: &str =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
const IOS_UA: &str =
    "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";
const ANDROID_UA: &str =
    "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip";
const ANDROID_VR_UA: &str =
    "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct YtMediaItem {
    pub id: String,
    /// "video" or "playlist"
    pub item_type: String,
    pub title: String,
    pub subtitle: String,
    pub duration_text: String,
    pub duration_sec: u64,
    pub thumbnail_url: String,
    pub is_live: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ResolvedStreamPayload {
    pub video_id: String,
    pub title: String,
    pub author: String,
    pub duration_sec: u64,
    pub primary_url: String,
    pub secondary_audio_url: Option<String>,
    pub mime_type: String,
    pub user_agent: String,
    pub quality_label: String,
    pub is_hls: bool,
    pub is_audio_only: bool,
}

#[derive(Debug, Clone)]
struct CandidateFormat {
    url: String,
    mime_base: String,
    codecs: String,
    bitrate: u64,
    short_edge: u32,
    has_video: bool,
    has_audio: bool,
}

pub async fn search_youtube(
    http: &Client,
    bearer_token: Option<&str>,
    query: &str,
) -> Result<Vec<YtMediaItem>, String> {
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return fetch_feed(http, bearer_token, "home").await;
    }
    execute_search_query(http, bearer_token, trimmed).await
}

async fn execute_search_query(
    http: &Client,
    bearer_token: Option<&str>,
    trimmed: &str,
) -> Result<Vec<YtMediaItem>, String> {
    let body = json!({
        "context": {
            "client": {
                "clientName": "WEB",
                "clientVersion": "2.20250120.01.00",
                "hl": "vi",
                "gl": "VN"
            }
        },
        "query": trimmed
    });

    let mut req = http
        .post("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
        .header(header::USER_AGENT, WEB_DESKTOP_UA)
        .header(header::COOKIE, "SOCS=CAISAiAD")
        .json(&body);

    if let Some(tok) = bearer_token {
        req = req.header(header::AUTHORIZATION, format!("Bearer {tok}"));
    }

    let resp = req
        .send()
        .await
        .map_err(|e| format!("Lỗi mạng khi tìm kiếm YouTube: {e}"))?;

    let val: Value = resp
        .json()
        .await
        .map_err(|e| format!("Lỗi phân tích kết quả tìm kiếm: {e}"))?;

    let mut out = Vec::new();
    collect_media_items(&val, &mut out);
    dedup_items(&mut out);
    Ok(out)
}

pub async fn fetch_feed(
    http: &Client,
    bearer_token: Option<&str>,
    feed_kind: &str,
) -> Result<Vec<YtMediaItem>, String> {
    if let Some(pl_id) = feed_kind.strip_prefix("playlist:") {
        return fetch_playlist_items(http, bearer_token, pl_id).await;
    }

    match feed_kind {
        "home" => {
            if let Some(tok) = bearer_token {
                // Sync personalized YouTube videos from the signed-in Google account:
                // 1) Home recommendations (FEwhat_to_watch)
                // 2) Subscriptions feed (FEsubscriptions)
                // 3) Watch history (FEhistory) / Liked videos (VLLL)
                for browse_id in ["FEwhat_to_watch", "FEsubscriptions", "FEhistory", "VLLL"] {
                    if let Ok(items) = browse_authenticated(http, tok, browse_id).await {
                        if !items.is_empty() {
                            return Ok(items);
                        }
                    }
                }
            }
            // Guest fallback curated car driving feed (only when NOT signed in)
            execute_search_query(
                http,
                bearer_token,
                "tuyển tập nhạc acoustic lofi lái xe đường dài",
            )
            .await
        }
        "subscriptions" => {
            let tok = bearer_token.ok_or_else(|| {
                "Vui lòng đăng nhập Google bằng Mã QR để xem Kênh đăng ký.".to_string()
            })?;
            browse_authenticated(http, tok, "FEsubscriptions").await
        }
        "liked" => {
            let tok = bearer_token.ok_or_else(|| {
                "Vui lòng đăng nhập Google bằng Mã QR để đồng bộ Video đã thích.".to_string()
            })?;
            browse_authenticated(http, tok, "VLLL").await
        }
        "history" => {
            let tok = bearer_token.ok_or_else(|| {
                "Vui lòng đăng nhập Google bằng Mã QR để đồng bộ Lịch sử xem.".to_string()
            })?;
            browse_authenticated(http, tok, "FEhistory").await
        }
        "playlists" => {
            let tok = bearer_token.ok_or_else(|| {
                "Vui lòng đăng nhập Google bằng Mã QR để đồng bộ Playlist cá nhân.".to_string()
            })?;
            let mut items = vec![
                YtMediaItem {
                    id: "LL".to_string(),
                    item_type: "playlist".to_string(),
                    title: "Bài Hát & Video Đã Thích".to_string(),
                    subtitle: "Danh sách tự động đồng bộ từ tài khoản Google".to_string(),
                    duration_text: "PLAYLIST".to_string(),
                    duration_sec: 0,
                    thumbnail_url: String::new(),
                    is_live: false,
                },
                YtMediaItem {
                    id: "HISTORY".to_string(),
                    item_type: "playlist".to_string(),
                    title: "Lịch Sử Xem & Nghe Gần Đây".to_string(),
                    subtitle: "Nghe tiếp các bài vừa mở trên điện thoại".to_string(),
                    duration_text: "LỊCH SỬ".to_string(),
                    duration_sec: 0,
                    thumbnail_url: String::new(),
                    is_live: false,
                },
            ];

            if let Ok(mut lib_items) = browse_authenticated(http, tok, "FElibrary").await {
                items.append(&mut lib_items);
            }
            if items.len() <= 2 {
                if let Ok(mut my_yt) = browse_authenticated(http, tok, "FEmy_youtube").await {
                    items.append(&mut my_yt);
                }
            }
            dedup_items(&mut items);
            Ok(items)
        }
        _ => execute_search_query(http, bearer_token, feed_kind).await,
    }
}

async fn fetch_playlist_items(
    http: &Client,
    bearer_token: Option<&str>,
    playlist_id: &str,
) -> Result<Vec<YtMediaItem>, String> {
    if playlist_id == "HISTORY" {
        if let Some(tok) = bearer_token {
            return browse_authenticated(http, tok, "FEhistory").await;
        }
        return Err("Cần đăng nhập Google để xem lịch sử.".to_string());
    }

    let browse_id = if playlist_id.starts_with("VL") {
        playlist_id.to_string()
    } else {
        format!("VL{playlist_id}")
    };

    if let Some(tok) = bearer_token {
        if let Ok(items) = browse_authenticated(http, tok, &browse_id).await {
            if !items.is_empty() {
                return Ok(items);
            }
        }
    }

    // Fallback to public WEB browse for public playlists
    let body = json!({
        "context": {
            "client": {
                "clientName": "WEB",
                "clientVersion": "2.20250120.01.00",
                "hl": "vi",
                "gl": "VN"
            }
        },
        "browseId": browse_id
    });

    let resp = http
        .post("https://www.youtube.com/youtubei/v1/browse?prettyPrint=false")
        .header(header::USER_AGENT, WEB_DESKTOP_UA)
        .json(&body)
        .send()
        .await
        .map_err(|e| format!("Lỗi tải Playlist: {e}"))?;

    let val: Value = resp
        .json()
        .await
        .map_err(|e| format!("Lỗi đọc dữ liệu Playlist: {e}"))?;

    let mut out = Vec::new();
    collect_media_items(&val, &mut out);
    dedup_items(&mut out);
    Ok(out)
}

/// Authenticated YouTube Browse cascade: tries TVHTML5 (native OAuth TV Device token) first,
/// then automatically cascades to authenticated ANDROID client if TVHTML5 returns empty.
async fn browse_authenticated(
    http: &Client,
    bearer_token: &str,
    browse_id: &str,
) -> Result<Vec<YtMediaItem>, String> {
    let last_err = match browse_tv_authenticated(http, bearer_token, browse_id).await {
        Ok(items) if !items.is_empty() => return Ok(items),
        Ok(_) => "TVHTML5 trả về danh sách trống".to_string(),
        Err(e) => e,
    };

    match browse_android_authenticated(http, bearer_token, browse_id).await {
        Ok(items) if !items.is_empty() => Ok(items),
        Ok(_) => Ok(Vec::new()),
        Err(e) => {
            if last_err.is_empty() {
                Err(e)
            } else {
                Err(last_err)
            }
        }
    }
}

async fn browse_tv_authenticated(
    http: &Client,
    bearer_token: &str,
    browse_id: &str,
) -> Result<Vec<YtMediaItem>, String> {
    let visitor_data = get_or_fetch_visitor_data(http).await;
    let mut client = json!({
        "clientName": "TVHTML5",
        "clientVersion": "7.20250120.15.00",
        "clientScreen": "WATCH",
        "platform": "TV",
        "hl": "vi",
        "gl": "VN"
    });
    if let Some(ref vd) = visitor_data {
        client["visitorData"] = Value::String(vd.clone());
    }
    let body = json!({
        "context": { "client": client },
        "browseId": browse_id
    });

    let mut req = http
        .post("https://www.youtube.com/youtubei/v1/browse?prettyPrint=false")
        .header(header::USER_AGENT, TV_USER_AGENT)
        .header(header::ORIGIN, "https://www.youtube.com")
        .header(header::REFERER, "https://www.youtube.com/tv")
        .header("X-YouTube-Client-Name", "7")
        .header("X-YouTube-Client-Version", "7.20250120.15.00")
        .header(header::AUTHORIZATION, format!("Bearer {bearer_token}"))
        .json(&body);

    if let Some(ref vd) = visitor_data {
        req = req.header("X-Goog-Visitor-Id", vd);
    }

    let resp = req
        .send()
        .await
        .map_err(|e| format!("Lỗi kết nối YouTube cá nhân: {e}"))?;

    if !resp.status().is_success() {
        return Err(format!("YouTube TV Browse lỗi HTTP {}", resp.status()));
    }

    let val: Value = resp
        .json()
        .await
        .map_err(|e| format!("Lỗi đọc dữ liệu tài khoản YouTube: {e}"))?;

    let mut out = Vec::new();
    collect_media_items(&val, &mut out);
    dedup_items(&mut out);
    Ok(out)
}

async fn browse_android_authenticated(
    http: &Client,
    bearer_token: &str,
    browse_id: &str,
) -> Result<Vec<YtMediaItem>, String> {
    let visitor_data = get_or_fetch_visitor_data(http).await;
    let mut client = json!({
        "clientName": "ANDROID",
        "clientVersion": "20.10.38",
        "osName": "Android",
        "osVersion": "14",
        "androidSdkVersion": 34,
        "hl": "vi",
        "gl": "VN"
    });
    if let Some(ref vd) = visitor_data {
        client["visitorData"] = Value::String(vd.clone());
    }
    let body = json!({
        "context": { "client": client },
        "browseId": browse_id
    });

    let mut req = http
        .post("https://www.youtube.com/youtubei/v1/browse?prettyPrint=false")
        .header(header::USER_AGENT, ANDROID_UA)
        .header("X-YouTube-Client-Name", "3")
        .header("X-YouTube-Client-Version", "20.10.38")
        .header(header::AUTHORIZATION, format!("Bearer {bearer_token}"))
        .json(&body);

    if let Some(ref vd) = visitor_data {
        req = req.header("X-Goog-Visitor-Id", vd);
    }

    let resp = req
        .send()
        .await
        .map_err(|e| format!("Lỗi kết nối YouTube Android cá nhân: {e}"))?;

    if !resp.status().is_success() {
        return Err(format!("YouTube Android Browse lỗi HTTP {}", resp.status()));
    }

    let val: Value = resp
        .json()
        .await
        .map_err(|e| format!("Lỗi đọc dữ liệu YouTube Android: {e}"))?;

    let mut out = Vec::new();
    collect_media_items(&val, &mut out);
    dedup_items(&mut out);
    Ok(out)
}

pub async fn resolve_playback_stream(
    http: &Client,
    bearer_token: Option<&str>,
    video_id: &str,
    audio_only: bool,
    max_height: u32,
) -> Result<ResolvedStreamPayload, String> {
    resolve_stream_internal(http, bearer_token, video_id, audio_only, max_height, false).await
}

pub async fn resolve_download_stream(
    http: &Client,
    bearer_token: Option<&str>,
    video_id: &str,
    audio_only: bool,
    max_height: u32,
) -> Result<ResolvedStreamPayload, String> {
    resolve_stream_internal(http, bearer_token, video_id, audio_only, max_height, true).await
}

async fn resolve_stream_internal(
    http: &Client,
    bearer_token: Option<&str>,
    video_id: &str,
    audio_only: bool,
    max_height: u32,
    for_download: bool,
) -> Result<ResolvedStreamPayload, String> {
    let target_height = max_height.clamp(240, 1080);
    let visitor_data = get_or_fetch_visitor_data(http).await;

    // Build 2026-verified client cascade:
    // CRITICAL: `"params": "2AMB"` disables SABR 1MB preview cutoff so googlevideo streams 100%
    // of the track from byte 0 to EOF without throwing HTTP 403 ("Source error") after a few seconds!
    let mut attempts: Vec<(&str, Value, &str, Option<&str>)> = Vec::new();

    let mut ios_client = json!({
        "clientName": "IOS",
        "clientVersion": "20.10.4",
        "deviceMake": "Apple",
        "deviceModel": "iPhone16,2",
        "osName": "iPhone",
        "osVersion": "18.3.2.22D82",
        "hl": "vi",
        "gl": "VN"
    });
    if let Some(ref vd) = visitor_data {
        ios_client["visitorData"] = Value::String(vd.clone());
    }

    attempts.push((
        "IOS",
        json!({
            "context": { "client": ios_client },
            "videoId": video_id,
            "params": "2AMB",
            "contentCheckOk": true,
            "racyCheckOk": true
        }),
        IOS_UA,
        None,
    ));

    let mut android_client = json!({
        "clientName": "ANDROID",
        "clientVersion": "20.10.38",
        "osName": "Android",
        "osVersion": "14",
        "androidSdkVersion": 34,
        "hl": "vi",
        "gl": "VN"
    });
    if let Some(ref vd) = visitor_data {
        android_client["visitorData"] = Value::String(vd.clone());
    }

    attempts.push((
        "ANDROID",
        json!({
            "context": { "client": android_client },
            "videoId": video_id,
            "params": "2AMB",
            "contentCheckOk": true,
            "racyCheckOk": true
        }),
        ANDROID_UA,
        None,
    ));

    if let Some(tok) = bearer_token {
        attempts.push((
            "TVHTML5_EMBED",
            json!({
                "context": {
                    "client": {
                        "clientName": "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                        "clientVersion": "2.0",
                        "hl": "vi",
                        "gl": "VN"
                    },
                    "thirdParty": {
                        "embedUrl": "https://www.youtube.com/"
                    }
                },
                "videoId": video_id,
                "contentCheckOk": true,
                "racyCheckOk": true
            }),
            TV_USER_AGENT,
            Some(tok),
        ));
    }

    attempts.push((
        "ANDROID_VR",
        json!({
            "context": {
                "client": {
                    "clientName": "ANDROID_VR",
                    "clientVersion": "1.62.27",
                    "deviceMake": "Oculus",
                    "deviceModel": "Quest 3",
                    "osName": "Android",
                    "osVersion": "12L",
                    "androidSdkVersion": 32,
                    "hl": "vi",
                    "gl": "VN"
                }
            },
            "videoId": video_id,
            "contentCheckOk": true,
            "racyCheckOk": true
        }),
        ANDROID_VR_UA,
        bearer_token,
    ));

    let mut last_err = String::from("Không tìm thấy luồng phát phù hợp");

    for (_name, payload, ua, auth_tok) in attempts {
        let mut req = http
            .post("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .header(header::USER_AGENT, ua)
            .json(&payload);

        if let Some(ref vd) = visitor_data {
            req = req.header("X-Goog-Visitor-Id", vd.as_str());
        }
        if let Some(tok) = auth_tok {
            req = req.header(header::AUTHORIZATION, format!("Bearer {tok}"));
        }

        match req.send().await {
            Ok(resp) if resp.status().is_success() => {
                if let Ok(json_val) = resp.json::<Value>().await {
                    if let Some(resolved) = select_best_stream_from_player(
                        video_id,
                        &json_val,
                        ua,
                        audio_only,
                        target_height,
                        for_download,
                    ) {
                        return Ok(resolved);
                    } else {
                        let reason = json_val
                            .pointer("/playabilityStatus/reason")
                            .and_then(|x| x.as_str())
                            .unwrap_or("Client không trả về URL trực tiếp");
                        last_err = reason.to_string();
                    }
                }
            }
            Ok(resp) => {
                last_err = format!("HTTP {}", resp.status());
            }
            Err(e) => {
                last_err = format!("Lỗi mạng: {e}");
            }
        }
    }

    // Emergency Layer 5: Public Piped API fallback (skip HLS-only when downloading file)
    if let Some(piped_stream) =
        fallback_piped_extract(http, video_id, audio_only, target_height).await
    {
        if !for_download || !piped_stream.is_hls {
            return Ok(piped_stream);
        }
    }

    Err(format!("Không thể trích xuất luồng YouTube ({last_err})"))
}

fn select_best_stream_from_player(
    video_id: &str,
    root: &Value,
    user_agent: &str,
    audio_only: bool,
    max_height: u32,
    for_download: bool,
) -> Option<ResolvedStreamPayload> {
    let details = root.get("videoDetails");
    let title = details
        .and_then(|d| d.get("title"))
        .and_then(|x| x.as_str())
        .unwrap_or("YouTube Stream")
        .to_string();
    let author = details
        .and_then(|d| d.get("author"))
        .and_then(|x| x.as_str())
        .unwrap_or("YouTube")
        .to_string();
    let duration_sec = details
        .and_then(|d| d.get("lengthSeconds"))
        .and_then(|x| x.as_str())
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(0);

    let streaming = root.get("streamingData")?;
    let hls_url = streaming
        .get("hlsManifestUrl")
        .and_then(|x| x.as_str())
        .map(|s| s.to_string());

    let mut formats = Vec::new();
    if let Some(arr) = streaming.get("formats").and_then(|x| x.as_array()) {
        for f in arr {
            if let Some(cf) = parse_format_entry(f, true) {
                formats.push(cf);
            }
        }
    }
    if let Some(arr) = streaming.get("adaptiveFormats").and_then(|x| x.as_array()) {
        for f in arr {
            if let Some(cf) = parse_format_entry(f, false) {
                formats.push(cf);
            }
        }
    }

    // Best pure-audio stream (prefer M4A/AAC hardware-friendly on Android 6, then Opus)
    let best_audio = formats
        .iter()
        .filter(|f| f.has_audio && !f.has_video)
        .max_by_key(|f| {
            let aac_bonus: u64 = if f.mime_base == "audio/mp4" || f.codecs.contains("mp4a") {
                500_000
            } else {
                0
            };
            // Target sweet spot ~128-160kbps for car 4G stability
            let bitrate_score = f.bitrate.min(192_000);
            aac_bonus + bitrate_score
        })
        .cloned();

    if audio_only {
        if let Some(a) = best_audio {
            let label = if a.mime_base == "audio/mp4" {
                format!("M4A {}k", (a.bitrate / 1000).max(64))
            } else {
                format!("Opus {}k", (a.bitrate / 1000).max(64))
            };
            return Some(ResolvedStreamPayload {
                video_id: video_id.to_string(),
                title,
                author,
                duration_sec,
                primary_url: a.url,
                secondary_audio_url: None,
                mime_type: a.mime_base,
                user_agent: user_agent.to_string(),
                quality_label: label,
                is_hls: false,
                is_audio_only: true,
            });
        }
    }

    // Video mode:
    // Strictly exclude AV1 (`av01`) and HEVC (`hev1`/`hvc1`) because 99% of Android 6-12 Car Head Units
    // only have hardware decoders for H.264 (`avc1`)!
    let is_h264_mp4 = |f: &&CandidateFormat| -> bool {
        !f.codecs.contains("av01")
            && !f.codecs.contains("vp9")
            && !f.codecs.contains("vp09")
            && (f.codecs.contains("avc1") || (f.codecs.is_empty() && f.mime_base == "video/mp4"))
    };

    // 1. Check if a muxed H.264+AAC MP4 matches <= max_height
    let best_muxed = formats
        .iter()
        .filter(|f| f.has_video && f.has_audio && f.short_edge <= max_height && !f.codecs.contains("av01"))
        .max_by_key(|f| {
            let h264_bonus: u32 = if f.codecs.contains("avc1") { 1000 } else { 0 };
            h264_bonus + f.short_edge
        })
        .cloned();

    // Prefer AAC (`audio/mp4` `mp4a`, itag 140) for both MediaMuxer offline MP4 AND ExoPlayer MergingMediaSource!
    let best_mp4_audio = formats
        .iter()
        .filter(|f| {
            f.has_audio
                && !f.has_video
                && (f.mime_base == "audio/mp4" || f.codecs.contains("mp4a"))
        })
        .max_by_key(|f| f.bitrate.min(192_000))
        .cloned();

    // 2. Check adaptive H.264 (`avc1`) video <= max_height (handles 16:9, 21:9 cinema MVs, and 9:16 vertical Shorts)
    //    If all video tracks exceed max_height, gracefully pick the smallest H.264 track rather than failing!
    let best_adaptive_video = formats
        .iter()
        .filter(|f| f.has_video && !f.has_audio && f.short_edge <= max_height)
        .filter(is_h264_mp4)
        .max_by_key(|f| (f.short_edge, f.bitrate))
        .cloned()
        .or_else(|| {
            formats
                .iter()
                .filter(|f| f.has_video && !f.has_audio)
                .filter(is_h264_mp4)
                .min_by_key(|f| f.short_edge)
                .cloned()
        });

    let paired_audio = if for_download {
        best_mp4_audio.as_ref()
    } else {
        best_mp4_audio.as_ref().or(best_audio.as_ref())
    };

    // Prefer single-connection muxed MP4 if its resolution is close to adaptive; otherwise use adaptive H.264 + AAC
    if let Some(m) = &best_muxed {
        let adaptive_h = best_adaptive_video.as_ref().map(|v| v.short_edge).unwrap_or(0);
        if m.short_edge + 40 >= adaptive_h {
            return Some(ResolvedStreamPayload {
                video_id: video_id.to_string(),
                title,
                author,
                duration_sec,
                primary_url: m.url.clone(),
                secondary_audio_url: None,
                mime_type: m.mime_base.clone(),
                user_agent: user_agent.to_string(),
                quality_label: format!("{}p MP4", m.short_edge.max(240)),
                is_hls: false,
                is_audio_only: audio_only,
            });
        }
    }

    if let (Some(v), Some(a)) = (&best_adaptive_video, paired_audio) {
        let display_p = v.short_edge.max(240);
        return Some(ResolvedStreamPayload {
            video_id: video_id.to_string(),
            title,
            author,
            duration_sec,
            primary_url: v.url.clone(),
            secondary_audio_url: Some(a.url.clone()),
            mime_type: v.mime_base.clone(),
            user_agent: user_agent.to_string(),
            quality_label: format!("{}p H.264", display_p),
            is_hls: false,
            is_audio_only: false,
        });
    }

    if let Some(m) = best_muxed {
        return Some(ResolvedStreamPayload {
            video_id: video_id.to_string(),
            title,
            author,
            duration_sec,
            primary_url: m.url,
            secondary_audio_url: None,
            mime_type: m.mime_base,
            user_agent: user_agent.to_string(),
            quality_label: format!("{}p MP4", m.short_edge.max(240)),
            is_hls: false,
            is_audio_only: audio_only,
        });
    }

    // Live streams or iOS HLS fallback (only for streaming, not single-file download)
    if !for_download {
        if let Some(hls) = hls_url {
            return Some(ResolvedStreamPayload {
                video_id: video_id.to_string(),
                title,
                author,
                duration_sec,
                primary_url: hls,
                secondary_audio_url: None,
                mime_type: "application/x-mpegURL".to_string(),
                user_agent: user_agent.to_string(),
                quality_label: "HLS Live".to_string(),
                is_hls: true,
                is_audio_only: audio_only,
            });
        }
    }

    None
}

fn parse_format_entry(f: &Value, is_muxed_list: bool) -> Option<CandidateFormat> {
    let url = f.get("url")?.as_str()?.to_string();
    let mime_raw = f.get("mimeType")?.as_str()?;
    let mime_base = mime_raw.split(';').next()?.trim().to_string();
    let codecs = mime_raw
        .split("codecs=\"")
        .nth(1)
        .and_then(|s| s.split('"').next())
        .unwrap_or("")
        .to_string();

    let bitrate = f
        .get("averageBitrate")
        .or_else(|| f.get("bitrate"))
        .and_then(|x| x.as_u64())
        .unwrap_or(128_000);

    let width = f.get("width").and_then(|x| x.as_u64()).unwrap_or(0) as u32;
    let height = f.get("height").and_then(|x| x.as_u64()).unwrap_or(0) as u32;
    let short_edge = if width > 0 && height > 0 {
        width.min(height)
    } else {
        height
    };
    let has_video = mime_base.starts_with("video/") || height > 0;
    let has_audio = mime_base.starts_with("audio/")
        || is_muxed_list
        || f.get("audioQuality").is_some();

    Some(CandidateFormat {
        url,
        mime_base,
        codecs,
        bitrate,
        short_edge,
        has_video,
        has_audio,
    })
}

async fn fallback_piped_extract(
    http: &Client,
    video_id: &str,
    audio_only: bool,
    max_height: u32,
) -> Option<ResolvedStreamPayload> {
    let instances = [
        "https://pipedapi.kavin.rocks",
        "https://api.piped.private.coffee",
    ];
    for base in instances {
        let url = format!("{base}/streams/{video_id}");
        if let Ok(resp) = http
            .get(&url)
            .header(header::USER_AGENT, WEB_DESKTOP_UA)
            .send()
            .await
        {
            if !resp.status().is_success() {
                continue;
            }
            if let Ok(val) = resp.json::<Value>().await {
                let title = val
                    .get("title")
                    .and_then(|x| x.as_str())
                    .unwrap_or("YouTube")
                    .to_string();
                let author = val
                    .get("uploader")
                    .and_then(|x| x.as_str())
                    .unwrap_or("YouTube")
                    .to_string();
                let duration_sec = val.get("duration").and_then(|x| x.as_u64()).unwrap_or(0);

                if audio_only {
                    if let Some(arr) = val.get("audioStreams").and_then(|x| x.as_array()) {
                        if let Some(best) = arr
                            .iter()
                            .filter_map(|a| {
                                let u = a.get("url")?.as_str()?.to_string();
                                let mime = a
                                    .get("mimeType")
                                    .and_then(|x| x.as_str())
                                    .unwrap_or("audio/mp4")
                                    .to_string();
                                Some((u, mime))
                            })
                            .next()
                        {
                            return Some(ResolvedStreamPayload {
                                video_id: video_id.to_string(),
                                title,
                                author,
                                duration_sec,
                                primary_url: best.0,
                                secondary_audio_url: None,
                                mime_type: best.1,
                                user_agent: WEB_DESKTOP_UA.to_string(),
                                quality_label: "Audio 128k".to_string(),
                                is_hls: false,
                                is_audio_only: true,
                            });
                        }
                    }
                }

                if let Some(hls) = val.get("hls").and_then(|x| x.as_str()) {
                    if !hls.is_empty() {
                        return Some(ResolvedStreamPayload {
                            video_id: video_id.to_string(),
                            title,
                            author,
                            duration_sec,
                            primary_url: hls.to_string(),
                            secondary_audio_url: None,
                            mime_type: "application/x-mpegURL".to_string(),
                            user_agent: WEB_DESKTOP_UA.to_string(),
                            quality_label: format!("{}p HLS", max_height.min(720)),
                            is_hls: true,
                            is_audio_only: false,
                        });
                    }
                }
            }
        }
    }
    None
}

fn collect_media_items(v: &Value, out: &mut Vec<YtMediaItem>) {
    match v {
        Value::Object(map) => {
            // Standard Web / Mobile video renderers
            for key in [
                "videoRenderer",
                "compactVideoRenderer",
                "playlistVideoRenderer",
                "gridVideoRenderer",
                "videoWithContextRenderer",
            ] {
                if let Some(vr) = map.get(key) {
                    if let Some(item) = parse_standard_video_renderer(vr) {
                        out.push(item);
                    }
                }
            }

            // Modern 2025/2026 YouTube authenticated feed renderer (`lockupViewModel`)
            if let Some(lvm) = map.get("lockupViewModel") {
                if let Some(item) = parse_lockup_view_model(lvm) {
                    out.push(item);
                }
            }

            // Standard Playlist renderers
            for key in [
                "playlistRenderer",
                "compactPlaylistRenderer",
                "gridPlaylistRenderer",
            ] {
                if let Some(pr) = map.get(key) {
                    if let Some(item) = parse_standard_playlist_renderer(pr) {
                        out.push(item);
                    }
                }
            }

            // TVHTML5 tileRenderer (used by authenticated TV browse feeds!)
            if let Some(tr) = map.get("tileRenderer") {
                if let Some(item) = parse_tv_tile_renderer(tr) {
                    out.push(item);
                }
            }

            for child in map.values() {
                collect_media_items(child, out);
            }
        }
        Value::Array(arr) => {
            for elem in arr {
                collect_media_items(elem, out);
            }
        }
        _ => {}
    }
}

fn parse_lockup_view_model(lvm: &Value) -> Option<YtMediaItem> {
    let content_id = lvm.get("contentId")?.as_str()?.trim();
    if content_id.is_empty() {
        return None;
    }
    let content_type = lvm
        .get("contentType")
        .and_then(|x| x.as_str())
        .unwrap_or("");
    let title = lvm
        .pointer("/metadata/lockupMetadataViewModel/title/content")
        .and_then(|x| x.as_str())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())?;

    let subtitle = lvm
        .pointer("/metadata/lockupMetadataViewModel/metadata/contentMetadataViewModel/metadataRows/0/metadataParts/0/text/content")
        .and_then(|x| x.as_str())
        .unwrap_or("YouTube · Tài khoản Google")
        .to_string();

    if content_type.contains("PLAYLIST") || content_id.starts_with("PL") || content_id.starts_with("RD") {
        let thumb = lvm
            .pointer("/contentImage/collectionThumbnailViewModel/primaryThumbnail/thumbnailViewModel/image/sources/0/url")
            .or_else(|| lvm.pointer("/contentImage/thumbnailViewModel/image/sources/0/url"))
            .and_then(|x| x.as_str())
            .unwrap_or("")
            .to_string();
        return Some(YtMediaItem {
            id: content_id.to_string(),
            item_type: "playlist".to_string(),
            title,
            subtitle,
            duration_text: "PLAYLIST".to_string(),
            duration_sec: 0,
            thumbnail_url: thumb,
            is_live: false,
        });
    }

    if content_id.len() != 11 {
        return None;
    }
    let dur_text = lvm
        .pointer("/contentImage/thumbnailViewModel/overlays/0/thumbnailOverlayBadgeViewModel/thumbnailBadges/0/thumbnailBadgeViewModel/text")
        .and_then(|x| x.as_str())
        .unwrap_or("YouTube")
        .trim()
        .to_string();
    let is_live = dur_text.eq_ignore_ascii_case("LIVE") || dur_text.contains("TRỰC TIẾP");
    let duration_sec = parse_duration_str(&dur_text);

    Some(YtMediaItem {
        thumbnail_url: format!("https://i.ytimg.com/vi/{content_id}/mqdefault.jpg"),
        id: content_id.to_string(),
        item_type: "video".to_string(),
        title,
        subtitle,
        duration_text: dur_text,
        duration_sec,
        is_live,
    })
}

fn parse_standard_video_renderer(vr: &Value) -> Option<YtMediaItem> {
    let id = vr.get("videoId")?.as_str()?.to_string();
    let title = vr
        .get("title")
        .and_then(extract_yt_text)
        .unwrap_or_else(|| "Video YouTube".to_string());

    let author = vr
        .get("ownerText")
        .or_else(|| vr.get("longBylineText"))
        .or_else(|| vr.get("shortBylineText"))
        .and_then(extract_yt_text)
        .unwrap_or_else(|| "YouTube".to_string());

    let views = vr
        .get("shortViewCountText")
        .or_else(|| vr.get("viewCountText"))
        .and_then(extract_yt_text)
        .unwrap_or_default();

    let subtitle = if views.is_empty() {
        author
    } else {
        format!("{author} · {views}")
    };

    let duration_text = vr
        .get("lengthText")
        .and_then(extract_yt_text)
        .unwrap_or_else(|| "LIVE".to_string());
    let is_live = duration_text == "LIVE" || vr.get("lengthText").is_none();
    let duration_sec = parse_duration_str(&duration_text);

    Some(YtMediaItem {
        thumbnail_url: format!("https://i.ytimg.com/vi/{id}/mqdefault.jpg"),
        id,
        item_type: "video".to_string(),
        title,
        subtitle,
        duration_text,
        duration_sec,
        is_live,
    })
}

fn parse_standard_playlist_renderer(pr: &Value) -> Option<YtMediaItem> {
    let id = pr.get("playlistId")?.as_str()?.to_string();
    let title = pr
        .get("title")
        .and_then(extract_yt_text)
        .unwrap_or_else(|| "Playlist YouTube".to_string());
    let count = pr
        .get("videoCountText")
        .or_else(|| pr.get("videoCountShortText"))
        .and_then(extract_yt_text)
        .unwrap_or_else(|| "Playlist".to_string());
    let thumb = pr
        .pointer("/thumbnails/0/thumbnails/0/url")
        .or_else(|| pr.pointer("/thumbnail/thumbnails/0/url"))
        .and_then(|x| x.as_str())
        .unwrap_or("")
        .to_string();

    Some(YtMediaItem {
        id,
        item_type: "playlist".to_string(),
        title,
        subtitle: format!("Playlist · {count}"),
        duration_text: "PLAYLIST".to_string(),
        duration_sec: 0,
        thumbnail_url: thumb,
        is_live: false,
    })
}

fn parse_tv_tile_renderer(tr: &Value) -> Option<YtMediaItem> {
    let meta = tr.pointer("/metadata/tileMetadataRenderer")?;
    let title = meta.get("title").and_then(extract_yt_text)?;

    let line1 = meta
        .pointer("/lines/0/lineRenderer/items/0/lineItemRenderer/text")
        .and_then(extract_yt_text)
        .unwrap_or_else(|| "YouTube".to_string());

    let dur_badge = tr
        .pointer("/header/tileHeaderRenderer/thumbnailOverlays/0/thumbnailOverlayTimeStatusRenderer/text")
        .and_then(extract_yt_text)
        .unwrap_or_default();

    // Check if tile navigates to watchEndpoint (video) or browseEndpoint (playlist)
    if let Some(vid) = tr
        .pointer("/onSelectCommand/watchEndpoint/videoId")
        .and_then(|x| x.as_str())
    {
        let duration_text = if dur_badge.is_empty() {
            "YT".to_string()
        } else {
            dur_badge
        };
        let duration_sec = parse_duration_str(&duration_text);
        return Some(YtMediaItem {
            id: vid.to_string(),
            item_type: "video".to_string(),
            title,
            subtitle: line1,
            duration_text,
            duration_sec,
            thumbnail_url: format!("https://i.ytimg.com/vi/{vid}/mqdefault.jpg"),
            is_live: false,
        });
    }

    if let Some(bid) = tr
        .pointer("/onSelectCommand/browseEndpoint/browseId")
        .and_then(|x| x.as_str())
    {
        if bid.starts_with("VL") || bid == "FEhistory" {
            let clean_id = bid.strip_prefix("VL").unwrap_or(bid).to_string();
            return Some(YtMediaItem {
                id: clean_id,
                item_type: "playlist".to_string(),
                title,
                subtitle: format!("Playlist cá nhân · {line1}"),
                duration_text: "PLAYLIST".to_string(),
                duration_sec: 0,
                thumbnail_url: String::new(),
                is_live: false,
            });
        }
    }

    None
}

pub fn parse_duration_str(txt: &str) -> u64 {
    let parts: Vec<u64> = txt
        .trim()
        .split(':')
        .filter_map(|p| p.trim().parse::<u64>().ok())
        .collect();
    match parts.as_slice() {
        [m, s] => m * 60 + s,
        [h, m, s] => h * 3600 + m * 60 + s,
        _ => 0,
    }
}

fn dedup_items(items: &mut Vec<YtMediaItem>) {
    let mut seen = std::collections::HashSet::new();
    items.retain(|it| seen.insert(format!("{}:{}", it.item_type, it.id)));
}
