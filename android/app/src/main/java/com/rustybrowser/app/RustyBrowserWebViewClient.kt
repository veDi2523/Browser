package com.rustybrowser.app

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
 * Intercepts requests through rustyBrowser's Rust core:
 * - Serves `https://rustybrowser.internal/` directly from embedded minified assets with CSP,
 *   `Cache-Control`, and `X-Frame-Options` preserved.
 * - Reads `@Volatile currentMainFrameUrl` inside `shouldInterceptRequest` (never
 *   calling `view?.url` off the main thread).
 * - Blocks untrusted external webpages/subframes from navigating to `rustybrowser://` or
 *   `https://rustybrowser.internal`.
 */
class RustyBrowserWebViewClient(
    private val tabId: Long,
    private val isPrivate: Boolean,
    private val onPageStartedCb: (String) -> Unit,
    private val onPageFinishedCb: (WebView, String) -> Unit,
    private val onExternalRedirect: (String) -> Unit,
    private val onMediaDetected: (tabId: Long) -> Unit = {},
    private val onExternalDownload: (tabId: Long, isPrivate: Boolean, url: String) -> Unit = { _, _, _ -> }
) : WebViewClient() {

    @Volatile
    var currentMainFrameUrl: String = ""

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        val req = request ?: return null
        val url = req.url?.toString() ?: return null

        // 1. Serve rustyBrowser internal virtual origin strictly (exact delimiter match).
        if (InternalIpcBridge.isInternalOriginUrl(url)) {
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
            val cacheControl = (res[3] as? String).orEmpty()
            val xFrameOptions = (res[4] as? String).orEmpty()
            val body = (res[5] as? ByteArray) ?: ByteArray(0)
            val headers = mutableMapOf(
                "X-Content-Type-Options" to "nosniff",
                "Referrer-Policy" to "no-referrer"
            )
            if (csp.isNotEmpty()) headers["Content-Security-Policy"] = csp
            if (cacheControl.isNotEmpty()) headers["Cache-Control"] = cacheControl
            if (xFrameOptions.isNotEmpty()) headers["X-Frame-Options"] = xFrameOptions
            return WebResourceResponse(
                mime,
                charset,
                status,
                if (status == 200) "OK" else "Error",
                headers,
                ByteArrayInputStream(body)
            )
        }

        // 2. Run Rust adblock / privacy check on HTTP(S) subresources & main-frame redirects/POSTs.
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return null
        }
        val headers = req.requestHeaders ?: emptyMap()
        val dest = headers["Sec-Fetch-Dest"] ?: headers["sec-fetch-dest"] ?: ""
        val accept = headers["Accept"] ?: headers["accept"] ?: ""
        val method = req.method ?: "GET"
        val firstParty = currentMainFrameUrl.ifEmpty { url }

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
                "Blocked by rustyBrowser",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(ByteArray(0))
            )
            "redirect" -> {
                if (req.isForMainFrame) {
                    val target = decision.optString("redirectUrl")
                    if (target.isNotEmpty() && target != url &&
                        (target.startsWith("https://") || target.startsWith("http://"))
                    ) {
                        onExternalRedirect(target)
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            204,
                            "Redirected",
                            mapOf("Cache-Control" to "no-store"),
                            ByteArrayInputStream(ByteArray(0))
                        )
                    }
                }
                null
            }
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
            else -> {
                if (!req.isForMainFrame) {
                    val mimeHint = GhostDownloaderClient.sniffMimeHint(url, dest, accept)
                    if (mimeHint != null) {
                        val sniffRes = NativeBridge.call(
                            "gd3SniffMedia",
                            org.json.JSONObject()
                                .put("tabId", tabId)
                                .put("url", url)
                                .put("mime", mimeHint)
                                .put("pageUrl", firstParty)
                                .put("title", "")
                        )
                        if (sniffRes.optBoolean("added", false)) {
                            onMediaDetected(tabId)
                        }
                    }
                }
                null
            }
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
        val currentUrl = view?.url.orEmpty()

        // Never let untrusted external webpages or subframes navigate into privileged internal pages.
        if (scheme == "rustybrowser" || InternalIpcBridge.isInternalOriginUrl(url)) {
            if (!req.isForMainFrame || !InternalIpcBridge.isInternalOriginUrl(currentUrl)) {
                return true
            }
            if (scheme == "rustybrowser") {
                val host = uri.host ?: "settings"
                if (host.equals("passwords", ignoreCase = true)) {
                    // Must go through Activity auth gate.
                    return true
                }
                val query = uri.encodedQuery?.let { "?$it" }.orEmpty()
                val target = "${InternalIpcBridge.INTERNAL_ORIGIN}/$host/$query"
                currentMainFrameUrl = target
                view?.loadUrl(target)
                return true
            }
            currentMainFrameUrl = url
            return false
        }

        if (scheme != "http" && scheme != "https" && scheme != "about" && scheme != "data" && scheme != "blob") {
            if (GhostDownloaderClient.isExternalDownloadScheme(url)) {
                onExternalDownload(tabId, isPrivate, url)
                return true
            }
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
            currentMainFrameUrl = url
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
                        currentMainFrameUrl = target
                        if (target.startsWith("https://") || target.startsWith("http://")) {
                            val hdrs = NativeBridge.privacyHeadersMap()
                            if (hdrs.isNotEmpty()) view?.loadUrl(target, hdrs) else view?.loadUrl(target)
                        } else {
                            view?.loadUrl(target)
                        }
                        return true
                    }
                }
            }
        }
        return false
    }

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        if (!url.isNullOrEmpty()) {
            currentMainFrameUrl = url
            onPageStartedCb(url)
        }
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        if (view != null && !url.isNullOrEmpty()) {
            currentMainFrameUrl = url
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
            val errPage = "${InternalIpcBridge.INTERNAL_ORIGIN}/error/?url=$failedUrl&code=$code"
            currentMainFrameUrl = errPage
            view.loadUrl(errPage)
        }
    }
}
