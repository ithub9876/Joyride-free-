package inc.`fun`.joyride.agent

import inc.`fun`.joyride.agent.provider.CoordinateSpace
import org.junit.Assert.*
import org.junit.Test

class CommandParserTest {
    @Test fun parsesAllCoreActionsAndQuotedStrings() {
        assertEquals(AgentCommand.Move(120f, 340f), CommandParser.parseLine("move 120 340"))
        assertEquals(AgentCommand.Click(500f, 250f, false), CommandParser.parseLine("click 500 250"))
        assertEquals(AgentCommand.Click(500f, 250f, true), CommandParser.parseLine("click 500 250 right"))
        assertEquals(AgentCommand.DoubleClick(500f, 250f), CommandParser.parseLine("click 500 250 x2"))
        assertEquals(AgentCommand.Drag(100f, 200f, 100f, 800f), CommandParser.parseLine("drag 100 200 100 800"))
        assertEquals(AgentCommand.Scroll(500f, 500f, 0f, -300f), CommandParser.parseLine("scroll 500 500 0 -300"))
        assertEquals(AgentCommand.TypeText("hello \"world\"\nline2"), CommandParser.parseLine("""type "hello \"world\"\nline2""""))
        assertEquals(AgentCommand.PressKey("enter"), CommandParser.parseLine("press enter"))
        assertEquals(AgentCommand.Back, CommandParser.parseLine("press esc"))
        assertEquals(AgentCommand.Apps, CommandParser.parseLine("apps"))
        assertEquals(AgentCommand.Home, CommandParser.parseLine("home"))
        assertEquals(AgentCommand.Wait(5000L), CommandParser.parseLine("wait 99999"))
        assertEquals(AgentCommand.Say("Opening Settings"), CommandParser.parseLine("say \"Opening Settings\""))
        assertEquals(AgentCommand.Done("Sent email"), CommandParser.parseLine("- done \"Sent email\""))
        assertEquals(AgentCommand.Fail("Blocked"), CommandParser.parseLine("1. fail \"Blocked\""))
    }

    @Test fun skipsMarkdownFencesAndMalformedLinesGracefully() {
        assertNull(CommandParser.parseLine(""))
        assertNull(CommandParser.parseLine("```"))
        assertNull(CommandParser.parseLine("// comment"))
        assertNull(CommandParser.parseLine("click nope 10"))
        assertNull(CommandParser.parseLine("unknownverb 1 2"))
    }

    @Test fun streamLineBufferDefersTruncatedFinalLine() {
        val buf = StreamLineBuffer()
        assertEquals(emptyList<String>(), buf.pushDelta("click 500 "))
        assertEquals(listOf("click 500 250"), buf.pushDelta("250\ntype \"hi"))
        assertEquals(emptyList<String>(), buf.flush(skipPartialIfTruncated = true))

        buf.pushDelta("done \"ok\"")
        assertEquals(listOf("done \"ok\""), buf.flush(skipPartialIfTruncated = false))
    }

    @Test fun scalesNorm1000AndPixelCoordinatesAccurately() {
        assertEquals(540f, CommandParser.scaleCoordinate(500f, CoordinateSpace.NORM_1000, 540, 1080), 0.1f)
        assertEquals(540f, CommandParser.scaleCoordinate(270f, CoordinateSpace.PIXEL, 540, 1080), 0.1f)
    }
}
