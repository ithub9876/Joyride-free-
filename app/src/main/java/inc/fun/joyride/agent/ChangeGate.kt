package inc.`fun`.joyride.agent

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/**
 * Port of Freefall's frame change detector (`capture/gate.py`).
 * Prevents idle unchanged frames from spamming provider turns while enforcing
 * a periodic heartbeat refresh so state never grows stale.
 */
class ChangeGate(
    private val threshold: Float = 1.5f,
    private val heartbeatMs: Long = 2_000L
) {
    data class Decision(
        val keep: Boolean,
        val changed: Boolean,
        val score: Float
    )

    private var lastThumbnail: ByteArray? = null
    private var lastKeptAtMs: Long? = null

    fun check(thumbnailGray: ByteArray, nowMs: Long): Decision {
        val score = diffScore(lastThumbnail, thumbnailGray)
        val changed = score >= threshold
        val prevAt = lastKeptAtMs
        val heartbeat = prevAt == null || (nowMs - prevAt) >= heartbeatMs
        val keep = changed || heartbeat
        if (keep) {
            lastThumbnail = thumbnailGray.copyOf()
            lastKeptAtMs = nowMs
        }
        return Decision(keep = keep, changed = changed, score = score)
    }

    fun reset() {
        lastThumbnail = null
        lastKeptAtMs = null
    }

    companion object {
        const val THUMB_WIDTH = 96
        const val THUMB_HEIGHT = 60

        fun diffScore(previous: ByteArray?, current: ByteArray): Float {
            if (previous == null || previous.size != current.size || current.isEmpty()) return 255f
            var sum = 0L
            for (i in current.indices) {
                val a = previous[i].toInt() and 0xFF
                val b = current[i].toInt() and 0xFF
                sum += abs(a - b)
            }
            return sum.toFloat() / current.size
        }

        fun downsampleGray(bitmap: Bitmap): ByteArray {
            val w = bitmap.width.coerceAtLeast(1)
            val h = bitmap.height.coerceAtLeast(1)
            val out = ByteArray(THUMB_WIDTH * THUMB_HEIGHT)
            var idx = 0
            for (ty in 0 until THUMB_HEIGHT) {
                val sy = ((ty + 0.5f) * h / THUMB_HEIGHT).toInt().coerceIn(0, h - 1)
                for (tx in 0 until THUMB_WIDTH) {
                    val sx = ((tx + 0.5f) * w / THUMB_WIDTH).toInt().coerceIn(0, w - 1)
                    val px = bitmap.getPixel(sx, sy)
                    val luma = (299 * Color.red(px) + 587 * Color.green(px) + 114 * Color.blue(px)) / 1000
                    out[idx++] = luma.coerceIn(0, 255).toByte()
                }
            }
            return out
        }
    }
}
