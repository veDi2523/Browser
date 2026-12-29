package com.rustybrowser.app

import androidx.annotation.Keep
import org.json.JSONObject

@Keep
fun interface DownloadProgressCallback {
    @Keep
    fun onProgress(received: Long, total: Long)
}

@Keep
object NativeBridge {
    init {
        System.loadLibrary("rustybrowser_core")
    }

    @JvmStatic
    private external fun nativeInit(initJson: String, keySealer: Any): String

    @JvmStatic
    private external fun nativeCall(action: String, payloadJson: String): String

    @JvmStatic
    private external fun nativeCheckRequest(
        tabId: Long,
        isMainFrame: Boolean,
        method: String,
        url: String,
        firstParty: String,
        secFetchDest: String,
        accept: String
    ): String

    @JvmStatic
    private external fun nativeServeInternal(url: String): Array<Any?>?

    @JvmStatic
    private external fun nativeRunDownload(
        downloadId: Long,
        url: String,
        destPath: String,
        userAgent: String,
        cookie: String,
        accelerated: Boolean,
        progressCb: Any
    ): String

    @JvmStatic
    private external fun nativeShutdown()

    fun init(initJson: String, keySealer: KeystoreVault): String =
        nativeInit(initJson, keySealer)

    fun call(action: String, payload: JSONObject = JSONObject()): JSONObject {
        val raw = nativeCall(action, payload.toString())
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    fun checkRequest(
        tabId: Long,
        isMainFrame: Boolean,
        method: String,
        url: String,
        firstParty: String,
        secFetchDest: String,
        accept: String
    ): JSONObject {
        val raw = nativeCheckRequest(tabId, isMainFrame, method, url, firstParty, secFetchDest, accept)
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject().put("action", "allow"))
    }

    fun serveInternal(url: String): Array<Any?>? = nativeServeInternal(url)

    fun runDownload(
        downloadId: Long,
        url: String,
        destPath: String,
        userAgent: String,
        cookie: String,
        accelerated: Boolean,
        onProgress: (Long, Long) -> Unit
    ): JSONObject {
        val cb = DownloadProgressCallback { received, total -> onProgress(received, total) }
        val raw = nativeRunDownload(downloadId, url, destPath, userAgent, cookie, accelerated, cb)
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject().put("ok", false))
    }

    fun privacyHeadersMap(): Map<String, String> {
        val obj = call("privacyHeaders")
        val out = mutableMapOf<String, String>()
        obj.keys().forEach { k ->
            val v = obj.optString(k)
            if (v.isNotEmpty()) out[k] = v
        }
        return out
    }

    fun shutdown() = nativeShutdown()
}
