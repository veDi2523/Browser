package com.rustybrowser.app

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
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

/**
 * Responsive phone/tablet tab switcher dialog showing open tabs in a 1/2/3-column grid,
 * with sleeping-tab badges, private-tab badges, Frosted Glass cards, and quick actions.
 */
class TabSwitcherSheet(
    private val context: Context,
    private val theme: UiThemeState,
    private val onSelectTab: (Long) -> Unit,
    private val onCloseTab: (Long) -> Unit,
    private val onNewTab: (Boolean) -> Unit,
    private val onCloseAllPrivate: () -> Unit
) {
    fun show(tabs: JSONArray, activeId: Long) {
        val dialog = Dialog(context, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        val s = theme.uiScale
        val widthDp = UiStyle.screenWidthDp(context)
        val cols = when {
            widthDp >= 840 -> 3
            widthDp >= 520 -> 2
            else -> 1
        }
        val tablet = UiStyle.isTablet(context) || widthDp >= 600

        val outer = FrameLayout(context)
        outer.addView(UiStyle.createAmbientBackdrop(context, theme, isPrivate = false))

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
            text = "Tabs (${tabs.length()})"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(20f, s))
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(theme.textColor)
        }
        val newBtn = Button(context).apply {
            text = "+ Tab"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(13f, s))
            setOnClickListener {
                dialog.dismiss()
                onNewTab(false)
            }
        }
        val privBtn = Button(context).apply {
            text = "+ Private"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(13f, s))
            setOnClickListener {
                dialog.dismiss()
                onNewTab(true)
            }
        }
        header.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(newBtn)
        header.addView(privBtn)
        root.addView(header)

        val grid = GridLayout(context).apply {
            columnCount = cols
            setPadding(0, UiStyle.dp(context, 12, s), 0, UiStyle.dp(context, 12, s))
        }
        var hasPrivate = false
        for (i in 0 until tabs.length()) {
            val t = tabs.optJSONObject(i) ?: continue
            val id = t.optLong("id")
            val isPrivate = t.optBoolean("private")
            if (isPrivate) hasPrivate = true
            val isSleeping = t.optBoolean("sleeping")
            val isActive = id == activeId
            val labelText = t.optString("title").ifBlank { t.optString("url", "New Tab") }
            val subText = t.optString("url", "rustybrowser://newtab")

            val cardTint = if (isPrivate) {
                if (theme.dark) Color.parseColor("#251B3B") else Color.parseColor("#EDE4FB")
            } else {
                theme.surfaceColor
            }
            val stroke = if (isActive) {
                if (isPrivate) Color.parseColor("#B388FF") else theme.accentColor
            } else {
                null
            }

            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    UiStyle.dp(context, 14, s),
                    UiStyle.dp(context, 12, s),
                    UiStyle.dp(context, 8, s),
                    UiStyle.dp(context, 12, s)
                )
                background = UiStyle.cardDrawable(
                    context,
                    theme,
                    cornerDp = 14f,
                    strokeColor = stroke,
                    strokeDp = if (isActive) 2f else 1f,
                    tintOverride = cardTint
                )
                UiStyle.applyRipple(this)
                setOnClickListener {
                    dialog.dismiss()
                    onSelectTab(id)
                }
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            val meta = buildString {
                if (isPrivate) append("🕵 ")
                if (isSleeping) append("💤 ")
                append(labelText)
            }
            textCol.addView(TextView(context).apply {
                text = meta
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(theme.textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(15f, s))
                typeface = if (isActive) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            })
            textCol.addView(TextView(context).apply {
                text = subText
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setTextColor(theme.mutedTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(11.5f, s))
            })
            val closeBtn = TextView(context).apply {
                text = "✕"
                gravity = Gravity.CENTER
                setTextColor(theme.mutedTextColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(16f, s))
                UiStyle.applyRipple(this)
                setOnClickListener {
                    dialog.dismiss()
                    onCloseTab(id)
                }
            }
            card.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            card.addView(closeBtn, LinearLayout.LayoutParams(UiStyle.dp(context, 40, s), UiStyle.dp(context, 40, s)))

            val gap = UiStyle.dp(context, 8, s)
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(if (cols > 1) gap / 2 else 0, 0, if (cols > 1) gap / 2 else 0, gap)
            }
            grid.addView(card, lp)
        }

        val scroll = ScrollView(context).apply { addView(grid) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        if (hasPrivate) {
            val clearPriv = Button(context).apply {
                text = "Close all private tabs"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(14f, s))
                setOnClickListener {
                    dialog.dismiss()
                    onCloseAllPrivate()
                }
            }
            root.addView(clearPriv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        val doneBtn = Button(context).apply {
            text = "Done"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, UiStyle.sp(14f, s))
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(doneBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        outer.addView(root, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        dialog.setContentView(outer)
        dialog.show()
    }
}
