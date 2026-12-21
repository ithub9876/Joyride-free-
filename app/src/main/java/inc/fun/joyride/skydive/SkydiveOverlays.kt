package inc.`fun`.joyride.skydive

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.view.WindowManager.LayoutParams.*
import android.widget.*
import inc.`fun`.joyride.R
import org.json.JSONObject
import kotlin.math.roundToInt

/** The cursor, ink and messages never intercept user touches; safety prompts appear as compact dark dialogs. */
internal class SkydiveOverlays(
    private val ax: SkydiveWindows,
    announcementMs: Long,
    onIslandTapListen: () -> Unit = {},
    onIslandTapStop: () -> Unit = {}
) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags, PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
    ).top
    private val ink = SkydiveInk(ax)
    private val pointer = SkydivePointer(ax)
    private val island = DynamicIslandView(ax, onIslandTapListen, onIslandTapStop)
    private var confirmOverlay: View? = null

    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
    }

    init {
        pointer.connecting()
        wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
        wm.addView(
            island,
            layout(WRAP_CONTENT, WRAP_CONTENT, 0).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = topInset + dp(6)
                title = "Joyride Dynamic Island"
            }
        )
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun setIslandState(state: DynamicIslandView.State, detail: String? = null) {
        island.showState(state, detail)
        if (state == DynamicIslandView.State.WORKING || state == DynamicIslandView.State.LISTENING) {
            pointer.dismissGreeting()
        }
    }

    fun updateIslandAudio(rmsDb: Float) {
        island.updateAudioRms(rmsDb)
    }

    fun performWakeHaptic() {
        island.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    }

    fun announce(value: String, persistent: Boolean = false): Boolean {
        if (value.isBlank()) return false
        pointer.dismissGreeting()
        island.showState(DynamicIslandView.State.WORKING, value.trim())
        return true
    }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
    }

    fun showSafetyConfirmation(summary: String, onDecision: (Boolean) -> Unit) {
        dismissSafetyConfirmation()
        val card = LinearLayout(ax).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xff222225.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(maxOf(1, dp(1)), 0x3367B3FF)
            }
            setPadding(dp(20), dp(18), dp(20), dp(14))
            addView(TextView(ax).apply {
                setText(R.string.safety_confirm_title)
                setTextColor(Color.WHITE)
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            addView(TextView(ax).apply {
                text = summary
                setTextColor(0xffd0d0d6.toInt())
                textSize = 15f
                setPadding(0, dp(8), 0, dp(14))
            })
            addView(LinearLayout(ax).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                addView(Button(ax).apply {
                    setText(R.string.safety_deny)
                    isAllCaps = false
                    background = null
                    setTextColor(0xffa1a1a6.toInt())
                    minimumHeight = dp(48)
                    setOnClickListener {
                        dismissSafetyConfirmation()
                        onDecision(false)
                    }
                })
                addView(Button(ax).apply {
                    setText(R.string.safety_allow)
                    isAllCaps = false
                    background = null
                    setTextColor(0xff67B3FF.toInt())
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    minimumHeight = dp(48)
                    setOnClickListener {
                        dismissSafetyConfirmation()
                        onDecision(true)
                    }
                })
            })
        }
        val params = WindowManager.LayoutParams(
            dp(320), WRAP_CONTENT,
            TYPE_ACCESSIBILITY_OVERLAY,
            FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            title = "Joyride safety confirmation"
        }
        confirmOverlay = card
        wm.addView(card, params)
    }

    fun dismissSafetyConfirmation() {
        val overlay = confirmOverlay ?: return
        confirmOverlay = null
        if (overlay.parent != null) wm.removeViewImmediate(overlay)
    }

    fun showEndPill(message: String): Boolean {
        if (SkydiveWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive) return false
        close()
        val icon = ax.getDrawable(R.drawable.cursor)!!.apply { setBounds(0, 0, dp(18), dp(18)) }
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(0xff101014.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
            }
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(7)
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(notice, layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset + dp(6)
            title = "Joyride session end"
        })
        ax.keepEndPill(notice, 5_000L)
        return true
    }

    override fun close() {
        dismissSafetyConfirmation()
        targetChanged(false)
        if (island.parent != null) wm.removeViewImmediate(island)
        if (layer.parent != null) wm.removeViewImmediate(layer)
    }
}
