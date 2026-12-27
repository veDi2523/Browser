package com.gunwale.browser

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight zero-WebView native New Tab screen mirroring Gunwale's principle
 * that opening a New Tab allocates zero extra WebView renderer processes.
 */
class NewTabView(
    context: Context,
    private val onNavigate: (String) -> Unit
) : ScrollView(context) {

    private val container = LinearLayout(context)
    private val clockView = TextView(context)
    private val greetingView = TextView(context)
    private val searchBox = EditText(context)
    private val linksGrid = GridLayout(context)

    private var bgColor = Color.parseColor("#0D0F12")
    private var surfaceColor = Color.parseColor("#171A21")
    private var textColor = Color.parseColor("#EEF1F6")
    private var accentColor = Color.parseColor("#5E8BFF")

    init {
        isFillViewport = true
        setBackgroundColor(bgColor)

        container.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(56), dp(24), dp(32))
        }

        clockView.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 48f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(textColor)
            gravity = Gravity.CENTER
        }

        greetingView.apply {
            text = "Gunwale"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.argb(180, Color.red(textColor), Color.green(textColor), Color.blue(textColor)))
            gravity = Gravity.CENTER
        }

        searchBox.apply {
            hint = "Search or enter address"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(textColor)
            setHintTextColor(Color.argb(130, Color.red(textColor), Color.green(textColor), Color.blue(textColor)))
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadius = dp(14).toFloat()
            }
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    val q = text.toString().trim()
                    if (q.isNotEmpty()) {
                        text.clear()
                        clearFocus()
                        onNavigate(q)
                    }
                    true
                } else {
                    false
                }
            }
        }

        linksGrid.apply {
            columnCount = 4
        }

        container.addView(clockView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        container.addView(greetingView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(28)
        })
        container.addView(searchBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(28)
        })
        container.addView(linksGrid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        addView(container, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    fun applyState(state: JSONObject, isPrivate: Boolean = false) {
        val theme = state.optJSONObject("theme")
        if (theme != null) {
            bgColor = parseHex(theme.optString("bg"), bgColor)
            surfaceColor = parseHex(theme.optString("surface"), surfaceColor)
            textColor = parseHex(theme.optString("text"), textColor)
            accentColor = parseHex(theme.optString("accent"), accentColor)
        }
        val effectiveBg = if (isPrivate) Color.parseColor("#181326") else bgColor
        setBackgroundColor(effectiveBg)
        clockView.setTextColor(textColor)
        val showClock = state.optBoolean("showClock", true)
        clockView.visibility = if (showClock) VISIBLE else GONE
        val fmt = if (state.optBoolean("clock24h", true)) "HH:mm" else "h:mm a"
        clockView.text = SimpleDateFormat(fmt, Locale.getDefault()).format(Date())

        greetingView.text = if (isPrivate) "Private Browsing" else state.optString("appName", "Gunwale")
        greetingView.setTextColor(if (isPrivate) Color.parseColor("#D0B4FF") else Color.argb(180, Color.red(textColor), Color.green(textColor), Color.blue(textColor)))

        searchBox.visibility = if (state.optBoolean("showSearch", true)) VISIBLE else GONE
        searchBox.setTextColor(textColor)
        searchBox.setHintTextColor(Color.argb(130, Color.red(textColor), Color.green(textColor), Color.blue(textColor)))
        searchBox.background = GradientDrawable().apply {
            setColor(surfaceColor)
            cornerRadius = dp(14).toFloat()
        }

        linksGrid.removeAllViews()
        val links = state.optJSONArray("quickLinks") ?: return
        for (i in 0 until links.length().coerceAtMost(8)) {
            val item = links.optJSONObject(i) ?: continue
            val title = item.optString("title", "Site")
            val url = item.optString("url", "")
            val tile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(10), dp(6), dp(10))
                setOnClickListener { if (url.isNotEmpty()) onNavigate(url) }
            }
            val monogram = TextView(context).apply {
                text = title.firstOrNull()?.uppercase() ?: "•"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accentColor)
                background = GradientDrawable().apply {
                    setColor(surfaceColor)
                    cornerRadius = dp(14).toFloat()
                }
            }
            val label = TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(textColor)
                gravity = Gravity.CENTER
                isSingleLine = true
                setPadding(0, dp(6), 0, 0)
            }
            tile.addView(monogram, LinearLayout.LayoutParams(dp(48), dp(48)))
            tile.addView(label, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            linksGrid.addView(tile, lp)
        }
    }

    private fun parseHex(raw: String, fallback: Int): Int =
        runCatching { if (raw.isNotEmpty()) Color.parseColor(raw) else fallback }.getOrDefault(fallback)

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
