package inc.`fun`.joyride.skydive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.content.ContextCompat
import inc.`fun`.joyride.R
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Hardware-accelerated floating cursor with continuous velocity-preserving 2D spring glide,
 * responsive motion banking, and crisp tap pulses.
 */
internal class SkydivePointer(context: Context) : FrameLayout(context) {
    private val d = resources.displayMetrics.density
    private val pulseEase = PathInterpolator(.16f, 1f, .3f, 1f)
    private val ink = 0xff161522.toInt()
    private val cursorSizePx = (44 * d).roundToInt().coerceAtLeast(1)
    private val shadowPadPx = (4 * d).roundToInt().coerceAtLeast(2)

    private var destination: PointF? = null
    private var available = false
    private var greeting: SkydiveAnnouncement? = null
    private var greetingPending = false
    private var connecting = false

    private val cursor = ImageView(context).apply {
        setImageDrawable(buildShadowedCursorDrawable(context))
        alpha = 0f
    }

    private val idle = CursorIdle()
    private val choreographer = Choreographer.getInstance()
    private var animRunning = false
    private var lastStepNs = 0L

    // Continuous 2D critically-damped spring state (never snaps or kills momentum mid-flight).
    private var posInitialized = false
    private var curX = 0f
    private var curY = 0f
    private var velX = 0f
    private var velY = 0f
    private var targetX = 0f
    private var targetY = 0f

    private var curFlipX = 1f
    private var curFlipY = 1f
    private var targetFlipX = 1f
    private var targetFlipY = 1f

    private var pressScale = 1f
    private var pressVel = 0f
    private var motionAngularSpeed = 18f

    private val pulse = object : View(context) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        override fun onDraw(canvas: Canvas) {
            pen.color = ink
            pen.strokeWidth = 5 * d
            canvas.drawCircle(width / 2f, height / 2f, 27 * d, pen)
            pen.color = Color.WHITE
            pen.strokeWidth = 3 * d
            canvas.drawCircle(width / 2f, height / 2f, 27 * d, pen)
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!animRunning || !isAttachedToWindow) {
                animRunning = false
                return
            }
            val dt = if (lastStepNs == 0L) 1f / 60f
            else ((frameTimeNanos - lastStepNs) / 1_000_000_000f).coerceIn(1f / 240f, 0.032f)
            lastStepNs = frameTimeNanos
            stepPhysics(dt)
            choreographer.postFrameCallback(this)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        clipChildren = false
        layoutDirection = LAYOUT_DIRECTION_LTR
        addView(pulse, (62 * d).toInt(), (62 * d).toInt())
        val totalSize = cursorSizePx + shadowPadPx * 2
        addView(cursor, totalSize, totalSize)
        cursor.pivotX = shadowPadPx + 4 * d
        cursor.pivotY = shadowPadPx + 4 * d
        targetChanged(false)
    }

    private fun buildShadowedCursorDrawable(context: Context): BitmapDrawable {
        val total = cursorSizePx + shadowPadPx * 2
        val bmp = Bitmap.createBitmap(total, total, Bitmap.Config.ARGB_8888)
        val raw = Bitmap.createBitmap(cursorSizePx, cursorSizePx, Bitmap.Config.ARGB_8888)
        val rawCanvas = Canvas(raw)
        ContextCompat.getDrawable(context, R.drawable.cursor)?.apply {
            setBounds(0, 0, cursorSizePx, cursorSizePx)
            draw(rawCanvas)
        }
        val outCanvas = Canvas(bmp)
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            setShadowLayer(2.5f * d, 0f, 1.2f * d, 0xbd10142c.toInt())
        }
        outCanvas.drawBitmap(raw, shadowPadPx.toFloat(), shadowPadPx.toFloat(), shadowPaint)
        raw.recycle()
        return BitmapDrawable(resources, bmp)
    }

    private fun stepPhysics(dt: Float) {
        if (!posInitialized) return

        // Analytical critically damped spring step (omega = motionAngularSpeed).
        val w = motionAngularSpeed
        val decay = exp(-w * dt)

        val dx = curX - targetX
        val dy = curY - targetY
        val newDx = (dx + (velX + w * dx) * dt) * decay
        val newDy = (dy + (velY + w * dy) * dt) * decay
        velX = (velX - w * (velX + w * dx) * dt) * decay
        velY = (velY - w * (velY + w * dy) * dt) * decay
        curX = if (abs(newDx) < 0.08f && abs(velX) < 1f) {
            velX = 0f
            targetX
        } else {
            targetX + newDx
        }
        curY = if (abs(newDy) < 0.08f && abs(velY) < 1f) {
            velY = 0f
            targetY
        } else {
            targetY + newDy
        }

        // Smooth edge-flip scale spring.
        val flipW = 24f
        val flipDecay = exp(-flipW * dt)
        curFlipX = targetFlipX + (curFlipX - targetFlipX) * flipDecay
        curFlipY = targetFlipY + (curFlipY - targetFlipY) * flipDecay

        // Underdamped tap press rebound.
        val pressStiffness = 380f
        val pressDamp = 22f
        val pressAcc = -pressStiffness * (pressScale - 1f) - pressDamp * pressVel
        pressVel += pressAcc * dt
        pressScale += pressVel * dt
        if (abs(pressScale - 1f) < 0.002f && abs(pressVel) < 0.01f) {
            pressScale = 1f
            pressVel = 0f
        }

        val bankTilt = (velX / (140f * d)).coerceIn(-11f, 11f)
        val idleTilt = if (ValueAnimator.areAnimatorsEnabled()) {
            idle.angle(SystemClock.uptimeMillis())
        } else 0f

        cursor.translationX = curX - cursor.pivotX
        cursor.translationY = curY - cursor.pivotY
        cursor.scaleX = curFlipX * pressScale
        cursor.scaleY = curFlipY * pressScale
        cursor.rotation = idleTilt + bankTilt
    }

    private fun startLoop() {
        if (animRunning || !isAttachedToWindow) return
        animRunning = true
        lastStepNs = 0L
        choreographer.postFrameCallback(frameCallback)
    }

    private fun stopLoop() {
        animRunning = false
        lastStepNs = 0L
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun prepareBubble() {
        if (greeting != null) return
        greeting = SkydiveAnnouncement(context, GREETING_MS, besideCursor = true).apply {
            translationZ = -1f
            forceHasOverlappingRendering(false)
        }
        addView(greeting, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            rightMargin = (12 * d).roundToInt()
        })
    }

    fun connecting() {
        prepareBubble()
        connecting = true
        greetingPending = true
        showIfReady()
    }

    fun greet() {
        if (greeting != null && !connecting) return
        prepareBubble()
        connecting = false
        greetingPending = true
        if (!available) targetChanged(false) else showIfReady()
    }

    fun finishConnecting() {
        connecting = false
        dismissGreeting()
        if (!available) targetChanged(false)
    }

    fun dismissGreeting() {
        greetingPending = false
        greeting?.fadeOut()
    }

    fun targetChanged(available: Boolean) {
        this.available = available
        pulse.animate().cancel()
        pulse.alpha = 0f
        if (available || connecting) {
            showIfReady()
        } else {
            greeting?.dismiss()
            cursor.animate().cancel()
            cursor.alpha = 0f
            posInitialized = false
            velX = 0f
            velY = 0f
            stopIdle()
        }
    }

    private fun stopIdle() {
        stopLoop()
        cursor.rotation = 0f
        idle.reset()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (available || connecting) startLoop()
    }

    override fun onDetachedFromWindow() {
        stopIdle()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && oldh > 0) {
            cursor.animate().cancel()
            cursor.alpha = 0f
            posInitialized = false
            destination = null
            if (connecting) greetingPending = true else dismissGreeting()
        }
        showIfReady()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val bubble = greeting ?: return
        if (bubble.visibility == VISIBLE) {
            val top = (cursor.y + 17 * d - bubble.height / 2f).roundToInt()
            bubble.offsetTopAndBottom(top - bubble.top)
        }
    }

    private fun showIfReady() {
        if ((!available && !connecting) || width == 0 || height == 0) return
        if (cursor.alpha == 0f || !posInitialized) {
            val last = destination
            val startX = width * .38f - cursorSizePx / 2f + 4 * d
            val startY = height / 3f - 17 * d + 4 * d
            move(last?.x ?: startX, last?.y ?: startY, false, 0)
        }
        val bubble = greeting ?: return
        if (!isAttachedToWindow) return
        startLoop()
        if (!greetingPending) return
        if (isInLayout) {
            post { showIfReady() }
            return
        }
        val params = bubble.layoutParams as LayoutParams
        params.leftMargin = (curX + cursorSizePx).roundToInt()
        val text = if (connecting) R.string.connecting else R.string.voice_greeting
        greetingPending = !bubble.show(context.getString(text), persistent = connecting)
    }

    fun point(x: Float, y: Float, press: Boolean = false, travelMs: Long = 100) {
        if (!available) return
        dismissGreeting()
        move(x, y, press, travelMs)
    }

    private fun move(x: Float, y: Float, press: Boolean, travelMs: Long) {
        val moved = destination?.equals(x, y) != true
        if (moved) destination = PointF(x, y)
        if (width == 0 || height == 0) return

        val sx = if (x + 41 * d > width) -1f else 1f
        val sy = if (y + 41 * d > height) -1f else 1f
        targetFlipX = sx
        targetFlipY = sy

        if (!posInitialized || cursor.alpha == 0f || !ValueAnimator.areAnimatorsEnabled()) {
            posInitialized = true
            curX = x
            curY = y
            targetX = x
            targetY = y
            velX = 0f
            velY = 0f
            curFlipX = sx
            curFlipY = sy
            cursor.translationX = curX - cursor.pivotX
            cursor.translationY = curY - cursor.pivotY
            cursor.scaleX = curFlipX
            cursor.scaleY = curFlipY
            if (cursor.alpha == 0f) {
                cursor.animate().cancel()
                cursor.animate().alpha(1f).setDuration(140L).start()
            }
        } else {
            val dist = hypot(x - curX, y - curY)
            // Adapt spring tightness cleanly to travelMs & distance so short hops snap fast and long glides stay silky.
            val targetSec = (travelMs.coerceIn(70L, 260L) / 1000f)
            motionAngularSpeed = (3.8f / targetSec).coerceIn(14f, 34f)
            if (dist > 4f * d) {
                idle.move(SystemClock.uptimeMillis(), if (press) maxOf(travelMs, PRESS_MS) else travelMs)
            }
            targetX = x
            targetY = y
            startLoop()
        }

        if (!press) return
        idle.move(SystemClock.uptimeMillis(), PRESS_MS)
        pressScale = 0.78f
        pressVel = -1.2f
        startLoop()

        pulse.animate().cancel()
        pulse.translationX = x - 31 * d
        pulse.translationY = y - 31 * d
        pulse.alpha = 0.95f
        pulse.scaleX = .22f
        pulse.scaleY = .22f
        pulse.animate()
            .scaleX(1.06f)
            .scaleY(1.06f)
            .alpha(0f)
            .setInterpolator(pulseEase)
            .setDuration(320L)
            .start()
    }

    private companion object {
        const val GREETING_MS = 3_000L
        const val PRESS_MS = 180L
    }
}
