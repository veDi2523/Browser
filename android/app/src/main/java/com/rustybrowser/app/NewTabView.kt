package com.rustybrowser.app

import android.content.Context
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Native zero-WebView New Tab screen matching rustyBrowser's New Tab design & settings:
 * - Real clock (`showClock`, `clock24h`)
 * - Time-of-day greeting (`showGreeting`, `greetingText`)
 * - Search bar (`showSearch`)
 * - Exact rustyBrowser background modes (`solid`, `gradient` presets 0..=3) + Frosted Glass
 * - Brand vector icons (Wikipedia, GitHub, YouTube, Hacker News) + custom monograms
 * - `+ Add shortcut` button, long-press to remove, `linksShape`, responsive phone/tablet grid
 * - Bottom-right `Customize` trigger opening `rustybrowser://settings#newtab`
 */
class NewTabView(
    context: Context,
    private val onNavigate: (String) -> Unit,
    private val onAddShortcut: () -> Unit = {},
    private val onRemoveShortcut: (title: String, url: String) -> Unit = { _, _ -> },
    private val onCustomize: () -> Unit = {}
) : FrameLayout(context) {

    private var backdropView: View? = null
    private val scrollView = ScrollView(context)
    private val innerWrap = LinearLayout(context)
    private val container = LinearLayout(context)
    private val clockView = TextView(context)
    private val greetingView = TextView(context)
    private val searchBox = EditText(context)
    private val linksHeader = TextView(context)
    private val linksGrid = GridLayout(context)
    private val customizeBtn = TextView(context)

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

        greetingView.gravity = Gravity.CENTER

        searchBox.apply {
            hint = "Search the web or enter address"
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

        linksHeader.apply {
            text = "Quick links"
            gravity = Gravity.START
        }

        customizeBtn.apply {
            text = "⚙ Customize"
            gravity = Gravity.CENTER
            UiStyle.applyRipple(this)
            setOnClickListener { onCustomize() }
        }

        container.addView(clockView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        container.addView(greetingView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        container.addView(searchBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        container.addView(linksHeader, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        container.addView(linksGrid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        innerWrap.addView(container, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        scrollView.addView(innerWrap, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(scrollView, LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val fabLp = LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            marginEnd = UiStyle.dp(context, 16)
            bottomMargin = UiStyle.dp(context, 16)
        }
        addView(customizeBtn, fabLp)
    }

    fun applyState(state: JSONObject, isPrivate: Boolean = false) {
        lastState = state
        lastPrivate = isPrivate

        val themeJson = state.optJSONObject("theme") ?: JSONObject()
        val theme = UiThemeState.fromJson(themeJson)
        val s = theme.uiScale
        val widthDp = UiStyle.screenWidthDp(context)
        val tablet = UiStyle.isTablet(context) || widthDp >= 600

        // Background mode & exact rustyBrowser gradient presets (0..=3) + Frosted Glass.
        val bgMode = state.optString("backgroundMode", "solid")
        val gradPreset = state.optInt("gradientPreset", 0).coerceIn(0, 3)
        backdropView?.let { removeView(it) }
        val newBackdrop = buildNewTabBackdrop(theme, isPrivate, bgMode, gradPreset)
        backdropView = newBackdrop
        addView(newBackdrop, 0)

        val maxContentWidth = if (tablet) UiStyle.dp(context, 620, s) else MATCH_PARENT
        innerWrap.setPadding(
            UiStyle.dp(context, if (tablet) 32 else 18, s),
            UiStyle.dp(context, if (tablet) 72 else 48, s),
            UiStyle.dp(context, if (tablet) 32 else 18, s),
            UiStyle.dp(context, 72, s)
        )
        container.layoutParams = LinearLayout.LayoutParams(maxContentWidth, WRAP_CONTENT)

        // Clock (defaults to visible on mobile if user hasn't explicitly configured New Tab yet?
        // Honor config directly, while always showing clock when showClock OR greeting is hidden).
        val showClock = state.optBoolean("showClock", false)
        val showGreeting = state.optBoolean("showGreeting", false)
        clockView.visibility = if (showClock || (!showGreeting && !isPrivate)) VISIBLE else GONE
        clockView.setTextColor(theme.textColor)
        clockView.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(if (tablet) 58f else 44f, s))
        val fmt = if (state.optBoolean("clock24h", true)) "HH:mm" else "h:mm a"
        clockView.text = SimpleDateFormat(fmt, Locale.getDefault()).format(Date())

        // Greeting ("Good morning/afternoon/evening, Name" matching rustyBrowser desktop/settings preview).
        val customGreeting = state.optString("greetingText", "").trim()
        val greetingStr = when {
            isPrivate -> "Private Browsing"
            showGreeting -> {
                val tod = timeOfDayGreeting()
                if (customGreeting.isNotEmpty()) "$tod, $customGreeting" else tod
            }
            else -> state.optString("appName", "rustyBrowser")
        }
        greetingView.visibility = VISIBLE
        greetingView.text = greetingStr
        greetingView.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(if (tablet) 17f else 15f, s))
        greetingView.setTextColor(if (isPrivate) Color.parseColor("#D0B4FF") else theme.mutedTextColor)
        (greetingView.layoutParams as LinearLayout.LayoutParams).apply {
            topMargin = UiStyle.dp(context, 6, s)
            bottomMargin = UiStyle.dp(context, if (tablet) 30 else 22, s)
        }

        // Search box.
        searchBox.visibility = if (state.optBoolean("showSearch", true)) VISIBLE else GONE
        searchBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(15f, s))
        searchBox.setTextColor(theme.textColor)
        searchBox.setHintTextColor(theme.mutedTextColor)
        searchBox.setPadding(
            UiStyle.dp(context, 18, s),
            UiStyle.dp(context, 13, s),
            UiStyle.dp(context, 18, s),
            UiStyle.dp(context, 13, s)
        )
        searchBox.background = UiStyle.cardDrawable(context, theme, cornerDp = 16f)
        (searchBox.layoutParams as LinearLayout.LayoutParams).apply {
            bottomMargin = UiStyle.dp(context, if (tablet) 28 else 22, s)
        }

        // Quick links header + grid with brand vector icons + "+ Add shortcut".
        linksHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(13f, s))
        linksHeader.setTextColor(theme.mutedTextColor)
        linksHeader.typeface = Typeface.DEFAULT_BOLD
        (linksHeader.layoutParams as LinearLayout.LayoutParams).apply {
            bottomMargin = UiStyle.dp(context, 10, s)
            marginStart = UiStyle.dp(context, 4, s)
        }

        val shape = state.optString("linksShape", "rounded")
        val linkCornerDp = when (shape) {
            "circle" -> 99f
            "square" -> 8f
            else -> 16f
        }
        val cfgCols = state.optInt("linksColumns", 4)
        val cols = when {
            widthDp >= 720 -> cfgCols.coerceIn(4, 6)
            widthDp < 360 -> 4
            else -> 4
        }
        linksGrid.removeAllViews()
        linksGrid.columnCount = cols

        val links = state.optJSONArray("quickLinks")
        val count = links?.length()?.coerceAtMost(12) ?: 0
        val iconBoxSize = UiStyle.dp(context, if (tablet) 54 else 48, s)

        for (i in 0 until count) {
            val item = links?.optJSONObject(i) ?: continue
            val title = item.optString("title", "Site")
            val url = item.optString("url", "")
            val tile = buildQuickLinkTile(title, url, theme, isPrivate, iconBoxSize, linkCornerDp, s)
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            linksGrid.addView(tile, lp)
        }

        // Add "+ Add shortcut" button (normal mode only, up to 12 links).
        if (!isPrivate && count < 12) {
            val addTile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(UiStyle.dp(context, 4, s), UiStyle.dp(context, 8, s), UiStyle.dp(context, 4, s), UiStyle.dp(context, 8, s))
                UiStyle.applyRipple(this)
                setOnClickListener { onAddShortcut() }
            }
            val plusBox = TextView(context).apply {
                text = "+"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(22f, s))
                setTextColor(theme.mutedTextColor)
                background = UiStyle.cardDrawable(context, theme, cornerDp = linkCornerDp)
            }
            val addLabel = TextView(context).apply {
                text = "Add shortcut"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(11.5f, s))
                setTextColor(theme.mutedTextColor)
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, UiStyle.dp(context, 6, s), 0, 0)
            }
            addTile.addView(plusBox, LinearLayout.LayoutParams(iconBoxSize, iconBoxSize))
            addTile.addView(addLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            }
            linksGrid.addView(addTile, lp)
        }

        // Customize trigger (always visible on mobile/tablet unless explicitly hidden).
        customizeBtn.visibility = if (!isPrivate && !state.optBoolean("hideCustomizeTrigger", false)) VISIBLE else GONE
        customizeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(12.5f, s))
        customizeBtn.setTextColor(theme.textColor)
        customizeBtn.setPadding(
            UiStyle.dp(context, 14, s),
            UiStyle.dp(context, 8, s),
            UiStyle.dp(context, 14, s),
            UiStyle.dp(context, 8, s)
        )
        customizeBtn.background = UiStyle.cardDrawable(context, theme, cornerDp = 99f)
    }

    private fun buildQuickLinkTile(
        title: String,
        url: String,
        theme: UiThemeState,
        isPrivate: Boolean,
        iconBoxSize: Int,
        cornerDp: Float,
        scale: Float
    ): LinearLayout {
        val tile = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(
                UiStyle.dp(context, 4, scale),
                UiStyle.dp(context, 8, scale),
                UiStyle.dp(context, 4, scale),
                UiStyle.dp(context, 8, scale)
            )
            UiStyle.applyRipple(this)
            setOnClickListener { if (url.isNotEmpty()) onNavigate(url) }
            if (!isPrivate && url.isNotEmpty()) {
                setOnLongClickListener {
                    onRemoveShortcut(title, url)
                    true
                }
            }
        }

        val iconRes = iconDrawableFor(url, title)
        val iconFrame = FrameLayout(context).apply {
            background = UiStyle.cardDrawable(context, theme, cornerDp = cornerDp)
        }
        if (iconRes != 0) {
            val img = ImageView(context).apply {
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = UiStyle.dp(context, 10, scale)
                setPadding(pad, pad, pad, pad)
            }
            iconFrame.addView(img, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        } else {
            val monogram = TextView(context).apply {
                text = title.firstOrNull()?.uppercase() ?: "•"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(18f, scale))
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isPrivate) Color.parseColor("#D0B4FF") else theme.accentColor)
            }
            iconFrame.addView(monogram, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        val label = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(11.5f, scale))
            setTextColor(theme.textColor)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, UiStyle.dp(context, 6, scale), 0, 0)
        }
        tile.addView(iconFrame, LinearLayout.LayoutParams(iconBoxSize, iconBoxSize))
        tile.addView(label, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return tile
    }

    private fun iconDrawableFor(url: String, title: String): Int {
        val hay = "${url.lowercase()} ${title.lowercase()}"
        return when {
            hay.contains("wikipedia.org") || hay.contains("wikipedia") -> R.drawable.ic_ql_wikipedia
            hay.contains("github.com") || hay.contains("github") -> R.drawable.ic_ql_github
            hay.contains("youtube.com") || hay.contains("youtu.be") || hay.contains("youtube") -> R.drawable.ic_ql_youtube
            hay.contains("news.ycombinator.com") || hay.contains("hacker news") -> R.drawable.ic_ql_hackernews
            else -> 0
        }
    }

    /** Match the exact four ambient gradients from `ui/pages/settings.css`. */
    private fun buildNewTabBackdrop(
        theme: UiThemeState,
        isPrivate: Boolean,
        bgMode: String,
        preset: Int
    ): View {
        if (theme.frostedGlass || isPrivate) {
            return UiStyle.createAmbientBackdrop(context, theme, isPrivate)
        }
        val base = theme.bgColor
        if (bgMode != "gradient") {
            return View(context).apply {
                setBackgroundColor(base)
                layoutParams = LayoutParams(MATCH_PARENT, MATCH_PARENT)
            }
        }
        val (c1, c2) = when (preset) {
            1 -> Color.parseColor("#6366F1") to Color.parseColor("#38BDF8")
            2 -> Color.parseColor("#10B981") to Color.parseColor("#0EA5E9")
            3 -> Color.parseColor("#F59E0B") to Color.parseColor("#F472B6")
            else -> theme.accentColor to theme.accentColor
        }
        val topGlow = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = UiStyle.dp(context, 420).toFloat()
            setGradientCenter(0.22f, 0.10f)
            colors = intArrayOf(UiStyle.withAlpha(c1, if (theme.dark) 62 else 46), Color.TRANSPARENT)
        }
        val botGlow = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = UiStyle.dp(context, 440).toFloat()
            setGradientCenter(0.84f, 0.88f)
            colors = intArrayOf(UiStyle.withAlpha(c2, if (theme.dark) 44 else 36), Color.TRANSPARENT)
        }
        val layer = LayerDrawable(arrayOf(GradientDrawable().apply { setColor(base) }, topGlow, botGlow))
        return View(context).apply {
            background = layer
            layoutParams = LayoutParams(MATCH_PARENT, MATCH_PARENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRenderEffect(RenderEffect.createBlurEffect(24f, 24f, Shader.TileMode.CLAMP))
            }
        }
    }

    private fun timeOfDayGreeting(): String {
        return when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "Good morning"
            in 12..17 -> "Good afternoon"
            else -> "Good evening"
        }
    }

    fun refreshResponsive() {
        if (lastState.length() > 0) {
            applyState(lastState, lastPrivate)
        }
    }
}
