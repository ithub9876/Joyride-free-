package inc.`fun`.joyride.agent

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SafetyGateTest {
    private val alwaysAllow = object : SafetyConfirmationRequester {
        override suspend fun requestConfirmation(summary: String): Boolean = true
    }
    private val alwaysDeny = object : SafetyConfirmationRequester {
        override suspend fun requestConfirmation(summary: String): Boolean = false
    }

    @Test fun blocksPasswordFieldsAndCredentialInputs() {
        val gate = SafetyGate(alwaysAllow)
        val verdict = gate.evaluate(
            AgentCommand.TypeText("secret"),
            screenText = "",
            targetNode = null,
            focusedNode = ScreenNodeContext(label = "Password", isPassword = true, isEditable = true)
        )
        assertEquals(SafetyOutcome.BLOCK, verdict.outcome)

        val keywordBlock = gate.evaluate(
            AgentCommand.TypeText("123456"),
            screenText = "",
            targetNode = null,
            focusedNode = ScreenNodeContext(label = "Enter security code (OTP)", isPassword = false, isEditable = true)
        )
        assertEquals(SafetyOutcome.BLOCK, keywordBlock.outcome)
    }

    @Test fun confirmsRiskyClicksAndRespectsUserDenial() = runTest {
        val gateDeny = SafetyGate(alwaysDeny)
        val sendNode = ScreenNodeContext(label = "Send message", viewId = "com.chat:id/send_btn")
        val verdict = gateDeny.evaluate(AgentCommand.Click(900f, 800f), "", sendNode, null)
        assertEquals(SafetyOutcome.CONFIRM, verdict.outcome)
        assertFalse(gateDeny.checkAndConfirm(AgentCommand.Click(900f, 800f), "", sendNode, null))

        val deleteNode = ScreenNodeContext(label = "Delete photo", viewId = "com.gallery:id/trash")
        assertEquals(SafetyOutcome.CONFIRM, gateDeny.evaluate(AgentCommand.Click(100f, 100f), "", deleteNode, null).outcome)

        val benignNode = ScreenNodeContext(label = "Search", viewId = "com.app:id/search")
        assertEquals(SafetyOutcome.ALLOW, gateDeny.evaluate(AgentCommand.Click(500f, 100f), "", benignNode, null).outcome)
        assertTrue(gateDeny.checkAndConfirm(AgentCommand.Click(500f, 100f), "", benignNode, null))
    }

    @Test fun killSwitchBlocksEverything() {
        val ks = KillSwitch()
        val gate = SafetyGate(alwaysAllow, ks)
        ks.trigger()
        assertEquals(SafetyOutcome.BLOCK, gate.evaluate(AgentCommand.Home, "", null, null).outcome)
    }
}
