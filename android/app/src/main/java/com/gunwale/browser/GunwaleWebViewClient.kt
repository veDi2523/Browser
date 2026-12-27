package com.gunwale.browser

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream

/**
 * Intercepts requests through Gunwale's Rust core:
 * - Serves `https://gunwale.internal/*` directly from embedded minified assets with CSP.
 * - Routes HTTP/HTTPS requests through `NativeBridge.checkRequest` for tracking-param
 *   stripping, HTTPS-Only upgrades / POST interstitial, and `adblock::RuleEngine` blocking.
 * - Handles external intents (`tel:`, `mailto:`, `geo:`, `intent:`) safely.
 */
class GunwaleWebViewClient(
    private val tabId: Long,
    private val isPrivate: Boolean,
    private val onPageStartedCb: (String) -> Unit,
    private val onPageFinishedCb: (WebView, String) -> Unit,
    private val onExternalRedirect: (String) -> Unit
) : WebViewClient() {

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        val req = request ?: return null
        val url = req.url?.toString() ?: return null

        // 1. Serve Gunwale internal virtual origin directly from Rust core.
        if (url.startsWith(InternalIpcBridge.INTERNAL_ORIGIN)) {
            val res = NativeBridge.serveInternal(url) ?: return WebResourceResponse(
                "text/plain",
                "utf-8",
                404,
                "Not Found",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(ByteArray(0))
            )
            val status = (res[0] as? String)?.toIntOrNull() ?: 200
            val rawMime = (res[1] as? String) ?: "text/plain"
            val mime = rawMime.substringBefore(';').trim()
            val charset = if (rawMime.contains("charset=")) {
                rawMime.substringAfter("charset=").trim()
            } else {
                "utf-8"
            }
            val csp = (res[2] as? String).orEmpty()
            val body = (res[3] as? ByteArray) ?: ByteArray(0)
            val headers = mutableMapOf(
                "X-Content-Type-Options" to "nosniff",
                "Referrer-Policy" to "no-referrer"
            )
            if (csp.isNotEmpty()) {
                headers["Content-Security-Policy"] = csp
            }
            return WebResourceResponse(
                mime,
                charset,
                status,
                if (status == 200) "OK" else "Error",
                headers,
                ByteArrayInputStream(body)
            )
        }

        // 2. Run Rust adblock / privacy check on HTTP(S) subresources & POST HTTPS-Only.
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return null
        }
        val headers = req.requestHeaders ?: emptyMap()
        val dest = headers["Sec-Fetch-Dest"] ?: headers["sec-fetch-dest"] ?: ""
        val accept = headers["Accept"] ?: headers["accept"] ?: ""
        val method = req.method ?: "GET"
        val firstParty = view?.url ?: url

        val decision = NativeBridge.checkRequest(
            tabId = tabId,
            isMainFrame = req.isForMainFrame,
            method = method,
            url = url,
            firstParty = firstParty,
            secFetchDest = dest,
            accept = accept
        )
        return when (decision.optString("action")) {
            "block" -> WebResourceResponse(
                "text/plain",
                "utf-8",
                403,
                "Blocked by Gunwale",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(ByteArray(0))
            )
            "httpsWarning" -> {
                val warnUrl = decision.optString("redirectUrl")
                if (warnUrl.isNotEmpty()) onExternalRedirect(warnUrl)
                WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    403,
                    "HTTPS-Only",
                    mapOf("Cache-Control" to "no-store"),
                    ByteArrayInputStream(ByteArray(0))
                )
            }
            else -> null
        }
    }

    override fun shouldOverrideUrlLoading(
        view: WebView?,
        request: WebResourceRequest?
    ): Boolean {
        val req = request ?: return false
        val uri = req.url ?: return false
        val url = uri.toString()
        val scheme = uri.scheme?.lowercase() ?: ""

        // Note: addWebMessageListener automatically scopes privileged IPC to https://gunwale.internal.
        val currentUrl = view?.url.orEmpty()

        if (scheme == "gunwale") {
            val host = uri.host ?: "settings"
            val query = uri.encodedQuery?.let { "?$it" }.orEmpty()
            view?.loadUrl("${InternalIpcBridge.INTERNAL_ORIGIN}/$host/$query")
            return true
        }

        if (scheme != "http" && scheme != "https" && scheme != "about" && scheme != "data" && scheme != "blob") {
            return try {
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                view?.context?.startActivity(intent)
                true
            } catch (_: ActivityNotFoundException) {
                true
            }
        }

        if (req.isForMainFrame && (scheme == "http" || scheme == "https")) {
            val decision = NativeBridge.checkRequest(
                tabId = tabId,
                isMainFrame = true,
                method = req.method ?: "GET",
                url = url,
                firstParty = currentUrl,
                secFetchDest = "document",
                accept = "text/html"
            )
            when (decision.optString("action")) {
                "redirect", "httpsWarning" -> {
                    val target = decision.optString("redirectUrl")
                    if (target.isNotEmpty() && target != url) {
                        view?.loadUrl(target)
                        return true
                    }
                }
            }
        }
        return false
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        if (!url.isNullOrEmpty()) onPageStartedCb(url)
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        if (view != null && !url.isNullOrEmpty()) {
            onPageFinishedCb(view, url)
        }
    }

    override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: WebResourceError?
    ) {
        if (request?.isForMainFrame == true && error != null && view != null) {
            val failedUrl = Uri.encode(request.url?.toString().orEmpty())
            val code = Uri.encode(error.description?.toString() ?: "ERR_FAILED")
            view.loadUrl("${InternalIpcBridge.INTERNAL_ORIGIN}/error/?url=$failedUrl&code=$code")
        }
    }
}
