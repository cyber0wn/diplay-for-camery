package com.shilapi.xcertplay.connection

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import androidx.core.graphics.ColorUtils

/** Ice-Blue Cockpit palette & pure-View drawable builders for Camry head units (API 23+). */
internal data class CamryCockpitColors(
    val isNight: Boolean,
    val bgTop: Int,
    val bgBottom: Int,
    val ambientGlow: Int,
    val arcColor: Int,
    val tickColor: Int,
    val cardTop: Int,
    val cardBottom: Int,
    val cardTopHighlight: Int,
    val cardBorder: Int,
    val badgeTop: Int,
    val badgeBottom: Int,
    val innerTileFill: Int,
    val track: Int,
    val text: Int,
    val muted: Int,
    val subtle: Int,
    val accent: Int,
    val accentHot: Int,
    val accentSolidStart: Int,
    val accentSolidEnd: Int,
    val accentSoft: Int,
    val btAccent: Int,
    val btSoft: Int,
    val success: Int,
    val successSoft: Int,
    val danger: Int,
    val dangerSoft: Int,
    val warning: Int,
    val pillFill: Int,
    val pillBorder: Int,
    val pillText: Int,
    val brandPillFill: Int,
    val ripple: Int,
) {
    companion object {
        fun of(night: Boolean): CamryCockpitColors = if (night) DARK else LIGHT

        val DARK = CamryCockpitColors(
            isNight = true,
            bgTop = Color.rgb(7, 16, 32),
            bgBottom = Color.rgb(4, 8, 17),
            ambientGlow = Color.argb(56, 56, 142, 255),
            arcColor = Color.argb(36, 128, 186, 255),
            tickColor = Color.argb(52, 128, 186, 255),
            cardTop = Color.argb(235, 19, 32, 52),
            cardBottom = Color.argb(245, 12, 21, 36),
            cardTopHighlight = Color.argb(78, 166, 209, 255),
            cardBorder = Color.argb(46, 120, 170, 235),
            badgeTop = Color.rgb(24, 42, 68),
            badgeBottom = Color.rgb(9, 17, 30),
            innerTileFill = Color.argb(140, 9, 17, 30),
            track = Color.argb(36, 148, 184, 232),
            text = Color.rgb(241, 246, 255),
            muted = Color.rgb(148, 172, 203),
            subtle = Color.rgb(96, 120, 154),
            accent = Color.rgb(99, 179, 255),
            accentHot = Color.rgb(214, 242, 255),
            accentSolidStart = Color.rgb(47, 123, 229),
            accentSolidEnd = Color.rgb(79, 156, 249),
            accentSoft = Color.argb(38, 99, 179, 255),
            btAccent = Color.rgb(94, 234, 212),
            btSoft = Color.argb(36, 94, 234, 212),
            success = Color.rgb(74, 222, 128),
            successSoft = Color.argb(36, 74, 222, 128),
            danger = Color.rgb(248, 113, 113),
            dangerSoft = Color.argb(38, 248, 113, 113),
            warning = Color.rgb(251, 191, 36),
            pillFill = Color.argb(20, 148, 194, 255),
            pillBorder = Color.argb(72, 148, 194, 255),
            pillText = Color.rgb(230, 240, 255),
            brandPillFill = Color.argb(24, 120, 178, 255),
            ripple = Color.argb(56, 99, 179, 255),
        )

        val LIGHT = CamryCockpitColors(
            isNight = false,
            bgTop = Color.rgb(246, 249, 254),
            bgBottom = Color.rgb(228, 236, 246),
            ambientGlow = Color.argb(34, 37, 99, 235),
            arcColor = Color.argb(30, 30, 64, 128),
            tickColor = Color.argb(52, 30, 64, 128),
            cardTop = Color.rgb(255, 255, 255),
            cardBottom = Color.rgb(245, 249, 255),
            cardTopHighlight = Color.argb(242, 255, 255, 255),
            cardBorder = Color.argb(36, 30, 64, 128),
            badgeTop = Color.rgb(255, 255, 255),
            badgeBottom = Color.rgb(237, 243, 251),
            innerTileFill = Color.argb(166, 235, 243, 253),
            track = Color.argb(28, 30, 64, 128),
            text = Color.rgb(15, 23, 42),
            muted = Color.rgb(71, 85, 105),
            subtle = Color.rgb(100, 116, 139),
            accent = Color.rgb(37, 99, 235),
            accentHot = Color.rgb(56, 189, 248),
            accentSolidStart = Color.rgb(37, 99, 235),
            accentSolidEnd = Color.rgb(29, 78, 216),
            accentSoft = Color.argb(26, 37, 99, 235),
            btAccent = Color.rgb(13, 148, 136),
            btSoft = Color.argb(26, 13, 148, 136),
            success = Color.rgb(21, 128, 61),
            successSoft = Color.argb(28, 21, 128, 61),
            danger = Color.rgb(220, 38, 38),
            dangerSoft = Color.argb(26, 220, 38, 38),
            warning = Color.rgb(180, 83, 9),
            pillFill = Color.argb(12, 15, 23, 42),
            pillBorder = Color.argb(56, 30, 64, 128),
            pillText = Color.rgb(30, 41, 59),
            brandPillFill = Color.argb(20, 37, 99, 235),
            ripple = Color.argb(40, 37, 99, 235),
        )
    }
}

internal object CamryCockpitDrawables {
    /** Beveled glass-like card with crisp 1px top highlight and vertical gradient (zero blur). */
    fun beveledCard(
        density: Float,
        colors: CamryCockpitColors,
        borderColor: Int = colors.cardBorder,
        topHighlightColor: Int = colors.cardTopHighlight,
        radiusDp: Float = 16f,
    ): Drawable {
        val radius = radiusDp * density
        val stroke = (1f * density).toInt().coerceAtLeast(1)
        val outerBorder = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(topHighlightColor, borderColor),
        ).apply {
            cornerRadius = radius
        }
        val innerFill = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(colors.cardTop, colors.cardBottom),
        ).apply {
            cornerRadius = (radius - stroke).coerceAtLeast(0f)
        }
        return LayerDrawable(arrayOf(outerBorder, innerFill)).apply {
            setLayerInset(1, stroke, stroke, stroke, stroke)
        }
    }

    /** Crisp rounded badge container for icons / CarPlay emblem. */
    fun iconBadge(
        density: Float,
        fillColor: Int,
        strokeColor: Int,
        radiusDp: Float = 10f,
    ): Drawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = radiusDp * density
        setStroke((1f * density).toInt().coerceAtLeast(1), strokeColor)
    }

    /** Restrained frosted-stroke pill button or chip with RippleDrawable feedback. */
    fun frostedPill(
        density: Float,
        colors: CamryCockpitColors,
        strokeColor: Int = colors.pillBorder,
        fillColor: Int = colors.pillFill,
        radiusDp: Float = 24f,
    ): Drawable {
        val radius = radiusDp * density
        val content = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = radius
            setStroke((1f * density).toInt().coerceAtLeast(1), strokeColor)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        return RippleDrawable(ColorStateList.valueOf(colors.ripple), content, mask)
    }

    /** Primary Ice-Blue gradient button with subtle bevel stroke and ripple. */
    fun primaryGradientButton(
        density: Float,
        colors: CamryCockpitColors,
        radiusDp: Float = 18f,
    ): Drawable {
        val radius = radiusDp * density
        val content = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(colors.accentSolidStart, colors.accentSolidEnd),
        ).apply {
            cornerRadius = radius
            setStroke((1f * density).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(colors.accentHot, 96))
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        return RippleDrawable(ColorStateList.valueOf(Color.argb(72, 255, 255, 255)), content, mask)
    }

    /** Tinted danger/disconnect capsule button. */
    fun dangerOutlineButton(
        density: Float,
        colors: CamryCockpitColors,
        radiusDp: Float = 18f,
    ): Drawable {
        val radius = radiusDp * density
        val content = GradientDrawable().apply {
            setColor(colors.dangerSoft)
            cornerRadius = radius
            setStroke((1f * density).toInt().coerceAtLeast(1), ColorUtils.setAlphaComponent(colors.danger, 120))
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        return RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(colors.danger, 64)), content, mask)
    }

    /** Solid danger button used on connection failure retry CTA. */
    fun solidDangerButton(
        density: Float,
        colors: CamryCockpitColors,
        radiusDp: Float = 24f,
    ): Drawable {
        val radius = radiusDp * density
        val content = GradientDrawable().apply {
            setColor(colors.danger)
            cornerRadius = radius
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        return RippleDrawable(ColorStateList.valueOf(Color.argb(72, 255, 255, 255)), content, mask)
    }
}

/**
 * Lightweight HH:mm cockpit clock without TextClock's Settings.System constructor lookup,
 * safe under Robolectric Settings.System shadows and updates only while attached and visible.
 */
internal class CockpitClockView(context: Context) : android.widget.TextView(context) {
    private val format = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
    private val tick = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || visibility != VISIBLE) return
            updateNow()
            val delayMs = (60_000L - (System.currentTimeMillis() % 60_000L)).coerceIn(1_000L, 60_000L)
            postDelayed(this, delayMs)
        }
    }

    init {
        fontFeatureSettings = "tnum"
        setSingleLine(true)
        updateNow()
    }

    private fun updateNow() {
        text = format.format(java.util.Date())
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        removeCallbacks(tick)
        if (visibility == VISIBLE) {
            updateNow()
            val delayMs = (60_000L - (System.currentTimeMillis() % 60_000L)).coerceIn(1_000L, 60_000L)
            postDelayed(tick, delayMs)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }
}
