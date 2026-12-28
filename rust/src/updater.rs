use std::fs::File;
use std::io::{BufWriter, Write};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use reqwest::{header, Client};
use serde::{Deserialize, Serialize};

const UPDATER_UA: &str = "LPTubeCar-Updater/1.0 (Android Car)";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReleaseAssetInfo {
    pub name: String,
    pub download_url: String,
    pub size: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppReleaseInfo {
    pub tag_name: String,
    pub release_name: String,
    pub notes: String,
    pub published_at: String,
    pub html_url: String,
    pub assets: Vec<ReleaseAssetInfo>,
}

#[derive(Debug, Deserialize)]
struct GhAssetRaw {
    name: Option<String>,
    browser_download_url: Option<String>,
    size: Option<u64>,
}

#[derive(Debug, Deserialize)]
struct GhReleaseRaw {
    tag_name: Option<String>,
    name: Option<String>,
    body: Option<String>,
    published_at: Option<String>,
    html_url: Option<String>,
    assets: Option<Vec<GhAssetRaw>>,
}

pub struct UpdateDownloadTracker {
    downloaded_bytes: AtomicU64,
    total_bytes: AtomicU64,
    cancelled: AtomicBool,
}

impl UpdateDownloadTracker {
    pub fn new() -> Self {
        Self {
            downloaded_bytes: AtomicU64::new(0),
            total_bytes: AtomicU64::new(0),
            cancelled: AtomicBool::new(false),
        }
    }

    pub fn reset(&self) {
        self.downloaded_bytes.store(0, Ordering::Relaxed);
        self.total_bytes.store(0, Ordering::Relaxed);
        self.cancelled.store(false, Ordering::Relaxed);
    }

    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::Relaxed);
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::Relaxed)
    }

    pub fn progress(&self) -> (u64, u64, u32) {
        let dl = self.downloaded_bytes.load(Ordering::Relaxed);
        let tot = self.total_bytes.load(Ordering::Relaxed);
        let pct = if tot > 0 {
            ((dl.saturating_mul(100)) / tot).min(100) as u32
        } else {
            0
        };
        (dl, tot, pct)
    }
}

/// Fetches the latest GitHub Release metadata over `rustls` so even Android 6.0 (API 23)
/// car head units with expired system Root CAs can check for updates reliably.
pub async fn fetch_latest_release(http: &Client, repo_slug: &str) -> Result<AppReleaseInfo, String> {
    let clean_repo = repo_slug.trim().trim_matches('/');
    if clean_repo.is_empty() || !clean_repo.contains('/') {
        return Err("Tên kho GitHub không hợp lệ".to_string());
    }

    let url = format!("https://api.github.com/repos/{clean_repo}/releases/latest");
    let resp = http
        .get(&url)
        .header(header::USER_AGENT, UPDATER_UA)
        .header(header::ACCEPT, "application/vnd.github+json")
        .send()
        .await
        .map_err(|e| format!("Không thể kết nối GitHub kiểm tra bản mới: {e}"))?;

    if !resp.status().is_success() {
        return Err(format!(
            "GitHub trả về mã lỗi HTTP {} khi kiểm tra cập nhật",
            resp.status().as_u16()
        ));
    }

    let raw: GhReleaseRaw = resp
        .json()
        .await
        .map_err(|e| format!("Không đọc được dữ liệu bản phát hành mới: {e}"))?;

    let tag_name = raw
        .tag_name
        .unwrap_or_default()
        .trim()
        .to_string();
    if tag_name.is_empty() {
        return Err("Không tìm thấy mã phiên bản trên GitHub Releases".to_string());
    }

    let assets = raw
        .assets
        .unwrap_or_default()
        .into_iter()
        .filter_map(|a| {
            let name = a.name?.trim().to_string();
            let download_url = a.browser_download_url?.trim().to_string();
            if name.is_empty() || download_url.is_empty() {
                return None;
            }
            Some(ReleaseAssetInfo {
                name,
                download_url,
                size: a.size.unwrap_or(0),
            })
        })
        .collect();

    Ok(AppReleaseInfo {
        release_name: raw
            .name
            .unwrap_or_else(|| format!("LPTube Car {tag_name}"))
            .trim()
            .to_string(),
        tag_name,
        notes: raw.body.unwrap_or_default().trim().to_string(),
        published_at: raw.published_at.unwrap_or_default().trim().to_string(),
        html_url: raw.html_url.unwrap_or_default().trim().to_string(),
        assets,
    })
}

/// Streams a GitHub Release APK file directly to `dest_path` over `rustls` with no short wall-clock
/// timeout (uses 20s read timeout per chunk so slow car 4G networks never fail mid-download) and
/// validates the APK ZIP header (`PK\x03\x04`) before returning success.
pub async fn download_apk_to_file(
    url: &str,
    dest_path: &Path,
    tracker: &UpdateDownloadTracker,
) -> Result<u64, String> {
    tracker.reset();

    if let Some(parent) = dest_path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }

    let dl_client = Client::builder()
        .connect_timeout(Duration::from_secs(10))
        .read_timeout(Duration::from_secs(25))
        .build()
        .map_err(|e| format!("Lỗi khởi tạo kết nối tải bản cập nhật: {e}"))?;

    let mut resp = dl_client
        .get(url)
        .header(header::USER_AGENT, UPDATER_UA)
        .header(header::ACCEPT, "application/octet-stream")
        .send()
        .await
        .map_err(|e| format!("Không thể tải file cập nhật APK: {e}"))?;

    if !resp.status().is_success() {
        return Err(format!(
            "Máy chủ tải APK trả về lỗi HTTP {}",
            resp.status().as_u16()
        ));
    }

    if let Some(len) = resp.content_length() {
        tracker.total_bytes.store(len, Ordering::Relaxed);
    }

    let file = File::create(dest_path)
        .map_err(|e| format!("Không thể tạo file APK tạm trên bộ nhớ: {e}"))?;
    let mut writer = BufWriter::with_capacity(128 * 1024, file);

    let mut total_written: u64 = 0;
    let mut header_checked = false;
    let mut first_four = Vec::with_capacity(4);

    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|e| {
            let _ = std::fs::remove_file(dest_path);
            format!("Mất kết nối trong lúc tải bản cập nhật: {e}")
        })?
    {
        if tracker.is_cancelled() {
            let _ = std::fs::remove_file(dest_path);
            return Err("Đã hủy tải bản cập nhật".to_string());
        }

        if !header_checked {
            for &b in chunk.iter() {
                if first_four.len() < 4 {
                    first_four.push(b);
                }
            }
            if first_four.len() == 4 {
                header_checked = true;
                // Valid Android APK must start with ZIP local file header PK\x03\x04
                if first_four != [0x50, 0x4B, 0x03, 0x04] {
                    let _ = std::fs::remove_file(dest_path);
                    return Err("Tệp tải về không phải định dạng APK hợp lệ (có thể mạng bị chặn cổng đăng nhập)".to_string());
                }
            }
        }

        writer.write_all(&chunk).map_err(|e| {
            let _ = std::fs::remove_file(dest_path);
            format!("Lỗi ghi file APK vào bộ nhớ xe: {e}")
        })?;

        let n = chunk.len() as u64;
        total_written += n;
        tracker.downloaded_bytes.fetch_add(n, Ordering::Relaxed);
    }

    writer.flush().map_err(|e| {
        let _ = std::fs::remove_file(dest_path);
        format!("Lỗi hoàn tất ghi file APK: {e}")
    })?;

    if !header_checked || total_written < 512 * 1024 {
        let _ = std::fs::remove_file(dest_path);
        return Err("File APK tải về chưa đầy đủ, vui lòng thử lại".to_string());
    }

    if tracker.total_bytes.load(Ordering::Relaxed) == 0 {
        tracker.total_bytes.store(total_written, Ordering::Relaxed);
    }

    Ok(total_written)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_update_tracker_progress_math() {
        let tracker = UpdateDownloadTracker::new();
        assert_eq!(tracker.progress(), (0, 0, 0));
        tracker.total_bytes.store(10_000_000, Ordering::Relaxed);
        tracker.downloaded_bytes.store(5_000_000, Ordering::Relaxed);
        assert_eq!(tracker.progress(), (5_000_000, 10_000_000, 50));
        tracker.cancel();
        assert!(tracker.is_cancelled());
        tracker.reset();
        assert!(!tracker.is_cancelled());
        assert_eq!(tracker.progress(), (0, 0, 0));
    }
}
