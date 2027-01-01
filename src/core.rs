//! Engine-agnostic browser orchestrator for Android (and host tests).
//!
//! Coordinates rustyBrowser's portable Rust modules (`config`, `tabs`, `memory`,
//! `energy`, `adblock::RuleEngine`, `privacy`, `navigation`, `storage::Store`,
//! `stats`, `vault::Vault`, `autofill`, `dialogs`, `zoom`, `i18n`, `ipc`,
//! `protocol`) with zero Android/JNI dependencies so everything is directly
//! unit-testable on the host.

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::adblock::{self, ContentFilter, ResourceType, RuleEngine};
use crate::branding;
use crate::config::{self, Config, Paths, Session, SessionTab, Theme};
use crate::dialogs::{Dialog, DialogGuard};
use crate::energy::{self, PowerStatus};
use crate::i18n;
use crate::ipc::{self, Capability, IpcMessage, Source};
use crate::memory::{self, SleepPolicy};
use crate::navigation::{self, OmniboxTarget};
use crate::owner_only;
use crate::platform::{self, BatteryState};
use crate::privacy;
use crate::protocol::{self, InternalPage, InternalResponse};
use crate::stats::{StatsRange, StatsRecorder};
use crate::storage::Store;
use crate::tabs::{Placement, TabId, TabManager, TabState};
use crate::vault::Vault;
use crate::zoom;

/// Startup configuration passed from Android (`MainActivity`) or host tests.
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CoreInit {
    pub files_dir: String,
    pub cache_dir: String,
    pub downloads_dir: String,
    pub system_locale: String,
    pub dark_mode: bool,
    pub battery_level: i32,
    pub charging: bool,
    pub power_save: bool,
}

/// Decision returned to Android's `shouldInterceptRequest` / navigation hooks.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum RequestAction {
    Allow,
    Block,
    Redirect,
    HttpsWarning,
}

/// Full outcome of evaluating a network or navigation request.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RequestDecision {
    pub action: RequestAction,
    pub redirect_url: Option<String>,
    pub resource_type: String,
}

/// Result of a Memory Saver / Energy Saver sleep evaluation.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SleepPlan {
    pub sleep_tab_ids: Vec<u64>,
    /// Delay in milliseconds until the next foreground check is due (or `None`
    /// when no background tab is eligible to sleep).
    pub next_check_ms: Option<i64>,
}

fn unix_now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// Infer an adblock [`ResourceType`] from Android `WebViewClient` request
/// headers (`Sec-Fetch-Dest`, `Accept`) and URL path heuristics. Defaults to
/// [`ResourceType::Other`] when unknown so fewer sites break.
pub fn infer_resource_type(
    is_main_frame: bool,
    url: &str,
    sec_fetch_dest: &str,
    accept: &str,
) -> ResourceType {
    if is_main_frame {
        return ResourceType::Document;
    }
    let dest = sec_fetch_dest.trim().to_ascii_lowercase();
    match dest.as_str() {
        "document" => return ResourceType::Document,
        "iframe" | "frame" | "embed" | "object" => return ResourceType::Subdocument,
        "script" | "worker" | "sharedworker" | "serviceworker" => return ResourceType::Script,
        "style" => return ResourceType::Stylesheet,
        "image" => return ResourceType::Image,
        "font" => return ResourceType::Font,
        "audio" | "video" | "track" => return ResourceType::Media,
        "empty" => return ResourceType::Xhr,
        _ => {}
    }
    let acc = accept.to_ascii_lowercase();
    if acc.contains("text/css") {
        return ResourceType::Stylesheet;
    }
    if acc.starts_with("image/") {
        return ResourceType::Image;
    }
    if acc.contains("javascript") {
        return ResourceType::Script;
    }
    let guessed = ResourceType::guess_from_url(url);
    if guessed != ResourceType::Other {
        return guessed;
    }
    ResourceType::Other
}

fn resource_type_name(kind: ResourceType) -> &'static str {
    match kind {
        ResourceType::Document => "document",
        ResourceType::Subdocument => "subdocument",
        ResourceType::Script => "script",
        ResourceType::Image => "image",
        ResourceType::Stylesheet => "stylesheet",
        ResourceType::Font => "font",
        ResourceType::Media => "media",
        ResourceType::Xhr => "xhr",
        ResourceType::Ping => "ping",
        ResourceType::WebSocket => "websocket",
        ResourceType::Other => "other",
    }
}

fn theme_palette(theme: Theme, dark_mode: bool) -> (&'static str, &'static str, &'static str, &'static str, bool) {
    // (bg_chrome, bg_surface, text_primary, accent_default, is_dark)
    match theme {
        Theme::CleanLight => ("#f4f6f9", "#ffffff", "#171c24", "#3b6be0", false),
        Theme::OledBlack => ("#000000", "#111214", "#eef1f6", "#5e8bff", true),
        Theme::Graphite => ("#18191c", "#23252a", "#eef1f6", "#7a9cff", true),
        Theme::Midnight => ("#0d1321", "#161f33", "#e6edf7", "#6ea8fe", true),
        Theme::NordDark => ("#2e3440", "#3b4252", "#eceff4", "#88c0d0", true),
        Theme::CatppuccinMocha => ("#1e1e2e", "#28283d", "#cdd6f4", "#89b4fa", true),
        Theme::TokyoNight => ("#1a1b26", "#24283b", "#c0caf5", "#7aa2f7", true),
        Theme::RosePine => ("#191724", "#26233a", "#e0def4", "#c4a7e7", true),
        Theme::WarmCharcoal => ("#1c1b19", "#262421", "#ece8e1", "#d49a6a", true),
        Theme::DefaultDark => ("#0d0f12", "#171a21", "#eef1f6", "#5e8bff", true),
        Theme::Custom => {
            if dark_mode {
                ("#0d0f12", "#171a21", "#eef1f6", "#5e8bff", true)
            } else {
                ("#f4f6f9", "#ffffff", "#171c24", "#3b6be0", false)
            }
        }
    }
}

/// Core stateful browser engine coordinating all portable rustyBrowser subsystems.
pub struct BrowserCore {
    pub paths: Paths,
    pub cache_dir: PathBuf,
    pub downloads_dir: PathBuf,
    pub config: Config,
    pub tabs: TabManager,
    private_tabs: HashSet<TabId>,
    temp_allowed_http: HashSet<String>,
    temp_allowed_adblock: HashSet<String>,
    private_temp_allowed_http: HashSet<String>,
    private_temp_allowed_adblock: HashSet<String>,
    sniffed_media: HashMap<TabId, Vec<crate::ghost_downloader::MediaCandidate>>,
    dialogs: HashMap<TabId, DialogGuard>,
    #[cfg(test)]
    origin_instant: Instant,
    #[cfg(test)]
    virtual_now_ms: Option<i64>,
    /// Test-only override for sleep duration (in ms) so tests do not wait 5 minutes.
    sleep_after_override_ms: Option<i64>,
    store: Store,
    vault: Option<Vault>,
    stats_recorder: StatsRecorder,
    adblock_engine: RuleEngine,
    power_status: PowerStatus,
    power_save_mode: bool,
    dark_mode: bool,
    session_seed: u64,
}

impl BrowserCore {
    /// Initialize `BrowserCore` from Android directory paths and system signals.
    /// Fails loudly if SQLite storage cannot be opened (never silently falls back
    /// to an in-memory database).
    pub fn try_new(init: CoreInit) -> Result<Self, String> {
        let files = PathBuf::from(&init.files_dir);
        let paths = Paths::from_dirs(files.join("config"), files.join("data"));
        let cache_dir = PathBuf::from(&init.cache_dir);
        let downloads_dir = PathBuf::from(&init.downloads_dir);

        owner_only::create_dir(&paths.config_dir)
            .map_err(|e| format!("failed to create config dir: {e}"))?;
        owner_only::create_dir(&paths.data_dir)
            .map_err(|e| format!("failed to create data dir: {e}"))?;
        let _ = owner_only::create_dir(&cache_dir);

        let mut cfg: Config = config::load_json_or_default(&paths.config_file());
        if !paths.config_file().exists() && !init.system_locale.is_empty() {
            cfg.language = i18n::normalize_language(&init.system_locale).to_string();
        }
        cfg.sanitize();
        if cfg.downloads.folder.is_empty() {
            cfg.downloads.folder = init.downloads_dir.clone();
        }

        let db_path = paths.storage_file();
        let _ = owner_only::prepare_file(&db_path);
        let store = Store::open(&db_path)
            .map_err(|e| format!("failed to open SQLite store at {}: {e}", db_path.display()))?;

        let power_status = PowerStatus {
            has_battery: init.battery_level >= 0,
            on_battery: !init.charging && init.battery_level >= 0,
            battery_percent: (init.battery_level >= 0 && init.battery_level <= 100)
                .then_some(init.battery_level as u8),
        };
        platform::set_battery_state(BatteryState {
            level: init.battery_level,
            charging: init.charging,
            power_save: init.power_save,
        });

        // Build adblock matcher synchronously from embedded builtin/annoyance rules + custom rules.
        let rules = adblock::rules_for_config(&cfg.adblock);
        let adblock_engine = RuleEngine::from_rules_with_custom(
            &rules,
            &cfg.adblock.custom_rules,
            cfg.adblock.cosmetic_hiding,
        );

        let now = Instant::now();
        let mut tabs = TabManager::new();

        // Restore saved normal tabs as sleeping (only active tab wakes a WebView).
        let session: Session = config::load_json_or_default(&paths.session_file());
        if cfg.performance.restore_tabs && !session.tabs.is_empty() {
            let mut restored_ids = Vec::with_capacity(session.tabs.len());
            for (idx, st) in session.tabs.iter().enumerate() {
                let sleeping = idx != session.active_index;
                let id = tabs.open(&st.url, &st.title, Placement::End, st.pinned, sleeping, now);
                restored_ids.push(id);
            }
            if let Some(&active_id) = restored_ids.get(session.active_index) {
                let _ = tabs.activate(active_id, now);
            } else if let Some(&first_id) = restored_ids.first() {
                let _ = tabs.activate(first_id, now);
            }
        }

        let seed = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos() as u64)
            .unwrap_or(0x5a5a_1234);

        Ok(Self {
            paths,
            cache_dir,
            downloads_dir,
            config: cfg,
            tabs,
            private_tabs: HashSet::new(),
            temp_allowed_http: HashSet::new(),
            temp_allowed_adblock: HashSet::new(),
            private_temp_allowed_http: HashSet::new(),
            private_temp_allowed_adblock: HashSet::new(),
            sniffed_media: HashMap::new(),
            dialogs: HashMap::new(),
            #[cfg(test)]
            origin_instant: now,
            #[cfg(test)]
            virtual_now_ms: None,
            sleep_after_override_ms: None,
            store,
            vault: None,
            stats_recorder: StatsRecorder::new(false),
            adblock_engine,
            power_status,
            power_save_mode: init.power_save,
            dark_mode: init.dark_mode,
            session_seed: seed,
        })
    }

    pub fn new(init: CoreInit) -> Self {
        Self::try_new(init).expect("BrowserCore initialization failed")
    }

    fn now_instant(&self) -> Instant {
        #[cfg(test)]
        if let Some(ms) = self.virtual_now_ms
            && ms >= 0
        {
            return self.origin_instant + Duration::from_millis(ms as u64);
        }
        Instant::now()
    }

    pub fn is_private(&self, tab_id: TabId) -> bool {
        self.private_tabs.contains(&tab_id)
    }

    /// Persist `config.json` atomically.
    pub fn save_config(&self) {
        let _ = config::save_json(&self.paths.config_file(), &self.config);
    }

    /// Flush non-private statistics delta to SQLite.
    pub fn flush_stats(&mut self) {
        if let Some(delta) = self.stats_recorder.take_delta() {
            let _ = self.store.record_stats_delta(&delta);
        }
    }

    /// Save normal tabs to `session.json`. Strictly excludes ALL private tabs.
    pub fn save_session(&self) {
        let mut normal_tabs = Vec::new();
        let active_id = self.tabs.active_id();
        let mut active_index = 0usize;
        for tab in self.tabs.tabs() {
            if self.is_private(tab.id) {
                continue;
            }
            if Some(tab.id) == active_id {
                active_index = normal_tabs.len();
            }
            normal_tabs.push(SessionTab {
                url: tab.url.clone(),
                title: tab.title.clone(),
                pinned: tab.pinned,
                scroll: tab.scroll.map(|(x, y)| [x, y]),
                group: None,
                omnibox_draft: None,
                search_draft: None,
            });
        }
        let session = Session {
            tabs: normal_tabs,
            active_index,
            groups: Vec::new(),
            restart: false,
            maximized: false,
        };
        let _ = config::save_json(&self.paths.session_file(), &session);
    }

    /// Rebuild adblock engine after rule/config change.
    pub fn rebuild_adblock(&mut self) {
        let rules = adblock::rules_for_config(&self.config.adblock);
        self.adblock_engine = RuleEngine::from_rules_with_custom(
            &rules,
            &self.config.adblock.custom_rules,
            self.config.adblock.cosmetic_hiding,
        );
    }

    /// Open a new tab (normal or private) and make it active.
    pub fn new_tab(&mut self, url: Option<&str>, private: bool) -> u64 {
        let target = url
            .map(|u| protocol::display_url_of(u))
            .unwrap_or_else(|| format!("{}://newtab", branding::PROTOCOL_SCHEME));
        let now = self.now_instant();
        let id = self.tabs.open(&target, "", Placement::End, false, false, now);
        if private {
            self.private_tabs.insert(id);
        }
        let _ = self.tabs.activate(id, now);
        id
    }

    /// Close a tab and return the updated tabs JSON.
    pub fn close_tab(&mut self, id: u64) -> String {
        let now = self.now_instant();
        self.private_tabs.remove(&id);
        if self.private_tabs.is_empty() {
            self.private_temp_allowed_http.clear();
            self.private_temp_allowed_adblock.clear();
        }
        self.dialogs.remove(&id);
        self.sniffed_media.remove(&id);
        let _ = self.tabs.close(id, now);
        self.list_tabs_json()
    }

    /// Close every private tab immediately.
    pub fn close_private_tabs(&mut self) -> String {
        let ids: Vec<TabId> = self.private_tabs.drain().collect();
        self.private_temp_allowed_http.clear();
        self.private_temp_allowed_adblock.clear();
        let now = self.now_instant();
        for id in ids {
            self.dialogs.remove(&id);
            self.sniffed_media.remove(&id);
            let _ = self.tabs.close(id, now);
        }
        self.list_tabs_json()
    }

    /// Activate a tab (waking it if sleeping) and return its metadata JSON.
    pub fn activate_tab(&mut self, id: u64) -> String {
        let now = self.now_instant();
        let _ = self.tabs.activate(id, now);
        self.tabs
            .get(id)
            .map(|t| {
                json!({
                    "id": t.id,
                    "url": t.url,
                    "loadUrl": self.resolve_load_url(&t.url),
                    "title": t.title,
                    "private": self.is_private(t.id),
                })
                .to_string()
            })
            .unwrap_or_else(|| "{}".to_string())
    }

    fn resolve_load_url(&self, display_url: &str) -> String {
        protocol::load_url_of(display_url).unwrap_or_else(|| display_url.to_string())
    }

    /// Resolve omnibox text (URL, internal `rustybrowser://` page, or search query).
    pub fn navigate_input(&mut self, tab_id: u64, input: &str) -> String {
        let trimmed = input.trim();
        if trimmed.is_empty() {
            return json!({"action": "noop"}).to_string();
        }
        if let Some(load) = protocol::load_url_of(trimmed) {
            let display = protocol::display_url_of(&load);
            self.tabs.set_url(tab_id, &display);
            if display == "rustybrowser://newtab" {
                return json!({"action": "newtab", "displayUrl": display}).to_string();
            }
            return json!({"action": "load", "url": load, "displayUrl": display}).to_string();
        }
        let target = match navigation::resolve_input(
            trimmed,
            self.config.search.engine,
            &self.config.search.custom_url,
        ) {
            Some(OmniboxTarget::Url(u)) | Some(OmniboxTarget::Search(u)) => u,
            Some(OmniboxTarget::Refused(reason)) => {
                return json!({"action": "refused", "reason": reason}).to_string();
            }
            None => return json!({"action": "noop"}).to_string(),
        };
        let cleaned = if self.config.privacy.strip_tracking_params {
            privacy::strip_tracking_params(&target)
        } else {
            target
        };
        let temp_http = if self.is_private(tab_id) {
            &self.private_temp_allowed_http
        } else {
            &self.temp_allowed_http
        };
        let final_url = privacy::https_upgrade_target(
            &cleaned,
            self.config.privacy.https_only,
            temp_http,
            &self.config.privacy.site_exceptions,
        )
        .unwrap_or(cleaned);
        self.tabs.set_url(tab_id, &final_url);
        json!({
            "action": "load",
            "url": final_url,
            "displayUrl": protocol::display_url_of(&final_url),
            "extraHeaders": self.privacy_request_headers(),
        })
        .to_string()
    }

    /// Optional privacy headers attached to main-frame `loadUrl(url, extraHeaders)`.
    pub fn privacy_request_headers(&self) -> Value {
        let mut map = serde_json::Map::new();
        if self.config.privacy.global_privacy_control {
            map.insert("Sec-GPC".to_string(), json!("1"));
        }
        if self.config.privacy.do_not_track {
            map.insert("DNT".to_string(), json!("1"));
        }
        Value::Object(map)
    }

    /// JSON string of `Sec-GPC` / `DNT` headers for Kotlin tab restore & redirect loads.
    pub fn privacy_headers_json(&self) -> String {
        self.privacy_request_headers().to_string()
    }

    /// Mark a page navigation started.
    pub fn on_page_started(&mut self, tab_id: u64, url: &str) {
        let display = protocol::display_url_of(url);
        self.tabs.set_url(tab_id, &display);
        self.tabs.set_loading(tab_id, true);
        if let Some(tab) = self.tabs.get_mut(tab_id) {
            tab.blocked = 0;
        }
        self.sniffed_media.remove(&tab_id);
        self.dialogs.entry(tab_id).or_default().new_page();
    }

    /// Mark a page finished; records history and stats for non-private HTTP(S) pages.
    pub fn on_page_finished(&mut self, tab_id: u64, url: &str, title: &str) -> String {
        let display = protocol::display_url_of(url);
        self.tabs.set_url(tab_id, &display);
        self.tabs.set_title(tab_id, title);
        self.tabs.set_loading(tab_id, false);
        if !self.is_private(tab_id) && (url.starts_with("http://") || url.starts_with("https://")) {
            let _ = self.store.record_visit(url, title, unix_now());
            self.stats_recorder.record_page_visit(url);
            self.flush_stats();
        }
        json!({
            "displayUrl": display,
            "security": format!("{:?}", navigation::security_of(&display)).to_lowercase(),
            "bookmarked": !self.is_private(tab_id) && self.store.is_bookmarked(&display).unwrap_or(false),
            "blocked": self.tabs.get(tab_id).map(|t| t.blocked).unwrap_or(0),
        })
        .to_string()
    }

    /// Update per-tab audio playback state and recalculate next sleep deadline.
    pub fn on_audio_changed(&mut self, tab_id: u64, playing: bool) -> SleepPlan {
        if let Some(tab) = self.tabs.get_mut(tab_id) {
            tab.playing_audio = playing;
        }
        self.evaluate_sleep_internal(self.now_instant(), false)
    }

    /// Update battery / power-save state from Android signals and re-evaluate sleep plan.
    pub fn on_battery_changed(&mut self, level: i32, charging: bool, power_save: bool) -> SleepPlan {
        self.power_status = PowerStatus {
            has_battery: level >= 0,
            on_battery: !charging && level >= 0,
            battery_percent: (level >= 0 && level <= 100).then_some(level as u8),
        };
        self.power_save_mode = power_save;
        platform::set_battery_state(BatteryState { level, charging, power_save });
        self.evaluate_sleep_internal(self.now_instant(), false)
    }

    /// Evaluate a network or navigation request against tracking-param stripping,
    /// HTTPS-Only, and rustyBrowser's Rust `adblock::RuleEngine` (with same-site guard).
    #[allow(clippy::too_many_arguments)]
    pub fn check_request(
        &mut self,
        tab_id: u64,
        is_main_frame: bool,
        method: &str,
        url: &str,
        first_party: &str,
        sec_fetch_dest: &str,
        accept: &str,
    ) -> RequestDecision {
        let kind = infer_resource_type(is_main_frame, url, sec_fetch_dest, accept);
        let rtype = resource_type_name(kind).to_string();

        // Strictly check exact internal origin (never matches `https://rustybrowser.internal.evil.com`).
        if protocol::is_internal_origin_url(url) {
            return RequestDecision {
                action: RequestAction::Allow,
                redirect_url: None,
                resource_type: rtype,
            };
        }

        let is_http = url.starts_with("http://") || url.starts_with("https://");
        if !is_http {
            return RequestDecision {
                action: RequestAction::Allow,
                redirect_url: None,
                resource_type: rtype,
            };
        }

        let private = self.is_private(tab_id);
        let method_upper = method.trim().to_ascii_uppercase();
        let temp_http = if private {
            &self.private_temp_allowed_http
        } else {
            &self.temp_allowed_http
        };
        let temp_adblock = if private {
            &self.private_temp_allowed_adblock
        } else {
            &self.temp_allowed_adblock
        };

        if is_main_frame {
            // HTTPS-Only: NEVER replay POST bodies on plain HTTP — route to interstitial.
            if method_upper != "GET" && method_upper != "HEAD" {
                if privacy::https_upgrade_target(
                    url,
                    self.config.privacy.https_only,
                    temp_http,
                    &self.config.privacy.site_exceptions,
                )
                .is_some()
                {
                    let encoded = percent_encoding::utf8_percent_encode(
                        url,
                        percent_encoding::NON_ALPHANUMERIC,
                    )
                    .to_string();
                    return RequestDecision {
                        action: RequestAction::HttpsWarning,
                        redirect_url: Some(format!(
                            "{}/https-warning/?url={encoded}",
                            protocol::INTERNAL_ORIGIN
                        )),
                        resource_type: rtype,
                    };
                }
                return RequestDecision {
                    action: RequestAction::Allow,
                    redirect_url: None,
                    resource_type: rtype,
                };
            }

            // Tracking-parameter stripping on main-frame GET.
            let mut next = url.to_string();
            let mut changed = false;
            if self.config.privacy.strip_tracking_params {
                let stripped = privacy::strip_tracking_params(&next);
                if stripped != next {
                    next = stripped;
                    changed = true;
                    if !private {
                        self.stats_recorder.record_params_stripped(1);
                    }
                }
            }

            // HTTPS-Only upgrade on main-frame GET.
            if let Some(upgraded) = privacy::https_upgrade_target(
                &next,
                self.config.privacy.https_only,
                temp_http,
                &self.config.privacy.site_exceptions,
            ) {
                next = upgraded;
                changed = true;
                if !private {
                    self.stats_recorder.record_https_upgrade();
                }
            }

            if changed {
                return RequestDecision {
                    action: RequestAction::Redirect,
                    redirect_url: Some(next),
                    resource_type: rtype,
                };
            }
            return RequestDecision {
                action: RequestAction::Allow,
                redirect_url: None,
                resource_type: rtype,
            };
        }

        // Subresource ad & tracker blocking.
        if !self.config.privacy.ad_blocker || !self.config.adblock.enabled {
            return RequestDecision {
                action: RequestAction::Allow,
                redirect_url: None,
                resource_type: rtype,
            };
        }
        let source = if first_party.is_empty() { url } else { first_party };
        if let Some(host) = navigation::host_of(source)
            && (self
                .config
                .privacy
                .paused_sites
                .iter()
                .any(|p| p.eq_ignore_ascii_case(&host))
                || temp_adblock.contains(&host.to_ascii_lowercase()))
        {
            return RequestDecision {
                action: RequestAction::Allow,
                redirect_url: None,
                resource_type: rtype,
            };
        }

        if self.adblock_engine.should_block(url, source, kind) {
            if let Some(tab) = self.tabs.get_mut(tab_id) {
                tab.blocked = tab.blocked.saturating_add(1);
            }
            if !private {
                let dom = navigation::host_of(url);
                let is_tracker = !adblock::same_site(url, source);
                // Record in memory; flushed on page finish / saveSession / getStats / shutdown
                // to avoid blocking WebView IO threads with synchronous SQLite commits.
                self.stats_recorder.record_ad_blocked(dom.as_deref(), is_tracker);
            }
            return RequestDecision {
                action: RequestAction::Block,
                redirect_url: None,
                resource_type: rtype,
            };
        }

        RequestDecision {
            action: RequestAction::Allow,
            redirect_url: None,
            resource_type: rtype,
        }
    }

    /// Build the effective `SleepPolicy` factoring in Energy Saver and test overrides.
    fn sleep_policy(&self) -> (SleepPolicy, Option<Duration>) {
        let energy_on = self.power_save_mode
            || energy::is_active(self.config.performance.energy_saver.mode, self.power_status);
        let policy = SleepPolicy {
            enabled: self.config.performance.memory_saver,
            after: self.config.performance.sleep_after,
            keep_pinned_awake: self.config.performance.keep_pinned_awake,
        };
        let base_mins = policy.after.duration().map(|d| d.as_secs() / 60);
        let effective_duration = if let Some(ms) = self.sleep_after_override_ms {
            Some(Duration::from_millis(ms.max(0) as u64))
        } else {
            energy::effective_sleep_minutes(base_mins, energy_on)
                .map(|m| Duration::from_secs(m * 60))
        };
        (policy, effective_duration)
    }

    /// Evaluate which background tabs should be destroyed by Memory Saver now,
    /// and when the single cancellable foreground timer should next fire.
    /// Always uses monotonic `Instant::now()` in production so device uptime
    /// never skews deadlines.
    pub fn evaluate_sleep_now(&mut self, low_memory: bool) -> SleepPlan {
        let now = self.now_instant();
        self.evaluate_sleep_internal(now, low_memory)
    }

    #[cfg(test)]
    pub fn evaluate_sleep(&mut self, now_ms: i64, low_memory: bool) -> SleepPlan {
        self.virtual_now_ms = Some(now_ms);
        let now = self.now_instant();
        self.evaluate_sleep_internal(now, low_memory)
    }

    fn evaluate_sleep_internal(&mut self, now: Instant, low_memory: bool) -> SleepPlan {
        let (policy, effective_limit) = self.sleep_policy();
        let due: Vec<TabId> = if low_memory {
            memory::tabs_to_sleep_now(self.tabs.tabs(), &policy)
        } else if let Some(limit) = effective_limit {
            if !policy.enabled {
                Vec::new()
            } else {
                self.tabs
                    .tabs()
                    .iter()
                    .filter(|t| {
                        t.state == TabState::Background
                            && !(t.pinned && policy.keep_pinned_awake)
                            && !t.playing_audio
                    })
                    .filter(|t| now.saturating_duration_since(t.last_active_at) >= limit)
                    .map(|t| t.id)
                    .collect()
            }
        } else {
            memory::tabs_due_for_sleep(self.tabs.tabs(), &policy, now)
        };

        for &id in &due {
            self.tabs.set_sleeping(id);
        }

        // Compute next due deadline strictly for remaining eligible non-audio background tabs.
        let next_check_ms = if policy.enabled {
            effective_limit.and_then(|limit| {
                self.tabs
                    .tabs()
                    .iter()
                    .filter(|t| {
                        t.state == TabState::Background
                            && !(t.pinned && policy.keep_pinned_awake)
                            && !t.playing_audio
                    })
                    .map(|t| {
                        let elapsed = now.saturating_duration_since(t.last_active_at);
                        limit.saturating_sub(elapsed).as_millis() as i64
                    })
                    .min()
                    .map(|ms| ms.max(1_000))
            })
        } else {
            None
        };

        SleepPlan { sleep_tab_ids: due, next_check_ms }
    }

    /// Return conditional cosmetic CSS & JS shields for `url` (0 bytes JS when disabled).
    pub fn page_scripts_for(&self, tab_id: TabId, url: &str) -> String {
        if !url.starts_with("http://") && !url.starts_with("https://") {
            return json!({"css": "", "js": ""}).to_string();
        }
        let host = navigation::host_of(url);
        let mut js = privacy::build_protection_script(
            &self.config.privacy,
            host.as_deref(),
            self.session_seed,
        );
        if self.config.privacy.ad_blocker && self.config.adblock.enabled {
            let yt = crate::video_ads::script(
                self.session_seed,
                &self.config.adblock,
                &self.config.privacy.paused_sites,
            );
            if !yt.is_empty() {
                if !js.is_empty() {
                    js.push('\n');
                }
                js.push_str(&yt);
            }
        }
        let css = if self.config.privacy.ad_blocker && self.config.adblock.cosmetic_hiding {
            self.adblock_engine.cosmetic_css_for(url).unwrap_or_default()
        } else {
            String::new()
        };
        json!({
            "css": css,
            "js": js,
            "audioHook": true,
            "autofillEnabled": self.config.autofill.passwords_enabled && !self.is_private(tab_id),
        })
        .to_string()
    }

    /// Serve `https://rustybrowser.internal/*` requests directly from embedded minified assets.
    pub fn serve_internal(&self, url: &str) -> Option<InternalResponse> {
        protocol::serve_path(url, &self.config.language)
    }

    /// Strictly capability-checked IPC handler for internal pages.
    /// Rejects subframes (`!is_main_frame`) and any URL not matching an internal page.
    pub fn handle_ipc(
        &mut self,
        tab_id: u64,
        actual_url: &str,
        is_main_frame: bool,
        body: &str,
    ) -> String {
        if !is_main_frame {
            return json!({"ok": false, "error": "denied: subframe IPC is forbidden"}).to_string();
        }
        let display = protocol::display_url_of(actual_url);
        let cap = Capability::of(Source::Tab(tab_id), &display);
        if cap == Capability::Web {
            return json!({"ok": false, "error": "denied: non-internal origin"}).to_string();
        }

        let msg = match ipc::authorize(cap, body, None) {
            Ok(m) => m,
            Err(reason) => {
                return json!({"ok": false, "error": format!("denied: {reason:?}")}).to_string();
            }
        };

        let private = self.is_private(tab_id);
        match msg {
            IpcMessage::VaultSavePassword { entry } => {
                if private {
                    return json!({"type": "vaultSaved", "kind": "password", "ok": false, "error": "vault is disabled in Private Browsing"})
                        .to_string();
                }
                match self.with_vault(|v| v.save_password(&entry)) {
                    Ok(saved) => json!({"type": "vaultSaved", "kind": "password", "ok": true, "entry": saved}).to_string(),
                    Err(e) => json!({"type": "vaultSaved", "kind": "password", "ok": false, "error": e}).to_string(),
                }
            }
            IpcMessage::VaultDeletePassword { id } => {
                if private {
                    return json!({"type": "vaultDeleted", "kind": "password", "ok": false, "id": id, "error": "vault is disabled in Private Browsing"})
                        .to_string();
                }
                match self.with_vault(|v| v.delete_password(id)) {
                    Ok(_) => json!({"type": "vaultDeleted", "kind": "password", "ok": true, "id": id}).to_string(),
                    Err(e) => json!({"type": "vaultDeleted", "kind": "password", "ok": false, "id": id, "error": e}).to_string(),
                }
            }
            IpcMessage::VaultList => {
                if private {
                    return json!({"type": "vaultData", "ok": false, "isPrivate": true, "error": "vault is disabled in Private Browsing", "passwords": []})
                        .to_string();
                }
                match self.with_vault(|v| {
                    Ok(json!({
                        "type": "vaultData",
                        "ok": true,
                        "isPrivate": false,
                        "passwords": v.list_passwords()?,
                        "payments": v.list_payments()?,
                        "contacts": v.list_contacts()?,
                        "documents": v.list_documents()?,
                    }))
                }) {
                    Ok(data) => data.to_string(),
                    Err(e) => json!({"type": "vaultData", "ok": false, "isPrivate": false, "error": e, "passwords": []}).to_string(),
                }
            }
            IpcMessage::GetHistory { query, offset } => {
                let page_size = 100usize;
                let mut entries = self
                    .store
                    .history(&query, page_size + 1, offset)
                    .unwrap_or_default();
                let more = entries.len() > page_size;
                entries.truncate(page_size);
                json!({
                    "type": "history",
                    "ok": true,
                    "query": query,
                    "offset": offset,
                    "entries": entries,
                    "more": more,
                })
                .to_string()
            }
            IpcMessage::DeleteHistory { url } => {
                if private {
                    return json!({"ok": false, "error": "denied in Private Browsing"}).to_string();
                }
                let _ = self.store.delete_history_url(&url);
                json!({"ok": true}).to_string()
            }
            IpcMessage::GetBookmarks { query } => {
                let items = self.store.bookmarks(&query).unwrap_or_default();
                let folders = self.store.list_bookmark_folders();
                json!({"type": "bookmarks", "ok": true, "items": items, "folders": folders}).to_string()
            }
            IpcMessage::GetBookmarkFolders => {
                let folders = self.store.list_bookmark_folders();
                json!({"type": "bookmarkFolders", "ok": true, "folders": folders}).to_string()
            }
            IpcMessage::RemoveBookmark { url } => {
                if private {
                    return json!({"ok": false, "error": "denied in Private Browsing"}).to_string();
                }
                let _ = self.store.remove_bookmark(&url);
                json!({"type": "bookmarksChanged", "ok": true}).to_string()
            }
            IpcMessage::GetDownloads => {
                let items = self.store.downloads(200).unwrap_or_default();
                json!({"type": "downloads", "ok": true, "items": items}).to_string()
            }
            IpcMessage::RemoveDownload { id } => {
                if private {
                    return json!({"ok": false, "error": "denied in Private Browsing"}).to_string();
                }
                if let Some(num) = id.strip_prefix('d').and_then(|s| s.parse::<i64>().ok()) {
                    let _ = self.store.remove_download(num);
                }
                json!({"ok": true}).to_string()
            }
            IpcMessage::GetStats { range } => {
                self.flush_stats();
                let r = StatsRange::parse(&range);
                let snap = self.store.query_stats(r).ok();
                json!({"type": "statsData", "ok": true, "stats": snap}).to_string()
            }
            IpcMessage::ResetStats { .. } => {
                if private {
                    return json!({"ok": false, "error": "denied in Private Browsing"}).to_string();
                }
                let _ = self.store.reset_stats();
                json!({"type": "statsReset", "ok": true}).to_string()
            }
            IpcMessage::GetState => {
                self.flush_stats();
                let stats_snap = self.store.query_stats(StatsRange::All).ok();
                let target_url = actual_url
                    .split_once('?')
                    .and_then(|(_, q)| q.split('&').find_map(|kv| kv.strip_prefix("url=")))
                    .map(|u| percent_encoding::percent_decode_str(u).decode_utf8_lossy().into_owned())
                    .unwrap_or_default();
                json!({
                    "type": "state",
                    "ok": true,
                    "config": &self.config,
                    "appearance": &self.config.appearance,
                    "isPrivate": private,
                    "targetUrl": target_url,
                    "stats": stats_snap,
                    "name": branding::APP_NAME,
                    "version": branding::APP_VERSION,
                    "displayVersion": branding::display_version(),
                    "codename": branding::CODENAME,
                    "channel": branding::channel_name(),
                    "repo": branding::REPOSITORY_URL,
                })
                .to_string()
            }
            IpcMessage::SaveConfig { config: new_cfg } => {
                if private {
                    return json!({"ok": false, "error": "cannot modify settings from Private Browsing"}).to_string();
                }
                self.config = *new_cfg;
                self.config.sanitize();
                self.rebuild_adblock();
                self.save_config();
                json!({"type": "state", "ok": true, "config": &self.config, "appearance": &self.config.appearance}).to_string()
            }
            IpcMessage::HttpsWarningAction { action, url } => {
                match action {
                    ipc::HttpsWarningAction::ContinueOnce | ipc::HttpsWarningAction::AllowSite => {
                        if !url.starts_with("http://") && !url.starts_with("https://") {
                            return json!({"ok": false, "error": "invalid target scheme"}).to_string();
                        }
                        if matches!(action, ipc::HttpsWarningAction::AllowSite) && private {
                            return json!({"ok": false, "error": "cannot save site exception in Private Browsing"}).to_string();
                        }
                        if let Some(host) = navigation::host_of(&url) {
                            let key = host.to_ascii_lowercase();
                            if matches!(action, ipc::HttpsWarningAction::AllowSite) {
                                self.config
                                    .privacy
                                    .site_exceptions
                                    .entry(key)
                                    .or_default()
                                    .allow_http = true;
                                self.save_config();
                            } else if private {
                                self.private_temp_allowed_http.insert(key);
                            } else {
                                self.temp_allowed_http.insert(key);
                            }
                        }
                        json!({"ok": true, "action": "load", "url": url}).to_string()
                    }
                    ipc::HttpsWarningAction::Back => json!({"ok": true, "action": "back"}).to_string(),
                }
            }
            IpcMessage::CompleteOnboarding => {
                if private {
                    return json!({"ok": false, "error": "cannot modify onboarding in Private Browsing"}).to_string();
                }
                self.config.onboarding_completed = true;
                self.save_config();
                json!({"ok": true}).to_string()
            }
            IpcMessage::ErrorPageAction { action } => {
                let failed_url = actual_url
                    .split_once('?')
                    .and_then(|(_, q)| q.split('&').find_map(|kv| kv.strip_prefix("url=")))
                    .map(|u| percent_encoding::percent_decode_str(u).decode_utf8_lossy().into_owned())
                    .filter(|u| u.starts_with("http://") || u.starts_with("https://"));
                match action.as_str() {
                    "retry" => match failed_url {
                        Some(u) => json!({"ok": true, "action": "load", "url": u}).to_string(),
                        None => json!({"ok": true, "action": "reload"}).to_string(),
                    },
                    "back" => json!({"ok": true, "action": "back"}).to_string(),
                    "allowOnce" => {
                        if let Some(ref u) = failed_url
                            && let Some(host) = navigation::host_of(u)
                        {
                            let key = host.to_ascii_lowercase();
                            if private {
                                self.private_temp_allowed_adblock.insert(key);
                            } else {
                                self.temp_allowed_adblock.insert(key);
                            }
                        }
                        match failed_url {
                            Some(u) => json!({"ok": true, "action": "load", "url": u}).to_string(),
                            None => json!({"ok": true, "action": "allowOnce"}).to_string(),
                        }
                    }
                    _ => json!({"ok": false, "error": "unsupported error action"}).to_string(),
                }
            }
            IpcMessage::CheckForUpdates | IpcMessage::CheckUpdatesChannel { .. } | IpcMessage::ShowUpdate | IpcMessage::InstallUpdate => {
                json!({
                    "ok": true,
                    "action": "checkUpdates",
                    "releasesUrl": branding::releases_page_url(),
                    "apiUrl": branding::releases_api_url(),
                })
                .to_string()
            }
            IpcMessage::OpenUpdateRelease => {
                json!({
                    "ok": true,
                    "action": "load",
                    "url": branding::releases_page_url(),
                })
                .to_string()
            }
            _ => json!({"ok": false, "error": "unsupported command on Android"}).to_string(),
        }
    }

    fn with_vault<T, F: FnOnce(&mut Vault) -> Result<T, String>>(
        &mut self,
        f: F,
    ) -> Result<T, String> {
        if self.vault.is_none() {
            let v = Vault::open(&self.paths.data_dir, false)
                .map_err(|e| format!("failed to open vault: {e:?}"))?;
            self.vault = Some(v);
        }
        f(self.vault.as_mut().unwrap())
    }

    /// JSON list of all open tabs for `TabSwitcherSheet`.
    pub fn list_tabs_json(&self) -> String {
        let active = self.tabs.active_id();
        let items: Vec<Value> = self
            .tabs
            .tabs()
            .iter()
            .map(|t| {
                json!({
                    "id": t.id,
                    "url": t.url,
                    "title": t.title,
                    "pinned": t.pinned,
                    "sleeping": t.state == TabState::Sleeping,
                    "active": Some(t.id) == active,
                    "private": self.is_private(t.id),
                    "playingAudio": t.playing_audio,
                    "blocked": t.blocked,
                })
            })
            .collect();
        json!({"tabs": items, "activeId": active}).to_string()
    }

    /// Theme color tokens synced to Kotlin native chrome (`ChromeBarView`, `NewTabView`, bars).
    pub fn theme_tokens_json(&self) -> String {
        let (bg, surface, text, default_accent, is_dark) =
            theme_palette(self.config.appearance.theme, self.dark_mode);
        let accent = if config::is_hex_color(&self.config.appearance.accent_color) {
            self.config.appearance.accent_color.as_str()
        } else {
            default_accent
        };
        json!({
            "bg": bg,
            "surface": surface,
            "text": text,
            "accent": accent,
            "dark": is_dark,
            "corners": format!("{:?}", self.config.appearance.corner_style).to_lowercase(),
            "frostedGlass": self.config.appearance.frosted_glass,
            "uiScale": self.config.appearance.ui_scale,
        })
        .to_string()
    }

    /// State powering the native zero-WebView `NewTabView.kt`.
    pub fn new_tab_state_json(&self) -> String {
        json!({
            "appName": branding::APP_NAME,
            "quickLinks": &self.config.quick_links,
            "showClock": self.config.new_tab.show_clock,
            "clock24h": self.config.new_tab.clock_24h,
            "showGreeting": self.config.new_tab.show_greeting,
            "greetingText": &self.config.new_tab.greeting_text,
            "showSearch": self.config.new_tab.show_search,
            "backgroundMode": format!("{:?}", self.config.new_tab.background_mode).to_lowercase(),
            "gradientPreset": self.config.new_tab.gradient_preset,
            "linksColumns": self.config.new_tab.links_columns,
            "linksShape": format!("{:?}", self.config.new_tab.links_shape).to_lowercase(),
            "hideCustomizeTrigger": self.config.new_tab.hide_customize_trigger,
            "searchEngine": format!("{:?}", self.config.search.engine),
            "language": &self.config.language,
            "theme": serde_json::from_str::<Value>(&self.theme_tokens_json()).unwrap_or(Value::Null),
        })
        .to_string()
    }

    /// Add a shortcut to `config.quick_links` (normal mode only) and return updated New Tab state.
    pub fn add_quick_link(&mut self, title: &str, url: &str) -> String {
        let t = title.trim();
        let u = url.trim();
        let full_url = if u.starts_with("http://") || u.starts_with("https://") {
            u.to_string()
        } else {
            format!("https://{u}")
        };
        if !t.is_empty()
            && full_url.len() > 8
            && self.config.quick_links.len() < config::MAX_QUICK_LINKS
            && !self.config.quick_links.iter().any(|q| q.url.eq_ignore_ascii_case(&full_url))
        {
            self.config.quick_links.push(config::QuickLink {
                title: t.chars().take(40).collect(),
                url: full_url,
            });
            self.config.sanitize();
            self.save_config();
        }
        self.new_tab_state_json()
    }

    /// Remove a shortcut by URL from `config.quick_links` and return updated New Tab state.
    pub fn remove_quick_link(&mut self, url: &str) -> String {
        let target = url.trim();
        let before = self.config.quick_links.len();
        self.config.quick_links.retain(|q| !q.url.eq_ignore_ascii_case(target));
        if self.config.quick_links.len() != before {
            self.save_config();
        }
        self.new_tab_state_json()
    }

    /// Ranked omnibox suggestions from SQLite history & bookmarks.
    pub fn omnibox_suggestions_json(&self, query: &str) -> String {
        let q = query.trim();
        let items = self.store.suggest(q, 8).unwrap_or_default();
        json!({"suggestions": items}).to_string()
    }

    /// Toggle bookmark on current tab's URL (no-op in Private Mode or non-HTTP(S) URLs).
    pub fn toggle_bookmark(&mut self, tab_id: u64, url: &str, title: &str) -> bool {
        if self.is_private(tab_id) {
            return false;
        }
        if !url.starts_with("http://") && !url.starts_with("https://") {
            return false;
        }
        let display = protocol::display_url_of(url);
        if self.store.is_bookmarked(&display).unwrap_or(false) {
            let _ = self.store.remove_bookmark(&display);
            false
        } else {
            let _ = self.store.add_bookmark(&display, title, unix_now());
            true
        }
    }

    /// Step zoom level for a host and persist to SQLite.
    pub fn set_tab_zoom(&mut self, tab_id: u64, delta: i8) -> f64 {
        let private = self.is_private(tab_id);
        let current = self.tabs.get(tab_id).map(|t| t.zoom).unwrap_or(1.0);
        let next = zoom::clamp(zoom::step(current, delta));
        let host = if let Some(tab) = self.tabs.get_mut(tab_id) {
            tab.zoom = next;
            if !private { navigation::host_of(&tab.url) } else { None }
        } else {
            None
        };
        if let Some(h) = host {
            let _ = self.store.set_zoom(&h, next);
        }
        next
    }

    /// Evaluate whether a JS `alert`/`confirm`/`prompt` should be suppressed.
    pub fn dialog_policy(&mut self, tab_id: u64) -> &'static str {
        let now = self.now_instant();
        match self.dialogs.entry(tab_id).or_default().opens(now) {
            Dialog::Plain => "plain",
            Dialog::WithChoice => "withChoice",
            Dialog::Refused => "refused",
        }
    }

    /// Record user's choice from a repeated JS dialog prompt.
    pub fn dialog_closed(&mut self, tab_id: u64, refuse_more: bool) {
        let now = self.now_instant();
        self.dialogs.entry(tab_id).or_default().closed(now, refuse_more);
    }

    /// Record a non-private download in SQLite history.
    pub fn record_download(&mut self, tab_id: u64, url: &str, path: &str, file_name: &str) -> i64 {
        if self.is_private(tab_id) {
            return -1;
        }
        self.store.add_download(url, path, file_name, unix_now()).unwrap_or(-1)
    }

    /// Finish a non-private download record in SQLite.
    pub fn finish_download(&mut self, id: i64, ok: bool, received: u64, _total: u64, final_path: Option<&str>) {
        if id < 0 {
            return;
        }
        let state = if ok {
            crate::storage::DownloadState::Completed
        } else {
            crate::storage::DownloadState::Failed
        };
        let _ = self
            .store
            .finish_download(id, state, final_path, received as i64, unix_now());
    }

    /// Summary stats JSON for `stats_json()` / native badge.
    pub fn stats_json(&self) -> String {
        let snap = self.store.query_stats(StatsRange::All).ok();
        let (ads, trackers) = snap
            .as_ref()
            .map(|s| (s.ads_blocked, s.trackers_blocked))
            .unwrap_or((0, 0));
        json!({
            "adsBlocked": ads,
            "trackersBlocked": trackers,
            "blockedTotal": ads + trackers,
        })
        .to_string()
    }

    /// History JSON helper (non-private persisted history).
    pub fn history_json(&self, query: &str) -> String {
        let items = self.store.history(query, 100, 0).unwrap_or_default();
        json!({"items": items}).to_string()
    }

    /// Internal page URL lookup helper for Kotlin navigation menu.
    pub fn internal_url_for(page: &str) -> Option<String> {
        InternalPage::from_host(page)
            .filter(|p| p.opens_in_tab())
            .map(|p| format!("{}/{}/", protocol::INTERNAL_ORIGIN, p.host()))
    }

    /// Check whether `dir` exists and create parent dirs if missing.
    pub fn ensure_dir(dir: &Path) {
        let _ = owner_only::create_dir(dir);
    }

    // --- Ghost Downloader 3 companion integration ---------------------------

    /// Return current Ghost Downloader 3 preferences JSON (never exposes `pairToken`).
    pub fn gd3_config_json(&self) -> String {
        json!({
            "ok": true,
            "enabled": self.config.ghost_downloader.enabled,
            "autoHandoffDownloads": self.config.ghost_downloader.auto_handoff_downloads,
            "openAsDraft": self.config.ghost_downloader.open_as_draft,
            "port": self.config.ghost_downloader.port,
            "paired": !self.config.ghost_downloader.pair_token.is_empty(),
            "candidatePorts": crate::ghost_downloader::CANDIDATE_PORTS,
        })
        .to_string()
    }

    /// Update Ghost Downloader 3 preferences and persist `config.json`.
    pub fn gd3_save_config(&mut self, patch: &Value) -> String {
        let cfg = &mut self.config.ghost_downloader;
        if let Some(v) = patch.get("enabled").and_then(Value::as_bool) {
            cfg.enabled = v;
        }
        if let Some(v) = patch.get("autoHandoffDownloads").and_then(Value::as_bool) {
            cfg.auto_handoff_downloads = v;
        }
        if let Some(v) = patch.get("openAsDraft").and_then(Value::as_bool) {
            cfg.open_as_draft = v;
        }
        if let Some(v) = patch.get("port").and_then(Value::as_u64) {
            cfg.port = v.min(u16::MAX as u64) as u16;
        }
        if let Some(v) = patch.get("pairToken").and_then(Value::as_str) {
            cfg.pair_token = v.trim().to_string();
        }
        cfg.sanitize();
        self.save_config();
        self.gd3_config_json()
    }

    /// Passively record a sniffed media resource for `tab_id` if classified as media.
    /// In-memory only: cleared on navigation/close and never written to disk.
    pub fn gd3_sniff_media(&mut self, tab_id: TabId, url: &str, mime: &str, page_url: &str, title: &str) -> bool {
        let Some(kind) = crate::ghost_downloader::classify_media(url, mime) else {
            return false;
        };
        let list = self.sniffed_media.entry(tab_id).or_default();
        crate::ghost_downloader::record_media(
            list,
            crate::ghost_downloader::MediaCandidate {
                url: url.to_string(),
                kind: kind.to_string(),
                mime: mime.to_string(),
                title: title.to_string(),
                page_url: page_url.to_string(),
                size: 0,
            },
        )
    }

    /// List sniffed media candidates for `tab_id` as JSON.
    pub fn gd3_list_media_json(&self, tab_id: TabId) -> String {
        let items = self.sniffed_media.get(&tab_id).map(Vec::as_slice).unwrap_or(&[]);
        json!({
            "ok": true,
            "count": items.len(),
            "items": items,
        })
        .to_string()
    }

    /// Clear sniffed media list for `tab_id`.
    pub fn gd3_clear_media(&mut self, tab_id: TabId) {
        self.sniffed_media.remove(&tab_id);
    }

    /// Cache a probed Content-Length file size (bytes) for a sniffed media item.
    pub fn gd3_update_media_size(&mut self, tab_id: TabId, url: &str, size: u64) -> bool {
        if size == 0 {
            return false;
        }
        if let Some(items) = self.sniffed_media.get_mut(&tab_id)
            && let Some(item) = items.iter_mut().find(|m| m.url == url)
        {
            item.size = size;
            return true;
        }
        false
    }

    /// Update native Android UI appearance preferences (`frostedGlass`, `uiScale`).
    pub fn set_ui_prefs(&mut self, patch: &Value) -> String {
        if let Some(v) = patch.get("frostedGlass").and_then(Value::as_bool) {
            self.config.appearance.frosted_glass = v;
        }
        if let Some(v) = patch.get("uiScale").and_then(Value::as_u64) {
            self.config.appearance.ui_scale = v.min(200) as u32;
        }
        self.config.sanitize();
        self.save_config();
        self.theme_tokens_json()
    }

    #[cfg(test)]
    pub fn set_https_only_for_test(&mut self, enabled: bool) {
        self.config.privacy.https_only = enabled;
    }

    #[cfg(test)]
    pub fn set_sleep_after_ms_for_test(&mut self, ms: i64) {
        self.sleep_after_override_ms = Some(ms);
    }
}

// ---------------------------------------------------------------------------
// Active multi-part download control registry (pause / resume / cancel)
// ---------------------------------------------------------------------------

static DOWNLOAD_CONTROLS: std::sync::OnceLock<
    std::sync::Mutex<HashMap<u64, crate::downloader::DownloadControl>>,
> = std::sync::OnceLock::new();

fn download_controls(
) -> &'static std::sync::Mutex<HashMap<u64, crate::downloader::DownloadControl>> {
    DOWNLOAD_CONTROLS.get_or_init(|| std::sync::Mutex::new(HashMap::new()))
}

pub fn register_download_control(id: u64, control: crate::downloader::DownloadControl) {
    if let Ok(mut map) = download_controls().lock() {
        map.insert(id, control);
    }
}

pub fn remove_download_control(id: u64) {
    if let Ok(mut map) = download_controls().lock() {
        map.remove(&id);
    }
}

pub fn pause_download(id: u64) -> bool {
    if let Ok(map) = download_controls().lock()
        && let Some(ctrl) = map.get(&id)
    {
        ctrl.pause();
        return true;
    }
    false
}

pub fn resume_download(id: u64) -> bool {
    if let Ok(map) = download_controls().lock()
        && let Some(ctrl) = map.get(&id)
    {
        ctrl.resume();
        return true;
    }
    false
}

pub fn cancel_download(id: u64) -> bool {
    if let Ok(mut map) = download_controls().lock()
        && let Some(ctrl) = map.remove(&id)
    {
        ctrl.cancel();
        return true;
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_core(dir: &std::path::Path) -> BrowserCore {
        BrowserCore::new(CoreInit {
            files_dir: dir.join("files").to_string_lossy().into_owned(),
            cache_dir: dir.join("cache").to_string_lossy().into_owned(),
            downloads_dir: dir.join("downloads").to_string_lossy().into_owned(),
            system_locale: "en".into(),
            dark_mode: true,
            battery_level: 80,
            charging: true,
            power_save: false,
        })
    }

    #[test]
    fn session_excludes_private_tabs() {
        let dir = tempfile::tempdir().unwrap();
        {
            let mut core = test_core(dir.path());
            let _n = core.new_tab(Some("https://example.com/normal"), false);
            let _p = core.new_tab(Some("https://secret.example/private"), true);
            core.save_session();
        }
        let reloaded = test_core(dir.path());
        let tabs = reloaded.list_tabs_json();
        assert!(tabs.contains("https://example.com/normal"), "normal tab must persist: {tabs}");
        assert!(!tabs.contains("secret.example"), "private tab must never persist: {tabs}");
    }

    #[test]
    fn private_mode_rejects_storage_and_vault_writes() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        let p = core.new_tab(Some("https://secret.example/"), true);
        core.on_page_finished(p, "https://secret.example/", "Secret");
        let _ = core.check_request(
            p,
            false,
            "GET",
            "https://doubleclick.net/ads.js",
            "https://secret.example/",
            "script",
            "*/*",
        );
        let history = core.history_json("");
        assert!(!history.contains("secret.example"), "private visit leaked to history: {history}");
        let stats = core.stats_json();
        assert!(
            stats.contains("\"blockedTotal\":0") || stats.contains("\"adsBlocked\":0"),
            "private block leaked to stats: {stats}"
        );
        let vault_reply = core.handle_ipc(
            p,
            "https://rustybrowser.internal/passwords/",
            true,
            r#"{"type":"vaultSavePassword","entry":{"origin":"https://secret.example","username":"u","password":"p","note":""}}"#,
        );
        assert!(
            vault_reply.contains("error") || vault_reply.contains("denied"),
            "private vault write must fail: {vault_reply}"
        );
    }

    #[test]
    fn memory_saver_exempts_audio_tab_and_schedules_next_non_audio() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        core.set_sleep_after_ms_for_test(60_000);
        let t_audio = core.new_tab(Some("https://music.example"), false);
        let t_idle = core.new_tab(Some("https://docs.example"), false);
        let t_active = core.new_tab(Some("https://active.example"), false);
        core.activate_tab(t_active);
        let _ = core.on_audio_changed(t_audio, true);
        let plan = core.evaluate_sleep(120_000, false);
        assert!(!plan.sleep_tab_ids.contains(&t_audio), "audio tab must never sleep");
        assert!(!plan.sleep_tab_ids.contains(&t_active), "active tab must never sleep");
        assert!(plan.sleep_tab_ids.contains(&t_idle), "idle bg tab should sleep");
        let plan_stop = core.on_audio_changed(t_audio, false);
        assert!(plan_stop.sleep_tab_ids.contains(&t_audio), "stopped audio tab should sleep immediately when past deadline");
        let plan2 = core.evaluate_sleep(180_000, false);
        assert!(!plan2.sleep_tab_ids.contains(&t_audio), "already-sleeping tab must not be returned twice");
    }

    #[test]
    fn ipc_rejects_non_internal_and_subframe_sources() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        let tab = core.new_tab(Some("https://example.com"), false);
        let r1 = core.handle_ipc(
            tab,
            "https://rustybrowser.internal/settings/",
            false,
            r#"{"type":"setSetting","key":"language","value":"fr"}"#,
        );
        assert!(r1.contains("denied") || r1.contains("error"), "subframe IPC must be rejected: {r1}");
        let r2 = core.handle_ipc(
            tab,
            "https://example.com/evil",
            true,
            r#"{"type":"setSetting","key":"language","value":"fr"}"#,
        );
        assert!(r2.contains("denied") || r2.contains("error"), "external IPC must be rejected: {r2}");
    }

    #[test]
    fn https_only_blocks_http_post_without_replay() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        core.set_https_only_for_test(true);
        let tab = core.new_tab(Some("https://example.com"), false);
        let d = core.check_request(
            tab,
            true,
            "POST",
            "http://example.com/login",
            "http://example.com/",
            "document",
            "text/html",
        );
        assert_eq!(d.action, RequestAction::HttpsWarning);
        assert!(
            d.redirect_url.is_none()
                || d.redirect_url
                    .as_deref()
                    .is_some_and(|u| u.starts_with("https://rustybrowser.internal/https-warning"))
        );
    }

    #[test]
    fn resource_type_inference_defaults_to_other() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        let tab = core.new_tab(Some("https://example.com"), false);
        let d = core.check_request(
            tab,
            false,
            "GET",
            "https://cdn.example.com/opaque-endpoint",
            "https://example.com/",
            "weird-unknown-dest",
            "application/x-custom",
        );
        assert_eq!(d.resource_type, "other");
        assert_eq!(d.action, RequestAction::Allow);
    }

    #[test]
    fn tracking_params_stripped_on_main_frame_get() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        let tab = core.new_tab(Some("https://example.com"), false);
        let d = core.check_request(
            tab,
            true,
            "GET",
            "https://example.com/article?utm_source=x&ok=1",
            "https://example.com/",
            "document",
            "text/html",
        );
        assert_eq!(d.action, RequestAction::Redirect);
        assert_eq!(d.redirect_url.as_deref(), Some("https://example.com/article?ok=1"));
    }

    #[test]
    fn internal_ipc_returns_typed_envelopes_matching_ui_pages() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        let tab = core.new_tab(Some("https://example.com/hello"), false);
        core.on_page_finished(tab, "https://example.com/hello", "Hello");

        let state: Value = serde_json::from_str(&core.handle_ipc(
            tab,
            "https://rustybrowser.internal/settings/",
            true,
            r#"{"cmd":"getState"}"#,
        ))
        .unwrap();
        assert_eq!(state["type"], "state");
        assert!(state["appearance"].is_object());
        assert_eq!(state["isPrivate"], false);

        let hist: Value = serde_json::from_str(&core.handle_ipc(
            tab,
            "https://rustybrowser.internal/history/",
            true,
            r#"{"cmd":"getHistory","query":"","offset":0}"#,
        ))
        .unwrap();
        assert_eq!(hist["type"], "history");
        assert!(hist["entries"].is_array());
        assert!(hist["more"].is_boolean());

        let saved: Value = serde_json::from_str(&core.handle_ipc(
            tab,
            "https://rustybrowser.internal/passwords/",
            true,
            r#"{"cmd":"vaultSavePassword","entry":{"origin":"https://a.example","username":"alice","password":"pw","note":""}}"#,
        ))
        .unwrap();
        assert_eq!(saved["type"], "vaultSaved");
        assert_eq!(saved["kind"], "password");
        assert_eq!(saved["ok"], true);
        assert_eq!(saved["entry"]["username"], "alice");

        let list: Value = serde_json::from_str(&core.handle_ipc(
            tab,
            "https://rustybrowser.internal/passwords/",
            true,
            r#"{"cmd":"vaultList"}"#,
        ))
        .unwrap();
        assert_eq!(list["type"], "vaultData");
        assert_eq!(list["ok"], true);
        assert!(list["passwords"].is_array());
        assert_eq!(list["passwords"][0]["username"], "alice");

        let unknown: Value = serde_json::from_str(&core.handle_ipc(
            tab,
            "https://rustybrowser.internal/settings/",
            true,
            r#"{"cmd":"openDownloadsFolder"}"#,
        ))
        .unwrap();
        assert_eq!(unknown["ok"], false);
    }

    #[test]
    fn https_warning_rejects_javascript_scheme_xss() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        let tab = core.new_tab(Some("https://example.com"), false);
        let res: Value = serde_json::from_str(&core.handle_ipc(
            tab,
            "https://rustybrowser.internal/https-warning/",
            true,
            r#"{"cmd":"httpsWarningAction","action":"continueOnce","url":"javascript:alert(1)"}"#,
        ))
        .unwrap();
        assert_eq!(res["ok"], false);
        assert_ne!(res["action"], "load");
    }

    #[test]
    fn private_tab_cannot_mutate_config_or_leak_http_allowlist() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        core.set_https_only_for_test(true);
        let p = core.new_tab(Some("https://example.com"), true);
        let n = core.new_tab(Some("https://example.com"), false);

        let deny_cfg: Value = serde_json::from_str(&core.handle_ipc(
            p,
            "https://rustybrowser.internal/settings/",
            true,
            r#"{"cmd":"completeOnboarding"}"#,
        ))
        .unwrap();
        assert_eq!(deny_cfg["ok"], false);

        let _ = core.handle_ipc(
            p,
            "https://rustybrowser.internal/https-warning/",
            true,
            r#"{"cmd":"httpsWarningAction","action":"continueOnce","url":"http://plain.example/"}"#,
        );
        // Normal tab must still upgrade/redirect plain HTTP to HTTPS.
        let d_normal = core.check_request(
            n,
            true,
            "GET",
            "http://plain.example/",
            "http://plain.example/",
            "document",
            "text/html",
        );
        assert_eq!(d_normal.action, RequestAction::Redirect);
    }

    #[test]
    fn internal_origin_check_requires_delimiter() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        let tab = core.new_tab(Some("https://rustybrowser.internal.evil.com/"), false);
        let d = core.check_request(
            tab,
            true,
            "GET",
            "https://rustybrowser.internal.evil.com/?utm_source=track&ok=1",
            "https://rustybrowser.internal.evil.com/",
            "document",
            "text/html",
        );
        // Must NOT be treated as internal origin; tracking param must still be stripped.
        assert_eq!(d.action, RequestAction::Redirect);
        assert_eq!(d.redirect_url.as_deref(), Some("https://rustybrowser.internal.evil.com/?ok=1"));
        assert_eq!(
            protocol::display_url_of("https://rustybrowser.internal.evil.com/foo"),
            "https://rustybrowser.internal.evil.com/foo"
        );
    }

    #[test]
    fn try_new_returns_err_when_storage_path_is_unwritable_dir() {
        let dir = tempfile::tempdir().unwrap();
        let files = dir.path().join("files");
        let db_blocker = files.join("data").join(config::STORAGE_FILE);
        std::fs::create_dir_all(&db_blocker).unwrap();
        let res = BrowserCore::try_new(CoreInit {
            files_dir: files.to_string_lossy().into_owned(),
            cache_dir: dir.path().join("cache").to_string_lossy().into_owned(),
            downloads_dir: dir.path().join("downloads").to_string_lossy().into_owned(),
            system_locale: "en".into(),
            dark_mode: true,
            battery_level: 80,
            charging: true,
            power_save: false,
        });
        assert!(res.is_err(), "try_new must fail instead of silently using an in-memory SQLite DB");
    }

    #[test]
    fn privacy_headers_json_reflects_gpc_and_dnt_settings() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        core.config.privacy.global_privacy_control = true;
        core.config.privacy.do_not_track = true;
        let headers: Value = serde_json::from_str(&core.privacy_headers_json()).unwrap();
        assert_eq!(headers["Sec-GPC"], "1");
        assert_eq!(headers["DNT"], "1");

        core.config.privacy.global_privacy_control = false;
        core.config.privacy.do_not_track = false;
        let headers_off: Value = serde_json::from_str(&core.privacy_headers_json()).unwrap();
        assert!(headers_off.as_object().unwrap().is_empty());
    }

    #[test]
    fn downloader_control_registry_pauses_resumes_and_cancels() {
        let ctrl = crate::downloader::DownloadControl::new();
        register_download_control(42, ctrl.clone());
        assert!(pause_download(42));
        assert!(resume_download(42));
        assert!(cancel_download(42));
        assert!(!cancel_download(42), "removed control must return false");
    }

    #[test]
    fn gd3_core_redacts_token_and_clears_sniffed_media() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        let saved: Value = serde_json::from_str(&core.gd3_save_config(&json!({
            "enabled": true,
            "autoHandoffDownloads": true,
            "openAsDraft": true,
            "port": 24370,
            "pairToken": "super-secret-pair-token",
        })))
        .unwrap();
        assert_eq!(saved["paired"], true);
        assert_eq!(saved["port"], 24370);
        assert!(saved.get("pairToken").is_none(), "pairToken must not leak in gd3_config_json");

        let tab = core.new_tab(Some("https://video.example/watch"), false);
        assert!(core.gd3_sniff_media(
            tab,
            "https://cdn.example/master.m3u8",
            "application/vnd.apple.mpegurl",
            "https://video.example/watch",
            "Demo",
        ));
        assert!(!core.gd3_sniff_media(
            tab,
            "https://cdn.example/seg_1.ts",
            "video/mp2t",
            "https://video.example/watch",
            "Demo",
        ));
        let listed: Value = serde_json::from_str(&core.gd3_list_media_json(tab)).unwrap();
        assert_eq!(listed["count"], 1);
        assert_eq!(listed["items"][0]["kind"], "m3u8");

        core.on_page_started(tab, "https://other.example/");
        let after_nav: Value = serde_json::from_str(&core.gd3_list_media_json(tab)).unwrap();
        assert_eq!(after_nav["count"], 0);
    }

    #[test]
    fn ui_prefs_and_media_size_cache_round_trip() {
        let dir = tempfile::tempdir().unwrap();
        let mut core = test_core(dir.path());
        let tokens: Value = serde_json::from_str(&core.set_ui_prefs(&json!({
            "frostedGlass": true,
            "uiScale": 116,
        })))
        .unwrap();
        assert_eq!(tokens["frostedGlass"], true);
        assert_eq!(tokens["uiScale"], 115);

        let tab = core.new_tab(Some("https://video.example/watch"), false);
        assert!(core.gd3_sniff_media(
            tab,
            "https://cdn.example/clip.mp4",
            "video/mp4",
            "https://video.example/watch",
            "Clip",
        ));
        assert!(core.gd3_update_media_size(tab, "https://cdn.example/clip.mp4", 12_345_678));
        assert!(!core.gd3_update_media_size(tab, "https://cdn.example/clip.mp4", 0));
        let listed: Value = serde_json::from_str(&core.gd3_list_media_json(tab)).unwrap();
        assert_eq!(listed["items"][0]["size"], 12_345_678);
    }
}
