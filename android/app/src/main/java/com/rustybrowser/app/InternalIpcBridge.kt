package com.rustybrowser.app

import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/**
 * Origin-scoped IPC bridge for rustyBrowser internal pages (`https://rustybrowser.internal`).
 *
 * Uses `WebViewCompat.addWebMessageListener` (WebView 81+) restricted strictly to
 * `https://rustybrowser.internal` AND `isMainFrame == true`. Never attaches a global
 * `@JavascriptInterface` to external web pages.
 */
object InternalIpcBridge {
    const val INTERNAL_ORIGIN = "https://rustybrowser.internal"
    private const val JS_OBJ_NAME = "__rustyBrowserIpc"

    /** True only when `url` is strictly on `https://rustybrowser.internal` (with delimiter). */
    fun isInternalOriginUrl(url: String): Boolean {
        if (!url.startsWith(INTERNAL_ORIGIN)) return false
        if (url.length == INTERNAL_ORIGIN.length) return true
        val next = url[INTERNAL_ORIGIN.length]
        return next == '/' || next == '?' || next == '#'
    }

    fun supportsScopedListener(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)

    fun attachIfSupported(
        webView: WebView,
        tabId: Long,
        onAction: (JSONObject) -> Unit
    ): Boolean {
        if (!supportsScopedListener()) return false
        WebViewCompat.addWebMessageListener(
            webView,
            JS_OBJ_NAME,
            setOf(INTERNAL_ORIGIN)
        ) { view, message, sourceOrigin, isMainFrame, replyProxy ->
            val raw = message.data ?: return@addWebMessageListener
            val originStr = sourceOrigin.toString()
            if (!isMainFrame || originStr != INTERNAL_ORIGIN) {
                return@addWebMessageListener
            }
            val actualUrl = view.url ?: ""
            val payload = JSONObject().apply {
                put("tabId", tabId)
                put("actualUrl", actualUrl)
                put("isMainFrame", isMainFrame)
                put("body", raw)
            }
            val response = NativeBridge.call("ipc", payload)
            onAction(response)
            // Always send the reply back to `window.__rustyBrowserIpc` -> `window.mbReceive(msg)`.
            runCatching { replyProxy.postMessage(response.toString()) }
        }
        return true
    }
}
