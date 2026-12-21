package inc.`fun`.joyride.agent

/** Matches the "Joyride" wake phrase and extracts any inline trailing command. */
object WakeWordMatcher {
    sealed interface Match {
        data object None : Match
        data object WakeOnly : Match
        data class WithCommand(val command: String) : Match
    }

    private val WAKE_REGEX = Regex(
        """(?i)(?:^|\b)(?:(?:hey|ok|okay|hi)\s+)?joy\s*[-\s]?\s*(?:ride|right|write)\b[,:;.!?\s]*(.*)$"""
    )

    fun match(transcript: String): Match {
        val clean = transcript.trim()
        if (clean.isEmpty()) return Match.None
        val found = WAKE_REGEX.find(clean) ?: return Match.None
        val trailing = found.groupValues.getOrNull(1).orEmpty().trim()
        return if (trailing.isEmpty()) Match.WakeOnly else Match.WithCommand(trailing)
    }
}
