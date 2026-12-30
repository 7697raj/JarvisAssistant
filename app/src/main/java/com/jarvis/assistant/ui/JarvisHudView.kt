package com.jarvis.assistant.ui

import android.animation.ArgbEvaluator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.jarvis.assistant.data.HudState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen Iron Man inspired JARVIS HUD rendered with pure Canvas.
 * Smoothly runs on hardware acceleration using layered alpha glow strokes
 * and radial gradients instead of expensive software blur masks.
 */
class JarvisHudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onCoreClickListener: (() -> Unit)? = null

    private var hudState: HudState = HudState.IDLE
    private var currentAccentColor: Int = COLOR_IDLE
    private var targetAccentColor: Int = COLOR_IDLE
    private var stateTransitionStartMs: Long = 0L
    private var fromAccentColor: Int = COLOR_IDLE

    private var audioLevel: Float = 0f // 0..1 smoothed
    private var targetAudioLevel: Float = 0f

    private var rippleProgress: Float = 1f // 0..1
    private var lastFrameMs: Long = SystemClock.uptimeMillis()

    // Rotation angles (degrees)
    private var angleOuter = 0f
    private var angleMid = 0f
    private var angleInner = 0f
    private var angleRadar = 0f
    private var pulsePhase = 0f

    // Geometry cache
    private var cx = 0f
    private var cy = 0f
    private var baseRadius = 0f
    private val rect = RectF()
    private val trianglePath = Path()
    private val argbEvaluator = ArgbEvaluator()

    // Reusable paints
    private val bgGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val coreGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = Color.argb(26, 0, 229, 255)
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        letterSpacing = 0.22f
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        letterSpacing = 0.14f
    }

    private var cachedWidth = 0
    private var cachedHeight = 0
    private var lastGradientColor = -1

    fun setState(state: HudState) {
        if (state == hudState) return
        hudState = state
        fromAccentColor = currentAccentColor
        targetAccentColor = colorForState(state)
        stateTransitionStartMs = SystemClock.uptimeMillis()
        if (state != HudState.LISTENING && state != HudState.SPEAKING) {
            targetAudioLevel = 0f
        }
        postInvalidateOnAnimation()
    }

    fun getState(): HudState = hudState

    /**
     * Accepts normalized microphone RMS level in [0f, 1f].
     */
    fun setAudioLevel(level: Float) {
        targetAudioLevel = level.coerceIn(0f, 1f)
    }

    fun triggerRipple() {
        rippleProgress = 0f
        postInvalidateOnAnimation()
    }

    private fun colorForState(state: HudState): Int = when (state) {
        HudState.IDLE -> COLOR_IDLE
        HudState.LISTENING -> COLOR_LISTENING
        HudState.THINKING -> COLOR_THINKING
        HudState.SPEAKING -> COLOR_SPEAKING
        HudState.ERROR -> COLOR_ERROR
    }

    private fun labelForState(state: HudState): String = when (state) {
        HudState.IDLE -> "ONLINE"
        HudState.LISTENING -> "LISTENING"
        HudState.THINKING -> "PROCESSING"
        HudState.SPEAKING -> "SPEAKING"
        HudState.ERROR -> "ALERT"
    }

    private fun hintForState(state: HudState): String = when (state) {
        HudState.IDLE -> "TAP CORE"
        HudState.LISTENING -> "SPEAK NOW"
        HudState.THINKING -> "GEMINI 2.5"
        HudState.SPEAKING -> "TAP TO STOP"
        HudState.ERROR -> "RETRY"
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedWidth = w
        cachedHeight = h
        cx = w / 2f
        // Shift reactor slightly above true center to balance the bottom subtitle panel
        cy = h * 0.43f
        baseRadius = min(w, h) * 0.36f
        lastGradientColor = -1
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameMs).coerceIn(1L, 64L)) / 1000f
        lastFrameMs = now

        // Smooth color interpolation across states
        val colorElapsed = ((now - stateTransitionStartMs) / 360f).coerceIn(0f, 1f)
        currentAccentColor = argbEvaluator.evaluate(colorElapsed, fromAccentColor, targetAccentColor) as Int

        // Smooth audio level
        val lerpRate = if (targetAudioLevel > audioLevel) 14f else 6f
        audioLevel += (targetAudioLevel - audioLevel) * (dt * lerpRate).coerceIn(0f, 1f)

        // Speed multipliers by state
        val speedMul = when (hudState) {
            HudState.IDLE -> 1.0f
            HudState.LISTENING -> 1.8f
            HudState.THINKING -> 3.4f
            HudState.SPEAKING -> 1.6f
            HudState.ERROR -> 0.8f
        }

        angleOuter = (angleOuter + dt * 16f * speedMul) % 360f
        angleMid = (angleMid - dt * 28f * speedMul) % 360f
        angleInner = (angleInner + dt * 42f * speedMul) % 360f
        angleRadar = (angleRadar + dt * 55f * speedMul) % 360f
        pulsePhase = (pulsePhase + dt * (2.4f + if (hudState == HudState.THINKING) 2.5f else 0f)) % (2f * PI.toFloat())

        if (rippleProgress < 1f) {
            rippleProgress = (rippleProgress + dt * 1.9f).coerceAtMost(1f)
        }

        // Background base
        canvas.drawColor(COLOR_BG)

        drawAmbientGlow(canvas)
        drawTacticalGrid(canvas)
        drawCornerBrackets(canvas)

        val pulse = 0.5f + 0.5f * sin(pulsePhase)
        val reactiveBoost = when (hudState) {
            HudState.LISTENING -> audioLevel * baseRadius * 0.14f
            HudState.SPEAKING -> (0.35f + 0.65f * pulse) * baseRadius * 0.08f
            else -> 0f
        }

        drawOuterTicks(canvas, baseRadius * 1.06f)
        drawGlowingSegmentedRing(
            canvas = canvas,
            radius = baseRadius * 0.96f,
            startAngle = angleOuter,
            sweepLengths = floatArrayOf(74f, 48f, 92f, 54f),
            gap = 23f,
            strokeDp = 3.2f,
            color = currentAccentColor,
            alphaScale = 0.85f
        )
        drawRadarSweep(canvas, baseRadius * 0.90f)
        drawDashedOrbit(canvas, baseRadius * 0.84f, angleMid)
        drawGlowingSegmentedRing(
            canvas = canvas,
            radius = baseRadius * 0.76f,
            startAngle = angleMid * 1.25f,
            sweepLengths = floatArrayOf(110f, 65f, 80f),
            gap = 35f,
            strokeDp = 5.0f,
            color = currentAccentColor,
            alphaScale = 0.95f
        )
        drawAudioWaveformRing(canvas, baseRadius * 0.66f + reactiveBoost * 0.35f, pulse)
        drawGlowingSegmentedRing(
            canvas = canvas,
            radius = baseRadius * 0.57f,
            startAngle = angleInner,
            sweepLengths = floatArrayOf(50f, 50f, 50f, 50f),
            gap = 40f,
            strokeDp = 2.6f,
            color = COLOR_IDLE_ICE,
            alphaScale = 0.65f
        )

        drawTapRipple(canvas)
        drawArcReactorCore(canvas, baseRadius * 0.44f, pulse, reactiveBoost)
        drawCoreText(canvas, baseRadius * 0.44f)

        postInvalidateOnAnimation()
    }

    private fun drawAmbientGlow(canvas: Canvas) {
        if (lastGradientColor != currentAccentColor && cachedWidth > 0 && cachedHeight > 0) {
            lastGradientColor = currentAccentColor
            val r = Color.red(currentAccentColor)
            val g = Color.green(currentAccentColor)
            val b = Color.blue(currentAccentColor)
            bgGlowPaint.shader = RadialGradient(
                cx, cy, baseRadius * 2.1f,
                intArrayOf(
                    Color.argb(48, r, g, b),
                    Color.argb(18, r, g, b),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx, cy, baseRadius * 2.1f, bgGlowPaint)
    }

    private fun drawTacticalGrid(canvas: Canvas) {
        val spacing = dp(38f)
        val w = width.toFloat()
        val h = height.toFloat()

        gridPaint.color = Color.argb(14, 0, 229, 255)
        gridPaint.strokeWidth = 1f

        var x = cx % spacing
        while (x < w) {
            canvas.drawLine(x, 0f, x, h, gridPaint)
            x += spacing
        }
        var y = cy % spacing
        while (y < h) {
            canvas.drawLine(0f, y, w, y, gridPaint)
            y += spacing
        }

        // Crosshair axis through reactor center
        gridPaint.color = withAlpha(currentAccentColor, 34)
        gridPaint.strokeWidth = dp(1f)
        canvas.drawLine(0f, cy, cx - baseRadius * 1.12f, cy, gridPaint)
        canvas.drawLine(cx + baseRadius * 1.12f, cy, w, cy, gridPaint)
        canvas.drawLine(cx, 0f, cx, cy - baseRadius * 1.12f, gridPaint)
        canvas.drawLine(cx, cy + baseRadius * 1.12f, cx, h, gridPaint)
    }

    private fun drawCornerBrackets(canvas: Canvas) {
        val pad = dp(14f)
        val len = dp(24f)
        val w = width.toFloat()
        val h = height.toFloat()

        arcPaint.color = withAlpha(currentAccentColor, 95)
        arcPaint.strokeWidth = dp(1.5f)

        // Bottom-left / top-left / top-right / bottom-right delicate HUD framing
        val topY = pad + dp(62f)
        val botY = h - pad - dp(196f)
        if (botY <= topY + len * 2) return

        // Top-left bracket
        canvas.drawLine(pad, topY, pad + len, topY, arcPaint)
        canvas.drawLine(pad, topY, pad, topY + len, arcPaint)
        // Top-right bracket
        canvas.drawLine(w - pad - len, topY, w - pad, topY, arcPaint)
        canvas.drawLine(w - pad, topY, w - pad, topY + len, arcPaint)
        // Bottom-left bracket
        canvas.drawLine(pad, botY - len, pad, botY, arcPaint)
        canvas.drawLine(pad, botY, pad + len, botY, arcPaint)
        // Bottom-right bracket
        canvas.drawLine(w - pad, botY - len, w - pad, botY, arcPaint)
        canvas.drawLine(w - pad - len, botY, w - pad, botY, arcPaint)
    }

    private fun drawOuterTicks(canvas: Canvas, radius: Float) {
        val tickCount = 72
        for (i in 0 until tickCount) {
            val deg = i * (360f / tickCount)
            val rad = Math.toRadians((deg + angleOuter * 0.25f).toDouble())
            val isMajor = i % 6 == 0
            val len = if (isMajor) dp(10f) else dp(4.5f)
            tickPaint.strokeWidth = if (isMajor) dp(1.8f) else dp(1.0f)
            tickPaint.color = withAlpha(currentAccentColor, if (isMajor) 170 else 68)

            val x1 = cx + cos(rad).toFloat() * radius
            val y1 = cy + sin(rad).toFloat() * radius
            val x2 = cx + cos(rad).toFloat() * (radius + len)
            val y2 = cy + sin(rad).toFloat() * (radius + len)
            canvas.drawLine(x1, y1, x2, y2, tickPaint)
        }
    }

    private fun drawGlowingSegmentedRing(
        canvas: Canvas,
        radius: Float,
        startAngle: Float,
        sweepLengths: FloatArray,
        gap: Float,
        strokeDp: Float,
        color: Int,
        alphaScale: Float
    ) {
        rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        val baseStroke = dp(strokeDp)
        var cursor = startAngle

        for (sweep in sweepLengths) {
            // Outer soft halo pass
            arcPaint.strokeWidth = baseStroke * 3.2f
            arcPaint.color = withAlpha(color, (26 * alphaScale).toInt())
            canvas.drawArc(rect, cursor, sweep, false, arcPaint)

            // Mid halo pass
            arcPaint.strokeWidth = baseStroke * 1.8f
            arcPaint.color = withAlpha(color, (68 * alphaScale).toInt())
            canvas.drawArc(rect, cursor, sweep, false, arcPaint)

            // Crisp core pass
            arcPaint.strokeWidth = baseStroke
            arcPaint.color = withAlpha(color, (235 * alphaScale).toInt())
            canvas.drawArc(rect, cursor, sweep, false, arcPaint)

            cursor += sweep + gap
        }
    }

    private fun drawRadarSweep(canvas: Canvas, radius: Float) {
        rect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        arcPaint.strokeWidth = dp(2.0f)
        val steps = 16
        val slice = 3.2f
        for (i in 0 until steps) {
            val alpha = ((i + 1) / steps.toFloat() * 140).toInt()
            arcPaint.color = withAlpha(currentAccentColor, alpha)
            canvas.drawArc(rect, angleRadar + i * slice, slice + 0.5f, false, arcPaint)
        }
    }

    private fun drawDashedOrbit(canvas: Canvas, radius: Float, rotationDeg: Float) {
        canvas.save()
        canvas.rotate(rotationDeg, cx, cy)
        dashedPaint.strokeWidth = dp(1.3f)
        dashedPaint.color = withAlpha(currentAccentColor, 115)
        canvas.drawCircle(cx, cy, radius, dashedPaint)
        canvas.restore()
    }

    private fun drawAudioWaveformRing(canvas: Canvas, radius: Float, pulse: Float) {
        val bars = 48
        val activeIntensity = when (hudState) {
            HudState.LISTENING -> 0.25f + audioLevel * 1.15f
            HudState.SPEAKING -> 0.35f + 0.45f * pulse
            HudState.THINKING -> 0.28f + 0.32f * pulse
            HudState.ERROR -> 0.22f
            HudState.IDLE -> 0.08f + 0.05f * pulse
        }

        tickPaint.strokeWidth = dp(2.2f)
        for (i in 0 until bars) {
            val angleDeg = i * (360f / bars)
            val rad = Math.toRadians(angleDeg.toDouble())
            val wave = (0.5f + 0.5f * sin(pulsePhase * 2.1f + i * 0.65f))
            val len = dp(3f) + dp(18f) * activeIntensity * wave
            val alpha = (90 + (wave * 150 * activeIntensity.coerceAtMost(1f))).toInt().coerceIn(70, 240)
            tickPaint.color = withAlpha(currentAccentColor, alpha)

            val x1 = cx + cos(rad).toFloat() * radius
            val y1 = cy + sin(rad).toFloat() * radius
            val x2 = cx + cos(rad).toFloat() * (radius + len)
            val y2 = cy + sin(rad).toFloat() * (radius + len)
            canvas.drawLine(x1, y1, x2, y2, tickPaint)
        }
    }

    private fun drawTapRipple(canvas: Canvas) {
        if (rippleProgress >= 1f) return
        val r = baseRadius * (0.42f + rippleProgress * 0.85f)
        val alpha = ((1f - rippleProgress) * 190).toInt()
        arcPaint.strokeWidth = dp(2.5f * (1f - rippleProgress * 0.5f))
        arcPaint.color = withAlpha(currentAccentColor, alpha)
        canvas.drawCircle(cx, cy, r, arcPaint)
    }

    private fun drawArcReactorCore(canvas: Canvas, coreRadius: Float, pulse: Float, reactiveBoost: Float) {
        val dynamicRadius = coreRadius + reactiveBoost * 0.45f + dp(4f) * pulse

        // Glowing core backdrop gradient
        val cr = Color.red(currentAccentColor)
        val cg = Color.green(currentAccentColor)
        val cb = Color.blue(currentAccentColor)
        coreGlowPaint.shader = RadialGradient(
            cx, cy, dynamicRadius * 1.45f,
            intArrayOf(
                Color.argb((125 + 65 * pulse).toInt().coerceAtMost(220), cr, cg, cb),
                Color.argb(46, cr, cg, cb),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, dynamicRadius * 1.45f, coreGlowPaint)

        // Inner dark metallic disk
        fillPaint.color = Color.argb(232, 4, 15, 26)
        canvas.drawCircle(cx, cy, coreRadius * 0.88f, fillPaint)

        // Reactor ring border with glow
        arcPaint.strokeWidth = dp(7f)
        arcPaint.color = withAlpha(currentAccentColor, (60 + 35 * pulse).toInt())
        canvas.drawCircle(cx, cy, coreRadius * 0.90f, arcPaint)

        arcPaint.strokeWidth = dp(2.4f)
        arcPaint.color = withAlpha(currentAccentColor, 240)
        canvas.drawCircle(cx, cy, coreRadius * 0.90f, arcPaint)

        // Subtle rotating Mark-VI style triangular reticle inside the core
        val triR = coreRadius * 0.72f
        val triAngleOffset = if (hudState == HudState.THINKING) angleInner * 0.7f else 90f
        trianglePath.reset()
        for (k in 0..2) {
            val a = Math.toRadians((triAngleOffset + k * 120f).toDouble())
            val tx = cx + cos(a).toFloat() * triR
            val ty = cy + sin(a).toFloat() * triR
            if (k == 0) trianglePath.moveTo(tx, ty) else trianglePath.lineTo(tx, ty)
        }
        trianglePath.close()
        arcPaint.strokeWidth = dp(1.5f)
        arcPaint.color = withAlpha(currentAccentColor, (80 + 40 * pulse).toInt())
        canvas.drawPath(trianglePath, arcPaint)

        // Tiny bright center pupil dot below label
        val pupilY = cy - coreRadius * 0.36f
        fillPaint.color = withAlpha(Color.WHITE, (180 + 70 * pulse).toInt())
        canvas.drawCircle(cx, pupilY, dp(2.6f), fillPaint)
    }

    private fun drawCoreText(canvas: Canvas, coreRadius: Float) {
        val label = labelForState(hudState)
        textPaint.color = Color.argb(245, 232, 252, 255)
        textPaint.textSize = (coreRadius * 0.25f).coerceIn(dp(11f), dp(18f))
        canvas.drawText(label, cx, cy + dp(4f), textPaint)

        subTextPaint.color = withAlpha(currentAccentColor, 220)
        subTextPaint.textSize = (coreRadius * 0.14f).coerceIn(dp(8.5f), dp(11.5f))
        canvas.drawText(hintForState(hudState), cx, cy + coreRadius * 0.34f, subTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val dist = hypot(event.x - cx, event.y - cy)
            if (dist <= baseRadius * 0.78f) {
                triggerRipple()
                performClick()
                onCoreClickListener?.invoke()
                return true
            }
        } else if (event.action == MotionEvent.ACTION_DOWN) {
            val dist = hypot(event.x - cx, event.y - cy)
            if (dist <= baseRadius * 0.78f) {
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(
            alpha.coerceIn(0, 255),
            Color.red(color),
            Color.green(color),
            Color.blue(color)
        )
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    companion object {
        private val COLOR_BG = Color.parseColor("#030B14")
        private val COLOR_IDLE = Color.parseColor("#00E5FF")
        private val COLOR_IDLE_ICE = Color.parseColor("#80D8FF")
        private val COLOR_LISTENING = Color.parseColor("#00FF9C")
        private val COLOR_THINKING = Color.parseColor("#FFB300")
        private val COLOR_SPEAKING = Color.parseColor("#40C4FF")
        private val COLOR_ERROR = Color.parseColor("#FF5252")
    }
}
