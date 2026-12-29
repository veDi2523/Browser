package com.rustybrowser.app

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Lightweight on-demand GitHub Releases updater linked to `veDi2523/Browser`.
 * Zero background polling — runs strictly when the user taps "Check for updates".
 */
object UpdateChecker {
    private const val RELEASES_API = "https://api.github.com/repos/veDi2523/Browser/releases/latest"
    const val RELEASES_PAGE = "https://github.com/veDi2523/Browser/releases"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    sealed class CheckResult {
        data class UpdateAvailable(
            val currentVersion: String,
            val latestVersion: String,
            val releaseUrl: String,
            val apkUrl: String?,
            val apkName: String?,
            val apkSize: Long,
            val notes: String
        ) : CheckResult()

        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Failed(val reason: String) : CheckResult()
    }

    fun check(currentVersion: String, onResult: (CheckResult) -> Unit) {
        executor.execute {
            val result = runCatching { fetchLatest(currentVersion) }
                .getOrElse { e -> CheckResult.Failed(e.message ?: e.javaClass.simpleName) }
            mainHandler.post { onResult(result) }
        }
    }

    fun showUpdateDialog(
        context: Context,
        currentVersion: String,
        onOpenUrl: (String) -> Unit,
        onDownloadApk: (url: String, fileName: String) -> Unit
    ) {
        Toast.makeText(context, "Checking GitHub Releases…", Toast.LENGTH_SHORT).show()
        check(currentVersion) { res ->
            when (res) {
                is CheckResult.UpdateAvailable -> {
                    val sizeText = if (res.apkSize > 0L) " (${UiStyle.formatBytes(res.apkSize)})" else ""
                    val notes = res.notes.trim().take(500).ifBlank { "New release available on GitHub." }
                    val builder = AlertDialog.Builder(context)
                        .setTitle("Update available: v${res.latestVersion}")
                        .setMessage("Installed: v${res.currentVersion}\nLatest: v${res.latestVersion}$sizeText\n\n$notes")
                        .setNegativeButton("Later", null)
                        .setNeutralButton("Releases") { _, _ -> onOpenUrl(res.releaseUrl) }
                    if (!res.apkUrl.isNullOrBlank()) {
                        val fileName = res.apkName ?: "rustybrowser-v${res.latestVersion}-android.apk"
                        builder.setPositiveButton("Download APK") { _, _ ->
                            onDownloadApk(res.apkUrl, fileName)
                        }
                    } else {
                        builder.setPositiveButton("Open") { _, _ -> onOpenUrl(res.releaseUrl) }
                    }
                    builder.show()
                }
                is CheckResult.UpToDate -> {
                    AlertDialog.Builder(context)
                        .setTitle("Up to date")
                        .setMessage("rustyBrowser v${res.currentVersion} is the latest release on veDi2523/Browser.")
                        .setPositiveButton("OK", null)
                        .setNeutralButton("Releases") { _, _ -> onOpenUrl(RELEASES_PAGE) }
                        .show()
                }
                is CheckResult.Failed -> {
                    AlertDialog.Builder(context)
                        .setTitle("Update check failed")
                        .setMessage("Could not reach GitHub Releases:\n${res.reason}")
                        .setPositiveButton("OK", null)
                        .setNeutralButton("Open Releases") { _, _ -> onOpenUrl(RELEASES_PAGE) }
                        .show()
                }
            }
        }
    }

    private fun fetchLatest(currentVersion: String): CheckResult {
        val conn = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 7_000
            readTimeout = 7_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "rustyBrowser-Android/$currentVersion")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                return CheckResult.Failed("HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").removePrefix("v").removePrefix("V").trim()
            if (tag.isEmpty()) return CheckResult.Failed("Missing tag_name")
            val htmlUrl = json.optString("html_url", RELEASES_PAGE)
            val notes = json.optString("body", "")

            if (compareSemver(tag, currentVersion) > 0) {
                var apkUrl: String? = null
                var apkName: String? = null
                var apkSize = 0L
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url")
                            apkName = name
                            apkSize = a.optLong("size", 0L)
                            break
                        }
                    }
                }
                CheckResult.UpdateAvailable(
                    currentVersion = currentVersion,
                    latestVersion = tag,
                    releaseUrl = htmlUrl,
                    apkUrl = apkUrl,
                    apkName = apkName,
                    apkSize = apkSize,
                    notes = notes
                )
            } else {
                CheckResult.UpToDate(currentVersion)
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Return >0 if `a` is newer than `b`, 0 if equal, <0 otherwise. */
    private fun compareSemver(a: String, b: String): Int {
        val pa = a.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val len = maxOf(pa.size, pb.size)
        for (i in 0 until len) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
