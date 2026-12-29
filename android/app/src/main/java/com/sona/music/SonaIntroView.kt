package com.sona.music

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Hardware-accelerated 120Hz native launch intro matching SONA's acoustic disc emblem (icon.svg).
 * Appears at 0ms on cold APK launch while SonaWebView hydrates underneath, then dissolves smoothly.
 */
class SonaIntroView(
    context: Context,
    private val onTapSkip: () -> Unit
) : View(context) {

    private val density = resources.displayMetrics.density
    private var elapsedMs = 0f
    private var animator: ValueAnimator? = null
    private var exiting = false

    private val bgColor = Color.parseColor("#08090F")
    private val spotlightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1f, 1f * density)
    }
    private val housingShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 0, 0, 0)
    }
    private val housingBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val housingBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(26, 255, 255, 255)
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(51, 255, 255, 255)
    }
    private val whiteBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val goldBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wordmarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 255, 255, 255)
        textSize = 21f * density
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.28f
    }
    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val housingRect = RectF()
    private val shadowRect = RectF()
    private val borderRect = RectF()
    private val arcRect = RectF()
    private val rippleRect = RectF()
    private val barRect = RectF()
    private val horizonRect = RectF()

    private var cx = 0f
    private var cy = 0f
    private val markSize = 108f * density
    private val unit = markSize / 512f

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setLayerType(LAYER_TYPE_HARDWARE, null)
        setOnClickListener { onTapSkip() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimation()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    private fun startAnimation() {
        stopAnimation()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            elapsedMs = 1500f
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(0f, 1600f).apply {
            duration = 1600L
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                elapsedMs = va.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stopAnimation() {
        animator?.cancel()
        animator = null
    }

    fun dismissSmoothly(onEnd: () -> Unit) {
        if (exiting) return
        exiting = true
        isClickable = false
        val dur = if (ValueAnimator.areAnimatorsEnabled()) 380L else 180L
        animate()
            .alpha(0f)
            .scaleX(1.035f)
            .scaleY(1.035f)
            .setDuration(dur)
            .setInterpolator(PathInterpolator(0.32f, 0.72f, 0f, 1f))
            .withEndAction {
                stopAnimation()
                onEnd()
            }
            .start()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        cx = w * 0.5f
        cy = h * 0.5f - 31.5f * density

        val spotRadius = max(w, h) * 0.56f
        spotlightPaint.shader = RadialGradient(
            cx,
            h * 0.46f,
            spotRadius,
            intArrayOf(
                Color.argb(24, 223, 217, 250),
                Color.argb(8, 229, 169, 60),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP
        )

        val halfMark = markSize * 0.5f
        housingRect.set(cx - halfMark, cy - halfMark, cx + halfMark, cy + halfMark)
        shadowRect.set(
            housingRect.left + 2f * density,
            housingRect.top + 10f * density,
            housingRect.right - 2f * density,
            housingRect.bottom + 14f * density
        )

        val borderInset = 14f * unit
        borderRect.set(
            housingRect.left + borderInset,
            housingRect.top + borderInset,
            housingRect.right - borderInset,
            housingRect.bottom - borderInset
        )
        housingBorderPaint.strokeWidth = 3f * unit

        housingBgPaint.shader = LinearGradient(
            housingRect.left,
            housingRect.top,
            housingRect.right,
            housingRect.bottom,
            Color.parseColor("#191923"),
            Color.parseColor("#07070A"),
            Shader.TileMode.CLAMP
        )

        val arcRadius = 154f * unit
        arcRect.set(cx - arcRadius, cy - arcRadius, cx + arcRadius, cy + arcRadius)
        arcPaint.strokeWidth = 18f * unit
        arcPaint.shader = LinearGradient(
            arcRect.left,
            arcRect.top,
            arcRect.right,
            arcRect.bottom,
            intArrayOf(
                Color.WHITE,
                Color.parseColor("#D4D4DC"),
                Color.parseColor("#8B8B99")
            ),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP
        )

        groovePaint.strokeWidth = 6f * unit

        val goldHalfH = 24f * unit * 1.4f
        goldBarPaint.shader = LinearGradient(
            cx + 42f * unit,
            cy + goldHalfH,
            cx + 60f * unit,
            cy - goldHalfH,
            Color.parseColor("#E5A93C"),
            Color.parseColor("#FDE68A"),
            Shader.TileMode.CLAMP
        )

        val horizonHalfW = 36f * density
        horizonPaint.shader = LinearGradient(
            cx - horizonHalfW,
            0f,
            cx + horizonHalfW,
            0f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(184, 223, 217, 250),
                Color.parseColor("#FDE68A"),
                Color.argb(184, 223, 217, 250),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.26f, 0.5f, 0.74f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bgColor)
        if (width <= 0 || height <= 0) return

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), spotlightPaint)

        // 1. Expanding concentric acoustic soundwave ripples
        drawRipple(canvas, startMs = 100f, durationMs = 1350f, baseColor = Color.rgb(223, 217, 250), maxAlpha = 46)
        drawRipple(canvas, startMs = 280f, durationMs = 1350f, baseColor = Color.rgb(253, 230, 138), maxAlpha = 34)

        // 2. SONA housing squircle + disc + 4 harmonic equalizer bars
        val markP = easeOutCubic(progress(elapsedMs, 0f, 420f))
        val markScale = 0.88f + 0.12f * markP
        val markAlpha = (255f * markP).toInt().coerceIn(0, 255)

        canvas.save()
        canvas.scale(markScale, markScale, cx, cy)

        housingShadowPaint.alpha = (105f * markP).toInt().coerceIn(0, 105)
        val outerCorner = 116f * unit
        canvas.drawRoundRect(shadowRect, outerCorner, outerCorner, housingShadowPaint)

        housingBgPaint.alpha = markAlpha
        canvas.drawRoundRect(housingRect, outerCorner, outerCorner, housingBgPaint)

        housingBorderPaint.alpha = (26f * markP).toInt().coerceIn(0, 26)
        val innerCorner = 104f * unit
        canvas.drawRoundRect(borderRect, innerCorner, innerCorner, housingBorderPaint)

        // Inner vinyl groove
        val grooveP = easeOutCubic(progress(elapsedMs, 160f, 460f))
        if (grooveP > 0f) {
            groovePaint.alpha = (51f * grooveP).toInt().coerceIn(0, 51)
            canvas.drawCircle(cx, cy, 106f * unit, groovePaint)
        }

        // Precision outer open acoustic disc arc (-145 deg -> -35 deg, 282.76 deg sweep)
        val arcP = easeOutCubic(progress(elapsedMs, 40f, 840f))
        if (arcP > 0.005f) {
            arcPaint.alpha = markAlpha
            val startDeg = -145f + 110f * arcP
            val sweepDeg = 282.76f * arcP
            canvas.drawArc(arcRect, startDeg, sweepDeg, false, arcPaint)
        }

        // 4 Harmonic equalizer bars (centered vertically at cy, matching icon.svg)
        whiteBarPaint.alpha = markAlpha
        goldBarPaint.alpha = markAlpha
        drawEqBar(canvas, offsetX = -51f * unit, fullHeight = 60f * unit, scaleY = eqWave(progress(elapsedMs, 80f, 920f), 1.26f, 0.64f, 1.08f), paint = whiteBarPaint)
        drawEqBar(canvas, offsetX = -17f * unit, fullHeight = 136f * unit, scaleY = eqWave(progress(elapsedMs, 140f, 920f), 1.16f, 0.68f, 1.05f), paint = whiteBarPaint)
        drawEqBar(canvas, offsetX = 17f * unit, fullHeight = 100f * unit, scaleY = eqWave(progress(elapsedMs, 200f, 920f), 1.26f, 0.64f, 1.08f), paint = whiteBarPaint)
        drawEqBar(canvas, offsetX = 51f * unit, fullHeight = 48f * unit, scaleY = eqWave(progress(elapsedMs, 260f, 940f), 1.38f, 0.66f, 1.12f), paint = goldBarPaint)

        canvas.restore()

        // 3. SONA wordmark
        val wordP = easeOutCubic(progress(elapsedMs, 200f, 520f))
        if (wordP > 0f) {
            wordmarkPaint.alpha = (245f * wordP).toInt().coerceIn(0, 245)
            val wordYOffset = (1f - wordP) * 8f * density
            val fm = wordmarkPaint.fontMetrics
            val wordTop = housingRect.bottom + 24f * density + wordYOffset
            val baseline = wordTop - fm.ascent
            canvas.drawText("SONA", cx, baseline, wordmarkPaint)

            // 4. Acoustic horizon filament
            val horP = easeOutCubic(progress(elapsedMs, 280f, 660f))
            if (horP > 0.01f) {
                val halfW = 36f * density * horP
                val horTop = baseline + fm.descent + 12f * density
                val horH = max(1.5f, 1.5f * density)
                horizonPaint.alpha = (235f * min(1f, horP * 1.6f)).toInt().coerceIn(0, 235)
                horizonRect.set(cx - halfW, horTop, cx + halfW, horTop + horH)
                canvas.drawRoundRect(horizonRect, horH, horH, horizonPaint)
            }
        }
    }

    private fun drawRipple(canvas: Canvas, startMs: Float, durationMs: Float, baseColor: Int, maxAlpha: Int) {
        val raw = progress(elapsedMs, startMs, durationMs)
        if (raw <= 0f || raw >= 1f) return
        val eased = easeOutCubic(raw)
        val scale = 0.88f + 0.54f * eased
        val alphaEnvelope = if (raw < 0.28f) (raw / 0.28f) else (1f - (raw - 0.28f) / 0.72f)
        val alpha = (maxAlpha * alphaEnvelope).toInt().coerceIn(0, maxAlpha)
        if (alpha <= 0) return

        ripplePaint.color = Color.argb(
            alpha,
            Color.red(baseColor),
            Color.green(baseColor),
            Color.blue(baseColor)
        )
        val halfSpan = (markSize * 0.5f + 6f * density) * scale
        val corner = 32f * density * scale
        rippleRect.set(cx - halfSpan, cy - halfSpan, cx + halfSpan, cy + halfSpan)
        canvas.drawRoundRect(rippleRect, corner, corner, ripplePaint)
    }

    private fun drawEqBar(canvas: Canvas, offsetX: Float, fullHeight: Float, scaleY: Float, paint: Paint) {
        val halfW = 9f * unit
        val halfH = max(halfW, (fullHeight * 0.5f) * scaleY)
        val bx = cx + offsetX
        barRect.set(bx - halfW, cy - halfH, bx + halfW, cy + halfH)
        canvas.drawRoundRect(barRect, halfW, halfW, paint)
    }

    private fun progress(nowMs: Float, startMs: Float, durationMs: Float): Float {
        if (durationMs <= 0f) return 1f
        return ((nowMs - startMs) / durationMs).coerceIn(0f, 1f)
    }

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv.pow(3)
    }

    private fun eqWave(p: Float, peak1: Float, trough: Float, peak2: Float): Float {
        return when {
            p <= 0f -> 0.16f
            p < 0.34f -> smoothLerp(0.16f, peak1, p / 0.34f)
            p < 0.62f -> smoothLerp(peak1, trough, (p - 0.34f) / 0.28f)
            p < 0.84f -> smoothLerp(trough, peak2, (p - 0.62f) / 0.22f)
            p < 1f -> smoothLerp(peak2, 1f, (p - 0.84f) / 0.16f)
            else -> 1f
        }
    }

    private fun smoothLerp(a: Float, b: Float, t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        val cosineT = (1f - cos(clamped * Math.PI).toFloat()) * 0.5f
        return a + (b - a) * cosineT
    }
}
