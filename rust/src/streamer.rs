use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::Mutex;
use std::time::Duration;

use bytes::Bytes;
use reqwest::{header, Client, StatusCode};

/// 512 KB chunked HTTP Range size:
/// - Defeats YouTube googlevideo single-GET bandwidth throttling
/// - Keeps native heap footprint < 1 MB per active stream on 1 GB RAM Android 6 car head units
const CHUNK_SIZE: u64 = 512 * 1024;

struct ActiveStreamSession {
    url: String,
    user_agent: String,
    cursor: u64,
    end_exclusive: Option<u64>,
    buffer: Bytes,
    buffer_pos: usize,
    eof: bool,
}

pub struct StreamManager {
    next_id: AtomicI64,
    sessions: Mutex<HashMap<i64, ActiveStreamSession>>,
}

impl StreamManager {
    pub fn new() -> Self {
        Self {
            next_id: AtomicI64::new(1),
            sessions: Mutex::new(HashMap::new()),
        }
    }

    /// Opens a chunked HTTP Range stream via `rustls` + `webpki-roots` and probes total content length.
    /// Returns `(handle_id, remaining_bytes_or_minus_1)`.
    pub async fn open(
        &self,
        http: &Client,
        url: String,
        user_agent: String,
        start_offset: u64,
        requested_length: i64,
    ) -> Result<(i64, i64), String> {
        let first_end = if requested_length > 0 {
            let max_end = start_offset + (requested_length as u64) - 1;
            max_end.min(start_offset + CHUNK_SIZE - 1)
        } else {
            start_offset + CHUNK_SIZE - 1
        };

        let range_hdr = format!("bytes={start_offset}-{first_end}");
        let (total_size, first_bytes) =
            fetch_range_chunk_with_retry(http, &url, &user_agent, start_offset, &range_hdr).await?;

        let end_exclusive = match (requested_length > 0, total_size) {
            (true, Some(tot)) => Some((start_offset + requested_length as u64).min(tot)),
            (true, None) => Some(start_offset + requested_length as u64),
            (false, Some(tot)) => Some(tot),
            (false, None) => None,
        };

        let remaining = end_exclusive
            .map(|end| (end.saturating_sub(start_offset)) as i64)
            .unwrap_or(-1);

        let read_len = first_bytes.len() as u64;
        let eof = read_len == 0
            || end_exclusive
                .map(|end| start_offset + read_len >= end)
                .unwrap_or(false);

        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let sess = ActiveStreamSession {
            url,
            user_agent,
            cursor: start_offset + read_len,
            end_exclusive,
            buffer: first_bytes,
            buffer_pos: 0,
            eof,
        };

        self.sessions.lock().unwrap().insert(id, sess);
        Ok((id, remaining))
    }

    /// Reads up to `dst.len()` bytes into the caller's slice (mapped directly to Java DirectByteBuffer).
    /// Returns `0` on EOF or negative value on error.
    pub async fn read(&self, http: &Client, handle: i64, dst: &mut [u8]) -> Result<usize, String> {
        if dst.is_empty() {
            return Ok(0);
        }

        // Fast path: serve from existing in-memory 512KB chunk if available
        let fetch_params = {
            let mut map = self.sessions.lock().unwrap();
            let sess = map
                .get_mut(&handle)
                .ok_or_else(|| "Invalid stream handle".to_string())?;

            if sess.buffer_pos < sess.buffer.len() {
                let avail = sess.buffer.len() - sess.buffer_pos;
                let to_copy = avail.min(dst.len());
                dst[..to_copy]
                    .copy_from_slice(&sess.buffer[sess.buffer_pos..sess.buffer_pos + to_copy]);
                sess.buffer_pos += to_copy;
                return Ok(to_copy);
            }

            if sess.eof {
                return Ok(0);
            }

            if let Some(end) = sess.end_exclusive {
                if sess.cursor >= end {
                    sess.eof = true;
                    return Ok(0);
                }
            }

            let next_end = match sess.end_exclusive {
                Some(end) => (sess.cursor + CHUNK_SIZE - 1).min(end - 1),
                None => sess.cursor + CHUNK_SIZE - 1,
            };

            (
                sess.url.clone(),
                sess.user_agent.clone(),
                sess.cursor,
                next_end,
            )
        };

        let (url, ua, start, end) = fetch_params;
        let range_hdr = format!("bytes={start}-{end}");
        let (_, chunk) = fetch_range_chunk_with_retry(http, &url, &ua, start, &range_hdr).await?;

        let mut map = self.sessions.lock().unwrap();
        let sess = map
            .get_mut(&handle)
            .ok_or_else(|| "Stream closed during read".to_string())?;

        if chunk.is_empty() {
            sess.eof = true;
            return Ok(0);
        }

        sess.cursor += chunk.len() as u64;
        if let Some(total_end) = sess.end_exclusive {
            if sess.cursor >= total_end {
                sess.eof = true;
            }
        }

        let to_copy = chunk.len().min(dst.len());
        dst[..to_copy].copy_from_slice(&chunk[..to_copy]);
        sess.buffer = chunk;
        sess.buffer_pos = to_copy;

        Ok(to_copy)
    }

    pub fn close(&self, handle: i64) {
        self.sessions.lock().unwrap().remove(&handle);
    }
}

pub fn parse_content_range_total(header_val: &str) -> Option<u64> {
    // Format: "bytes 0-524287/14829102"
    let slash_part = header_val.split('/').nth(1)?.trim();
    if slash_part == "*" {
        None
    } else {
        slash_part.parse::<u64>().ok()
    }
}

/// Resilient 3-attempt chunked HTTP Range reader so brief 4G cell-tower handoffs while driving
/// never drop the stream or trigger ExoPlayer `Source error`.
async fn fetch_range_chunk_with_retry(
    http: &Client,
    url: &str,
    user_agent: &str,
    start_offset: u64,
    range_hdr: &str,
) -> Result<(Option<u64>, Bytes), String> {
    let mut last_err = String::from("Unknown stream error");
    for attempt in 1..=3u64 {
        let send_res = http
            .get(url)
            .header(header::USER_AGENT, user_agent)
            .header(header::RANGE, range_hdr)
            .send()
            .await;

        match send_res {
            Ok(resp)
                if resp.status().is_success() || resp.status() == StatusCode::PARTIAL_CONTENT =>
            {
                let total_size = resp
                    .headers()
                    .get(header::CONTENT_RANGE)
                    .and_then(|h| h.to_str().ok())
                    .and_then(parse_content_range_total)
                    .or_else(|| {
                        resp.content_length()
                            .map(|len| start_offset.saturating_add(len))
                    });

                match resp.bytes().await {
                    Ok(bytes) => return Ok((total_size, bytes)),
                    Err(e) => {
                        last_err = format!("Chunk payload error: {e}");
                    }
                }
            }
            Ok(resp) => {
                let code = resp.status();
                last_err = format!("Chunk HTTP status {code}");
                // Do not retry permanent 4xx client errors (except 408/429)
                if code.is_client_error()
                    && code != StatusCode::REQUEST_TIMEOUT
                    && code != StatusCode::TOO_MANY_REQUESTS
                {
                    return Err(last_err);
                }
            }
            Err(e) => {
                last_err = format!("Chunk network error: {e}");
            }
        }

        if attempt < 3 {
            tokio::time::sleep(Duration::from_millis(350 * attempt)).await;
        }
    }
    Err(last_err)
}
