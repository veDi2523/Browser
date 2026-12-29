package com.gunwale.browser

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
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
 *
 * Adapts cleanly across phones (4-col quick links) and tablets (centered max-width
 * layout with 6-col quick links) and supports optional Frosted Glass backdrop & cards.
 */
class NewTabView(
    context: Context,
    private val onNavigate: (String) -> Unit
) : FrameLayout(context) {

    private var backdropView: View? = null
    private val scrollView = ScrollView(context)
    private val innerWrap = LinearLayout(context)
    private val container = LinearLayout(context)
    private val clockView = TextView(context)
    private val greetingView = TextView(context)
    private val searchBox = EditText(context)
    private val linksGrid = GridLayout(context)

    private var lastState: JSONObject = JSONObject()
    private var lastPrivate: Boolean = false

    init {
        scrollView.isFillViewport = true

        innerWrap.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        container.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        clockView.apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }

        greetingView.apply {
            text = "Gunwale"
            gravity = Gravity.CENTER
        }

        searchBox.apply {
            hint = "Search or enter address"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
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

        container.addView(clockView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        container.addView(greetingView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        container.addView(searchBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        container.addView(linksGrid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        innerWrap.addView(container, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        scrollView.addView(innerWrap, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(scrollView, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    fun applyState(state: JSONObject, isPrivate: Boolean = false) {
        lastState = state
        lastPrivate = isPrivate

        val themeJson = state.optJSONObject("theme") ?: JSONObject()
        val theme = UiThemeState.fromJson(themeJson)
        val s = theme.uiScale
        val widthDp = UiStyle.screenWidthDp(context)
        val tablet = UiStyle.isTablet(context) || widthDp >= 600

        // Ambient blurred backdrop (renders behind cards when frosted glass is enabled).
        backdropView?.let { removeView(it) }
        val newBackdrop = UiStyle.createAmbientBackdrop(context, theme, isPrivate)
        backdropView = newBackdrop
        addView(newBackdrop, 0)

        // Responsive max-width centering on tablets & landscape.
        val maxContentWidth = if (tablet) UiStyle.dp(context, 620, s) else MATCH_PARENT
        innerWrap.setPadding(
            UiStyle.dp(context, if (tablet) 32 else 20, s),
            UiStyle.dp(context, if (tablet) 72 else 48, s),
            UiStyle.dp(context, if (tablet) 32 else 20, s),
            UiStyle.dp(context, 32, s)
        )
        container.layoutParams = LinearLayout.LayoutParams(maxContentWidth, WRAP_CONTENT)

        clockView.setTextColor(theme.textColor)
        clockView.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(if (tablet) 60f else 46f, s))
        clockView.visibility = if (state.optBoolean("showClock", true)) VISIBLE else GONE
        val fmt = if (state.optBoolean("clock24h", true)) "HH:mm" else "h:mm a"
        clockView.text = SimpleDateFormat(fmt, Locale.getDefault()).format(Date())

        greetingView.text = if (isPrivate) "Private Browsing" else state.optString("appName", "Gunwale")
        greetingView.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(if (tablet) 17f else 15f, s))
        greetingView.setTextColor(
            if (isPrivate) Color.parseColor("#D0B4FF") else theme.mutedTextColor
        )
        (greetingView.layoutParams as LinearLayout.LayoutParams).apply {
            topMargin = UiStyle.dp(context, 4, s)
            bottomMargin = UiStyle.dp(context, if (tablet) 32 else 24, s)
        }

        searchBox.visibility = if (state.optBoolean("showSearch", true)) VISIBLE else GONE
        searchBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(15.5f, s))
        searchBox.setTextColor(theme.textColor)
        searchBox.setHintTextColor(theme.mutedTextColor)
        searchBox.setPadding(
            UiStyle.dp(context, 18, s),
            UiStyle.dp(context, 14, s),
            UiStyle.dp(context, 18, s),
            UiStyle.dp(context, 14, s)
        )
        searchBox.background = UiStyle.cardDrawable(context, theme, cornerDp = 16f)
        (searchBox.layoutParams as LinearLayout.LayoutParams).apply {
            bottomMargin = UiStyle.dp(context, if (tablet) 32 else 24, s)
        }

        val cols = when {
            widthDp >= 720 -> 6
            else -> 4
        }
        linksGrid.removeAllViews()
        linksGrid.columnCount = cols
        val links = state.optJSONArray("quickLinks") ?: return
        val iconSize = UiStyle.dp(context, if (tablet) 56 else 48, s)
        for (i in 0 until links.length().coerceAtMost(12)) {
            val item = links.optJSONObject(i) ?: continue
            val title = item.optString("title", "Site")
            val url = item.optString("url", "")
            val tile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(
                    UiStyle.dp(context, 6, s),
                    UiStyle.dp(context, 10, s),
                    UiStyle.dp(context, 6, s),
                    UiStyle.dp(context, 10, s)
                )
                UiStyle.applyRipple(this)
                setOnClickListener { if (url.isNotEmpty()) onNavigate(url) }
            }
            val monogram = TextView(context).apply {
                text = title.firstOrNull()?.uppercase() ?: "•"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(18f, s))
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isPrivate) Color.parseColor("#D0B4FF") else theme.accentColor)
                background = UiStyle.cardDrawable(context, theme, cornerDp = 16f)
            }
            val label = TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(12f, s))
                setTextColor(theme.textColor)
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, UiStyle.dp(context, 6, s), 0, 0)
            }
            tile.addView(monogram, LinearLayout.LayoutParams(iconSize, iconSize))
            tile.addView(label, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            linksGrid.addView(tile, lp)
        }
    }

    fun refreshResponsive() {
        if (lastState.length() > 0) {
            applyState(lastState, lastPrivate)
        }
    }
}
