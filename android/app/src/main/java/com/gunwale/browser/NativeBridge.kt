package com.gunwale.browser

import androidx.annotation.Keep
import org.json.JSONObject

@Keep
object NativeBridge {
    init {
        System.loadLibrary("gunwale_core")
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

    fun shutdown() = nativeShutdown()
}
