package com.gunwale.browser

import android.Manifest
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.ProfileStore
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var rootLayout: LinearLayout
    private lateinit var chromeBar: ChromeBarView
    private lateinit var contentFrame: FrameLayout
    private lateinit var suggestionsBox: LinearLayout
    private lateinit var newTabView: NewTabView
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var tabManager: TabWebViewManager

    private var activeTabId: Long = -1L
    private var activeIsPrivate: Boolean = false
    private var activeDisplayUrl: String = "gunwale://newtab"
    private var activeBlockedCount: Int = 0
    private var activeMediaCount: Int = 0

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Degrades gracefully if denied; download still proceeds. */ }

    private val storagePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingLegacyDownload
        pendingLegacyDownload = null
        if (granted && pending != null) {
            pending()
        } else if (!granted) {
            Toast.makeText(this, "Storage permission is required to save downloads on Android 8–9.", Toast.LENGTH_LONG).show()
        }
    }

    private var pendingLegacyDownload: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as GunwaleApp
        app.storageError?.let { err ->
            AlertDialog.Builder(this)
                .setTitle("Storage Error")
                .setMessage("Gunwale could not open its local database:\n$err")
                .setPositiveButton("Close") { _, _ -> finish() }
                .setCancelable(false)
                .show()
            return
        }
        app.onLowMemoryCallback = { runOnUiThread { tabManager.evaluateSleep(lowMemory = true) } }

        tabManager = TabWebViewManager(
            context = this,
            onStateChanged = { runOnUiThread { refreshActiveUi() } },
            onNavigationAction = { res -> runOnUiThread { handleIpcAction(res) } },
            onDownloadRequested = { tabId, isPrivate, url, ua, cd, mime ->
                runOnUiThread { confirmAndStartDownload(tabId, isPrivate, url, ua, cd, mime) }
            },
            onProgress = { tabId, p ->
                runOnUiThread { if (tabId == activeTabId) chromeBar.setProgress(p) }
            },
            onTitle = { _, _ -> runOnUiThread { refreshActiveUi() } },
            onFileChooser = { cb, params ->
                filePathCallback?.onReceiveValue(null)
                filePathCallback = cb
                val intent = params?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                runCatching { filePickerLauncher.launch(intent) }.isSuccess
            },
            onFullscreenToggle = { view, cb -> runOnUiThread { toggleFullscreen(view, cb) } },
            onMediaDetected = { tabId ->
                runOnUiThread {
                    if (tabId == activeTabId) {
                        val prev = activeMediaCount
                        activeMediaCount = NativeBridge.call(
                            "gd3ListMedia",
                            JSONObject().put("tabId", tabId)
                        ).optInt("count", 0)
                        if (prev == 0 && activeMediaCount > 0) {
                            Toast.makeText(this, "Media detected — open Menu → Detected media", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onExternalDownload = { tabId, isPrivate, url ->
                runOnUiThread { handleExternalDownload(tabId, isPrivate, url) }
            }
        )

        buildLayout()
        applyTheme(NativeBridge.call("themeTokens"))
        setupBackNavigation()

        val initialTabs = NativeBridge.call("listTabs").optJSONArray("tabs") ?: JSONArray()
        if (initialTabs.length() == 0) {
            openNewTab(isPrivate = false, url = null)
        } else {
            val active = NativeBridge.call("listTabs").optLong("activeId", initialTabs.optJSONObject(0)?.optLong("id") ?: -1L)
            switchToTab(if (active >= 0) active else initialTabs.optJSONObject(0).optLong("id"))
        }

        handleIncomingIntent(intent)
        requestNotificationPermIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun buildLayout() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0F12"))
        }

        chromeBar = ChromeBarView(
            context = this,
            onSubmit = { q -> submitInput(q) },
            onShieldTap = { showShieldDialog() },
            onTabSwitcherTap = { openTabSwitcher() },
            onMenuTap = { showOverflowMenu() },
            onQueryChanged = { q -> updateSuggestions(q) }
        )

        suggestionsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#171A21"))
            visibility = View.GONE
        }

        contentFrame = FrameLayout(this)
        newTabView = NewTabView(this) { q -> submitInput(q) }
        contentFrame.addView(newTabView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        fullscreenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }

        rootLayout.addView(chromeBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        rootLayout.addView(suggestionsBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        rootLayout.addView(contentFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val outer = FrameLayout(this).apply {
            addView(rootLayout, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(fullscreenContainer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        setContentView(outer)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun applyTheme(tokens: JSONObject) {
        val bg = runCatching { Color.parseColor(tokens.optString("bg", "#0D0F12")) }.getOrDefault(Color.parseColor("#0D0F12"))
        val dark = tokens.optBoolean("dark", true)
        rootLayout.setBackgroundColor(bg)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            window.statusBarColor = bg
            @Suppress("DEPRECATION")
            window.navigationBarColor = bg
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        chromeBar.applyTheme(tokens)
        tabManager.darkTheme = dark
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    toggleFullscreen(null, null)
                    return
                }
                if (suggestionsBox.visibility == View.VISIBLE) {
                    suggestionsBox.visibility = View.GONE
                    return
                }
                val wv = tabManager.getAwake(activeTabId)
                if (wv != null && wv.parent != null && wv.visibility == View.VISIBLE && wv.canGoBack()) {
                    wv.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val data = intent.dataString ?: return
            if (data.startsWith("http://") || data.startsWith("https://")) {
                openNewTab(isPrivate = false, url = data)
            }
        }
    }

    private fun openNewTab(isPrivate: Boolean, url: String?) {
        if (isPrivate && !tabManager.supportsPrivateMode()) {
            AlertDialog.Builder(this)
                .setTitle("Private Browsing unavailable")
                .setMessage("Your Android System WebView does not support isolated profiles (Chromium 119+ required). Please update Android System WebView to use Private Browsing without leaking cookies.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val payload = JSONObject().put("private", isPrivate)
        if (!url.isNullOrBlank()) payload.put("url", url)
        val res = NativeBridge.call("newTab", payload)
        val id = res.optLong("id", -1L)
        if (id >= 0) switchToTab(id)
    }

    private fun switchToTab(tabId: Long) {
        val info = NativeBridge.call("activateTab", JSONObject().put("id", tabId))
        activeTabId = tabId
        activeIsPrivate = info.optBoolean("private", false)
        val displayUrl = info.optString("url", "gunwale://newtab")
        val loadUrl = info.optString("loadUrl", displayUrl)
        activeDisplayUrl = displayUrl

        tabManager.onTabActivated(tabId)
        suggestionsBox.visibility = View.GONE
        showTabSurface(tabId, displayUrl, loadUrl)
        refreshActiveUi()
    }

    private fun showTabSurface(tabId: Long, displayUrl: String, loadUrl: String) {
        contentFrame.removeAllViews()
        if (displayUrl == "gunwale://newtab" || displayUrl.isBlank()) {
            newTabView.applyState(NativeBridge.call("newTabState"), activeIsPrivate)
            contentFrame.addView(newTabView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            chromeBar.setProgress(0)
        } else if (displayUrl.startsWith("gunwale://passwords")) {
            authenticateForPasswords {
                val wv = tabManager.getOrCreate(tabId, activeIsPrivate, loadUrl)
                (wv.parent as? FrameLayout)?.removeView(wv)
                contentFrame.removeAllViews()
                contentFrame.addView(wv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        } else {
            val wv = tabManager.getOrCreate(tabId, activeIsPrivate, loadUrl)
            (wv.parent as? FrameLayout)?.removeView(wv)
            contentFrame.addView(wv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
    }

    private fun submitInput(raw: String) {
        suggestionsBox.visibility = View.GONE
        val res = NativeBridge.call("navigateInput", JSONObject().put("tabId", activeTabId).put("input", raw))
        when (res.optString("action")) {
            "newtab" -> {
                activeDisplayUrl = "gunwale://newtab"
                showTabSurface(activeTabId, "gunwale://newtab", "")
                refreshActiveUi()
            }
            "load" -> {
                val url = res.optString("url")
                val display = res.optString("displayUrl", url)
                if (display.startsWith("gunwale://passwords") || url.startsWith("${InternalIpcBridge.INTERNAL_ORIGIN}/passwords")) {
                    openInternalPage("passwords")
                    return
                }
                activeDisplayUrl = display
                val wv = tabManager.getOrCreate(activeTabId, activeIsPrivate, null)
                (wv.parent as? FrameLayout)?.removeView(wv)
                contentFrame.removeAllViews()
                contentFrame.addView(wv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                val headersObj = res.optJSONObject("extraHeaders")
                if (headersObj != null && headersObj.length() > 0 && (url.startsWith("https://") || url.startsWith("http://"))) {
                    val headers = mutableMapOf<String, String>()
                    headersObj.keys().forEach { k -> headers[k] = headersObj.optString(k) }
                    wv.loadUrl(url, headers)
                } else {
                    wv.loadUrl(url)
                }
                refreshActiveUi()
            }
            "refused" -> {
                Toast.makeText(this, res.optString("reason", "Address blocked"), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openInternalPage(page: String) {
        if (page == "passwords") {
            authenticateForPasswords {
                loadInternalPageNow(page)
            }
            return
        }
        loadInternalPageNow(page)
    }

    private fun loadInternalPageNow(page: String) {
        val url = "${InternalIpcBridge.INTERNAL_ORIGIN}/$page/"
        activeDisplayUrl = "gunwale://$page"
        val wv = tabManager.getOrCreate(activeTabId, activeIsPrivate, null)
        (wv.parent as? FrameLayout)?.removeView(wv)
        contentFrame.removeAllViews()
        contentFrame.addView(wv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        wv.loadUrl(url)
        refreshActiveUi()
    }

    private fun authenticateForPasswords(onSuccess: () -> Unit) {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isDeviceSecure != true) {
            onSuccess()
            return
        }
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    Toast.makeText(this@MainActivity, "Unlock canceled", Toast.LENGTH_SHORT).show()
                }
            }
        )
        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Saved Passwords")
            .setSubtitle("Verify your identity to view or export saved credentials.")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        prompt.authenticate(builder.build())
    }

    private fun handleIpcAction(res: JSONObject) {
        when (res.optString("action")) {
            "load" -> {
                val url = res.optString("url")
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    tabManager.getAwake(activeTabId)?.loadUrl(url)
                }
            }
            "reload" -> tabManager.getAwake(activeTabId)?.reload()
            "back" -> tabManager.getAwake(activeTabId)?.goBack()
        }
        if (res.has("config")) {
            applyTheme(NativeBridge.call("themeTokens"))
        }
    }

    private fun updateSuggestions(query: String) {
        if (query.isBlank()) {
            suggestionsBox.visibility = View.GONE
            return
        }
        val items = NativeBridge.call("suggestions", JSONObject().put("query", query)).optJSONArray("suggestions")
        suggestionsBox.removeAllViews()
        if (items == null || items.length() == 0) {
            suggestionsBox.visibility = View.GONE
            return
        }
        for (i in 0 until items.length().coerceAtMost(5)) {
            val item = items.optJSONObject(i) ?: continue
            val url = item.optString("url")
            val title = item.optString("title").ifBlank { url }
            val row = TextView(this).apply {
                text = "$title\n$url"
                setTextColor(Color.parseColor("#EEF1F6"))
                setPadding(36, 20, 36, 20)
                setOnClickListener {
                    suggestionsBox.visibility = View.GONE
                    submitInput(url)
                }
            }
            suggestionsBox.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        suggestionsBox.visibility = View.VISIBLE
    }

    private fun refreshActiveUi() {
        val state = NativeBridge.call("listTabs")
        val tabs = state.optJSONArray("tabs") ?: JSONArray()
        for (i in 0 until tabs.length()) {
            val t = tabs.optJSONObject(i) ?: continue
            if (t.optLong("id") == activeTabId) {
                activeDisplayUrl = t.optString("url", activeDisplayUrl)
                activeIsPrivate = t.optBoolean("private", activeIsPrivate)
                activeBlockedCount = t.optInt("blocked", 0)
                break
            }
        }
        chromeBar.setUrl(activeDisplayUrl, activeIsPrivate, activeBlockedCount)
        chromeBar.setTabCount(tabs.length(), activeIsPrivate)
        activeMediaCount = if (activeTabId >= 0) {
            NativeBridge.call("gd3ListMedia", JSONObject().put("tabId", activeTabId)).optInt("count", 0)
        } else {
            0
        }
    }

    private fun openTabSwitcher() {
        val state = NativeBridge.call("listTabs")
        val tabs = state.optJSONArray("tabs") ?: JSONArray()
        TabSwitcherSheet(
            context = this,
            onSelectTab = { id -> switchToTab(id) },
            onCloseTab = { id ->
                tabManager.closeTab(id)
                val updated = NativeBridge.call("closeTab", JSONObject().put("id", id))
                val rem = updated.optJSONArray("tabs") ?: JSONArray()
                if (rem.length() == 0) {
                    openNewTab(isPrivate = false, url = null)
                } else {
                    val nextId = updated.optLong("activeId", rem.optJSONObject(0).optLong("id"))
                    switchToTab(nextId)
                }
            },
            onNewTab = { priv -> openNewTab(priv, null) },
            onCloseAllPrivate = {
                tabManager.destroyPrivateProfile()
                val updated = NativeBridge.call("closePrivateTabs")
                val rem = updated.optJSONArray("tabs") ?: JSONArray()
                if (rem.length() == 0) {
                    openNewTab(isPrivate = false, url = null)
                } else {
                    val nextId = updated.optLong("activeId", rem.optJSONObject(0).optLong("id"))
                    switchToTab(nextId)
                }
            }
        ).show(tabs, activeTabId)
    }

    private fun showShieldDialog() {
        val stats = NativeBridge.call("stats")
        val msg = buildString {
            append("Mode: ${if (activeIsPrivate) "Private (isolated profile)" else "Normal"}\n")
            append("Blocked on this tab: $activeBlockedCount\n")
            append("Total blocked: ${stats.optLong("blockedTotal", 0)}\n")
            append("Ads: ${stats.optLong("adsBlocked", 0)} · Trackers: ${stats.optLong("trackersBlocked", 0)}")
        }
        AlertDialog.Builder(this)
            .setTitle("Gunwale Privacy Shield")
            .setMessage(msg)
            .setPositiveButton("Close", null)
            .setNeutralButton("Stats") { _, _ -> openInternalPage("stats") }
            .show()
    }

    private fun showOverflowMenu() {
        val popup = PopupMenu(this, chromeBar, Gravity.END)
        val mediaLabel = if (activeMediaCount > 0) "Detected media ($activeMediaCount)" else "Detected media"
        val items = listOf(
            "New tab", "New private tab", "Bookmark page",
            "Bookmarks", "History", "Downloads", "Passwords",
            "Statistics", mediaLabel, "Send page to GD3",
            "Ghost Downloader 3", "Reload", "Share", "Settings", "About"
        )
        items.forEachIndexed { idx, label -> popup.menu.add(0, idx, idx, label) }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                0 -> openNewTab(false, null)
                1 -> openNewTab(true, null)
                2 -> {
                    val title = tabManager.getAwake(activeTabId)?.title ?: activeDisplayUrl
                    val res = NativeBridge.call(
                        "toggleBookmark",
                        JSONObject().put("tabId", activeTabId).put("url", activeDisplayUrl).put("title", title)
                    )
                    val msg = if (activeIsPrivate) "Disabled in Private Mode" else if (res.optBoolean("bookmarked")) "Bookmarked" else "Bookmark removed"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                3 -> openInternalPage("bookmarks")
                4 -> openInternalPage("history")
                5 -> openInternalPage("downloads")
                6 -> openInternalPage("passwords")
                7 -> openInternalPage("stats")
                8 -> openMediaSniffer()
                9 -> sendCurrentPageToGd3()
                10 -> showGd3SettingsDialog()
                11 -> tabManager.getAwake(activeTabId)?.reload()
                12 -> {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, activeDisplayUrl)
                    }
                    startActivity(Intent.createChooser(share, "Share link"))
                }
                13 -> openInternalPage("settings")
                14 -> openInternalPage("about")
            }
            true
        }
        popup.show()
    }

    private fun cookieForTab(isPrivate: Boolean, url: String): String? {
        return if (isPrivate && tabManager.supportsPrivateMode()) {
            runCatching {
                ProfileStore.getInstance().getProfile(TabWebViewManager.PRIVATE_PROFILE_NAME)?.cookieManager?.getCookie(url)
            }.getOrNull()
        } else {
            CookieManager.getInstance().getCookie(url)
        }
    }

    private fun openMediaSniffer() {
        val list = NativeBridge.call("gd3ListMedia", JSONObject().put("tabId", activeTabId))
        val items = list.optJSONArray("items") ?: JSONArray()
        val gd3Installed = GhostDownloaderClient.isInstalled(this)
        val tabUrl = activeDisplayUrl
        val tabId = activeTabId
        val isPrivate = activeIsPrivate
        val ua = tabManager.getAwake(tabId)?.settings?.userAgentString.orEmpty()

        MediaSnifferSheet(
            context = this,
            onSendToGd3 = { mediaUrl, kind, title ->
                val cookie = cookieForTab(isPrivate, mediaUrl).orEmpty()
                val source = if (kind == "m3u8" || kind == "dash") "page_media" else "resource"
                confirmPrivateGd3Handoff(isPrivate, title) {
                    sendToGd3WithFeedback(
                        source = source,
                        url = mediaUrl,
                        title = title,
                        userAgent = ua,
                        cookie = cookie,
                        referer = tabUrl
                    )
                }
            },
            onDownloadBuiltIn = { mediaUrl, mime, title ->
                confirmAndStartDownload(tabId, isPrivate, mediaUrl, ua, "", mime, forceBuiltIn = true)
            },
            onSendCurrentPage = { sendCurrentPageToGd3() },
            onClear = {
                NativeBridge.call("gd3ClearMedia", JSONObject().put("tabId", tabId))
                activeMediaCount = 0
                Toast.makeText(this, "Cleared detected media", Toast.LENGTH_SHORT).show()
            },
            onOpenSettings = { showGd3SettingsDialog() }
        ).show(items, isPrivate, gd3Installed, tabUrl)
    }

    private fun sendCurrentPageToGd3() {
        val url = activeDisplayUrl
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "Open a web page first", Toast.LENGTH_SHORT).show()
            return
        }
        val title = tabManager.getAwake(activeTabId)?.title ?: url
        val ua = tabManager.getAwake(activeTabId)?.settings?.userAgentString.orEmpty()
        val cookie = cookieForTab(activeIsPrivate, url).orEmpty()
        confirmPrivateGd3Handoff(activeIsPrivate, title) {
            sendToGd3WithFeedback(
                source = "page_media",
                url = url,
                title = title,
                userAgent = ua,
                cookie = cookie,
                referer = url
            )
        }
    }

    private fun handleExternalDownload(tabId: Long, isPrivate: Boolean, url: String) {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull().orEmpty()
        val gd3Cfg = GhostDownloaderClient.getConfig()
        val gd3Installed = GhostDownloaderClient.isInstalled(this)
        val launch = {
            if (gd3Cfg.enabled && gd3Installed) {
                sendToGd3WithFeedback(
                    source = "download",
                    url = url,
                    title = url.take(80),
                    referer = tabManager.getAwake(tabId)?.url.orEmpty()
                )
            } else if (!GhostDownloaderClient.handoffIntent(this, url)) {
                AlertDialog.Builder(this)
                    .setTitle("External download link ($scheme)")
                    .setMessage("Install Ghost Downloader 3 to handle magnet, ed2k, thunder, flashget, qqdl, and FTP links directly from Gunwale.")
                    .setPositiveButton("Open GD3 Releases") { _, _ ->
                        openNewTab(isPrivate = false, url = "https://github.com/xiaoyouchr/ghost-downloader-3/releases")
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
        confirmPrivateGd3Handoff(isPrivate, "$scheme link", launch)
    }

    private fun confirmPrivateGd3Handoff(isPrivate: Boolean, label: String, onProceed: () -> Unit) {
        if (!isPrivate) {
            onProceed()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Private Mode — External App")
            .setMessage("Sending \"$label\" to Ghost Downloader 3 passes this URL (and session cookies, if any) outside Gunwale's isolated Private profile. Continue?")
            .setPositiveButton("Send to GD3") { _, _ -> onProceed() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun sendToGd3WithFeedback(
        source: String,
        url: String,
        title: String,
        filename: String = "",
        userAgent: String = "",
        cookie: String = "",
        referer: String = "",
        onUnavailable: (() -> Unit)? = null
    ) {
        GhostDownloaderClient.sendTask(
            context = this,
            source = source,
            url = url,
            title = title,
            filename = filename,
            userAgent = userAgent,
            cookie = cookie,
            referer = referer,
            onResult = { res ->
                runOnUiThread {
                    when (res) {
                        is GhostDownloaderClient.SendResult.RpcAccepted -> {
                            val msg = if (res.draft) "Queued in GD3 Draft" else "Sent to Ghost Downloader 3"
                            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        }
                        is GhostDownloaderClient.SendResult.IntentLaunched -> {
                            Toast.makeText(this, "Opened in Ghost Downloader 3", Toast.LENGTH_SHORT).show()
                        }
                        is GhostDownloaderClient.SendResult.Unavailable -> {
                            if (onUnavailable != null) {
                                onUnavailable()
                            } else {
                                Toast.makeText(this, res.reason, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
        )
    }

    private fun showGd3SettingsDialog() {
        val cfg = GhostDownloaderClient.getConfig()
        val installed = GhostDownloaderClient.isInstalled(this)
        val pad = (resources.displayMetrics.density * 16).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val statusTv = TextView(this).apply {
            val instLabel = if (installed) "Installed" else "Not installed"
            val pairLabel = if (cfg.paired) "Paired (port ${cfg.port})" else "Not paired (Intent fallback active)"
            text = "Status: $instLabel · $pairLabel"
            setPadding(0, 0, 0, pad / 2)
        }
        val enableBox = CheckBox(this).apply {
            text = "Enable Ghost Downloader 3 integration"
            isChecked = cfg.enabled
        }
        val autoBox = CheckBox(this).apply {
            text = "Auto-handoff downloads to GD3 (fallback to built-in)"
            isChecked = cfg.autoHandoffDownloads
        }
        val draftBox = CheckBox(this).apply {
            text = "Open handed-off tasks as Draft in GD3"
            isChecked = cfg.openAsDraft
        }
        val portLabel = TextView(this).apply {
            text = "Preferred loopback port (14370 / 24370 / 34370 / 44370 / 38370):"
            setPadding(0, pad / 2, 0, 0)
        }
        val portInput = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(cfg.port.toString())
        }
        val pairBtn = android.widget.Button(this).apply {
            text = if (cfg.paired) "Re-pair with GD3" else "Pair with GD3"
            isEnabled = installed
            setOnClickListener {
                statusTv.text = "Status: Pairing with Ghost Downloader 3…"
                GhostDownloaderClient.pair(this@MainActivity) { result ->
                    runOnUiThread {
                        when (result) {
                            is GhostDownloaderClient.PairResult.Paired -> {
                                portInput.setText(result.port.toString())
                                statusTv.text = "Status: Installed · Paired (port ${result.port})"
                                Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_SHORT).show()
                            }
                            is GhostDownloaderClient.PairResult.Failed -> {
                                statusTv.text = "Status: ${result.reason}"
                                Toast.makeText(this@MainActivity, result.reason, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
        }
        val wakeBtn = android.widget.Button(this).apply {
            text = "Wake GD3"
            isEnabled = installed
            setOnClickListener {
                val ok = GhostDownloaderClient.wakeApp(this@MainActivity)
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "Waking Ghost Downloader 3…" else "Could not wake Ghost Downloader 3",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        val unpairBtn = android.widget.Button(this).apply {
            text = "Unpair"
            isEnabled = cfg.paired
            setOnClickListener {
                GhostDownloaderClient.saveConfig(pairToken = "")
                statusTv.text = "Status: ${if (installed) "Installed" else "Not installed"} · Not paired"
                isEnabled = false
            }
        }

        container.addView(statusTv)
        container.addView(enableBox)
        container.addView(autoBox)
        container.addView(draftBox)
        container.addView(portLabel)
        container.addView(portInput)
        container.addView(pairBtn)
        container.addView(wakeBtn)
        container.addView(unpairBtn)

        AlertDialog.Builder(this)
            .setTitle("Ghost Downloader 3")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Save") { _, _ ->
                val p = portInput.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: cfg.port
                GhostDownloaderClient.saveConfig(
                    enabled = enableBox.isChecked,
                    autoHandoffDownloads = autoBox.isChecked,
                    openAsDraft = draftBox.isChecked,
                    port = p
                )
                Toast.makeText(this, "GD3 settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmAndStartDownload(
        tabId: Long,
        isPrivate: Boolean,
        url: String,
        userAgent: String,
        contentDisposition: String,
        mime: String,
        forceBuiltIn: Boolean = false
    ) {
        val fileName = URLUtil.guessFileName(url, contentDisposition, mime)
        val cookie = cookieForTab(isPrivate, url)
        val referer = tabManager.getAwake(tabId)?.url.orEmpty()
        val startBuiltIn = {
            runWithStoragePermission {
                DownloadService.enqueue(this, tabId, isPrivate, url, fileName, mime, userAgent, cookie)
                if (!isPrivate) {
                    Toast.makeText(this, "Downloading $fileName…", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val gd3Cfg = GhostDownloaderClient.getConfig()
        val useGd3Option = !forceBuiltIn && gd3Cfg.enabled && GhostDownloaderClient.isInstalled(this)
        val sendToGd3 = {
            sendToGd3WithFeedback(
                source = "download",
                url = url,
                title = fileName,
                filename = fileName,
                userAgent = userAgent,
                cookie = cookie.orEmpty(),
                referer = referer,
                onUnavailable = {
                    Toast.makeText(this, "GD3 unavailable — falling back to built-in downloader", Toast.LENGTH_SHORT).show()
                    startBuiltIn()
                }
            )
        }

        if (isPrivate) {
            val builder = AlertDialog.Builder(this)
                .setTitle("Download in Private Mode")
                .setMessage("\"$fileName\" will remain saved on your device even after you close private tabs. Gunwale will not log it in Downloads history or stats." +
                    if (useGd3Option) "\n\nNote: Sending to Ghost Downloader 3 shares this URL and cookies outside Gunwale's Private profile." else "")
                .setPositiveButton("Built-in") { _, _ -> startBuiltIn() }
                .setNegativeButton("Cancel", null)
            if (useGd3Option) {
                builder.setNeutralButton("Send to GD3") { _, _ -> sendToGd3() }
            }
            builder.show()
        } else if (useGd3Option && gd3Cfg.autoHandoffDownloads) {
            sendToGd3()
        } else if (useGd3Option) {
            AlertDialog.Builder(this)
                .setTitle("Download \"$fileName\"")
                .setMessage("Choose which downloader to use.")
                .setPositiveButton("Built-in") { _, _ -> startBuiltIn() }
                .setNeutralButton("Ghost Downloader 3") { _, _ -> sendToGd3() }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            startBuiltIn()
        }
    }

    private fun runWithStoragePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingLegacyDownload = action
            storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            action()
        }
    }

    private fun toggleFullscreen(view: View?, callback: WebChromeClient.CustomViewCallback?) {
        if (view != null) {
            customView = view
            customViewCallback = callback
            fullscreenContainer.removeAllViews()
            fullscreenContainer.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            fullscreenContainer.visibility = View.VISIBLE
            rootLayout.visibility = View.GONE
        } else {
            fullscreenContainer.removeAllViews()
            fullscreenContainer.visibility = View.GONE
            rootLayout.visibility = View.VISIBLE
            customViewCallback?.onCustomViewHidden()
            customView = null
            customViewCallback = null
        }
    }

    private fun requestNotificationPermIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onStart() {
        super.onStart()
        val b = SystemSignals.readBattery(this)
        NativeBridge.call(
            "onBatteryChanged",
            JSONObject().put("level", b.level).put("charging", b.charging).put("powerSave", b.powerSave)
        )
        tabManager.onActivityStart()
    }

    override fun onStop() {
        super.onStop()
        tabManager.onActivityStop()
        NativeBridge.call("saveSession")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            tabManager.destroyAll()
            NativeBridge.shutdown()
        }
    }
}
