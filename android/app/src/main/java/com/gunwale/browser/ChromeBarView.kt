package com.gunwale.browser

import android.content.Context
import android.graphics.Color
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
 * Compact touch-friendly address/omnibox bar synced to Gunwale's Rust theme
 * tokens (`bg`, `surface`, `text`, `accent`).
 */
class ChromeBarView(
    context: Context,
    private val onSubmit: (String) -> Unit,
    private val onShieldTap: () -> Unit,
    private val onTabSwitcherTap: () -> Unit,
    private val onMenuTap: () -> Unit,
    private val onQueryChanged: (String) -> Unit
) : LinearLayout(context) {

    private val omnibox: EditText
    private val shieldBadge: TextView
    private val tabPill: TextView
    private val menuBtn: TextView
    private val progressBar: ProgressBar
    private val row: LinearLayout
    private val pillContainer: FrameLayout
    private var suppressWatcher = false

    private var bgColor = Color.parseColor("#0D0F12")
    private var surfaceColor = Color.parseColor("#171A21")
    private var textColor = Color.parseColor("#EEF1F6")
    private var accentColor = Color.parseColor("#5E8BFF")

    init {
        orientation = VERTICAL
        setBackgroundColor(bgColor)

        row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = dp(8)
            val padV = dp(6)
            setPadding(padH, padV, padH, padV)
        }

        shieldBadge = TextView(context).apply {
            text = "🛡"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(textColor)
            minimumWidth = dp(40)
            minimumHeight = dp(40)
            setOnClickListener { onShieldTap() }
        }

        omnibox = EditText(context).apply {
            hint = "Search or enter address"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(textColor)
            setHintTextColor(Color.argb(140, Color.red(textColor), Color.green(textColor), Color.blue(textColor)))
            background = null
            setPadding(dp(12), dp(8), dp(12), dp(8))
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
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadius = dp(10).toFloat()
            }
            addView(omnibox, FrameLayout.LayoutParams(MATCH_PARENT, dp(42)))
        }

        tabPill = TextView(context).apply {
            text = "1"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(textColor)
            background = GradientDrawable().apply {
                setStroke(dp(1.5f), textColor)
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener { onTabSwitcherTap() }
        }

        menuBtn = TextView(context).apply {
            text = "⋮"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(textColor)
            minimumWidth = dp(40)
            minimumHeight = dp(40)
            setOnClickListener { onMenuTap() }
        }

        row.addView(shieldBadge, LayoutParams(dp(40), dp(42)))
        row.addView(pillContainer, LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(8)
        })
        row.addView(tabPill, LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(4) })
        row.addView(menuBtn, LayoutParams(dp(38), dp(42)))

        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.INVISIBLE
        }

        addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(progressBar, LayoutParams(MATCH_PARENT, dp(2)))
    }

    fun applyTheme(tokens: JSONObject) {
        bgColor = parseHex(tokens.optString("bg"), bgColor)
        surfaceColor = parseHex(tokens.optString("surface"), surfaceColor)
        textColor = parseHex(tokens.optString("text"), textColor)
        accentColor = parseHex(tokens.optString("accent"), accentColor)

        setBackgroundColor(bgColor)
        omnibox.setTextColor(textColor)
        omnibox.setHintTextColor(Color.argb(140, Color.red(textColor), Color.green(textColor), Color.blue(textColor)))
        pillContainer.background = GradientDrawable().apply {
            setColor(surfaceColor)
            cornerRadius = dp(10).toFloat()
        }
        tabPill.setTextColor(textColor)
        tabPill.background = GradientDrawable().apply {
            setStroke(dp(1.5f), textColor)
            cornerRadius = dp(6).toFloat()
        }
        shieldBadge.setTextColor(textColor)
        menuBtn.setTextColor(textColor)
    }

    fun setUrl(displayUrl: String, isPrivate: Boolean, blockedCount: Int) {
        if (!omnibox.hasFocus()) {
            suppressWatcher = true
            omnibox.setText(if (displayUrl == "gunwale://newtab") "" else displayUrl)
            suppressWatcher = false
        }
        shieldBadge.text = when {
            isPrivate -> "🕵"
            blockedCount > 0 -> "$blockedCount"
            else -> "🛡"
        }
        shieldBadge.setTextColor(if (blockedCount > 0) accentColor else textColor)
    }

    fun setTabCount(count: Int, isPrivate: Boolean) {
        tabPill.text = count.coerceAtLeast(1).toString()
        val stroke = if (isPrivate) Color.parseColor("#B388FF") else textColor
        tabPill.setTextColor(stroke)
        tabPill.background = GradientDrawable().apply {
            setStroke(dp(1.5f), stroke)
            cornerRadius = dp(6).toFloat()
        }
    }

    fun setProgress(progress: Int) {
        if (progress in 1..99) {
            progressBar.visibility = View.VISIBLE
            progressBar.progress = progress
        } else {
            progressBar.visibility = View.INVISIBLE
        }
    }

    fun focusOmnibox() {
        omnibox.requestFocus()
        omnibox.selectAll()
    }

    private fun parseHex(raw: String, fallback: Int): Int =
        runCatching { if (raw.isNotEmpty()) Color.parseColor(raw) else fallback }.getOrDefault(fallback)

    private fun dp(v: Int): Int = dp(v.toFloat())
    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
}
