package com.sona.music

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.view.Choreographer
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Monumental 120Hz hardware-accelerated kinetic launch sculpture for SONA APK.
 * Uses Choreographer with clamped frame deltas (<= 32ms) so background WebView / Chromium
 * initialization never causes animation skips or static-frame freezes.
 */
class SonaIntroView(
    context: Context,
    private var onFirstFrameDrawn: (() -> Unit)? = null,
    private val onTapSkip: () -> Unit
) : View(context) {

    private val density = resources.displayMetrics.density
    private var elapsedMs = 0f
    private var lastFrameNs = 0L
    private var running = false
    private var exiting = false
    private var firstFrameNotified = false

    private val bgColor = Color.parseColor("#07080D")
    private val stageSize = 268f * density
    private val halfStage = stageSize * 0.5f

    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1.2f, 1.25f * density)
    }
    private val platterShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(145, 0, 0, 0)
    }
    private val platterPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val platterBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1f, 1f * density)
        color = Color.argb(28, 255, 255, 255)
    }
    private val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1f, 0.9f * density)
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = max(1.5f, 1.8f * density)
        color = Color.argb(64, 223, 217, 250)
    }
    private val outerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 5.8f * density
    }
    private val goldArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3.5f * density
    }
    private val coreShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 0, 0, 0)
    }
    private val coreBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val coreBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1f, 1.1f * density)
        color = Color.argb(36, 255, 255, 255)
    }
    private val whiteBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val goldBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val charPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 38f * density
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val horizonTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(26, 255, 255, 255)
    }
    private val horizonBeamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val outerArcRect = RectF()
    private val goldArcRect = RectF()
    private val barRect = RectF()
    private val horizonTrackRect = RectF()
    private val horizonBeamRect = RectF()

    private val sheenMatrix = Matrix()
    private val beamMatrix = Matrix()
    private var sheenShader: SweepGradient? = null
    private var beamShader: LinearGradient? = null

    private var cx = 0f
    private var cy = 0f

    private val letters = arrayOf("S", "O", "N", "A")
    private val eqBaseHeightsDp = floatArrayOf(28f, 48f, 68f, 54f, 72f, 44f, 26f)
    private val eqIsGold = booleanArrayOf(false, false, false, true, false, true, false)
    private val eqSpeeds = floatArrayOf(4.1f, 5.0f, 4.5f, 5.4f, 4.7f, 5.2f, 3.9f)
    private val eqPhases = floatArrayOf(0.0f, 0.9f, 1.8f, 2.7f, 1.3f, 2.2f, 3.1f)
    private val waveColors = intArrayOf(
        Color.rgb(223, 217, 250),
        Color.rgb(253, 230, 138),
        Color.rgb(165, 180, 252)
    )

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (lastFrameNs == 0L) {
                lastFrameNs = frameTimeNanos
            } else {
                val rawDtMs = (frameTimeNanos - lastFrameNs) / 1_000_000f
                lastFrameNs = frameTimeNanos
                // Clamp delta to 32ms so a cold WebView load hitch never jumps the choreography
                elapsedMs += rawDtMs.coerceIn(0f, 32f)
            }
            invalidate()
            if (running) {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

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
            elapsedMs = 1400f
            invalidate()
            return
        }
        running = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stopAnimation() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    fun dismissSmoothly(onEnd: () -> Unit) {
        if (exiting) return
        exiting = true
        isClickable = false
        val dur = if (ValueAnimator.areAnimatorsEnabled()) 420L else 180L
        animate()
            .alpha(0f)
            .scaleX(1.055f)
            .scaleY(1.055f)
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
        cy = h * 0.5f - 36f * density

        val auraRadius = min(w, h) * 0.58f
        auraPaint.shader = RadialGradient(
            cx,
            cy,
            max(1f, auraRadius),
            intArrayOf(
                Color.argb(44, 223, 217, 250),
                Color.argb(26, 99, 102, 241),
                Color.argb(14, 229, 169, 60),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.36f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )

        val platterRadius = 106f * density
        platterPaint.shader = RadialGradient(
            cx,
            cy,
            platterRadius,
            intArrayOf(
                Color.parseColor("#131520"),
                Color.parseColor("#171926"),
                Color.parseColor("#0B0C12"),
                Color.parseColor("#07080C")
            ),
            floatArrayOf(0f, 0.45f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )

        sheenShader = SweepGradient(
            cx,
            cy,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(28, 223, 217, 250),
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                Color.argb(22, 253, 230, 138),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.10f, 0.22f, 0.50f, 0.60f, 0.74f)
        ).also { sheenPaint.shader = it }

        val outerR = 124f * density
        outerArcRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
        outerArcPaint.shader = LinearGradient(
            outerArcRect.left,
            outerArcRect.top,
            outerArcRect.right,
            outerArcRect.bottom,
            intArrayOf(
                Color.WHITE,
                Color.parseColor("#DFD9FA"),
                Color.parseColor("#6B6D82")
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )

        val goldR = 96f * density
        goldArcRect.set(cx - goldR, cy - goldR, cx + goldR, cy + goldR)
        goldArcPaint.shader = LinearGradient(
            goldArcRect.left,
            goldArcRect.bottom,
            goldArcRect.right,
            goldArcRect.top,
            Color.parseColor("#E5A93C"),
            Color.parseColor("#FDE68A"),
            Shader.TileMode.CLAMP
        )

        val coreR = 59f * density
        coreBgPaint.shader = RadialGradient(
            cx - coreR * 0.22f,
            cy - coreR * 0.28f,
            coreR * 1.35f,
            Color.parseColor("#1E2030"),
            Color.parseColor("#0B0C13"),
            Shader.TileMode.CLAMP
        )

        val maxBarHalf = 42f * density
        whiteBarPaint.shader = LinearGradient(
            0f,
            cy - maxBarHalf,
            0f,
            cy + maxBarHalf,
            Color.WHITE,
            Color.parseColor("#DFD9FA"),
            Shader.TileMode.CLAMP
        )
        goldBarPaint.shader = LinearGradient(
            0f,
            cy - maxBarHalf,
            0f,
            cy + maxBarHalf,
            Color.parseColor("#FDE68A"),
            Color.parseColor("#E5A93C"),
            Shader.TileMode.CLAMP
        )

        val beamHalfW = 48f * density
        beamShader = LinearGradient(
            -beamHalfW,
            0f,
            beamHalfW,
            0f,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(215, 223, 217, 250),
                Color.parseColor("#FDE68A"),
                Color.argb(215, 223, 217, 250),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.30f, 0.5f, 0.70f, 1f),
            Shader.TileMode.CLAMP
        ).also { horizonBeamPaint.shader = it }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bgColor)
        if (width <= 0 || height <= 0) return

        val sec = elapsedMs * 0.001f

        // 1. Living breathing ambient soundstage aura
        val auraScale = 0.94f + 0.14f * (0.5f + 0.5f * sin(sec * 2.1f))
        canvas.save()
        canvas.scale(auraScale, auraScale, cx, cy)
        canvas.drawCircle(cx, cy, min(width, height) * 0.58f, auraPaint)
        canvas.restore()

        // 2. Three continuous expanding full-stage soundwave rings
        val waveBaseR = 122f * density
        for (i in 0 until 3) {
            val offsetMs = i * 680f
            if (elapsedMs >= offsetMs) {
                val cycle = ((elapsedMs - offsetMs) % 2040f) / 2040f
                val eased = 1f - (1f - cycle).pow(3)
                val rad = waveBaseR * (0.74f + 0.90f * eased)
                val env = if (cycle < 0.24f) (cycle / 0.24f) else (1f - (cycle - 0.24f) / 0.76f)
                val alpha = (68f * env).toInt().coerceIn(0, 68)
                if (alpha > 1) {
                    val col = waveColors[i]
                    wavePaint.color = Color.argb(alpha, Color.red(col), Color.green(col), Color.blue(col))
                    canvas.drawCircle(cx, cy, rad, wavePaint)
                }
            }
        }

        // 3. Stage assembly entrance scale & alpha
        val stageP = easeOutCubic(progress(elapsedMs, 0f, 540f))
        val stageScale = 0.78f + 0.22f * stageP
        val stageAlpha = (255f * stageP).toInt().coerceIn(0, 255)

        canvas.save()
        canvas.scale(stageScale, stageScale, cx, cy)

        // 4. Illuminated vinyl platter + rotating anisotropic light sheen + micro-grooves
        val platterR = 106f * density
        platterShadowPaint.alpha = (140f * stageP).toInt().coerceIn(0, 140)
        canvas.drawCircle(cx, cy + 10f * density, platterR, platterShadowPaint)

        platterPaint.alpha = stageAlpha
        canvas.drawCircle(cx, cy, platterR, platterPaint)

        sheenShader?.let {
            sheenMatrix.reset()
            sheenMatrix.postRotate((sec * 56f) % 360f, cx, cy)
            it.setLocalMatrix(sheenMatrix)
            sheenPaint.alpha = stageAlpha
            canvas.drawCircle(cx, cy, platterR, sheenPaint)
        }

        platterBorderPaint.alpha = (28f * stageP).toInt().coerceIn(0, 28)
        canvas.drawCircle(cx, cy, platterR, platterBorderPaint)

        groovePaint.color = Color.argb((18f * stageP).toInt(), 255, 255, 255)
        canvas.drawCircle(cx, cy, 92f * density, groovePaint)
        groovePaint.color = Color.argb((22f * stageP).toInt(), 255, 255, 255)
        canvas.drawCircle(cx, cy, 78f * density, groovePaint)
        groovePaint.color = Color.argb((26f * stageP).toInt(), 223, 217, 250)
        canvas.drawCircle(cx, cy, 66f * density, groovePaint)

        // 5. Rotating 24-tick studio strobe crown
        val tickR = 112f * density
        val tickSpinDeg = sec * 20f
        tickPaint.alpha = (64f * stageP).toInt().coerceIn(0, 64)
        for (i in 0 until 24) {
            val angRad = ((i * 15f + tickSpinDeg) * PI / 180.0).toFloat()
            val cosA = cos(angRad)
            val sinA = sin(angRad)
            canvas.drawLine(
                cx + cosA * (tickR - 1.5f * density),
                cy + sinA * (tickR - 1.5f * density),
                cx + cosA * (tickR + 1.5f * density),
                cy + sinA * (tickR + 1.5f * density),
                tickPaint
            )
        }

        // 6. Outer titanium-lavender precision acoustic arc (continuous clockwise glide)
        val outerIn = easeOutCubic(progress(elapsedMs, 0f, 880f))
        outerArcPaint.alpha = stageAlpha
        val outerSpin = if (elapsedMs > 880f) ((elapsedMs - 880f) * 0.032f) else 0f
        val outerStart = -205f + 163f * outerIn + outerSpin
        val outerSweep = 70f + 182f * outerIn
        canvas.drawArc(outerArcRect, outerStart, outerSweep, false, outerArcPaint)

        // 7. Counter-rotating warm analog gold harmonic arc
        val goldIn = easeOutCubic(progress(elapsedMs, 40f, 960f))
        goldArcPaint.alpha = (245f * goldIn).toInt().coerceIn(0, 245)
        val goldSpin = if (elapsedMs > 960f) -((elapsedMs - 960f) * 0.042f) else 0f
        val goldStart = 260f - 142f * goldIn + goldSpin
        val goldSweep = 32f + 92f * goldIn
        canvas.drawArc(goldArcRect, goldStart, goldSweep, false, goldArcPaint)

        // 8. Center studio core medallion + 7 live polyrhythmic harmonic equalizer pillars
        val coreR = 59f * density
        coreShadowPaint.alpha = (145f * stageP).toInt().coerceIn(0, 145)
        canvas.drawCircle(cx, cy + 6f * density, coreR, coreShadowPaint)
        coreBgPaint.alpha = stageAlpha
        canvas.drawCircle(cx, cy, coreR, coreBgPaint)
        coreBorderPaint.alpha = (36f * stageP).toInt().coerceIn(0, 36)
        canvas.drawCircle(cx, cy, coreR, coreBorderPaint)

        val barWidth = 7f * density
        val barHalfW = barWidth * 0.5f
        val barStep = 13f * density
        whiteBarPaint.alpha = stageAlpha
        goldBarPaint.alpha = stageAlpha

        for (i in 0 until 7) {
            val bx = cx + (i - 3) * barStep
            val barIn = easeOutCubic(progress(elapsedMs, 40f + i * 35f, 440f))
            val wave = 0.72f + 0.42f * sin(sec * eqSpeeds[i] + eqPhases[i])
            val scaleY = (0.14f + (wave - 0.14f) * barIn).coerceIn(0.14f, 1.24f)
            val halfH = max(barHalfW, (eqBaseHeightsDp[i] * density * 0.5f) * scaleY)
            barRect.set(bx - barHalfW, cy - halfH, bx + barHalfW, cy + halfH)
            canvas.drawRoundRect(barRect, barHalfW, barHalfW, if (eqIsGold[i]) goldBarPaint else whiteBarPaint)
        }

        canvas.restore()

        // 9. Monumental staggered S O N A wordmark
        val fm = charPaint.fontMetrics
        val wordTop = cy + halfStage + 26f * density
        val baseLine = wordTop - fm.ascent
        val charStep = 36f * density

        for (i in 0 until 4) {
            val cp = easeOutCubic(progress(elapsedMs, 120f + i * 60f, 540f))
            if (cp > 0.01f) {
                val charX = cx + (i - 1.5f) * charStep
                val yOff = (1f - cp) * 18f * density
                val sc = 0.90f + 0.10f * cp
                charPaint.alpha = (250f * cp).toInt().coerceIn(0, 250)
                canvas.save()
                canvas.scale(sc, sc, charX, baseLine + yOff)
                canvas.drawText(letters[i], charX, baseLine + yOff, charPaint)
                canvas.restore()
            }
        }

        // 10. Sweeping 184dp acoustic laser horizon with continuous gliding golden-ice beam
        val horP = easeOutCubic(progress(elapsedMs, 240f, 620f))
        if (horP > 0.01f) {
            val trackHalfW = 92f * density * horP
            val horTop = baseLine + fm.descent + 16f * density
            val horH = max(2f, 2f * density)
            horizonTrackPaint.alpha = (28f * horP).toInt().coerceIn(0, 28)
            horizonTrackRect.set(cx - trackHalfW, horTop, cx + trackHalfW, horTop + horH)
            canvas.drawRoundRect(horizonTrackRect, horH, horH, horizonTrackPaint)

            beamShader?.let { shader ->
                val beamShift = sin(sec * 2.7f) * 54f * density * horP
                val beamCenter = cx + beamShift
                val beamHalfW = 48f * density * horP
                beamMatrix.reset()
                beamMatrix.setScale(max(0.05f, horP), 1f)
                beamMatrix.postTranslate(beamCenter, 0f)
                shader.setLocalMatrix(beamMatrix)
                horizonBeamPaint.alpha = (240f * horP).toInt().coerceIn(0, 240)
                val left = max(horizonTrackRect.left, beamCenter - beamHalfW)
                val right = min(horizonTrackRect.right, beamCenter + beamHalfW)
                if (right > left) {
                    horizonBeamRect.set(left, horTop, right, horTop + horH)
                    canvas.drawRoundRect(horizonBeamRect, horH, horH, horizonBeamPaint)
                }
            }
        }

        if (!firstFrameNotified) {
            firstFrameNotified = true
            val cb = onFirstFrameDrawn
            onFirstFrameDrawn = null
            cb?.let { post(it) }
        }
    }

    private fun progress(nowMs: Float, startMs: Float, durationMs: Float): Float {
        if (durationMs <= 0f) return 1f
        return ((nowMs - startMs) / durationMs).coerceIn(0f, 1f)
    }

    private fun easeOutCubic(t: Float): Float {
        val inv = 1f - t.coerceIn(0f, 1f)
        return 1f - inv.pow(3)
    }
}
