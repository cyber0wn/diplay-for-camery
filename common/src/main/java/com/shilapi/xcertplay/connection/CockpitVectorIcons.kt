package com.shilapi.xcertplay.connection

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/** Lightweight crisp vector icons drawn via Canvas (zero PNG bloat, exact stroke tint). */
internal object CockpitVectorIcons {
    enum class Kind { WIFI, BLUETOOTH, CHECK, ALERT, USB, SETTINGS, CARPLAY, GAUGE, NAV, SHIELD, PHONE, CAR, DIPLAY_MARK }

    fun drawable(kind: Kind, color: Int, strokeScale: Float = 1f): Drawable =
        IconDrawable(kind, color, strokeScale)

    private class IconDrawable(
        private val kind: Kind,
        private val color: Int,
        private val strokeScale: Float,
    ) : Drawable() {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = this@IconDrawable.color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = this@IconDrawable.color
            style = Paint.Style.FILL
        }
        private val path = Path()
        private val rect = RectF()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val s = minOf(b.width(), b.height()) / 24f
            strokePaint.strokeWidth = 2f * s * strokeScale
            canvas.save()
            canvas.translate(b.left + (b.width() - 24f * s) * 0.5f, b.top + (b.height() - 24f * s) * 0.5f)
            canvas.scale(s, s)
            when (kind) {
                Kind.WIFI -> {
                    rect.set(2f, 6f, 22f, 26f); canvas.drawArc(rect, 222f, 96f, false, strokePaint)
                    rect.set(5.5f, 10f, 18.5f, 23f); canvas.drawArc(rect, 224f, 92f, false, strokePaint)
                    rect.set(8.8f, 14f, 15.2f, 20.4f); canvas.drawArc(rect, 228f, 84f, false, strokePaint)
                    canvas.drawCircle(12f, 19.6f, 1.3f, fillPaint)
                }
                Kind.BLUETOOTH -> {
                    path.reset()
                    path.moveTo(7f, 7f); path.lineTo(17f, 17f); path.lineTo(12f, 22f)
                    path.lineTo(12f, 2f); path.lineTo(17f, 7f); path.lineTo(7f, 17f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.CHECK -> {
                    strokePaint.strokeWidth = 2.8f * s * strokeScale
                    path.reset()
                    path.moveTo(5f, 12.5f); path.lineTo(10f, 17.5f); path.lineTo(19.5f, 7.5f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.ALERT -> {
                    path.reset()
                    path.moveTo(12f, 3.5f); path.lineTo(21.2f, 19.5f); path.lineTo(2.8f, 19.5f); path.close()
                    canvas.drawPath(path, strokePaint)
                    canvas.drawLine(12f, 9.5f, 12f, 13.8f, strokePaint)
                    canvas.drawCircle(12f, 16.8f, 1.15f, fillPaint)
                }
                Kind.USB -> {
                    canvas.drawCircle(10f, 7f, 1.6f, strokePaint)
                    canvas.drawCircle(4.5f, 19.5f, 1.6f, strokePaint)
                    canvas.drawLine(5.6f, 18.4f, 18.5f, 5.5f, strokePaint)
                    path.reset()
                    path.moveTo(20.5f, 3.5f); path.lineTo(16.8f, 4.7f); path.lineTo(19.3f, 7.2f); path.close()
                    canvas.drawPath(path, fillPaint)
                    path.reset()
                    path.moveTo(9.2f, 8.2f); path.lineTo(6.5f, 12f); path.lineTo(8.2f, 15.8f)
                    canvas.drawPath(path, strokePaint)
                    path.reset()
                    path.moveTo(11f, 14f); path.lineTo(15.5f, 15.5f); path.lineTo(18f, 13f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.SETTINGS -> {
                    canvas.drawCircle(12f, 12f, 3.4f, strokePaint)
                    canvas.drawCircle(12f, 12f, 7.2f, strokePaint)
                    for (i in 0 until 8) {
                        val a = Math.toRadians(i * 45.0)
                        canvas.drawLine(
                            (12.0 + Math.cos(a) * 7.2).toFloat(),
                            (12.0 + Math.sin(a) * 7.2).toFloat(),
                            (12.0 + Math.cos(a) * 10.0).toFloat(),
                            (12.0 + Math.sin(a) * 10.0).toFloat(),
                            strokePaint,
                        )
                    }
                }
                Kind.CARPLAY -> {
                    canvas.drawCircle(12f, 12f, 9.5f, fillPaint)
                    val cutout = Paint(fillPaint).apply { color = android.graphics.Color.argb(235, 8, 16, 28) }
                    path.reset()
                    path.moveTo(10.1f, 7.9f); path.lineTo(16.8f, 12f); path.lineTo(10.1f, 16.1f); path.close()
                    canvas.drawPath(path, cutout)
                }
                Kind.GAUGE -> {
                    rect.set(3.5f, 3.5f, 20.5f, 20.5f); canvas.drawArc(rect, 135f, 270f, false, strokePaint)
                    canvas.drawLine(12f, 13.5f, 16f, 8.8f, strokePaint)
                    canvas.drawCircle(12f, 13.5f, 1.4f, fillPaint)
                }
                Kind.NAV -> {
                    path.reset()
                    path.moveTo(3.5f, 11.2f); path.lineTo(20.5f, 3.5f); path.lineTo(12.8f, 20.5f)
                    path.lineTo(11f, 13f); path.close()
                    canvas.drawPath(path, strokePaint)
                }
                Kind.SHIELD -> {
                    path.reset()
                    path.moveTo(12f, 2.5f); path.lineTo(19.5f, 5.5f); path.lineTo(19.5f, 11.5f)
                    path.quadTo(19.5f, 17.5f, 12f, 21.5f)
                    path.quadTo(4.5f, 17.5f, 4.5f, 11.5f)
                    path.lineTo(4.5f, 5.5f); path.close()
                    canvas.drawPath(path, strokePaint)
                    path.reset()
                    path.moveTo(8.8f, 12.2f); path.lineTo(11f, 14.5f); path.lineTo(15.5f, 9.8f)
                    canvas.drawPath(path, strokePaint)
                }
                Kind.PHONE -> {
                    rect.set(6.5f, 2.5f, 17.5f, 21.5f)
                    canvas.drawRoundRect(rect, 2.8f, 2.8f, strokePaint)
                    canvas.drawLine(10f, 18.2f, 14f, 18.2f, strokePaint)
                }
                Kind.CAR -> {
                    path.reset()
                    path.moveTo(4f, 14.5f); path.lineTo(5.8f, 9.5f); path.quadTo(6.6f, 7.5f, 8.8f, 7.5f)
                    path.lineTo(15.2f, 7.5f); path.quadTo(17.4f, 7.5f, 18.2f, 9.5f); path.lineTo(20f, 14.5f)
                    path.lineTo(20f, 17.5f); path.lineTo(4f, 17.5f); path.close()
                    canvas.drawPath(path, strokePaint)
                    canvas.drawCircle(7.8f, 17.5f, 2f, fillPaint)
                    canvas.drawCircle(16.2f, 17.5f, 2f, fillPaint)
                }
                Kind.DIPLAY_MARK -> {
                    rect.set(1.5f, 1.5f, 22.5f, 22.5f)
                    fillPaint.alpha = 38
                    canvas.drawRoundRect(rect, 6.2f, 6.2f, fillPaint)
                    fillPaint.alpha = 255
                    strokePaint.strokeWidth = 1.0f * s * strokeScale
                    strokePaint.alpha = 88
                    canvas.drawRoundRect(rect, 6.2f, 6.2f, strokePaint)
                    strokePaint.alpha = 255
                    path.reset()
                    path.moveTo(9.8f, 7.5f); path.lineTo(17.4f, 12f); path.lineTo(9.8f, 16.5f); path.close()
                    canvas.drawPath(path, fillPaint)
                    strokePaint.strokeWidth = 1.8f * s * strokeScale
                    rect.set(4.5f, 7.8f, 11.5f, 16.2f)
                    canvas.drawArc(rect, 138f, 84f, false, strokePaint)
                }
            }
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
