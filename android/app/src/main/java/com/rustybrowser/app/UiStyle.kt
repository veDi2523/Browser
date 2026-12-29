package com.rustybrowser.app

import android.content.Context
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Shared responsive scaling, phone/tablet breakpoints, and optional Frosted Glass
 * styling helper synced to rustyBrowser's Rust theme tokens (`bg`, `surface`, `text`,
 * `accent`, `dark`, `frostedGlass`, `uiScale`).
 */
data class UiThemeState(
    val bgColor: Int = Color.parseColor("#0D0F12"),
    val surfaceColor: Int = Color.parseColor("#171A21"),
    val textColor: Int = Color.parseColor("#EEF1F6"),
    val accentColor: Int = Color.parseColor("#5E8BFF"),
    val dark: Boolean = true,
    val frostedGlass: Boolean = false,
    val uiScale: Float = 1f,
    val cornerStyle: String = "balanced"
) {
    val mutedTextColor: Int
        get() = UiStyle.withAlpha(textColor, if (dark) 168 else 160)

    val subtleBorderColor: Int
        get() = when {
            frostedGlass && dark -> Color.argb(46, 255, 255, 255)
            frostedGlass && !dark -> Color.argb(28, 15, 23, 42)
            dark -> Color.argb(26, 255, 255, 255)
            else -> Color.argb(22, 15, 23, 42)
        }

    fun cornerRadiusDp(base: Float = 14f): Float = when (cornerStyle) {
        "sharp" -> (base * 0.45f).coerceAtLeast(4f)
        "rounded" -> base * 1.25f
        else -> base
    }

    companion object {
        fun fromJson(tokens: JSONObject): UiThemeState {
            val bg = UiStyle.parseHex(tokens.optString("bg"), Color.parseColor("#0D0F12"))
            val surface = UiStyle.parseHex(tokens.optString("surface"), Color.parseColor("#171A21"))
            val text = UiStyle.parseHex(tokens.optString("text"), Color.parseColor("#EEF1F6"))
            val accent = UiStyle.parseHex(tokens.optString("accent"), Color.parseColor("#5E8BFF"))
            val dark = tokens.optBoolean("dark", true)
            val frosted = tokens.optBoolean("frostedGlass", false)
            val scalePct = tokens.optInt("uiScale", 100).coerceIn(85, 125)
            val corners = tokens.optString("corners", "balanced")
            return UiThemeState(
                bgColor = bg,
                surfaceColor = surface,
                textColor = text,
                accentColor = accent,
                dark = dark,
                frostedGlass = frosted,
                uiScale = scalePct / 100f,
                cornerStyle = corners
            )
        }
    }
}

object UiStyle {

    fun dp(ctx: Context, v: Int, scale: Float = 1f): Int = dp(ctx, v.toFloat(), scale)

    fun dp(ctx: Context, v: Float, scale: Float = 1f): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v * scale.coerceIn(0.85f, 1.25f),
            ctx.resources.displayMetrics
        ).roundToInt()

    fun sp(v: Float, scale: Float = 1f): Float = v * scale.coerceIn(0.85f, 1.25f)

    fun isTablet(ctx: Context): Boolean = ctx.resources.configuration.smallestScreenWidthDp >= 600

    fun screenWidthDp(ctx: Context): Int = ctx.resources.configuration.screenWidthDp

    fun parseHex(raw: String, fallback: Int): Int =
        runCatching { if (raw.isNotEmpty()) Color.parseColor(raw) else fallback }.getOrDefault(fallback)

    fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    fun blend(a: Int, b: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        return Color.argb(
            (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * f).roundToInt(),
            (Color.red(a) + (Color.red(b) - Color.red(a)) * f).roundToInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * f).roundToInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).roundToInt()
        )
    }

    /** Format byte counts cleanly for Media Sniffer size badges. */
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(java.util.Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(java.util.Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(java.util.Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    /** Build a crisp card or floating panel background (translucent sheen when frosted). */
    fun cardDrawable(
        ctx: Context,
        theme: UiThemeState,
        cornerDp: Float = 14f,
        strokeColor: Int? = null,
        strokeDp: Float = 1f,
        tintOverride: Int? = null
    ): GradientDrawable {
        val radius = dp(ctx, theme.cornerRadiusDp(cornerDp), theme.uiScale).toFloat()
        val base = tintOverride ?: theme.surfaceColor
        val stroke = strokeColor ?: theme.subtleBorderColor
        return if (theme.frostedGlass) {
            val topTint = withAlpha(blend(base, if (theme.dark) Color.WHITE else Color.WHITE, if (theme.dark) 0.11f else 0.35f), if (theme.dark) 182 else 212)
            val botTint = withAlpha(base, if (theme.dark) 160 else 196)
            GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(topTint, botTint)).apply {
                cornerRadius = radius
                setStroke(dp(ctx, strokeDp).coerceAtLeast(1), stroke)
            }
        } else {
            GradientDrawable().apply {
                setColor(base)
                cornerRadius = radius
                if (strokeColor != null) {
                    setStroke(dp(ctx, strokeDp).coerceAtLeast(1), strokeColor)
                } else {
                    setStroke(dp(ctx, 0.75f).coerceAtLeast(1), stroke)
                }
            }
        }
    }

    /** Build the chrome bar background with an optional frosted glass sheen & bottom divider. */
    fun chromeBarDrawable(ctx: Context, theme: UiThemeState, isPrivate: Boolean): LayerDrawable {
        val base = if (isPrivate) {
            if (theme.dark) Color.parseColor("#1B142C") else Color.parseColor("#EDE7F6")
        } else {
            theme.bgColor
        }
        val bg = if (theme.frostedGlass) {
            val top = withAlpha(blend(base, Color.WHITE, if (theme.dark) 0.10f else 0.40f), if (theme.dark) 206 else 218)
            val bottom = withAlpha(base, if (theme.dark) 190 else 206)
            GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom))
        } else {
            GradientDrawable().apply { setColor(base) }
        }
        val divider = GradientDrawable().apply {
            setColor(theme.subtleBorderColor)
        }
        return LayerDrawable(arrayOf(bg, divider)).apply {
            val linePx = dp(ctx, 1f).coerceAtLeast(1)
            setLayerGravity(1, Gravity.BOTTOM)
            setLayerHeight(1, linePx)
        }
    }

    /** Soft blurred ambient backdrop behind frosted-glass sheets & New Tab (never blurs foreground text). */
    fun createAmbientBackdrop(ctx: Context, theme: UiThemeState, isPrivate: Boolean): View {
        val base = if (isPrivate) {
            if (theme.dark) Color.parseColor("#140E22") else Color.parseColor("#EFEAF8")
        } else {
            theme.bgColor
        }
        val accentGlow = if (isPrivate) {
            Color.parseColor("#9C6BFF")
        } else {
            theme.accentColor
        }
        val glow2 = blend(accentGlow, if (theme.dark) Color.parseColor("#00D4FF") else Color.parseColor("#6EE7B7"), 0.45f)

        val d = if (theme.frostedGlass) {
            val g1 = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    blend(base, accentGlow, if (theme.dark) 0.24f else 0.16f),
                    base,
                    blend(base, glow2, if (theme.dark) 0.20f else 0.14f)
                )
            )
            val radialTop = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(ctx, 460).toFloat()
                setGradientCenter(0.18f, 0.12f)
                colors = intArrayOf(withAlpha(accentGlow, if (theme.dark) 88 else 56), Color.TRANSPARENT)
            }
            val radialBottom = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(ctx, 500).toFloat()
                setGradientCenter(0.86f, 0.85f)
                colors = intArrayOf(withAlpha(glow2, if (theme.dark) 70 else 44), Color.TRANSPARENT)
            }
            LayerDrawable(arrayOf(g1, radialTop, radialBottom))
        } else {
            GradientDrawable().apply { setColor(base) }
        }

        return View(ctx).apply {
            background = d
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            if (theme.frostedGlass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRenderEffect(RenderEffect.createBlurEffect(48f, 48f, Shader.TileMode.CLAMP))
            }
        }
    }

    /** Apply standard borderless ripple feedback to compact toolbar buttons. */
    fun applyRipple(view: View) {
        val tv = TypedValue()
        if (view.context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            view.foreground = view.context.getDrawable(tv.resourceId)
        }
    }
}
