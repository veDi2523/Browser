package com.rustybrowser.app

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Fullscreen responsive phone/tablet sheet listing media streams passively detected
 * on the active tab (HLS `.m3u8`, DASH `.mpd`, direct video/audio) with:
 * - Real file size indication (`Content-Length` / `Content-Range` probe cached in Rust)
 * - Ghost Downloader 3 handoff & built-in Rust downloader fallback
 * - Frosted Glass styling & `uiScale` scaling
 */
class MediaSnifferSheet(
    private val context: Context,
    private val theme: UiThemeState,
    private val onSendToGd3: (url: String, kind: String, title: String) -> Unit,
    private val onDownloadBuiltIn: (url: String, mime: String, title: String) -> Unit,
    private val onSendCurrentPage: () -> Unit,
    private val onClear: () -> Unit,
    private val onOpenSettings: () -> Unit,
    private val onSizeResolved: (url: String, sizeBytes: Long) -> Unit = { _, _ -> }
) {
    private val probeExecutor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun show(
        items: JSONArray,
        isPrivate: Boolean,
        gd3Installed: Boolean,
        pageUrl: String,
        userAgent: String = "",
        cookieProvider: (String) -> String? = { null }
    ) {
        val dialog = Dialog(context, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        val s = theme.uiScale
        val widthDp = UiStyle.screenWidthDp(context)
        val cols = if (widthDp >= 720) 2 else 1
        val tablet = UiStyle.isTablet(context) || widthDp >= 600

        val outer = FrameLayout(context)
        outer.addView(UiStyle.createAmbientBackdrop(context, theme, isPrivate))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = UiStyle.dp(context, if (tablet) 28 else 16, s)
            setPadding(padH, UiStyle.dp(context, 24, s), padH, UiStyle.dp(context, 16, s))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "Detected Media (${items.length()})"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(20f, s))
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(theme.textColor)
        }
        val settingsBtn = Button(context).apply {
            text = "GD3"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(13f, s))
            setOnClickListener {
                dialog.dismiss()
                onOpenSettings()
            }
        }
        val clearBtn = Button(context).apply {
            text = "Clear"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(13f, s))
            isEnabled = items.length() > 0
            setOnClickListener {
                dialog.dismiss()
                onClear()
            }
        }
        header.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(settingsBtn)
        header.addView(clearBtn)
        root.addView(header)

        val statusText = buildString {
            append(if (gd3Installed) "Ghost Downloader 3 detected" else "Ghost Downloader 3 not installed (built-in downloader ready)")
            if (isPrivate) append(" · Private Mode: tap size pill to probe; handoff warns before sharing URL/cookies")
        }
        root.addView(TextView(context).apply {
            text = statusText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(12f, s))
            setTextColor(if (isPrivate) Color.parseColor("#C792EA") else theme.mutedTextColor)
            setPadding(0, UiStyle.dp(context, 4, s), 0, UiStyle.dp(context, 10, s))
        })

        if (pageUrl.startsWith("http://") || pageUrl.startsWith("https://")) {
            val sendPageBtn = Button(context).apply {
                text = "Send current page to GD3 (yt-dlp)"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(13.5f, s))
                isEnabled = gd3Installed
                setOnClickListener {
                    dialog.dismiss()
                    onSendCurrentPage()
                }
            }
            root.addView(sendPageBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiStyle.dp(context, 10, s)
            })
        }

        val grid = GridLayout(context).apply {
            columnCount = cols
            setPadding(0, UiStyle.dp(context, 4, s), 0, UiStyle.dp(context, 12, s))
        }

        if (items.length() == 0) {
            grid.columnCount = 1
            grid.addView(TextView(context).apply {
                text = "No media streams detected on this page yet. Start playing a video or audio track, or use \"Send current page to GD3\" above."
                setTextColor(theme.mutedTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(14f, s))
                setPadding(UiStyle.dp(context, 8, s), UiStyle.dp(context, 24, s), UiStyle.dp(context, 8, s), UiStyle.dp(context, 24, s))
            })
        } else {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val mediaUrl = item.optString("url")
                val kind = item.optString("kind", "video")
                val mime = item.optString("mime", "")
                val cachedSize = item.optLong("size", 0L)
                val label = item.optString("title").ifBlank { mediaUrl.substringAfterLast('/').substringBefore('?').ifBlank { mediaUrl } }
                val badge = when (kind) {
                    "m3u8" -> "HLS"
                    "dash" -> "DASH"
                    "audio" -> "AUDIO"
                    else -> "VIDEO"
                }
                val badgeColor = when (kind) {
                    "m3u8", "dash" -> "#F59E0B"
                    "audio" -> "#22C55E"
                    else -> "#5E8BFF"
                }

                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(
                        UiStyle.dp(context, 14, s),
                        UiStyle.dp(context, 12, s),
                        UiStyle.dp(context, 14, s),
                        UiStyle.dp(context, 12, s)
                    )
                    background = UiStyle.cardDrawable(context, theme, cornerDp = 14f)
                }

                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val badgeView = TextView(context).apply {
                    text = badge
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(11f, s))
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#0D0F12"))
                    setPadding(UiStyle.dp(context, 7, s), UiStyle.dp(context, 2, s), UiStyle.dp(context, 7, s), UiStyle.dp(context, 2, s))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(badgeColor))
                        cornerRadius = UiStyle.dp(context, 6, s).toFloat()
                    }
                }
                val labelView = TextView(context).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(14f, s))
                    setTextColor(theme.textColor)
                    typeface = Typeface.DEFAULT_BOLD
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(UiStyle.dp(context, 8, s), 0, UiStyle.dp(context, 8, s), 0)
                }
                val sizePill = TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(11f, s))
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(theme.accentColor)
                    setPadding(UiStyle.dp(context, 8, s), UiStyle.dp(context, 2, s), UiStyle.dp(context, 8, s), UiStyle.dp(context, 2, s))
                    background = GradientDrawable().apply {
                        setColor(UiStyle.withAlpha(theme.accentColor, 34))
                        cornerRadius = UiStyle.dp(context, 8, s).toFloat()
                    }
                    text = when {
                        kind == "m3u8" -> "Stream (HLS)"
                        kind == "dash" -> "Stream (DASH)"
                        cachedSize > 0L -> UiStyle.formatBytes(cachedSize)
                        isPrivate -> "Check size"
                        else -> "Checking…"
                    }
                }

                val triggerProbe = {
                    sizePill.text = "Checking…"
                    probeSizeAsync(mediaUrl, pageUrl, userAgent, cookieProvider(mediaUrl)) { bytes ->
                        mainHandler.post {
                            if (!dialog.isShowing) return@post
                            if (bytes > 0L) {
                                sizePill.text = UiStyle.formatBytes(bytes)
                                onSizeResolved(mediaUrl, bytes)
                            } else {
                                sizePill.text = "Size unknown"
                            }
                        }
                    }
                }

                if ((kind == "video" || kind == "audio") && cachedSize <= 0L) {
                    if (isPrivate) {
                        // In Private Mode, only probe when explicitly tapped by the user.
                        UiStyle.applyRipple(sizePill)
                        sizePill.setOnClickListener { triggerProbe() }
                    } else {
                        triggerProbe()
                    }
                }

                topRow.addView(badgeView)
                topRow.addView(labelView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                topRow.addView(sizePill)
                card.addView(topRow)

                card.addView(TextView(context).apply {
                    text = mediaUrl
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(11f, s))
                    setTextColor(theme.mutedTextColor)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, UiStyle.dp(context, 6, s), 0, UiStyle.dp(context, 10, s))
                })

                val actions = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                val gd3Btn = Button(context).apply {
                    text = "Send to GD3"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(13f, s))
                    isEnabled = gd3Installed
                    setOnClickListener {
                        dialog.dismiss()
                        onSendToGd3(mediaUrl, kind, label)
                    }
                }
                actions.addView(gd3Btn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                if (kind == "video" || kind == "audio") {
                    val dlBtn = Button(context).apply {
                        text = if (cachedSize > 0L) "Download (${UiStyle.formatBytes(cachedSize)})" else "Built-in"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(13f, s))
                        setOnClickListener {
                            dialog.dismiss()
                            onDownloadBuiltIn(mediaUrl, mime, label)
                        }
                    }
                    actions.addView(dlBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                        marginStart = UiStyle.dp(context, 8, s)
                    })
                }
                card.addView(actions)

                val gap = UiStyle.dp(context, 8, s)
                val lp = GridLayout.LayoutParams().apply {
                    width = 0
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(if (cols > 1) gap / 2 else 0, 0, if (cols > 1) gap / 2 else 0, gap)
                }
                grid.addView(card, lp)
            }
        }

        val scroll = ScrollView(context).apply { addView(grid) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val doneBtn = Button(context).apply {
            text = "Done"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(14f, s))
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(doneBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        outer.addView(root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        dialog.setOnDismissListener { probeExecutor.shutdownNow() }
        dialog.setContentView(outer)
        dialog.show()
    }

    private fun probeSizeAsync(
        urlStr: String,
        referer: String,
        userAgent: String,
        cookie: String?,
        onDone: (Long) -> Unit
    ) {
        if (!urlStr.startsWith("http://") && !urlStr.startsWith("https://")) {
            onDone(0L)
            return
        }
        probeExecutor.execute {
            val size = runCatching {
                val headSize = requestSize(urlStr, "HEAD", referer, userAgent, cookie, rangeHeader = null)
                if (headSize > 0L) headSize
                else requestSize(urlStr, "GET", referer, userAgent, cookie, rangeHeader = "bytes=0-0")
            }.getOrDefault(0L)
            onDone(size)
        }
    }

    private fun requestSize(
        urlStr: String,
        method: String,
        referer: String,
        userAgent: String,
        cookie: String?,
        rangeHeader: String?
    ): Long {
        val conn = (URL(urlStr).openConnection() as? HttpURLConnection) ?: return 0L
        return try {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 4_000
            conn.readTimeout = 4_000
            conn.requestMethod = method
            if (userAgent.isNotBlank()) conn.setRequestProperty("User-Agent", userAgent)
            if (referer.startsWith("http://") || referer.startsWith("https://")) {
                conn.setRequestProperty("Referer", referer)
            }
            if (!cookie.isNullOrBlank()) conn.setRequestProperty("Cookie", cookie)
            if (rangeHeader != null) conn.setRequestProperty("Range", rangeHeader)
            conn.connect()

            val contentRange = conn.getHeaderField("Content-Range")
            if (!contentRange.isNullOrBlank() && contentRange.contains('/')) {
                val total = contentRange.substringAfterLast('/').trim().toLongOrNull()
                if (total != null && total > 0L) return total
            }
            val cl = conn.contentLengthLong
            if (cl > 0L && rangeHeader == null) cl else 0L
        } finally {
            conn.disconnect()
        }
    }
}
