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
}
