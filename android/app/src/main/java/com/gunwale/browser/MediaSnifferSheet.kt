package com.gunwale.browser

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray

/**
 * Fullscreen touch sheet listing media streams passively detected on the active tab
 * (HLS `.m3u8`, DASH `.mpd`, direct video/audio) with Ghost Downloader 3 handoff
 * and built-in Rust downloader fallback actions.
 */
class MediaSnifferSheet(
    private val context: Context,
    private val onSendToGd3: (url: String, kind: String, title: String) -> Unit,
    private val onDownloadBuiltIn: (url: String, mime: String, title: String) -> Unit,
    private val onSendCurrentPage: () -> Unit,
    private val onClear: () -> Unit,
    private val onOpenSettings: () -> Unit
) {
    fun show(items: JSONArray, isPrivate: Boolean, gd3Installed: Boolean, pageUrl: String) {
        val dialog = Dialog(context, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0F12"))
            setPadding(dp(16), dp(24), dp(16), dp(16))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "Detected Media (${items.length()})"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF1F6"))
        }
        val settingsBtn = Button(context).apply {
            text = "GD3"
            setOnClickListener {
                dialog.dismiss()
                onOpenSettings()
            }
        }
        val clearBtn = Button(context).apply {
            text = "Clear"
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
            if (isPrivate) append(" · Private Mode: external handoff warns before sending URL/cookies")
        }
        root.addView(TextView(context).apply {
            text = statusText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor(if (isPrivate) "#C792EA" else "#9BA4B5"))
            setPadding(0, dp(4), 0, dp(10))
        })

        if (pageUrl.startsWith("http://") || pageUrl.startsWith("https://")) {
            val sendPageBtn = Button(context).apply {
                text = "Send current page to GD3 (yt-dlp)"
                isEnabled = gd3Installed
                setOnClickListener {
                    dialog.dismiss()
                    onSendCurrentPage()
                }
            }
            root.addView(sendPageBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }

        if (items.length() == 0) {
            listContainer.addView(TextView(context).apply {
                text = "No media streams detected on this page yet. Start playing a video or audio track, or use \"Send current page to GD3\" above."
                setTextColor(Color.parseColor("#9BA4B5"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(8), dp(24), dp(8), dp(24))
            })
        } else {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val mediaUrl = item.optString("url")
                val kind = item.optString("kind", "video")
                val mime = item.optString("mime", "")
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
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#171A21"))
                        cornerRadius = dp(10).toFloat()
                    }
                }

                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val badgeView = TextView(context).apply {
                    text = badge
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#0D0F12"))
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(badgeColor))
                        cornerRadius = dp(6).toFloat()
                    }
                }
                val labelView = TextView(context).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(Color.parseColor("#EEF1F6"))
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(dp(8), 0, 0, 0)
                }
                topRow.addView(badgeView)
                topRow.addView(labelView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                card.addView(topRow)

                card.addView(TextView(context).apply {
                    text = mediaUrl
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(Color.parseColor("#9BA4B5"))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, dp(4), 0, dp(8))
                })

                val actions = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                val gd3Btn = Button(context).apply {
                    text = "Send to GD3"
                    isEnabled = gd3Installed
                    setOnClickListener {
                        dialog.dismiss()
                        onSendToGd3(mediaUrl, kind, label)
                    }
                }
                actions.addView(gd3Btn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                if (kind == "video" || kind == "audio") {
                    val dlBtn = Button(context).apply {
                        text = "Built-in"
                        setOnClickListener {
                            dialog.dismiss()
                            onDownloadBuiltIn(mediaUrl, mime, label)
                        }
                    }
                    actions.addView(dlBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                        marginStart = dp(8)
                    })
                }
                card.addView(actions)

                listContainer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                })
            }
        }

        val scroll = ScrollView(context).apply { addView(listContainer) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val doneBtn = Button(context).apply {
            text = "Done"
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(doneBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        dialog.setContentView(root)
        dialog.show()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
}
