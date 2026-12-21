use std::fs;
use std::path::PathBuf;
use std::sync::RwLock;
use std::time::{SystemTime, UNIX_EPOCH};

use qrcode::{Color, QrCode};
use reqwest::{header, Client};
use serde::{Deserialize, Serialize};
use serde_json::json;

pub const TV_USER_AGENT: &str = "Mozilla/5.0 (SMART-TV; Linux; Tizen 5.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/5.0 NativeTVAds Safari/538.1";
const YOUTUBE_HOME_URL: &str = "https://www.youtube.com";
const YOUTUBE_TV_URL: &str = "https://www.youtube.com/tv";

// Default YouTube TV Limited-Input Device OAuth credentials (can also be overridden in settings)
const DEFAULT_CLIENT_ID: &str =
    "861556708454-d6dlm3lh05idd8npek18k6be8ba3oc68.apps.googleusercontent.com";
const DEFAULT_CLIENT_SECRET: &str = "SboVhoG9s0rNafixCSGGKXAT";
const OAUTH_SCOPE: &str = "http://gdata.youtube.com https://www.googleapis.com/auth/youtube";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StoredAuthSession {
    pub access_token: String,
    pub refresh_token: String,
    pub expires_at_unix: u64,
    pub account_name: String,
    pub account_email: String,
    #[serde(default)]
    pub account_avatar_url: String,
    pub custom_client_id: Option<String>,
    pub custom_client_secret: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceCodePayload {
    pub device_code: String,
    pub user_code: String,
    pub verification_url: String,
    pub expires_in: u32,
    pub interval: u32,
    pub qr_size: usize,
    /// String of '1' and '0' of length qr_size * qr_size for ultra-fast Android Bitmap rendering
    pub qr_bits: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthStatusPayload {
    pub signed_in: bool,
    pub status: String,
    pub account_name: String,
    pub account_email: String,
    pub account_avatar_url: String,
    pub message: String,
}

#[derive(Debug, Deserialize)]
struct GoogleDeviceCodeResp {
    device_code: String,
    user_code: String,
    verification_url: Option<String>,
    verification_uri: Option<String>,
    expires_in: u32,
    interval: Option<u32>,
}

#[derive(Debug, Deserialize)]
#[serde(untagged)]
enum GoogleTokenResp {
    Success {
        access_token: String,
        refresh_token: Option<String>,
        expires_in: u64,
    },
    Failure {
        error: String,
        #[serde(default)]
        error_description: String,
    },
}

pub struct AuthManager {
    storage_file: PathBuf,
    session: RwLock<Option<StoredAuthSession>>,
    custom_creds: RwLock<Option<(String, String)>>,
}

impl AuthManager {
    pub fn new(storage_dir: PathBuf) -> Self {
        let _ = fs::create_dir_all(&storage_dir);
        let storage_file = storage_dir.join("lptube_google_auth.json");
        let loaded = fs::read_to_string(&storage_file)
            .ok()
            .and_then(|txt| serde_json::from_str::<StoredAuthSession>(&txt).ok());

        let custom = loaded.as_ref().and_then(|s| {
            match (&s.custom_client_id, &s.custom_client_secret) {
                (Some(id), Some(sec)) if !id.is_empty() && !sec.is_empty() => {
                    Some((id.clone(), sec.clone()))
                }
                _ => None,
            }
        });

        Self {
            storage_file,
            session: RwLock::new(loaded),
            custom_creds: RwLock::new(custom),
        }
    }

    pub fn set_custom_credentials(&self, client_id: String, client_secret: String) {
        let mut guard = self.custom_creds.write().unwrap();
        if client_id.trim().is_empty() || client_secret.trim().is_empty() {
            *guard = None;
        } else {
            *guard = Some((client_id.trim().to_string(), client_secret.trim().to_string()));
        }
    }

    fn active_credentials(&self) -> (String, String) {
        if let Some((id, sec)) = self.custom_creds.read().unwrap().clone() {
            (id, sec)
        } else {
            (
                DEFAULT_CLIENT_ID.to_string(),
                DEFAULT_CLIENT_SECRET.to_string(),
            )
        }
    }

    pub fn get_status(&self) -> AuthStatusPayload {
        match self.session.read().unwrap().clone() {
            Some(s) => AuthStatusPayload {
                signed_in: true,
                status: "signed_in".to_string(),
                account_name: s.account_name,
                account_email: s.account_email,
                account_avatar_url: s.account_avatar_url,
                message: "Đã kết nối tài khoản Google YouTube".to_string(),
            },
            None => AuthStatusPayload {
                signed_in: false,
                status: "signed_out".to_string(),
                account_name: String::new(),
                account_email: String::new(),
                account_avatar_url: String::new(),
                message: "Chưa đăng nhập".to_string(),
            },
        }
    }

    pub fn logout(&self) -> AuthStatusPayload {
        *self.session.write().unwrap() = None;
        let _ = fs::remove_file(&self.storage_file);
        self.get_status()
    }

    fn save_session(&self, sess: &StoredAuthSession) {
        if let Ok(json_txt) = serde_json::to_string_pretty(sess) {
            let _ = fs::write(&self.storage_file, json_txt);
        }
        *self.session.write().unwrap() = Some(sess.clone());
    }

    pub async fn start_device_flow(&self, http: &Client) -> Result<DeviceCodePayload, String> {
        let (client_id, _) = self.active_credentials();
        let device_uuid = generate_pseudo_uuid();

        let body = json!({
            "client_id": client_id,
            "device_id": device_uuid,
            "device_model": "LPTube Car HeadUnit",
            "scope": OAUTH_SCOPE
        });

        let resp = http
            .post("https://www.youtube.com/o/oauth2/device/code")
            .header(header::USER_AGENT, TV_USER_AGENT)
            .header(header::ORIGIN, YOUTUBE_HOME_URL)
            .header(header::REFERER, YOUTUBE_TV_URL)
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("Lỗi mạng khi lấy mã QR Google: {e}"))?;

        if !resp.status().is_success() {
            let code = resp.status();
            let err_txt = resp.text().await.unwrap_or_default();
            return Err(format!("Google OAuth trả về mã {code}: {err_txt}"));
        }

        let parsed: GoogleDeviceCodeResp = resp
            .json()
            .await
            .map_err(|e| format!("Lỗi đọc phản hồi mã thiết bị: {e}"))?;

        let verify_url = parsed
            .verification_url
            .or(parsed.verification_uri)
            .unwrap_or_else(|| "https://www.google.com/device".to_string());

        // Build direct activation QR link so scanning opens the Google device page immediately
        let qr_target = if verify_url.contains('?') {
            format!("{}&user_code={}", verify_url, parsed.user_code)
        } else {
            format!("{}?user_code={}", verify_url, parsed.user_code)
        };

        let (qr_size, qr_bits) = encode_qr_matrix(&qr_target)?;

        Ok(DeviceCodePayload {
            device_code: parsed.device_code,
            user_code: parsed.user_code,
            verification_url: verify_url,
            expires_in: parsed.expires_in,
            interval: parsed.interval.unwrap_or(5).max(3),
            qr_size,
            qr_bits,
        })
    }

    pub async fn poll_device_token(
        &self,
        http: &Client,
        device_code: &str,
    ) -> Result<AuthStatusPayload, String> {
        let (client_id, client_secret) = self.active_credentials();
        let body = json!({
            "client_id": client_id,
            "client_secret": client_secret,
            "code": device_code,
            "grant_type": "http://oauth.net/grant_type/device/1.0"
        });

        let resp = http
            .post("https://www.youtube.com/o/oauth2/token")
            .header(header::USER_AGENT, TV_USER_AGENT)
            .header(header::ORIGIN, YOUTUBE_HOME_URL)
            .header(header::REFERER, YOUTUBE_TV_URL)
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("Lỗi kết nối xác thực: {e}"))?;

        let parsed: GoogleTokenResp = resp
            .json()
            .await
            .map_err(|e| format!("Lỗi đọc token Google: {e}"))?;

        match parsed {
            GoogleTokenResp::Success {
                access_token,
                refresh_token,
                expires_in,
            } => {
                let refresh = refresh_token
                    .ok_or_else(|| "Thiếu refresh_token từ máy chủ Google".to_string())?;
                let (account_name, account_email, account_avatar_url) =
                    fetch_account_profile(http, &access_token).await;
                let custom = self.custom_creds.read().unwrap().clone();

                let sess = StoredAuthSession {
                    access_token,
                    refresh_token: refresh,
                    expires_at_unix: now_unix() + expires_in,
                    account_name,
                    account_email,
                    account_avatar_url,
                    custom_client_id: custom.as_ref().map(|c| c.0.clone()),
                    custom_client_secret: custom.as_ref().map(|c| c.1.clone()),
                };
                self.save_session(&sess);
                Ok(self.get_status())
            }
            GoogleTokenResp::Failure {
                error,
                error_description,
            } => match error.as_str() {
                "authorization_pending" | "slow_down" => Ok(AuthStatusPayload {
                    signed_in: false,
                    status: "pending".to_string(),
                    account_name: String::new(),
                    account_email: String::new(),
                    account_avatar_url: String::new(),
                    message: "Đang chờ xác nhận trên điện thoại...".to_string(),
                }),
                "expired_token" => Ok(AuthStatusPayload {
                    signed_in: false,
                    status: "expired".to_string(),
                    account_name: String::new(),
                    account_email: String::new(),
                    account_avatar_url: String::new(),
                    message: "Mã QR đã hết hạn, vui lòng tạo mã mới.".to_string(),
                }),
                "access_denied" => Ok(AuthStatusPayload {
                    signed_in: false,
                    status: "denied".to_string(),
                    account_name: String::new(),
                    account_email: String::new(),
                    account_avatar_url: String::new(),
                    message: "Bạn đã từ chối cấp quyền đăng nhập.".to_string(),
                }),
                _ => Err(format!("{error}: {error_description}")),
            },
        }
    }

    /// Returns a fresh valid OAuth Bearer token if logged in, automatically refreshing if near expiry.
    pub async fn valid_access_token(&self, http: &Client) -> Option<String> {
        let current = self.session.read().unwrap().clone()?;
        if now_unix() + 120 < current.expires_at_unix {
            return Some(current.access_token);
        }

        let client_id = current
            .custom_client_id
            .clone()
            .unwrap_or_else(|| DEFAULT_CLIENT_ID.to_string());
        let client_secret = current
            .custom_client_secret
            .clone()
            .unwrap_or_else(|| DEFAULT_CLIENT_SECRET.to_string());

        let body = json!({
            "client_id": client_id,
            "client_secret": client_secret,
            "refresh_token": current.refresh_token,
            "grant_type": "refresh_token"
        });

        let resp = http
            .post("https://www.youtube.com/o/oauth2/token")
            .header(header::USER_AGENT, TV_USER_AGENT)
            .json(&body)
            .send()
            .await
            .ok()?;

        if let Ok(GoogleTokenResp::Success {
            access_token,
            refresh_token,
            expires_in,
        }) = resp.json::<GoogleTokenResp>().await
        {
            let mut updated = current.clone();
            updated.access_token = access_token.clone();
            if let Some(new_rt) = refresh_token {
                updated.refresh_token = new_rt;
            }
            updated.expires_at_unix = now_unix() + expires_in;
            self.save_session(&updated);
            Some(access_token)
        } else {
            Some(current.access_token)
        }
    }
}

async fn fetch_account_profile(http: &Client, access_token: &str) -> (String, String, String) {
    let payload = json!({
        "context": {
            "client": {
                "clientName": "TVHTML5",
                "clientVersion": "7.20250120.15.00",
                "hl": "vi",
                "gl": "VN"
            }
        }
    });

    let mut name = String::new();
    let mut handle = String::new();
    let mut avatar_url = String::new();

    if let Ok(resp) = http
        .post("https://www.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false")
        .header(header::USER_AGENT, TV_USER_AGENT)
        .header(header::AUTHORIZATION, format!("Bearer {access_token}"))
        .json(&payload)
        .send()
        .await
    {
        if let Ok(val) = resp.json::<serde_json::Value>().await {
            if let Some(n) = find_first_text_by_key(&val, "accountName") {
                name = n;
            }
            if let Some(h) = find_first_text_by_key(&val, "channelHandle")
                .or_else(|| find_first_text_by_key(&val, "email"))
            {
                handle = h;
            }
            if let Some(pic) = find_account_photo_url(&val) {
                avatar_url = normalize_avatar_url(&pic);
            }
        }
    }

    // Fallback to Google OAuth UserInfo endpoint if avatar URL or name is still empty
    if avatar_url.is_empty() || name.is_empty() {
        if let Ok(resp) = http
            .get("https://www.googleapis.com/oauth2/v2/userinfo")
            .header(header::AUTHORIZATION, format!("Bearer {access_token}"))
            .send()
            .await
        {
            if let Ok(val) = resp.json::<serde_json::Value>().await {
                if name.is_empty() {
                    if let Some(n) = val.get("name").and_then(|x| x.as_str()) {
                        name = n.trim().to_string();
                    }
                }
                if handle.is_empty() {
                    if let Some(e) = val.get("email").and_then(|x| x.as_str()) {
                        handle = e.trim().to_string();
                    }
                }
                if avatar_url.is_empty() {
                    if let Some(p) = val.get("picture").and_then(|x| x.as_str()) {
                        avatar_url = normalize_avatar_url(p);
                    }
                }
            }
        }
    }

    (
        if name.is_empty() { "Tài khoản Google".to_string() } else { name },
        if handle.is_empty() { "Đã đồng bộ YouTube Ô tô".to_string() } else { handle },
        avatar_url,
    )
}

fn normalize_avatar_url(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.starts_with("//") {
        format!("https:{trimmed}")
    } else {
        trimmed.to_string()
    }
}

fn find_account_photo_url(v: &serde_json::Value) -> Option<String> {
    match v {
        serde_json::Value::Object(map) => {
            if let Some(photo) = map.get("accountPhoto") {
                if let Some(arr) = photo.get("thumbnails").and_then(|x| x.as_array()) {
                    if let Some(url) = arr
                        .iter()
                        .rev()
                        .filter_map(|t| t.get("url").and_then(|u| u.as_str()))
                        .find(|u| !u.trim().is_empty())
                    {
                        return Some(url.to_string());
                    }
                }
            }
            for child in map.values() {
                if let Some(found) = find_account_photo_url(child) {
                    return Some(found);
                }
            }
            None
        }
        serde_json::Value::Array(arr) => {
            for item in arr {
                if let Some(found) = find_account_photo_url(item) {
                    return Some(found);
                }
            }
            None
        }
        _ => None,
    }
}

fn find_first_text_by_key(v: &serde_json::Value, key: &str) -> Option<String> {
    match v {
        serde_json::Value::Object(map) => {
            if let Some(target) = map.get(key) {
                if let Some(s) = extract_yt_text(target) {
                    if !s.trim().is_empty() {
                        return Some(s);
                    }
                }
            }
            for child in map.values() {
                if let Some(found) = find_first_text_by_key(child, key) {
                    return Some(found);
                }
            }
            None
        }
        serde_json::Value::Array(arr) => {
            for item in arr {
                if let Some(found) = find_first_text_by_key(item, key) {
                    return Some(found);
                }
            }
            None
        }
        _ => None,
    }
}

pub fn extract_yt_text(v: &serde_json::Value) -> Option<String> {
    if let Some(s) = v.as_str() {
        return Some(s.to_string());
    }
    if let Some(s) = v.get("simpleText").and_then(|x| x.as_str()) {
        return Some(s.to_string());
    }
    if let Some(runs) = v.get("runs").and_then(|x| x.as_array()) {
        let mut out = String::new();
        for r in runs {
            if let Some(t) = r.get("text").and_then(|x| x.as_str()) {
                out.push_str(t);
            }
        }
        if !out.is_empty() {
            return Some(out);
        }
    }
    None
}

pub fn encode_qr_matrix(content: &str) -> Result<(usize, String), String> {
    let code = QrCode::new(content.as_bytes()).map_err(|e| format!("QR encode error: {e}"))?;
    let width = code.width();
    let colors = code.to_colors();
    let mut bits = String::with_capacity(colors.len());
    for c in colors {
        bits.push(match c {
            Color::Dark => '1',
            Color::Light => '0',
        });
    }
    Ok((width, bits))
}

fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn generate_pseudo_uuid() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(123456789);
    let a = (nanos & 0xFFFF_FFFF) as u32;
    let b = ((nanos >> 32) & 0xFFFF) as u16;
    let c = (((nanos >> 48) & 0x0FFF) as u16) | 0x4000;
    let d = (((nanos >> 60) & 0x3FFF) as u16) | 0x8000;
    let e = (nanos.wrapping_mul(6364136223846793005) & 0xFFFF_FFFF_FFFF) as u64;
    format!("{a:08x}-{b:04x}-{c:04x}-{d:04x}-{e:012x}")
}
