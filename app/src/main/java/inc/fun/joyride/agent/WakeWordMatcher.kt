package inc.`fun`.joyride.agent

import java.util.Locale

/** Matches the "Joyride" wake phrase, resolves direct commands, and detects stop/interrupt phrases. */
object WakeWordMatcher {
    sealed interface Match {
        data object None : Match
        data object WakeOnly : Match
        data class WithCommand(val command: String) : Match
    }

    sealed interface SpokenIntent {
        data object Ignore : SpokenIntent
        data object WakeOnly : SpokenIntent
        data object StopCurrentTask : SpokenIntent
        data object EndSession : SpokenIntent
        data class RunTask(val task: String) : SpokenIntent
    }

    private val WAKE_REGEX = Regex(
        """(?i)(?:^|\b)(?:(?:hey|ok|okay|hi)\s+)?joy\s*[-\s]?\s*(?:ride|right|write)\b[,:;.!?\s]*(.*)$"""
    )

    private val STOP_TASK_PHRASES = setOf(
        "stop", "cancel", "abort", "never mind", "nevermind", "hold on", "pause", "stop task", "stop that"
    )

    private val END_SESSION_PHRASES = setOf(
        "stop joyride", "exit joyride", "quit joyride", "turn off joyride", "close joyride", "bye joyride", "goodbye joyride"
    )

    fun match(transcript: String): Match {
        val clean = transcript.trim()
        if (clean.isEmpty()) return Match.None
        val found = WAKE_REGEX.find(clean) ?: return Match.None
        val trailing = found.groupValues.getOrNull(1).orEmpty().trim()
        return if (trailing.isEmpty()) Match.WakeOnly else Match.WithCommand(trailing)
    }

    fun resolveIntent(transcript: String): SpokenIntent {
        val clean = transcript.trim()
        if (clean.length < 2) return SpokenIntent.Ignore

        val normalizedFull = clean.lowercase(Locale.US).trimEnd('.', '!', '?')
        if (normalizedFull in END_SESSION_PHRASES) return SpokenIntent.EndSession

        val resolvedText = when (val wake = match(clean)) {
            is Match.WithCommand -> wake.command
            Match.WakeOnly -> return SpokenIntent.WakeOnly
            Match.None -> clean
        }

        val norm = resolvedText.lowercase(Locale.US).trimEnd('.', '!', '?')
        if (norm.length < 2) return SpokenIntent.Ignore
        if (norm in STOP_TASK_PHRASES) return SpokenIntent.StopCurrentTask
        if (norm in END_SESSION_PHRASES) return SpokenIntent.EndSession
        return SpokenIntent.RunTask(resolvedText)
    }
}
