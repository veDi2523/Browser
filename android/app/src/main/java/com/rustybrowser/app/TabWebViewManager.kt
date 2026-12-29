package com.rustybrowser.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Owns awake Android `WebView` instances and enforces rustyBrowser's Memory Saver:
 * - Sleeping tabs are genuinely destroyed (`webView.destroy()`), keeping non-empty
 *   `saveState()` Bundles in a bounded in-memory LRU cache (NEVER on disk).
 * - Uses a single cancellable foreground `Handler.postDelayed` matching Rust's
 *   `SleepPlan.nextCheckMs` (cancelled immediately in `onStop()`).
 * - Private tabs require `WebViewFeature.MULTI_PROFILE` (`ProfileStore`), and the
 *   ephemeral profile is wiped when the last private tab closes, on `destroyAll()`,
 *   and on cold start.
 * - Hidden non-audio tabs call `onPause()`. `pauseTimers()`/`resumeTimers()` run
 *   via any live WebView instance (never skipped on `rustybrowser://newtab`).
 */
class TabWebViewManager(
    private val context: Context,
    private val onStateChanged: () -> Unit,
    private val onNavigationAction: (JSONObject) -> Unit,
    private val onDownloadRequested: (tabId: Long, isPrivate: Boolean, url: String, userAgent: String, contentDisposition: String, mime: String) -> Unit,
    private val onProgress: (tabId: Long, progress: Int) -> Unit,
    private val onTitle: (tabId: Long, title: String) -> Unit,
    private val onFileChooser: (android.webkit.ValueCallback<Array<android.net.Uri>>?, android.webkit.WebChromeClient.FileChooserParams?) -> Boolean,
    private val onFullscreenToggle: (android.view.View?, android.webkit.WebChromeClient.CustomViewCallback?) -> Unit,
    private val onMediaDetected: (tabId: Long) -> Unit = {},
    private val onExternalDownload: (tabId: Long, isPrivate: Boolean, url: String) -> Unit = { _, _, _ -> }
) {
    companion object {
        const val PRIVATE_PROFILE_NAME = "rustybrowser_ephemeral_private"
        private const val MAX_SAVED_STATES = 24
        private const val AUDIO_BRIDGE_NAME = "__gwAudio"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null

    private val webViews = mutableMapOf<Long, WebView>()
    private val tabPrivate = mutableMapOf<Long, Boolean>()
    private val tabAudio = mutableMapOf<Long, Boolean>()
    private val tabTokens = mutableMapOf<Long, String>()
    private val tabDesktopMode = mutableMapOf<Long, Boolean>()
    private var defaultMobileUa: String = ""

    // Bounded in-memory LRU cache for sleeping tabs' WebView state (never persisted to disk).
    private val savedStates = object : LinkedHashMap<Long, Bundle>(MAX_SAVED_STATES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Bundle>?): Boolean =
            size > MAX_SAVED_STATES
    }

    private val rng = SecureRandom()
    var darkTheme: Boolean = true
    var activeTabId: Long = -1L
        private set

    fun isDesktopMode(tabId: Long): Boolean = tabDesktopMode[tabId] == true

    fun toggleDesktopMode(tabId: Long): Boolean {
        val next = !(tabDesktopMode[tabId] == true)
        setDesktopMode(tabId, next)
        return next
    }

    fun setDesktopMode(tabId: Long, enabled: Boolean) {
        tabDesktopMode[tabId] = enabled
        val wv = webViews[tabId] ?: return
        applyUserAgentMode(wv, enabled)
        val url = wv.url.orEmpty()
        if (url.startsWith("http://") || url.startsWith("https://")) {
            wv.reload()
        }
    }

    private fun applyUserAgentMode(wv: WebView, desktop: Boolean) {
        if (defaultMobileUa.isEmpty()) {
            defaultMobileUa = wv.settings.userAgentString
        }
        if (desktop) {
            val chromeVer = Regex("Chrome/([0-9.]+)").find(defaultMobileUa)?.groupValues?.getOrNull(1)
                ?: "131.0.0.0"
            wv.settings.userAgentString =
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVer Safari/537.36"
            wv.settings.useWideViewPort = true
            wv.settings.loadWithOverviewMode = true
        } else {
            wv.settings.userAgentString = defaultMobileUa
            wv.settings.useWideViewPort = true
            wv.settings.loadWithOverviewMode = true
        }
    }

    init {
        // Clean up any leftover private profile from a previous killed process.
        if (supportsPrivateMode()) {
            runCatching { ProfileStore.getInstance().deleteProfile(PRIVATE_PROFILE_NAME) }
        }
    }

    fun supportsPrivateMode(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    fun hasActiveAudio(): Boolean = tabAudio.values.any { it }

    fun getAwake(tabId: Long): WebView? = webViews[tabId]

    fun getOrCreate(tabId: Long, isPrivate: Boolean, initialUrl: String?): WebView {
        webViews[tabId]?.let { return it }
        val wv = createWebView(tabId, isPrivate)
        webViews[tabId] = wv
        tabPrivate[tabId] = isPrivate

        val bundle = savedStates.remove(tabId)
        if (bundle != null && !bundle.isEmpty) {
            wv.restoreState(bundle)
        } else if (!initialUrl.isNullOrBlank() && initialUrl != "rustybrowser://newtab") {
            val target = toLoadUrl(initialUrl)
            if (!InternalIpcBridge.isInternalOriginUrl(target) && (target.startsWith("https://") || target.startsWith("http://"))) {
                val hdrs = NativeBridge.privacyHeadersMap()
                if (hdrs.isNotEmpty()) wv.loadUrl(target, hdrs) else wv.loadUrl(target)
            } else {
                wv.loadUrl(target)
            }
        }
        return wv
    }

    private fun toLoadUrl(url: String): String {
        if (url.startsWith("rustybrowser://")) {
            val rest = url.removePrefix("rustybrowser://")
            val host = rest.substringBefore('/').substringBefore('?').substringBefore('#')
            val tail = rest.removePrefix(host)
            return when {
                tail.isEmpty() -> "${InternalIpcBridge.INTERNAL_ORIGIN}/$host/"
                tail.startsWith("?") || tail.startsWith("#") -> "${InternalIpcBridge.INTERNAL_ORIGIN}/$host/$tail"
                else -> "${InternalIpcBridge.INTERNAL_ORIGIN}/$host$tail"
            }
        }
        return url
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(tabId: Long, isPrivate: Boolean): WebView {
        val wv = WebView(context)
        if (isPrivate && supportsPrivateMode()) {
            val profile = ProfileStore.getInstance().getOrCreateProfile(PRIVATE_PROFILE_NAME)
            WebViewCompat.setProfile(wv, PRIVATE_PROFILE_NAME)
            profile.cookieManager.setAcceptCookie(true)
            profile.cookieManager.setAcceptThirdPartyCookies(wv, false)
        } else {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, false)
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = !isPrivate
            @Suppress("DEPRECATION")
            saveFormData = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(wv.settings, darkTheme)
        }

        // Scoped IPC strictly restricted to https://rustybrowser.internal main frame.
        InternalIpcBridge.attachIfSupported(wv, tabId, onNavigationAction)

        // Unprivileged random-token-checked audio state hook (never exposes browser IPC).
        val token = ByteArray(16).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        tabTokens[tabId] = token
        wv.addJavascriptInterface(AudioStateHook(tabId, token), AUDIO_BRIDGE_NAME)

        wv.webViewClient = RustyBrowserWebViewClient(
            tabId = tabId,
            isPrivate = isPrivate,
            onPageStartedCb = { url ->
                NativeBridge.call("onPageStarted", JSONObject().put("tabId", tabId).put("url", url))
                onStateChanged()
            },
            onPageFinishedCb = { view, url ->
                NativeBridge.call(
                    "onPageFinished",
                    JSONObject()
                        .put("tabId", tabId)
                        .put("url", url)
                        .put("title", view.title ?: "")
                )
                injectPageScripts(view, tabId, url, token)
                onStateChanged()
                evaluateSleep(lowMemory = false)
            },
            onExternalRedirect = { targetUrl ->
                wv.post { wv.loadUrl(targetUrl) }
            },
            onMediaDetected = onMediaDetected,
            onExternalDownload = onExternalDownload
        )

        wv.webChromeClient = RustyBrowserChromeClient(
            tabId = tabId,
            onProgress = { p -> onProgress(tabId, p) },
            onTitle = { t -> onTitle(tabId, t) },
            onFileChooser = onFileChooser,
            onFullscreenToggle = onFullscreenToggle
        )

        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            onDownloadRequested(tabId, isPrivate, url, userAgent, contentDisposition, mimeType)
        }
        if (defaultMobileUa.isEmpty()) {
            defaultMobileUa = wv.settings.userAgentString
        }
        if (tabDesktopMode[tabId] == true) {
            applyUserAgentMode(wv, true)
        }
        return wv
    }

    private fun injectPageScripts(view: WebView, tabId: Long, url: String, token: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        if (InternalIpcBridge.isInternalOriginUrl(url)) return
        val res = NativeBridge.call(
            "pageScripts",
            JSONObject().put("tabId", tabId).put("url", url)
        )
        val css = res.optString("css", "")
        if (css.isNotEmpty()) {
            val escaped = JSONObject.quote(css)
            val cssJs = "(function(){var s=document.createElement('style');s.textContent=$escaped;(document.head||document.documentElement).appendChild(s);})();"
            view.evaluateJavascript(cssJs, null)
        }
        val shieldJs = res.optString("js", "")
        if (shieldJs.isNotEmpty()) {
            view.evaluateJavascript(shieldJs, null)
        }
        val audioJs = """
            (function(){
              if (window.top !== window || window.__gwAudioInit) return;
              window.__gwAudioInit = true;
              var tok = '$token';
              function report(){
                try {
                  var playing = false;
                  var els = document.querySelectorAll('audio,video');
                  for (var i=0;i<els.length;i++){
                    if (!els[i].paused && !els[i].ended && !els[i].muted && els[i].volume > 0) { playing = true; break; }
                  }
                  if (window.$AUDIO_BRIDGE_NAME) window.$AUDIO_BRIDGE_NAME.setPlaying(tok, playing);
                } catch(e){}
              }
              ['play','pause','ended','volumechange'].forEach(function(ev){
                document.addEventListener(ev, report, true);
              });
            })();
        """.trimIndent()
        view.evaluateJavascript(audioJs, null)
    }

    fun onTabActivated(tabId: Long) {
        val prev = activeTabId
        if (prev != tabId) {
            webViews[prev]?.let { old ->
                if (tabAudio[prev] != true) old.onPause()
            }
        }
        activeTabId = tabId
        webViews[tabId]?.onResume()
        evaluateSleep(lowMemory = false)
    }

    fun sleepTab(tabId: Long) {
        if (tabId == activeTabId) return
        val wv = webViews.remove(tabId) ?: return
        val isPrivate = tabPrivate[tabId] == true
        // Save state in-memory only when saveState actually populated the bundle (never to disk).
        if (!isPrivate) {
            val bundle = Bundle()
            val saved = runCatching { wv.saveState(bundle) }.getOrNull()
            if (saved != null && !bundle.isEmpty) {
                savedStates[tabId] = bundle
            }
        }
        wv.stopLoading()
        wv.onPause()
        wv.clearHistory()
        wv.removeAllViews()
        wv.destroy()
        tabTokens.remove(tabId)
        tabAudio.remove(tabId)
    }

    fun closeTab(tabId: Long) {
        savedStates.remove(tabId)
        val wasPrivate = tabPrivate.remove(tabId) == true
        tabAudio.remove(tabId)
        tabTokens.remove(tabId)
        tabDesktopMode.remove(tabId)
        webViews.remove(tabId)?.let { wv ->
            wv.stopLoading()
            wv.removeAllViews()
            wv.destroy()
        }
        if (wasPrivate && tabPrivate.values.none { it }) {
            deletePrivateProfile()
        }
    }

    fun destroyPrivateProfile() {
        val privateIds = tabPrivate.filterValues { it }.keys.toList()
        privateIds.forEach { id ->
            savedStates.remove(id)
            tabPrivate.remove(id)
            tabAudio.remove(id)
            tabTokens.remove(id)
            tabDesktopMode.remove(id)
            webViews.remove(id)?.let { wv ->
                wv.stopLoading()
                wv.removeAllViews()
                wv.destroy()
            }
        }
        deletePrivateProfile()
    }

    private fun deletePrivateProfile() {
        if (supportsPrivateMode()) {
            runCatching {
                ProfileStore.getInstance().deleteProfile(PRIVATE_PROFILE_NAME)
            }
        }
    }

    fun evaluateSleep(lowMemory: Boolean) {
        val plan = NativeBridge.call(
            "evaluateSleep",
            JSONObject().put("lowMemory", lowMemory)
        )
        val ids = plan.optJSONArray("sleepTabIds")
        if (ids != null) {
            for (i in 0 until ids.length()) {
                sleepTab(ids.optLong(i))
            }
        }
        scheduleNextSleep(if (plan.isNull("nextCheckMs")) null else plan.optLong("nextCheckMs"))
    }

    private fun scheduleNextSleep(delayMs: Long?) {
        cancelSleepTimer()
        if (delayMs == null || delayMs <= 0L) return
        val r = Runnable { evaluateSleep(lowMemory = false) }
        sleepRunnable = r
        handler.postDelayed(r, delayMs)
    }

    fun cancelSleepTimer() {
        sleepRunnable?.let { handler.removeCallbacks(it) }
        sleepRunnable = null
    }

    fun onActivityStop() {
        cancelSleepTimer()
        webViews.forEach { (id, wv) ->
            if (tabAudio[id] != true) wv.onPause()
        }
        if (!hasActiveAudio()) {
            webViews.values.firstOrNull()?.pauseTimers()
        }
    }

    fun onActivityStart() {
        webViews.values.firstOrNull()?.resumeTimers()
        webViews[activeTabId]?.onResume()
        evaluateSleep(lowMemory = false)
    }

    fun destroyAll() {
        cancelSleepTimer()
        val ids = webViews.keys.toList()
        ids.forEach { closeTab(it) }
        deletePrivateProfile()
        savedStates.clear()
    }

    private inner class AudioStateHook(
        private val tabId: Long,
        private val expectedToken: String
    ) {
        @JavascriptInterface
        fun setPlaying(token: String, playing: Boolean) {
            if (token != expectedToken) return
            handler.post {
                val url = webViews[tabId]?.url.orEmpty()
                if (InternalIpcBridge.isInternalOriginUrl(url)) return@post
                val prev = tabAudio[tabId] == true
                if (prev != playing) {
                    tabAudio[tabId] = playing
                    val plan = NativeBridge.call(
                        "onAudioChanged",
                        JSONObject().put("tabId", tabId).put("playing", playing)
                    )
                    val ids = plan.optJSONArray("sleepTabIds")
                    if (ids != null) {
                        for (i in 0 until ids.length()) {
                            sleepTab(ids.optLong(i))
                        }
                    }
                    scheduleNextSleep(if (plan.isNull("nextCheckMs")) null else plan.optLong("nextCheckMs"))
                }
            }
        }
    }
}
