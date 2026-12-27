package com.gunwale.browser

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
 * Mobile touch tab switcher dialog showing open tabs, sleeping-tab badges,
 * private-tab badges, and quick actions (New Tab, Private Tab, Close All Private).
 */
class TabSwitcherSheet(
    private val context: Context,
    private val onSelectTab: (Long) -> Unit,
    private val onCloseTab: (Long) -> Unit,
    private val onNewTab: (Boolean) -> Unit,
    private val onCloseAllPrivate: () -> Unit
) {
    fun show(tabs: JSONArray, activeId: Long) {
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
            text = "Tabs (${tabs.length()})"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#EEF1F6"))
        }
        val newBtn = Button(context).apply {
            text = "+ Tab"
            setOnClickListener {
                dialog.dismiss()
                onNewTab(false)
            }
        }
        val privBtn = Button(context).apply {
            text = "+ Private"
            setOnClickListener {
                dialog.dismiss()
                onNewTab(true)
            }
        }
        header.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(newBtn)
        header.addView(privBtn)
        root.addView(header)

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(12))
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

            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(8), dp(12))
                background = GradientDrawable().apply {
                    setColor(if (isPrivate) Color.parseColor("#241B3A") else Color.parseColor("#171A21"))
                    cornerRadius = dp(10).toFloat()
                    if (isActive) setStroke(dp(2), Color.parseColor("#5E8BFF"))
                }
                setOnClickListener {
                    dialog.dismiss()
                    onSelectTab(id)
                }
            }
            val meta = buildString {
                if (isPrivate) append("🕵 ")
                if (isSleeping) append("💤 ")
                append(labelText)
            }
            val tv = TextView(context).apply {
                text = meta
                isSingleLine = true
                setTextColor(Color.parseColor("#EEF1F6"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            }
            val closeBtn = TextView(context).apply {
                text = "✕"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#9BA4B5"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setOnClickListener {
                    dialog.dismiss()
                    onCloseTab(id)
                }
            }
            card.addView(tv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            card.addView(closeBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
            listContainer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }

        val scroll = ScrollView(context).apply { addView(listContainer) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        if (hasPrivate) {
            val clearPriv = Button(context).apply {
                text = "Close all private tabs"
                setOnClickListener {
                    dialog.dismiss()
                    onCloseAllPrivate()
                }
            }
            root.addView(clearPriv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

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
