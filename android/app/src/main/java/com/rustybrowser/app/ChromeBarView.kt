package com.rustybrowser.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject

/**
 * Responsive phone/tablet address bar synced to rustyBrowser's Rust theme tokens
 * (`bg`, `surface`, `text`, `accent`, `frostedGlass`, `uiScale`).
 *
 * - Phones: `[Shield] [Omnibox] [↻/✕] [Tabs] [⋮]`
 * - Tablets (`sw600dp+`): `[‹] [›] [↻/✕] [Shield] [Omnibox] [🖥] [Tabs] [⋮]`
 */
class ChromeBarView(
    context: Context,
    private val onSubmit: (String) -> Unit,
    private val onShieldTap: () -> Unit,
    private val onRefreshTap: () -> Unit,
    private val onTabSwitcherTap: () -> Unit,
    private val onMenuTap: () -> Unit,
    private val onQueryChanged: (String) -> Unit,
    private val onBackTap: () -> Unit = {},
    private val onForwardTap: () -> Unit = {},
    private val onDesktopToggle: () -> Unit = {}
) : LinearLayout(context) {

    private val row: LinearLayout
    private val backBtn: TextView
    private val forwardBtn: TextView
    private val shieldBadge: TextView
    private val omnibox: EditText
    private val pillContainer: FrameLayout
    private val refreshBtn: TextView
    private val desktopBtn: TextView
    private val tabPill: TextView
    private val menuBtn: TextView
    private val progressBar: ProgressBar

    private var suppressWatcher = false
    private var themeState = UiThemeState()
    private var isPrivateMode = false
    private var isLoading = false
    private var isDesktopMode = false
    private var currentBlockedCount = 0

    init {
        orientation = VERTICAL
        elevation = UiStyle.dp(context, 4).toFloat()

        row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        backBtn = makeIconButton("‹") { onBackTap() }
        forwardBtn = makeIconButton("›") { onForwardTap() }
        shieldBadge = makeIconButton("🛡") { onShieldTap() }
        refreshBtn = makeIconButton("↻") { onRefreshTap() }
        desktopBtn = makeIconButton("🖥") { onDesktopToggle() }
        menuBtn = makeIconButton("⋮") { onMenuTap() }

        omnibox = EditText(context).apply {
            hint = "Search or enter address"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            background = null
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    val q = text.toString().trim()
                    if (q.isNotEmpty()) {
                        clearFocus()
                        onSubmit(q)
                    }
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (!suppressWatcher && hasFocus()) {
                        onQueryChanged(s?.toString().orEmpty())
                    }
                }
            })
        }

        pillContainer = FrameLayout(context).apply {
            addView(omnibox, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        tabPill = TextView(context).apply {
            text = "1"
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            UiStyle.applyRipple(this)
            setOnClickListener { onTabSwitcherTap() }
        }

        row.addView(backBtn)
        row.addView(forwardBtn)
        row.addView(shieldBadge)
        row.addView(pillContainer)
        row.addView(refreshBtn)
        row.addView(desktopBtn)
        row.addView(tabPill)
        row.addView(menuBtn)

        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.INVISIBLE
        }

        addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(progressBar, LayoutParams(MATCH_PARENT, UiStyle.dp(context, 2)))

        applyResponsiveLayout()
        applyVisuals()
    }

    private fun makeIconButton(glyph: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = glyph
        gravity = Gravity.CENTER
        UiStyle.applyRipple(this)
        setOnClickListener { onClick() }
    }

    fun applyTheme(tokens: JSONObject) {
        themeState = UiThemeState.fromJson(tokens)
        applyResponsiveLayout()
        applyVisuals()
    }

    fun applyResponsiveLayout() {
        val tablet = UiStyle.isTablet(context) || UiStyle.screenWidthDp(context) >= 600
        val s = themeState.uiScale
        val padH = UiStyle.dp(context, if (tablet) 12 else 6, s)
        val padV = UiStyle.dp(context, if (tablet) 8 else 6, s)
        row.setPadding(padH, padV, padH, padV)

        val btnW = UiStyle.dp(context, if (tablet) 42 else 36, s)
        val btnH = UiStyle.dp(context, 40, s)

        backBtn.visibility = if (tablet) VISIBLE else GONE
        forwardBtn.visibility = if (tablet) VISIBLE else GONE
        desktopBtn.visibility = if (tablet) VISIBLE else GONE

        backBtn.layoutParams = LayoutParams(btnW, btnH)
        forwardBtn.layoutParams = LayoutParams(btnW, btnH)
        shieldBadge.layoutParams = LayoutParams(btnW, btnH)
        refreshBtn.layoutParams = LayoutParams(btnW, btnH)
        desktopBtn.layoutParams = LayoutParams(btnW, btnH)
        menuBtn.layoutParams = LayoutParams(btnW, btnH)

        pillContainer.layoutParams = LayoutParams(0, UiStyle.dp(context, if (tablet) 42 else 40, s), 1f).apply {
            marginStart = UiStyle.dp(context, 4, s)
            marginEnd = UiStyle.dp(context, 4, s)
        }
        omnibox.setPadding(
            UiStyle.dp(context, 12, s),
            UiStyle.dp(context, 4, s),
            UiStyle.dp(context, 12, s),
            UiStyle.dp(context, 4, s)
        )
        omnibox.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(if (tablet) 15f else 14f, s))

        val pillSize = UiStyle.dp(context, if (tablet) 28 else 26, s)
        tabPill.layoutParams = LayoutParams(pillSize, pillSize).apply {
            marginStart = UiStyle.dp(context, 4, s)
            marginEnd = UiStyle.dp(context, 2, s)
        }
        tabPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(12f, s))

        backBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(22f, s))
        forwardBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(22f, s))
        shieldBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(13f, s))
        refreshBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(19f, s))
        desktopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(15f, s))
        menuBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(20f, s))
    }

    private fun applyVisuals() {
        background = UiStyle.chromeBarDrawable(context, themeState, isPrivateMode)
        omnibox.setTextColor(themeState.textColor)
        omnibox.setHintTextColor(themeState.mutedTextColor)
        pillContainer.background = UiStyle.cardDrawable(context, themeState, cornerDp = 12f)

        val fg = themeState.textColor
        backBtn.setTextColor(fg)
        forwardBtn.setTextColor(fg)
        refreshBtn.setTextColor(fg)
        menuBtn.setTextColor(fg)
        desktopBtn.setTextColor(if (isDesktopMode) themeState.accentColor else themeState.mutedTextColor)
        desktopBtn.alpha = if (isDesktopMode) 1f else 0.72f
        desktopBtn.background = if (isDesktopMode) {
            GradientDrawable().apply {
                setColor(UiStyle.withAlpha(themeState.accentColor, 40))
                cornerRadius = UiStyle.dp(context, 10, themeState.uiScale).toFloat()
            }
        } else null

        shieldBadge.setTextColor(if (currentBlockedCount > 0 && !isPrivateMode) themeState.accentColor else fg)

        val stroke = if (isPrivateMode) Color.parseColor("#B388FF") else fg
        tabPill.setTextColor(stroke)
        tabPill.background = GradientDrawable().apply {
            setStroke(UiStyle.dp(context, 1.5f).coerceAtLeast(2), stroke)
            cornerRadius = UiStyle.dp(context, 7, themeState.uiScale).toFloat()
        }
        progressBar.progressDrawable?.setTint(if (isPrivateMode) Color.parseColor("#B388FF") else themeState.accentColor)
    }

    fun setUrl(displayUrl: String, isPrivate: Boolean, blockedCount: Int) {
        isPrivateMode = isPrivate
        currentBlockedCount = blockedCount
        if (!omnibox.hasFocus()) {
            suppressWatcher = true
            omnibox.setText(if (displayUrl == "rustybrowser://newtab") "" else displayUrl)
            suppressWatcher = false
        }
        shieldBadge.text = when {
            isPrivate -> "🕵"
            blockedCount > 0 -> "$blockedCount"
            else -> "🛡"
        }
        applyVisuals()
    }

    fun setTabCount(count: Int, isPrivate: Boolean) {
        isPrivateMode = isPrivate
        tabPill.text = count.coerceAtLeast(1).toString()
        applyVisuals()
    }

    fun setDesktopMode(desktop: Boolean) {
        isDesktopMode = desktop
        applyVisuals()
    }

    fun setProgress(progress: Int) {
        val loadingNow = progress in 1..99
        if (loadingNow != isLoading) {
            isLoading = loadingNow
            refreshBtn.text = if (isLoading) "✕" else "↻"
            refreshBtn.contentDescription = if (isLoading) "Stop loading" else "Reload page"
        }
        if (loadingNow) {
            progressBar.visibility = View.VISIBLE
            progressBar.progress = progress
        } else {
            progressBar.visibility = View.INVISIBLE
        }
    }

    fun isPageLoading(): Boolean = isLoading

    fun focusOmnibox() {
        omnibox.requestFocus()
        omnibox.selectAll()
    }

    fun clearOmniboxFocus() {
        if (omnibox.hasFocus()) {
            omnibox.clearFocus()
        }
    }
}
