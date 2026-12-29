//! Ghost Downloader 3 companion integration (`protocol v2` WebSocket RPC,
//! intent scheme classification, and per-tab in-memory media sniffing).
//!
//! Pure-Rust module with zero Android/UI dependencies so every wire message,
//! URL classifier, and sniffer rule is unit-tested on the host.
//!
//! License note: only the public JSON wire format of Ghost Downloader 3 is
//! implemented here — zero GPL-3.0 code is bundled into this MIT crate.

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

/// Ghost Downloader 3 Browser Pairing WebSocket RPC protocol version.
pub const PROTOCOL_VERSION: u32 = 2;

/// Localhost candidate ports probed by Ghost Downloader 3 (`browser_service.py`).
pub const CANDIDATE_PORTS: [u16; 5] = [14370, 24370, 34370, 44370, 38370];

/// Android package ID of the Ghost Downloader 3 companion app.
pub const GD3_PACKAGE: &str = "com.xychr.ghostdownloader";

/// Wake deep-link handled by GD3's `WakeLinkActivity`.
pub const GD3_WAKE_URI: &str = "ghostdownloader://wake";

/// Maximum sniffed media entries retained per tab (prevents unbounded RAM growth).
pub const MAX_MEDIA_PER_TAB: usize = 64;

/// User preferences for Ghost Downloader 3 integration (stored in `config.json`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct GhostDownloaderConfig {
    pub enabled: bool,
    pub auto_handoff_downloads: bool,
    pub open_as_draft: bool,
    pub port: u16,
    /// Pairing token issued by GD3 (`pair_result.token`). Never logged.
    pub pair_token: String,
}

impl Default for GhostDownloaderConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            auto_handoff_downloads: false,
            open_as_draft: false,
            port: CANDIDATE_PORTS[0],
            pair_token: String::new(),
        }
    }
}

impl GhostDownloaderConfig {
    pub fn sanitize(&mut self) {
        if self.port == 0 {
            self.port = CANDIDATE_PORTS[0];
        }
    }
}

/// A media stream or downloadable resource passively detected on a tab.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MediaCandidate {
    pub url: String,
    pub kind: String,
    pub mime: String,
    pub title: String,
    pub page_url: String,
    pub size: u64,
}

/// Classify whether `url` uses a protocol handled exclusively by Ghost Downloader 3.
pub fn is_external_download_scheme(url: &str) -> bool {
    let lower = url.trim().to_ascii_lowercase();
    [
        "magnet:",
        "ed2k://",
        "thunder://",
        "flashget://",
        "qqdl://",
        "ftp://",
        "ftps://",
    ]
    .iter()
    .any(|prefix| lower.starts_with(prefix))
}

/// Detect whether a subresource request looks like sniffable video/audio/HLS/DASH media.
/// Excludes individual streaming chunks (`.ts`, `.m4s`, `video/mp2t`, `video/iso.segment`).
pub fn classify_media(url: &str, mime: &str) -> Option<&'static str> {
    let lower_url = url.to_ascii_lowercase();
    if !lower_url.starts_with("http://") && !lower_url.starts_with("https://") {
        return None;
    }
    let lower_mime = mime.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
    let path = lower_url
        .split(['?', '#'])
        .next()
        .unwrap_or(&lower_url);

    // Explicitly skip individual media chunks belonging to HLS/DASH playlists.
    if path.ends_with(".ts")
        || path.ends_with(".m4s")
        || lower_mime == "video/mp2t"
        || lower_mime == "video/iso.segment"
    {
        return None;
    }

    if path.ends_with(".m3u8")
        || lower_mime == "application/vnd.apple.mpegurl"
        || lower_mime == "application/x-mpegurl"
        || lower_mime == "audio/mpegurl"
        || lower_mime == "audio/x-mpegurl"
    {
        return Some("m3u8");
    }
    if path.ends_with(".mpd") || lower_mime == "application/dash+xml" {
        return Some("dash");
    }
    if path.ends_with(".mp4")
        || path.ends_with(".webm")
        || path.ends_with(".mkv")
        || path.ends_with(".mov")
        || path.ends_with(".flv")
        || lower_mime.starts_with("video/")
    {
        return Some("video");
    }
    if path.ends_with(".mp3")
        || path.ends_with(".m4a")
        || path.ends_with(".aac")
        || path.ends_with(".ogg")
        || path.ends_with(".flac")
        || path.ends_with(".wav")
        || lower_mime.starts_with("audio/")
    {
        return Some("audio");
    }
    None
}

/// Build a GD3 `pair_request` message (JSON string).
pub fn pair_request_json(request_id: &str, client_version: &str) -> String {
    json!({
        "type": "pair_request",
        "requestId": request_id,
        "extensionVersion": client_version,
    })
    .to_string()
}

/// Build a GD3 `hello` handshake message (JSON string).
pub fn hello_json(request_id: &str, token: &str, client_version: &str) -> String {
    json!({
        "type": "hello",
        "requestId": request_id,
        "protocolVersion": PROTOCOL_VERSION,
        "token": token,
        "extensionVersion": client_version,
        "installType": "production",
    })
    .to_string()
}

/// Build a GD3 `create_task` message (`source`: `"download"`, `"resource"`, or `"page_media"`).
#[allow(clippy::too_many_arguments)]
pub fn create_task_json(
    request_id: &str,
    source: &str,
    url: &str,
    title: &str,
    filename: &str,
    size: u64,
    supports_range: bool,
    draft: bool,
    user_agent: &str,
    cookie: &str,
    referer: &str,
) -> String {
    let valid_source = match source {
        "download" | "resource" | "page_media" => source,
        _ => "resource",
    };

    let mut headers = Map::new();
    if !user_agent.is_empty() {
        headers.insert("user-agent".to_string(), json!(user_agent));
    }
    if !cookie.is_empty() {
        headers.insert("cookie".to_string(), json!(cookie));
    }
    if !referer.is_empty() {
        headers.insert("referer".to_string(), json!(referer));
    }

    let payload = if valid_source == "page_media" {
        json!({
            "url": url,
            "pageTitle": title,
            "headers": Value::Object(headers),
        })
    } else {
        let mut p = Map::new();
        p.insert("url".to_string(), json!(url));
        if !filename.is_empty() {
            p.insert("filename".to_string(), json!(filename));
        }
        if size > 0 {
            p.insert("size".to_string(), json!(size));
        }
        p.insert("supportsRange".to_string(), json!(supports_range));
        p.insert("headers".to_string(), Value::Object(headers));
        Value::Object(p)
    };

    json!({
        "type": "create_task",
        "requestId": request_id,
        "source": valid_source,
        "title": title,
        "draft": draft,
        "payload": payload,
    })
    .to_string()
}

/// Build a GD3 `task_action` message.
pub fn task_action_json(request_id: &str, task_id: &str, action: &str) -> String {
    json!({
        "type": "task_action",
        "requestId": request_id,
        "taskId": task_id,
        "action": action,
    })
    .to_string()
}

/// Parse an incoming GD3 WebSocket JSON message into its `(type, payload)`.
pub fn parse_gd3_message(raw: &str) -> Option<(String, Value)> {
    let val: Value = serde_json::from_str(raw).ok()?;
    let msg_type = val.get("type")?.as_str()?.to_string();
    Some((msg_type, val))
}

/// Record a sniffed media item into `list` with deduplication and bounded size.
/// Returns `true` if the item was newly added.
pub fn record_media(list: &mut Vec<MediaCandidate>, item: MediaCandidate) -> bool {
    if item.url.is_empty() || list.iter().any(|m| m.url == item.url) {
        return false;
    }
    if list.len() >= MAX_MEDIA_PER_TAB {
        list.remove(0);
    }
    list.push(item);
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_gd3_external_download_schemes() {
        for url in [
            "magnet:?xt=urn:btih:0123456789abcdef",
            "ed2k://|file|test.iso|123|abc|/",
            "thunder://QUFodHRwOi8vZXhhbXBsZS5jb20vZmlsZS56aXBaWg==",
            "flashget://test",
            "qqdl://test",
            "ftp://files.example.com/a.zip",
            "ftps://files.example.com/a.zip",
            "MAGNET:?xt=urn:btih:deadbeef",
        ] {
            assert!(is_external_download_scheme(url), "expected GD3 scheme for {url}");
        }
        for url in [
            "https://example.com/page",
            "http://example.com/file.zip",
            "rustybrowser://settings",
            "javascript:alert(1)",
            "mailto:a@b.com",
        ] {
            assert!(!is_external_download_scheme(url), "should NOT be GD3 external scheme: {url}");
        }
    }

    #[test]
    fn classifies_hls_dash_video_and_audio_media() {
        assert_eq!(classify_media("https://cdn.example/live/master.m3u8?token=x", ""), Some("m3u8"));
        assert_eq!(classify_media("https://cdn.example/stream/manifest.mpd", ""), Some("dash"));
        assert_eq!(classify_media("https://cdn.example/blob", "application/vnd.apple.mpegurl"), Some("m3u8"));
        assert_eq!(classify_media("https://cdn.example/blob", "application/dash+xml"), Some("dash"));
        assert_eq!(classify_media("https://cdn.example/video.mp4", ""), Some("video"));
        assert_eq!(classify_media("https://cdn.example/clip", "video/webm"), Some("video"));
        assert_eq!(classify_media("https://cdn.example/track.mp3", ""), Some("audio"));
        assert_eq!(classify_media("https://cdn.example/song", "audio/mpeg"), Some("audio"));
        // Ignore non-media & tiny chunk segments (.ts/.m4s segments belong to playlists).
        assert_eq!(classify_media("https://cdn.example/app.js", "text/javascript"), None);
        assert_eq!(classify_media("https://cdn.example/logo.png", "image/png"), None);
        assert_eq!(classify_media("https://cdn.example/seg_001.ts", "video/mp2t"), None);
        assert_eq!(classify_media("https://cdn.example/init.m4s", "video/iso.segment"), None);
    }

    #[test]
    fn builds_exact_gd3_protocol_v2_messages() {
        let pair: Value = serde_json::from_str(&pair_request_json("req-1", "1.0.0")).unwrap();
        assert_eq!(pair["type"], "pair_request");
        assert_eq!(pair["requestId"], "req-1");
        assert_eq!(pair["extensionVersion"], "1.0.0");

        let hello: Value = serde_json::from_str(&hello_json("req-2", "secret-tok", "1.0.0")).unwrap();
        assert_eq!(hello["type"], "hello");
        assert_eq!(hello["protocolVersion"], 2);
        assert_eq!(hello["token"], "secret-tok");
        assert_eq!(hello["installType"], "production");

        let dl: Value = serde_json::from_str(&create_task_json(
            "req-3",
            "download",
            "https://example.com/file.zip",
            "My File",
            "file.zip",
            1024,
            true,
            false,
            "rustyBrowser/1.0",
            "sid=abc",
            "https://example.com/",
        ))
        .unwrap();
        assert_eq!(dl["type"], "create_task");
        assert_eq!(dl["source"], "download");
        assert_eq!(dl["requestId"], "req-3");
        assert_eq!(dl["title"], "My File");
        assert_eq!(dl["draft"], false);
        assert_eq!(dl["payload"]["url"], "https://example.com/file.zip");
        assert_eq!(dl["payload"]["filename"], "file.zip");
        assert_eq!(dl["payload"]["size"], 1024);
        assert_eq!(dl["payload"]["supportsRange"], true);
        assert_eq!(dl["payload"]["headers"]["user-agent"], "rustyBrowser/1.0");
        assert_eq!(dl["payload"]["headers"]["cookie"], "sid=abc");
        assert_eq!(dl["payload"]["headers"]["referer"], "https://example.com/");

        let page: Value = serde_json::from_str(&create_task_json(
            "req-4",
            "page_media",
            "https://www.youtube.com/watch?v=abc",
            "Demo Video",
            "",
            0,
            false,
            true,
            "rustyBrowser/1.0",
            "",
            "",
        ))
        .unwrap();
        assert_eq!(page["source"], "page_media");
        assert_eq!(page["draft"], true);
        assert_eq!(page["payload"]["pageTitle"], "Demo Video");
        assert!(page["payload"]["headers"].get("cookie").is_none());

        let act: Value = serde_json::from_str(&task_action_json("req-5", "t-1", "toggle_pause")).unwrap();
        assert_eq!(act["type"], "task_action");
        assert_eq!(act["taskId"], "t-1");
        assert_eq!(act["action"], "toggle_pause");
    }

    #[test]
    fn parses_gd3_messages_and_deduplicates_media_with_cap() {
        let (kind, val) = parse_gd3_message(r#"{"type":"pair_result","ok":true,"token":"tok123"}"#).unwrap();
        assert_eq!(kind, "pair_result");
        assert_eq!(val["ok"], true);
        assert_eq!(val["token"], "tok123");
        assert!(parse_gd3_message("not-json").is_none());
        assert!(parse_gd3_message(r#"{"noType":true}"#).is_none());

        let mut list = Vec::new();
        let m1 = MediaCandidate {
            url: "https://cdn.example/a.m3u8".into(),
            kind: "m3u8".into(),
            mime: "".into(),
            title: "Video A".into(),
            page_url: "https://example.com".into(),
            size: 0,
        };
        assert!(record_media(&mut list, m1.clone()));
        assert!(!record_media(&mut list, m1), "duplicate URL must be ignored");
        for i in 0..(MAX_MEDIA_PER_TAB + 10) {
            let _ = record_media(
                &mut list,
                MediaCandidate {
                    url: format!("https://cdn.example/v{i}.mp4"),
                    kind: "video".into(),
                    mime: "video/mp4".into(),
                    title: format!("V{i}"),
                    page_url: "https://example.com".into(),
                    size: 0,
                },
            );
        }
        assert_eq!(list.len(), MAX_MEDIA_PER_TAB);
    }
}
