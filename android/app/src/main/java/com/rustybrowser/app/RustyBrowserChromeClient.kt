package com.rustybrowser.app

import android.app.AlertDialog
import android.net.Uri
import android.view.View
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.EditText
import org.json.JSONObject

/**
 * Handles progress bar, page title, JS alert/confirm/prompt suppression (via
 * rustyBrowser's Rust `dialogs.rs`), file chooser, and fullscreen video.
 */
class RustyBrowserChromeClient(
    private val tabId: Long,
    private val onProgress: (Int) -> Unit,
    private val onTitle: (String) -> Unit,
    private val onFileChooser: (ValueCallback<Array<Uri>>?, FileChooserParams?) -> Boolean,
    private val onFullscreenToggle: (View?, CustomViewCallback?) -> Unit
) : WebChromeClient() {

    override fun onProgressChanged(view: WebView?, newProgress: Int) {
        onProgress(newProgress)
    }

    override fun onReceivedTitle(view: WebView?, title: String?) {
        if (!title.isNullOrBlank()) onTitle(title)
    }

    override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?
    ): Boolean = onFileChooser(filePathCallback, fileChooserParams)

    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        onFullscreenToggle(view, callback)
    }

    override fun onHideCustomView() {
        onFullscreenToggle(null, null)
    }

    override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
        val ctx = view?.context ?: return false
        val policy = NativeBridge.call("dialogPolicy", JSONObject().put("tabId", tabId)).optString("policy", "plain")
        if (policy == "refused") {
            result?.cancel()
            return true
        }
        val b = AlertDialog.Builder(ctx)
            .setMessage(message ?: "")
            .setPositiveButton("OK") { _, _ -> result?.confirm() }
            .setOnCancelListener { result?.cancel() }
        if (policy == "withChoice") {
            b.setNeutralButton("Stop dialogs") { _, _ ->
                NativeBridge.call("dialogClosed", JSONObject().put("tabId", tabId).put("refuseMore", true))
                result?.cancel()
            }
        }
        b.show()
        return true
    }

    override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
        val ctx = view?.context ?: return false
        val policy = NativeBridge.call("dialogPolicy", JSONObject().put("tabId", tabId)).optString("policy", "plain")
        if (policy == "refused") {
            result?.cancel()
            return true
        }
        AlertDialog.Builder(ctx)
            .setMessage(message ?: "")
            .setPositiveButton("OK") { _, _ -> result?.confirm() }
            .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
            .setOnCancelListener { result?.cancel() }
            .show()
        return true
    }

    override fun onJsPrompt(
        view: WebView?,
        url: String?,
        message: String?,
        defaultValue: String?,
        result: JsPromptResult?
    ): Boolean {
        val ctx = view?.context ?: return false
        val input = EditText(ctx).apply { setText(defaultValue ?: "") }
        AlertDialog.Builder(ctx)
            .setMessage(message ?: "")
            .setView(input)
            .setPositiveButton("OK") { _, _ -> result?.confirm(input.text.toString()) }
            .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
            .setOnCancelListener { result?.cancel() }
            .show()
        return true
    }
}
