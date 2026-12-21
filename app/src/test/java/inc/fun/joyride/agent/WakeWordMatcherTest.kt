package inc.`fun`.joyride.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class WakeWordMatcherTest {
    @Test
    fun matchesWakePhraseAloneAndWithCommands() {
        assertEquals(WakeWordMatcher.Match.WakeOnly, WakeWordMatcher.match("Joyride"))
        assertEquals(WakeWordMatcher.Match.WakeOnly, WakeWordMatcher.match("hey joy ride"))
        assertEquals(WakeWordMatcher.Match.WakeOnly, WakeWordMatcher.match("Okay Joy-Ride!"))

        assertEquals(
            WakeWordMatcher.Match.WithCommand("open YouTube"),
            WakeWordMatcher.match("Joyride, open YouTube")
        )
        assertEquals(
            WakeWordMatcher.Match.WithCommand("scroll down and click settings"),
            WakeWordMatcher.match("Hey joy ride: scroll down and click settings")
        )

        assertEquals(WakeWordMatcher.Match.None, WakeWordMatcher.match("open YouTube"))
        assertEquals(WakeWordMatcher.Match.None, WakeWordMatcher.match("we had a fun ride today"))
    }

    @Test
    fun resolvesDirectFollowUpsInterruptsAndExits() {
        assertEquals(
            WakeWordMatcher.SpokenIntent.RunTask("open YouTube"),
            WakeWordMatcher.resolveIntent("open YouTube")
        )
        assertEquals(
            WakeWordMatcher.SpokenIntent.RunTask("search lo-fi beats"),
            WakeWordMatcher.resolveIntent("Joyride search lo-fi beats")
        )
        assertEquals(
            WakeWordMatcher.SpokenIntent.StopCurrentTask,
            WakeWordMatcher.resolveIntent("stop")
        )
        assertEquals(
            WakeWordMatcher.SpokenIntent.StopCurrentTask,
            WakeWordMatcher.resolveIntent("never mind")
        )
        assertEquals(
            WakeWordMatcher.SpokenIntent.EndSession,
            WakeWordMatcher.resolveIntent("stop joyride")
        )
        assertEquals(
            WakeWordMatcher.SpokenIntent.WakeOnly,
            WakeWordMatcher.resolveIntent("Joyride")
        )
    }
}
