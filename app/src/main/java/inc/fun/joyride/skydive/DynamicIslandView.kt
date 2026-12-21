package inc.`fun`.joyride.skydive

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.transition.ChangeBounds
import android.transition.TransitionManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.R
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Top-center Dynamic Island style pill showing whether Joyride is in Standby, Listening,
 * Working, or Not listening, with smooth morphing transitions and a live 5-band audio visualizer.
 */
internal class DynamicIslandView(
    context: Context,
    private val onTapListen: () -> Unit,
    private val onTapStop: () -> Unit
) : FrameLayout(context) {

    enum class State {
        STANDBY,
        LISTENING,
        WORKING,
        NOT_LISTENING,
        DONE
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private fun dpf(v: Float) = v * resources.displayMetrics.density

    private val bgDrawable = GradientDrawable().apply {
        setColor(0xEE0D0E12.toInt())
        cornerRadius = dpf(999f)
        setStroke(max(1, dp(1)), 0x38FFFFFF)
    }

    private val pill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = bgDrawable
        elevation = dpf(10f)
        clipToPadding = false
        setPadding(dp(12), dp(6), dp(12), dp(6))
    }

    private val cursorIcon = ImageView(context).apply {
        setImageResource(R.drawable.cursor)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val statusDot = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        var dotColor: Int = 0xff6E727D.toInt()
            set(value) {
                field = value
                invalidate()
            }
        var dotAlpha: Float = 1f
            set(value) {
                field = value
                invalidate()
            }

        override fun onDraw(canvas: Canvas) {
            paint.color = dotColor
            paint.alpha = (dotAlpha.coerceIn(0.2f, 1f) * 255).roundToInt()
            val r = minOf(width, height) * 0.42f
            canvas.drawCircle(width / 2f, height / 2f, r, paint)
        }
    }

    private val textColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private val primaryLabel = TextView(context).apply {
        textSize = 13.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(Color.WHITE)
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val secondaryLabel = TextView(context).apply {
        textSize = 12f
        setTextColor(0xFFB5B8C4.toInt())
        includeFontPadding = false
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        visibility = GONE
    }

    private val equalizer = EqualizerView(context).apply {
        visibility = GONE
    }

    private val stopButton = ImageButton(context).apply {
        setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
        setColorFilter(0xFFD0D3DE.toInt())
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x22FFFFFF)
        }
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        val pad = dp(12)
        setPadding(pad, pad, pad, pad)
        contentDescription = context.getString(R.string.stop_session)
        visibility = GONE
        setOnClickListener { onTapStop() }
    }

    private var currentState: State? = null
    private var currentStrokeColor = 0x38FFFFFF
    private var strokeAnim: ValueAnimator? = null
    private val morphTransition = ChangeBounds().apply {
        duration = 260L
        interpolator = PathInterpolator(0.2f, 0f, 0.1f, 1f)
    }

    private val dotPulse = ValueAnimator.ofFloat(0.45f, 1f).apply {
        duration = 900L
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            statusDot.dotAlpha = it.animatedValue as Float
        }
    }

    init {
        clipChildren = false
        clipToPadding = false
        layoutDirection = LAYOUT_DIRECTION_LTR

        pill.addView(cursorIcon, LayoutParams(dp(20), dp(20)).apply {
            marginEnd = dp(8)
        })
        pill.addView(statusDot, LayoutParams(dp(8), dp(8)).apply {
            marginEnd = dp(7)
        })
        textColumn.addView(primaryLabel, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        textColumn.addView(secondaryLabel, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        pill.addView(textColumn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            weight = 0f
        })
        pill.addView(equalizer, LayoutParams(dp(34), dp(20)).apply {
            marginStart = dp(10)
        })
        pill.addView(stopButton, LayoutParams(dp(48), dp(48)).apply {
            marginStart = dp(4)
            marginEnd = -dp(6)
        })

        pill.setOnClickListener {
            when (currentState) {
                State.STANDBY, State.NOT_LISTENING, State.DONE -> onTapListen()
                else -> Unit
            }
        }
        pill.setOnLongClickListener {
            onTapStop()
            true
        }

        addView(pill, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        showState(State.STANDBY)
    }

    fun showState(state: State, detail: String? = null) {
        val stateChanged = currentState != state
        currentState = state

        if (stateChanged && isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()) {
            TransitionManager.beginDelayedTransition(this, morphTransition)
            if (state == State.LISTENING || state == State.WORKING) {
                pill.animate().cancel()
                pill.scaleX = 0.93f
                pill.scaleY = 0.93f
                pill.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240L)
                    .setInterpolator(OvershootInterpolator(1.3f))
                    .start()
            }
        }

        val cleanDetail = detail?.trim().orEmpty()
        val maxTextWidth = dp(if (state == State.STANDBY) 140 else 210)
        primaryLabel.maxWidth = maxTextWidth
        secondaryLabel.maxWidth = maxTextWidth

        when (state) {
            State.STANDBY -> {
                pill.setPadding(dp(12), dp(7), dp(14), dp(7))
                pill.minimumHeight = dp(34)
                primaryLabel.text = context.getString(R.string.island_standby)
                primaryLabel.setTextColor(0xFFD5D8E0.toInt())
                secondaryLabel.visibility = GONE
                equalizer.setActive(false)
                equalizer.visibility = GONE
                stopButton.visibility = GONE
                statusDot.dotColor = 0xFF7B8190.toInt()
                statusDot.dotAlpha = 0.7f
                stopDotPulse()
                animateStroke(0x38FFFFFF)
            }
            State.LISTENING -> {
                pill.setPadding(dp(14), dp(6), dp(10), dp(6))
                pill.minimumHeight = dp(48)
                primaryLabel.text = context.getString(R.string.island_listening)
                primaryLabel.setTextColor(Color.WHITE)
                if (cleanDetail.isNotEmpty()) {
                    secondaryLabel.text = cleanDetail
                    secondaryLabel.visibility = VISIBLE
                } else {
                    secondaryLabel.visibility = GONE
                }
                equalizer.visibility = VISIBLE
                equalizer.setActive(true)
                stopButton.visibility = VISIBLE
                statusDot.dotColor = 0xFF67B3FF.toInt()
                startDotPulse()
                animateStroke(0xAA67B3FF.toInt())
            }
            State.WORKING -> {
                pill.setPadding(dp(14), dp(6), dp(10), dp(6))
                pill.minimumHeight = dp(48)
                primaryLabel.text = cleanDetail.ifEmpty { context.getString(R.string.island_working) }
                primaryLabel.setTextColor(Color.WHITE)
                secondaryLabel.visibility = GONE
                equalizer.setActive(false)
                equalizer.visibility = GONE
                stopButton.visibility = VISIBLE
                statusDot.dotColor = 0xFF34D399.toInt()
                startDotPulse()
                animateStroke(0x8834D399.toInt())
            }
            State.NOT_LISTENING -> {
                pill.setPadding(dp(14), dp(7), dp(14), dp(7))
                pill.minimumHeight = dp(38)
                primaryLabel.text = cleanDetail.ifEmpty { context.getString(R.string.island_not_listening) }
                primaryLabel.setTextColor(0xFFFCA5A5.toInt())
                secondaryLabel.visibility = GONE
                equalizer.setActive(false)
                equalizer.visibility = GONE
                stopButton.visibility = GONE
                statusDot.dotColor = 0xFFF87171.toInt()
                statusDot.dotAlpha = 1f
                stopDotPulse()
                animateStroke(0x66F87171)
            }
            State.DONE -> {
                pill.setPadding(dp(14), dp(7), dp(14), dp(7))
                pill.minimumHeight = dp(38)
                primaryLabel.text = cleanDetail.ifEmpty { context.getString(R.string.island_done) }
                primaryLabel.setTextColor(0xFFDCFCE7.toInt())
                secondaryLabel.visibility = GONE
                equalizer.setActive(false)
                equalizer.visibility = GONE
                stopButton.visibility = GONE
                statusDot.dotColor = 0xFF34D399.toInt()
                statusDot.dotAlpha = 1f
                stopDotPulse()
                animateStroke(0x7734D399)
            }
        }
    }

    fun updateAudioRms(rmsDb: Float) {
        equalizer.pushRms(rmsDb)
    }

    private fun startDotPulse() {
        if (!dotPulse.isStarted && ValueAnimator.areAnimatorsEnabled()) dotPulse.start()
    }

    private fun stopDotPulse() {
        if (dotPulse.isStarted) dotPulse.cancel()
    }

    private fun animateStroke(target: Int) {
        if (currentStrokeColor == target) return
        strokeAnim?.cancel()
        val start = currentStrokeColor
        if (!isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            currentStrokeColor = target
            bgDrawable.setStroke(max(1, dp(1)), target)
            return
        }
        strokeAnim = ValueAnimator.ofArgb(start, target).apply {
            duration = 220L
            addUpdateListener {
                currentStrokeColor = it.animatedValue as Int
                bgDrawable.setStroke(max(1, dp(1)), currentStrokeColor)
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        stopDotPulse()
        strokeAnim?.cancel()
        equalizer.setActive(false)
        super.onDetachedFromWindow()
    }

    /** 5-bar spring equalizer driven by live SpeechRecognizer RMS dB levels. */
    private class EqualizerView(context: Context) : View(context) {
        private val bars = VoiceBars()
        private val bands = DoubleArray(VoiceSpectrum.BANDS)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF67B3FF.toInt()
            style = Paint.Style.FILL
        }
        private var active = false
        private var latestRms = 0f

        private val ticker = object : Runnable {
            override fun run() {
                if (!active || !isAttachedToWindow) return
                val now = SystemClock.uptimeMillis()
                val t = now / 1000.0
                val norm = ((latestRms + 2f) / 12f).coerceIn(0.08f, 1f).toDouble()
                for (i in bands.indices) {
                    val ripple = 0.25 + 0.75 * (0.5 + 0.5 * sin(t * (7.0 + i * 1.4) + i * 1.1))
                    val centerBias = 1.0 - kotlin.math.abs(i - 2) * 0.14
                    bands[i] = (norm * ripple * centerBias).coerceIn(0.12, 1.0)
                }
                bars.level(bands, now)
                bars.advance(now)
                invalidate()
                postOnAnimation(this)
            }
        }

        fun setActive(enabled: Boolean) {
            if (active == enabled) return
            active = enabled
            removeCallbacks(ticker)
            if (enabled) {
                latestRms = 1f
                postOnAnimation(ticker)
            } else {
                latestRms = 0f
                for (i in bands.indices) bands[i] = 0.0
                bars.level(bands, SystemClock.uptimeMillis())
            }
        }

        fun pushRms(rmsDb: Float) {
            latestRms = rmsDb
        }

        override fun onDraw(canvas: Canvas) {
            val count = bars.heights.size
            val slotW = width / count.toFloat()
            val barW = slotW * 0.56f
            val r = barW / 2f
            val minH = max(barW, height * 0.22f)
            for (i in 0 until count) {
                val h = minH + (height - minH) * bars.heights[i].coerceIn(0f, 1f)
                val cx = i * slotW + slotW / 2f
                val top = (height - h) / 2f
                canvas.drawRoundRect(cx - r, top, cx + r, top + h, r, r, paint)
            }
        }
    }
}
