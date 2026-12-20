package inc.`fun`.joyride.agent

import java.util.Locale

data class ScreenNodeContext(
    val label: String,
    val viewId: String = "",
    val isPassword: Boolean = false,
    val isEditable: Boolean = false
)

enum class SafetyOutcome {
    ALLOW,
    CONFIRM,
    BLOCK
}

data class SafetyVerdict(
    val outcome: SafetyOutcome,
    val reason: String = ""
)

interface SafetyConfirmationRequester {
    suspend fun requestConfirmation(summary: String): Boolean
}

class KillSwitch {
    @Volatile
    var aborted: Boolean = false
        private set

    fun trigger() {
        aborted = true
    }

    fun reset() {
        aborted = false
    }
}

/**
 * Evaluates high-risk/irreversible actions before dispatch, protecting credential fields
 * unconditionally and gating send/delete/payment/sign-out/reset actions behind explicit confirmation.
 */
class SafetyGate(
    private val confirmationRequester: SafetyConfirmationRequester,
    val killSwitch: KillSwitch = KillSwitch()
) {
    fun evaluate(
        command: AgentCommand,
        screenText: String,
        targetNode: ScreenNodeContext?,
        focusedNode: ScreenNodeContext?
    ): SafetyVerdict {
        if (killSwitch.aborted) {
            return SafetyVerdict(SafetyOutcome.BLOCK, "Session aborted")
        }

        if (targetNode?.isPassword == true || focusedNode?.isPassword == true) {
            return SafetyVerdict(SafetyOutcome.BLOCK, "Protected password or credential field")
        }

        val combinedTarget = buildString {
            if (targetNode != null) {
                append(targetNode.label).append(' ').append(targetNode.viewId)
            }
        }.lowercase(Locale.US)

        val combinedFocus = buildString {
            if (focusedNode != null) {
                append(focusedNode.label).append(' ').append(focusedNode.viewId)
            }
        }.lowercase(Locale.US)

        val lowerScreen = screenText.lowercase(Locale.US)

        when (command) {
            is AgentCommand.Click, is AgentCommand.DoubleClick -> {
                if (containsRiskKeyword(combinedTarget, HIGH_RISK_CLICK_KEYWORDS)) {
                    val label = targetNode?.label?.takeIf { it.isNotBlank() } ?: "this control"
                    return SafetyVerdict(
                        SafetyOutcome.CONFIRM,
                        "Allow Joyride to tap \"$label\"? This looks like an irreversible or sensitive action."
                    )
                }
            }
            is AgentCommand.PressKey -> {
                val keyLower = command.key.lowercase(Locale.US)
                val isSubmitKey = keyLower in SUBMIT_KEYS
                if (isSubmitKey) {
                    val riskyContext = containsRiskKeyword(combinedFocus, SUBMIT_CONTEXT_KEYWORDS) ||
                        containsRiskKeyword(lowerScreen, SCREEN_SUBMIT_HINTS)
                    if (riskyContext) {
                        return SafetyVerdict(
                            SafetyOutcome.CONFIRM,
                            "Allow Joyride to press ${command.key} and submit or send this message?"
                        )
                    }
                }
            }
            is AgentCommand.TypeText -> {
                if (containsRiskKeyword(combinedFocus, CREDENTIAL_INPUT_KEYWORDS)) {
                    return SafetyVerdict(
                        SafetyOutcome.BLOCK,
                        "Typing into sensitive credential inputs is blocked."
                    )
                }
            }
            else -> Unit
        }

        return SafetyVerdict(SafetyOutcome.ALLOW)
    }

    suspend fun checkAndConfirm(
        command: AgentCommand,
        screenText: String,
        targetNode: ScreenNodeContext?,
        focusedNode: ScreenNodeContext?
    ): Boolean {
        val verdict = evaluate(command, screenText, targetNode, focusedNode)
        return when (verdict.outcome) {
            SafetyOutcome.ALLOW -> true
            SafetyOutcome.BLOCK -> false
            SafetyOutcome.CONFIRM -> confirmationRequester.requestConfirmation(verdict.reason)
        }
    }

    private fun containsRiskKeyword(haystack: String, keywords: List<String>): Boolean {
        if (haystack.isBlank()) return false
        return keywords.any { kw ->
            val regex = Regex("""\b${Regex.escape(kw)}\b""")
            regex.containsMatchIn(haystack) || (kw.length >= 6 && kw in haystack)
        }
    }

    companion object {
        private val SUBMIT_KEYS = setOf("enter", "return", "ctrl+enter", "send")

        private val HIGH_RISK_CLICK_KEYWORDS = listOf(
            "send", "post", "publish", "tweet", "reply", "submit",
            "delete", "remove", "erase", "trash", "uninstall", "clear all",
            "pay", "purchase", "buy", "checkout", "place order", "confirm order",
            "transfer", "wire", "sign out", "log out", "factory reset", "reset", "format"
        )

        private val SUBMIT_CONTEXT_KEYWORDS = listOf(
            "message", "compose", "reply", "comment", "email", "chat", "sms", "post", "pay"
        )

        private val SCREEN_SUBMIT_HINTS = listOf(
            "clickable \"send\"", "clickable \"post\"", "clickable \"submit\"",
            "clickable \"place order\"", "clickable \"pay\""
        )

        private val CREDENTIAL_INPUT_KEYWORDS = listOf(
            "password", "passcode", "pin code", "cvv", "security code", "one-time code", "otp"
        )
    }
}
