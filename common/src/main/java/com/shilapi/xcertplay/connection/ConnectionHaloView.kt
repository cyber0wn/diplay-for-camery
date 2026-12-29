package com.shilapi.xcertplay.connection

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 60fps Luxury Star-Track Precision Optical Halo for Camry's wireless connection screen.
 * Pure Android Canvas (API 23+), zero allocations inside [onDraw], automatically stops animating
 * when detached or invisible.
 */
internal class ConnectionHaloView(context: Context) : View(context) {
    private var colors = CamryCockpitColors.DARK
    private var targetProgress = 0.12f
    private var displayProgress = 0.12f
    private var connected = false
    private var failed = false
    private var lastBtComplete = false
    private var lastHotspotComplete = false
    private var lastConnected = false
    private var lastFailed = false

    private var animClockSec = 0f
    private var sweepAngleRad = 0f
    private var lastFrameNanos = 0L

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2_600L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = System.nanoTime()
            val dt = if (lastFrameNanos == 0L) 0.016f else ((now - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastFrameNanos = now
            advance(dt)
            invalidate()
        }
    }

    // Pre-allocated drawing primitives
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcRect = RectF()
    private val sweepRect = RectF()
    private val badgeRect = RectF()
    private val starPath = Path()
    private val emblemPath = Path()
    private val sheenPath = Path()
    private val clipPath = Path()

    // Fixed 60-tick trig cache
    private val tickAngles = FloatArray(60) { i -> (i / 60f) * (2f * PI.toFloat()) - (PI.toFloat() / 2f) }
    private val tickCos = FloatArray(60) { i -> cos(tickAngles[i]) }
    private val tickSin = FloatArray(60) { i -> sin(tickAngles[i]) }

    // Fixed 8-spark orbital wake pool
    private val sparkOffset = FloatArray(8) { i -> (i / 8f) * 1.15f + 0.05f }
    private val sparkDrift = FloatArray(8) { i -> (if (i % 2 == 0) 1f else -1f) * (2.5f + (i % 3) * 1.8f) }
    private val sparkSize = FloatArray(8) { i -> 1.0f + (i % 3) * 0.55f }
    private val sparkPhase = FloatArray(8) { i -> i * 0.85f }

    // Fixed 4-slot milestone pulse pool
    private val pulseActive = BooleanArray(4)
    private val pulseProgress = FloatArray(4)
    private val pulseColor = IntArray(4)
    private var pulseWriteIndex = 0

    // Cached shaders invalidated when size or theme changes
    private var cachedSizeKey = 0L
    private var badgeShader: LinearGradient? = null
    private var sheenShader: LinearGradient? = null
    private var auraShaderAccent: RadialGradient? = null
    private var auraShaderSuccess: RadialGradient? = null
    private var auraShaderDanger: RadialGradient? = null
    private var tipShaderAccent: RadialGradient? = null
    private var tipShaderSuccess: RadialGradient? = null

    fun setNight(night: Boolean) {
        if (colors.isNight == night) return
        colors = CamryCockpitColors.of(night)
        cachedSizeKey = 0L
        invalidate()
    }

    fun updateState(
        progressFraction: Float,
        connected: Boolean,
        failed: Boolean,
        btComplete: Boolean,
        hotspotComplete: Boolean,
    ) {
        this.targetProgress = progressFraction.coerceIn(0f, 1f)
        this.connected = connected
        this.failed = failed

        if (btComplete && !lastBtComplete) triggerMilestonePulse(isError = false)
        if (hotspotComplete && !lastHotspotComplete) triggerMilestonePulse(isError = false)
        if (connected && !lastConnected) triggerMilestonePulse(isError = false)
        if (failed && !lastFailed) triggerMilestonePulse(isError = true)

        lastBtComplete = btComplete
        lastHotspotComplete = hotspotComplete
        lastConnected = connected
        lastFailed = failed
        invalidate()
    }

    fun triggerMilestonePulse(isError: Boolean = false) {
        pulseActive[pulseWriteIndex] = true
        pulseProgress[pulseWriteIndex] = 0f
        pulseColor[pulseWriteIndex] = if (isError) colors.danger else colors.success
        pulseWriteIndex = (pulseWriteIndex + 1) % pulseActive.size
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimator()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        lastFrameNanos = 0L
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncAnimator()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncAnimator()
    }

    private fun syncAnimator() {
        val shouldRun = isAttachedToWindow && visibility == VISIBLE && windowVisibility == VISIBLE
        if (shouldRun && !animator.isRunning) {
            lastFrameNanos = 0L
            animator.start()
        } else if (!shouldRun && animator.isRunning) {
            animator.cancel()
            lastFrameNanos = 0L
        }
    }

    private fun advance(dt: Float) {
        displayProgress += (targetProgress - displayProgress) * minOf(1f, dt * 8f)
        animClockSec += dt
        sweepAngleRad -= (2f * PI.toFloat() * dt) / 2.6f
        for (i in pulseActive.indices) {
            if (!pulseActive[i]) continue
            pulseProgress[i] += dt * 0.92f
            if (pulseProgress[i] >= 1f) pulseActive[i] = false
        }
    }

    private fun ensureShaders(w: Float, h: Float, unit: Float) {
        val key = (w.toInt().toLong() shl 32) or (h.toInt().toLong() and 0xffffffffL) xor (if (colors.isNight) 1L else 0L)
        if (cachedSizeKey == key) return
        cachedSizeKey = key
        val cx = w * 0.5f
        val cy = h * 0.5f
        val badgeHalf = 31f * unit
        badgeShader = LinearGradient(
            cx - badgeHalf, cy - badgeHalf,
            cx + badgeHalf, cy + badgeHalf,
            colors.badgeTop, colors.badgeBottom,
            Shader.TileMode.CLAMP,
        )
        sheenShader = LinearGradient(
            -badgeHalf, 0f, badgeHalf, 0f,
            intArrayOf(Color.TRANSPARENT, Color.argb(128, 255, 255, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        val auraR = 68f * unit
        auraShaderAccent = RadialGradient(
            cx, cy, auraR,
            intArrayOf(ColorUtils.setAlphaComponent(colors.accent, if (colors.isNight) 84 else 42), Color.TRANSPARENT),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
        )
        auraShaderSuccess = RadialGradient(
            cx, cy, auraR,
            intArrayOf(ColorUtils.setAlphaComponent(colors.success, if (colors.isNight) 84 else 42), Color.TRANSPARENT),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
        )
        auraShaderDanger = RadialGradient(
            cx, cy, auraR,
            intArrayOf(ColorUtils.setAlphaComponent(colors.danger, if (colors.isNight) 72 else 36), Color.TRANSPARENT),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
        )
        val tipR = 12f * unit
        tipShaderAccent = RadialGradient(
            0f, 0f, tipR,
            intArrayOf(ColorUtils.setAlphaComponent(colors.accentHot, 230), ColorUtils.setAlphaComponent(colors.accent, 115), Color.TRANSPARENT),
            floatArrayOf(0f, 0.38f, 1f), Shader.TileMode.CLAMP,
        )
        tipShaderSuccess = RadialGradient(
            0f, 0f, tipR,
            intArrayOf(ColorUtils.setAlphaComponent(colors.success, 230), ColorUtils.setAlphaComponent(colors.success, 115), Color.TRANSPARENT),
            floatArrayOf(0f, 0.38f, 1f), Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val unit = minOf(w / 168f, h / 154f)
        val cx = w * 0.5f
        val cy = h * 0.5f
        ensureShaders(w, h, unit)

        val mainCol = when {
            failed -> colors.danger
            connected -> colors.success
            else -> colors.accent
        }
        val hotCol = when {
            failed -> colors.danger
            connected -> colors.success
            else -> colors.accentHot
        }

        // 1. Breathing radial ambient aura
        val breath = 0.5f + 0.5f * sin(animClockSec * 2.2f)
        paint.shader = when {
            failed -> auraShaderDanger
            connected -> auraShaderSuccess
            else -> auraShaderAccent
        }
        paint.alpha = (195 + (breath * 60f)).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, (60f + breath * 9f) * unit, paint)
        paint.shader = null
        paint.alpha = 255

        // 2. 60-tick luxury instrument bezel with dynamic radar sweep highlight
        val rTickIn = 62f * unit
        val rTickMaj = 69f * unit
        val rTickMin = 66f * unit
        for (i in 0 until 60) {
            val a = tickAngles[i]
            val diff = kotlin.math.abs(atan2(sin((a - sweepAngleRad).toDouble()), cos((a - sweepAngleRad).toDouble()))).toFloat()
            val boost = if (failed) 0f else max(0f, 1f - diff / 0.65f)
            val major = i % 5 == 0
            val rOut = if (major) rTickMaj else rTickMin
            val baseAlpha = if (major) 0.24f else 0.11f
            val alpha = minOf(0.95f, baseAlpha + boost * 0.65f)
            strokePaint.color = ColorUtils.setAlphaComponent(if (boost > 0.25f) hotCol else mainCol, (alpha * 255f).toInt())
            strokePaint.strokeWidth = (if (major) 1.5f else 1.0f) * unit
            canvas.drawLine(
                cx + tickCos[i] * rTickIn, cy + tickSin[i] * rTickIn,
                cx + tickCos[i] * rOut, cy + tickSin[i] * rOut,
                strokePaint,
            )
        }

        // 3. Dual expanding soft breathing ripple rings
        if (!failed) {
            strokePaint.strokeWidth = 1.0f * unit
            for (k in 0..1) {
                val rp = (animClockSec * 0.42f + k * 0.5f) % 1f
                val rr = (34f + rp * 42f) * unit
                val ra = (1f - rp) * (1f - rp) * 0.30f
                strokePaint.color = ColorUtils.setAlphaComponent(mainCol, (ra * 255f).toInt())
                canvas.drawCircle(cx, cy, rr, strokePaint)
            }
        }

        // 4. Outer counter-rotating subtle radar sweep arc
        if (!failed) {
            val sweepR = 56f * unit
            sweepRect.set(cx - sweepR, cy - sweepR, cx + sweepR, cy + sweepR)
            val arcLenDeg = 82f
            val baseDeg = Math.toDegrees(sweepAngleRad.toDouble()).toFloat()
            strokePaint.strokeWidth = 1.3f * unit
            val segs = 16
            val segDeg = arcLenDeg / segs
            for (s in 0 until segs) {
                val f = s / segs.toFloat()
                val alpha = (1f - f) * (if (connected) 0.24f else 0.54f)
                strokePaint.color = ColorUtils.setAlphaComponent(hotCol, (alpha * 255f).toInt())
                canvas.drawArc(sweepRect, baseDeg + f * arcLenDeg, segDeg + 0.8f, false, strokePaint)
            }
        }

        // 5. Milestone emerald/coral pulse waves
        for (i in pulseActive.indices) {
            if (!pulseActive[i]) continue
            val p = pulseProgress[i]
            val inv = 1f - p
            val eased = 1f - inv * inv * inv
            val rr = (34f + eased * 44f) * unit
            strokePaint.strokeWidth = (2.6f * (1f - p * 0.65f)) * unit
            strokePaint.color = ColorUtils.setAlphaComponent(pulseColor[i], (inv * 0.78f * 255f).toInt())
            canvas.drawCircle(cx, cy, rr, strokePaint)
        }

        // 6. Main progress base track + soft bloom + tapered luminous arc
        val ringR = 48f * unit
        arcRect.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
        strokePaint.color = colors.track
        strokePaint.strokeWidth = 3.2f * unit
        canvas.drawCircle(cx, cy, ringR, strokePaint)

        val shownPct = displayProgress.coerceIn(0.01f, 1f)
        val sweepDeg = shownPct * 360f
        strokePaint.color = ColorUtils.setAlphaComponent(mainCol, if (colors.isNight) 72 else 42)
        strokePaint.strokeWidth = 8.4f * unit
        canvas.drawArc(arcRect, -90f, sweepDeg, false, strokePaint)

        val arcSegs = max(8, (shownPct * 56f).toInt())
        val stepDeg = sweepDeg / arcSegs
        for (i in 0 until arcSegs) {
            val f1 = (i + 1f) / arcSegs
            val alpha = if (connected) 1f else (0.35f + f1 * 0.65f)
            val segCol = if (f1 > 0.78f) hotCol else mainCol
            strokePaint.color = ColorUtils.setAlphaComponent(segCol, (alpha * 255f).toInt())
            strokePaint.strokeWidth = (if (connected) 3.5f else (2.6f + f1 * 1.3f)) * unit
            canvas.drawArc(arcRect, -90f + i * stepDeg, stepDeg + 1.2f, false, strokePaint)
        }

        // 7. 8 orbital starlight micro-sparks along the progress wake
        val endRad = (-PI.toFloat() / 2f) + shownPct * 2f * PI.toFloat()
        if (!failed && shownPct > 0.06f) {
            paint.shader = null
            for (i in sparkOffset.indices) {
                val cycle = (animClockSec * 0.85f + sparkPhase[i]) % 1f
                val a = endRad - sparkOffset[i] - cycle * 0.35f
                if (a < -PI.toFloat() / 2f) continue
                val rr = ringR + sparkDrift[i] * cycle * unit
                val alpha = sin(cycle * PI.toFloat()) * 0.85f
                paint.color = ColorUtils.setAlphaComponent(if (connected) colors.success else colors.accentHot, (alpha * 255f).toInt())
                canvas.drawCircle(cx + cos(a) * rr, cy + sin(a) * rr, sparkSize[i] * unit, paint)
            }
        }

        // 8. Leading tip radial bloom + bright core dot + 4-point optical star flare
        if (!failed && shownPct > 0.01f) {
            val tx = cx + cos(endRad) * ringR
            val ty = cy + sin(endRad) * ringR
            canvas.save()
            canvas.translate(tx, ty)
            paint.shader = if (connected) tipShaderSuccess else tipShaderAccent
            canvas.drawCircle(0f, 0f, 12f * unit, paint)
            paint.shader = null
            paint.color = if (colors.isNight) Color.WHITE else hotCol
            canvas.drawCircle(0f, 0f, 3.0f * unit, paint)

            val twinkle = 0.78f + 0.22f * sin(animClockSec * 5.2f)
            val outerR = 11.2f * unit * twinkle
            val innerR = 1.4f * unit * twinkle
            starPath.reset()
            for (i in 0 until 8) {
                val ang = i * (PI.toFloat() / 4f)
                val r = if (i % 2 == 0) outerR else innerR
                val px = cos(ang) * r
                val py = sin(ang) * r
                if (i == 0) starPath.moveTo(px, py) else starPath.lineTo(px, py)
            }
            starPath.close()
            paint.color = ColorUtils.setAlphaComponent(if (colors.isNight) Color.WHITE else hotCol, (0.92f * twinkle * 255f).toInt())
            canvas.drawPath(starPath, paint)
            canvas.restore()
        }

        // 9. Center beveled glass squircle badge + diagonal metallic sheen + crisp vector emblem
        val badgeHalf = 31f * unit
        val badgeRadius = 19f * unit
        badgeRect.set(cx - badgeHalf, cy - badgeHalf, cx + badgeHalf, cy + badgeHalf)
        paint.shader = badgeShader
        canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, paint)
        paint.shader = null

        // Subtle metallic diagonal sheen sweep every 3.6s
        if (!failed) {
            val sheenCycle = (animClockSec % 3.6f) / 3.6f
            if (sheenCycle > 0.60f) {
                val local = ((sheenCycle - 0.60f) / 0.32f).coerceIn(0f, 1f)
                val shift = (-badgeHalf * 2.2f) + local * (badgeHalf * 4.4f)
                canvas.save()
                clipPath.reset()
                clipPath.addRoundRect(badgeRect, badgeRadius, badgeRadius, Path.Direction.CW)
                canvas.clipPath(clipPath)
                canvas.translate(cx + shift, cy)
                canvas.skew(-0.42f, 0f)
                paint.shader = sheenShader
                canvas.drawRect(-badgeHalf, -badgeHalf * 1.4f, badgeHalf, badgeHalf * 1.4f, paint)
                paint.shader = null
                canvas.restore()
            }
        }

        strokePaint.strokeWidth = 1.1f * unit
        strokePaint.color = when {
            failed -> ColorUtils.setAlphaComponent(colors.danger, 220)
            connected -> ColorUtils.setAlphaComponent(colors.success, 210)
            else -> colors.cardTopHighlight
        }
        canvas.drawRoundRect(badgeRect, badgeRadius, badgeRadius, strokePaint)

        // Emblem icon (Play circle / Check / Alert)
        if (connected) {
            strokePaint.color = colors.success
            strokePaint.strokeWidth = 3.2f * unit
            strokePaint.strokeJoin = Paint.Join.ROUND
            emblemPath.reset()
            emblemPath.moveTo(cx - 10f * unit, cy + 0.5f * unit)
            emblemPath.lineTo(cx - 3f * unit, cy + 7.5f * unit)
            emblemPath.lineTo(cx + 10.5f * unit, cy - 7f * unit)
            canvas.drawPath(emblemPath, strokePaint)
        } else if (failed) {
            strokePaint.color = colors.danger
            strokePaint.strokeWidth = 2.4f * unit
            strokePaint.strokeJoin = Paint.Join.ROUND
            emblemPath.reset()
            emblemPath.moveTo(cx, cy - 11f * unit)
            emblemPath.lineTo(cx + 12f * unit, cy + 9f * unit)
            emblemPath.lineTo(cx - 12f * unit, cy + 9f * unit)
            emblemPath.close()
            canvas.drawPath(emblemPath, strokePaint)
            canvas.drawLine(cx, cy - 3.5f * unit, cx, cy + 2.5f * unit, strokePaint)
            paint.color = colors.danger
            canvas.drawCircle(cx, cy + 6f * unit, 1.5f * unit, paint)
        } else {
            paint.color = mainCol
            canvas.drawCircle(cx, cy, 12.5f * unit, paint)
            paint.color = colors.badgeBottom
            emblemPath.reset()
            emblemPath.moveTo(cx - 2.6f * unit, cy - 5.4f * unit)
            emblemPath.lineTo(cx + 5.8f * unit, cy)
            emblemPath.lineTo(cx - 2.6f * unit, cy + 5.4f * unit)
            emblemPath.close()
            canvas.drawPath(emblemPath, paint)
        }
    }
}
