package com.rustybrowser.app

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Environment
import org.json.JSONObject

class RustyBrowserApp : Application() {
    lateinit var keySealer: KeystoreVault
        private set

    var initialSnapshot: JSONObject = JSONObject()
        private set

    var storageError: String? = null
        private set

    var onLowMemoryCallback: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        keySealer = KeystoreVault()
        val battery = SystemSignals.readBattery(this)
        val downloadsDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.absolutePath
            ?: filesDir.resolve("downloads").absolutePath
        val initJson = JSONObject().apply {
            put("filesDir", filesDir.absolutePath)
            put("cacheDir", cacheDir.absolutePath)
            put("downloadsDir", downloadsDir)
            put("systemLocale", resources.configuration.locales[0]?.toLanguageTag() ?: "en")
            put("darkMode", SystemSignals.isDarkMode(this@RustyBrowserApp))
            put("batteryLevel", battery.level)
            put("charging", battery.charging)
            put("powerSave", battery.powerSave)
        }
        val res = runCatching {
            JSONObject(NativeBridge.init(initJson.toString(), keySealer))
        }.getOrElse { e ->
            JSONObject().put("ok", false).put("error", e.message ?: "native init failed")
        }
        initialSnapshot = res
        if (!res.optBoolean("ok", false)) {
            storageError = res.optString("error", "Failed to initialize browser storage")
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            onLowMemoryCallback?.invoke()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        onLowMemoryCallback?.invoke()
    }
}
