package com.gunwale.browser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service (`dataSync`) executing downloads off the UI thread.
 *
 * - Disables auto-redirects and strips `Cookie` across host changes.
 * - Stages temporary downloads under `filesDir/downloads_tmp` (never `cacheDir`).
 * - Publishes completed files to `MediaStore.Downloads` (API 29+) and removes
 *   orphaned `IS_PENDING` rows on failure.
 * - Omits SQLite `downloads` / stats writes when `isPrivate == true`.
 * - Interrupts worker threads and disconnects active sockets on API 35 `onTimeout`.
 */
class DownloadService : Service() {
    companion object {
        private const val CHANNEL_ID = "gunwale_downloads"
        private const val NOTIF_ID_BASE = 2000
        private const val MAX_REDIRECTS = 10
        private const val EXTRA_URL = "url"
        private const val EXTRA_FILE_NAME = "fileName"
        private const val EXTRA_MIME = "mime"
        private const val EXTRA_USER_AGENT = "userAgent"
        private const val EXTRA_COOKIE = "cookie"
        private const val EXTRA_TAB_ID = "tabId"
        private const val EXTRA_PRIVATE = "isPrivate"

        private val nextNotifId = AtomicInteger(NOTIF_ID_BASE)

        fun enqueue(
            context: Context,
            tabId: Long,
            isPrivate: Boolean,
            url: String,
            fileName: String,
            mime: String,
            userAgent: String,
            cookie: String?
        ) {
            val intent = Intent(context, DownloadService::class.java).apply {
                putExtra(EXTRA_TAB_ID, tabId)
                putExtra(EXTRA_PRIVATE, isPrivate)
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_FILE_NAME, sanitizeFileName(fileName))
                putExtra(EXTRA_MIME, mime)
                putExtra(EXTRA_USER_AGENT, userAgent)
                putExtra(EXTRA_COOKIE, cookie ?: "")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        private fun sanitizeFileName(raw: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            return base.ifEmpty { "download-${System.currentTimeMillis()}" }
                .replace(Regex("[\\r\\n\"<>|:*?]"), "_")
        }
    }

    private val executor = Executors.newFixedThreadPool(2)
    private val activeCount = AtomicInteger(0)
    private val activeConnections = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
        val fileName = intent.getStringExtra(EXTRA_FILE_NAME) ?: "download"
        val mime = intent.getStringExtra(EXTRA_MIME) ?: "application/octet-stream"
        val userAgent = intent.getStringExtra(EXTRA_USER_AGENT) ?: ""
        val cookie = intent.getStringExtra(EXTRA_COOKIE).orEmpty()
        val tabId = intent.getLongExtra(EXTRA_TAB_ID, 0L)
        val isPrivate = intent.getBooleanExtra(EXTRA_PRIVATE, false)

        val notifId = nextNotifId.incrementAndGet()
        val notif = buildNotification(fileName, 0, -1, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(notifId, notif)
        }

        activeCount.incrementAndGet()
        executor.execute {
            runDownload(notifId, tabId, isPrivate, url, fileName, mime, userAgent, cookie)
            if (activeCount.decrementAndGet() <= 0) {
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        activeConnections.forEach { runCatching { it.disconnect() } }
        executor.shutdownNow()
        stopForeground(STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    override fun onDestroy() {
        activeConnections.forEach { runCatching { it.disconnect() } }
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun openFollowingRedirects(
        startUrl: String,
        userAgent: String,
        initialCookie: String
    ): HttpURLConnection {
        val startHost = runCatching { URL(startUrl).host.lowercase() }.getOrDefault("")
        var current = URL(startUrl)
        repeat(MAX_REDIRECTS) {
            val sendCookie = if (current.host.lowercase() == startHost) initialCookie else ""
            val conn = (current.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                if (userAgent.isNotEmpty()) setRequestProperty("User-Agent", userAgent)
                if (sendCookie.isNotEmpty()) setRequestProperty("Cookie", sendCookie)
            }
            activeConnections.add(conn)
            conn.connect()
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                activeConnections.remove(conn)
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("redirect without Location")
                current = URL(current, loc)
            } else {
                return conn
            }
        }
        throw IllegalStateException("too many redirects")
    }

    private fun runDownload(
        notifId: Int,
        tabId: Long,
        isPrivate: Boolean,
        rawUrl: String,
        fileName: String,
        mime: String,
        userAgent: String,
        cookie: String
    ) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val stageDir = File(filesDir, "downloads_tmp").apply { mkdirs() }
        val tempFile = File(stageDir, "${System.currentTimeMillis()}-$fileName.gwpart")
        var recordId = -1L
        if (!isPrivate) {
            recordId = NativeBridge.call(
                "recordDownload",
                JSONObject()
                    .put("tabId", tabId)
                    .put("url", rawUrl)
                    .put("path", tempFile.absolutePath)
                    .put("fileName", fileName)
            ).optLong("id", -1L)
        }

        var received = 0L
        var total = -1L
        var ok = false
        var finalUri: String? = null
        var conn: HttpURLConnection? = null
        try {
            conn = openFollowingRedirects(rawUrl, userAgent, cookie)
            total = conn.contentLengthLong
            val buf = ByteArray(64 * 1024)
            var lastUpdate = 0L
            conn.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    while (!Thread.currentThread().isInterrupted) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        received += n
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 250) {
                            lastUpdate = now
                            nm.notify(notifId, buildNotification(fileName, received, total, false))
                        }
                    }
                }
            }
            if (!Thread.currentThread().isInterrupted) {
                finalUri = publishToDownloads(tempFile, fileName, mime)
                ok = finalUri != null
            }
        } catch (_: Throwable) {
            ok = false
        } finally {
            conn?.let {
                activeConnections.remove(it)
                runCatching { it.disconnect() }
            }
            runCatching { tempFile.delete() }
        }

        if (!isPrivate && recordId >= 0) {
            NativeBridge.call(
                "finishDownload",
                JSONObject()
                    .put("id", recordId)
                    .put("ok", ok)
                    .put("received", received)
                    .put("total", total.coerceAtLeast(0L))
                    .put("finalPath", finalUri)
            )
        }
        nm.notify(notifId, buildNotification(fileName, received, total, true, ok))
    }

    private fun publishToDownloads(src: File, fileName: String, mime: String): String? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mime.ifEmpty { "application/octet-stream" })
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(src).use { inp -> inp.copyTo(out) }
                } ?: throw IllegalStateException("could not open MediaStore stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                uri.toString()
            } catch (_: Throwable) {
                runCatching { contentResolver.delete(uri, null, null) }
                null
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            val dst = File(dir, fileName)
            FileInputStream(src).use { inp ->
                FileOutputStream(dst).use { out -> inp.copyTo(out) }
            }
            dst.absolutePath
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.download_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.download_channel_desc)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(
        fileName: String,
        received: Long,
        total: Long,
        finished: Boolean,
        ok: Boolean = true
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(fileName)
            .setOnlyAlertOnce(true)
        if (finished) {
            builder.setSmallIcon(
                if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error
            )
            builder.setContentText(if (ok) "Download complete" else "Download failed")
            builder.setOngoing(false)
        } else {
            if (total > 0) {
                builder.setProgress(100, ((received * 100) / total).toInt().coerceIn(0, 100), false)
            } else {
                builder.setProgress(0, 0, true)
            }
            builder.setContentText("Downloading…")
            builder.setOngoing(true)
        }
        return builder.build()
    }
}
