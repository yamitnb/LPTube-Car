use std::fs::File;
use std::io::{BufWriter, Write};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use reqwest::{header, Client, StatusCode};

use crate::streamer::parse_content_range_total;

/// 512 KB chunks prevent YouTube throttling and allow per-chunk retry on moving car 4G networks.
const DOWNLOAD_CHUNK_SIZE: u64 = 512 * 1024;

pub struct DownloadTracker {
    downloaded_bytes: AtomicU64,
    total_bytes: AtomicU64,
    cancelled: AtomicBool,
}

impl DownloadTracker {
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

    /// Returns `(downloaded_bytes, total_bytes, percent_0_to_100)`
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

    /// Downloads `url` to `dest_path` using 512 KB HTTP Range chunks over `rustls`.
    /// `progress_weight` allows multi-part downloads (e.g. 80% video + 20% audio before muxing)
    /// or single-file downloads.
    pub async fn download_to_file(
        &self,
        http: &Client,
        url: &str,
        user_agent: &str,
        dest_path: &Path,
        reset_counters: bool,
    ) -> Result<u64, String> {
        if reset_counters {
            self.downloaded_bytes.store(0, Ordering::Relaxed);
            self.total_bytes.store(0, Ordering::Relaxed);
        }

        if let Some(parent) = dest_path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }

        let file = File::create(dest_path)
            .map_err(|e| format!("Không thể tạo file tạm trên bộ nhớ: {e}"))?;
        let mut writer = BufWriter::with_capacity(128 * 1024, file);

        let mut cursor: u64 = 0;
        let mut known_total: Option<u64> = None;

        loop {
            if self.is_cancelled() {
                let _ = std::fs::remove_file(dest_path);
                return Err("Đã hủy tải xuống".to_string());
            }

            let end = match known_total {
                Some(tot) => {
                    if cursor >= tot {
                        break;
                    }
                    (cursor + DOWNLOAD_CHUNK_SIZE - 1).min(tot - 1)
                }
                None => cursor + DOWNLOAD_CHUNK_SIZE - 1,
            };

            let range_hdr = format!("bytes={cursor}-{end}");
            let mut attempt = 0u8;
            let chunk_bytes = loop {
                attempt += 1;
                let req_res = http
                    .get(url)
                    .header(header::USER_AGENT, user_agent)
                    .header(header::RANGE, &range_hdr)
                    .send()
                    .await;

                match req_res {
                    Ok(resp)
                        if resp.status().is_success()
                            || resp.status() == StatusCode::PARTIAL_CONTENT =>
                    {
                        if known_total.is_none() {
                            let parsed_tot = resp
                                .headers()
                                .get(header::CONTENT_RANGE)
                                .and_then(|h| h.to_str().ok())
                                .and_then(parse_content_range_total)
                                .or_else(|| resp.content_length().map(|l| cursor + l));

                            if let Some(t) = parsed_tot {
                                known_total = Some(t);
                                self.total_bytes.fetch_add(t, Ordering::Relaxed);
                            }
                        }

                        match resp.bytes().await {
                            Ok(b) => break b,
                            Err(e) if attempt < 4 => {
                                tokio::time::sleep(Duration::from_millis(600 * attempt as u64))
                                    .await;
                                let _ = e;
                                continue;
                            }
                            Err(e) => {
                                let _ = std::fs::remove_file(dest_path);
                                return Err(format!("Lỗi đọc dữ liệu khi tải: {e}"));
                            }
                        }
                    }
                    Ok(resp) if attempt < 4 && resp.status().is_server_error() => {
                        tokio::time::sleep(Duration::from_millis(600 * attempt as u64)).await;
                        continue;
                    }
                    Ok(resp) => {
                        let code = resp.status();
                        let _ = std::fs::remove_file(dest_path);
                        return Err(format!("Máy chủ trả về lỗi HTTP {code} khi tải"));
                    }
                    Err(_) if attempt < 4 => {
                        tokio::time::sleep(Duration::from_millis(700 * attempt as u64)).await;
                        continue;
                    }
                    Err(e) => {
                        let _ = std::fs::remove_file(dest_path);
                        return Err(format!("Mất kết nối mạng 4G/Wi-Fi khi tải: {e}"));
                    }
                }
            };

            if chunk_bytes.is_empty() {
                break;
            }

            writer
                .write_all(&chunk_bytes)
                .map_err(|e| format!("Lỗi ghi dữ liệu vào bộ nhớ xe: {e}"))?;

            let n = chunk_bytes.len() as u64;
            cursor += n;
            self.downloaded_bytes.fetch_add(n, Ordering::Relaxed);

            if let Some(tot) = known_total {
                if cursor >= tot {
                    break;
                }
            } else if n < DOWNLOAD_CHUNK_SIZE {
                // Server ignored Range and returned entire payload in one response
                break;
            }
        }

        writer
            .flush()
            .map_err(|e| format!("Lỗi hoàn tất ghi file: {e}"))?;

        Ok(cursor)
    }
}
