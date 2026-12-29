package com.shilapi.xcertplay.connection

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * Ice-Blue Cockpit backdrop matching the Camry digital cluster horizon aesthetic.
 * All shaders and paths are cached in [onBoundsChange] so [draw] performs zero allocations.
 */
internal class CamryCockpitBackdropDrawable(night: Boolean, private val density: Float) : Drawable() {
    private var colors = CamryCockpitColors.of(night)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val topArc = Path()
    private val bottomArc = Path()
    private val tickMajor = FloatArray(5 * 4)
    private val tickMinor = FloatArray(24 * 4)

    fun setNight(night: Boolean) {
        if (colors.isNight == night) return
        colors = CamryCockpitColors.of(night)
        rebuild(bounds)
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rebuild(bounds)
    }

    private fun rebuild(b: Rect) {
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            colors.bgTop, colors.bgBottom,
            Shader.TileMode.CLAMP,
        )
        glowPaint.shader = RadialGradient(
            w * 0.5f, h * 0.34f, maxOf(w, h) * 0.46f,
            intArrayOf(colors.ambientGlow, Color.TRANSPARENT),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )

        arcPaint.color = colors.arcColor
        arcPaint.strokeWidth = 1.15f * density
        tickPaint.color = colors.tickColor

        topArc.reset()
        topArc.moveTo(w * 0.086f, h * 0.128f)
        topArc.quadTo(w * 0.5f, h * 0.022f, w * 0.914f, h * 0.128f)

        bottomArc.reset()
        bottomArc.moveTo(w * 0.14f, h * 0.91f)
        bottomArc.quadTo(w * 0.5f, h * 0.978f, w * 0.86f, h * 0.91f)

        val scaleX = w / 1280f
        val scaleY = h / 720f
        var majIdx = 0
        var minIdx = 0
        for (i in -14..14) {
            val x = (640f + i * 32f) * scaleX
            val y1 = (38f + (i * i) * 0.14f) * scaleY
            val major = i % 7 == 0
            val y2 = y1 + (if (major) 7f else 4f) * scaleY
            if (major && majIdx + 4 <= tickMajor.size) {
                tickMajor[majIdx++] = x
                tickMajor[majIdx++] = y1
                tickMajor[majIdx++] = x
                tickMajor[majIdx++] = y2
            } else if (!major && minIdx + 4 <= tickMinor.size) {
                tickMinor[minIdx++] = x
                tickMinor[minIdx++] = y1
                tickMinor[minIdx++] = x
                tickMinor[minIdx++] = y2
            }
        }
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        canvas.drawRect(bounds, bgPaint)
        canvas.drawRect(bounds, glowPaint)
        canvas.drawPath(topArc, arcPaint)
        canvas.drawPath(bottomArc, arcPaint)
        tickPaint.strokeWidth = 1.3f * density
        canvas.drawLines(tickMajor, tickPaint)
        tickPaint.strokeWidth = 0.85f * density
        canvas.drawLines(tickMinor, tickPaint)
    }

    override fun setAlpha(alpha: Int) {
        bgPaint.alpha = alpha
        glowPaint.alpha = alpha
        arcPaint.alpha = alpha
        tickPaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bgPaint.colorFilter = colorFilter
        glowPaint.colorFilter = colorFilter
        arcPaint.colorFilter = colorFilter
        tickPaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
