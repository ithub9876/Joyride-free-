package inc.`fun`.joyride.agent

import org.junit.Assert.*
import org.junit.Test

class ChangeGateTest {
    @Test fun detectsChangesAndEnforcesHeartbeat() {
        val gate = ChangeGate(threshold = 1.5f, heartbeatMs = 2000L)
        val blank = ByteArray(ChangeGate.THUMB_WIDTH * ChangeGate.THUMB_HEIGHT) { 20 }
        val same = blank.copyOf()
        val changed = blank.copyOf().also { arr ->
            for (i in 0 until arr.size / 2) arr[i] = 200.toByte()
        }

        val first = gate.check(blank, 0L)
        assertTrue(first.keep)
        assertTrue(first.changed)

        val unchangedEarly = gate.check(same, 500L)
        assertFalse(unchangedEarly.keep)
        assertFalse(unchangedEarly.changed)

        val heartbeatDue = gate.check(same, 2100L)
        assertTrue(heartbeatDue.keep)
        assertFalse(heartbeatDue.changed)

        val bigChange = gate.check(changed, 2300L)
        assertTrue(bigChange.keep)
        assertTrue(bigChange.changed)
        assertTrue(bigChange.score > 50f)
    }
}
