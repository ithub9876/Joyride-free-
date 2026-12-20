package inc.`fun`.joyride.agent.config

/**
 * Scrubs API keys, bearer tokens, and provider credential patterns from diagnostics,
 * error messages, and logs so secrets never surface in UI alerts or logcat.
 */
object SecretRedactor {
    private val googleKey = Regex("""AIza[0-9A-Za-z\-_]{20,}""")
    private val openAiOrOpenRouterKey = Regex("""sk-(?:or-v1-|proj-)?[0-9A-Za-z\-_]{16,}""")
    private val bearerHeader = Regex("""(?i)(Authorization\s*[:=]\s*Bearer\s+|Bearer\s+)[^\s,;'"`]+""")
    private val queryKey = Regex("""(?i)([?&](?:key|api_key|token|access_token)=)[^&\s]+""")
    private val headerKey = Regex("""(?i)(x-goog-api-key|x-api-key|api[_-]?key)\s*[:=]\s*[^\s,;'"`]+""")

    fun redact(text: String, knownSecrets: Collection<String> = emptyList()): String {
        if (text.isEmpty()) return text
        var scrubbed = text
        for (secret in knownSecrets) {
            val trimmed = secret.trim()
            if (trimmed.length >= 6) {
                scrubbed = scrubbed.replace(trimmed, "[REDACTED]")
            }
        }
        scrubbed = bearerHeader.replace(scrubbed) { "${it.groupValues[1]}[REDACTED]" }
        scrubbed = queryKey.replace(scrubbed) { "${it.groupValues[1]}[REDACTED]" }
        scrubbed = headerKey.replace(scrubbed) { "${it.groupValues[1]}: [REDACTED]" }
        scrubbed = googleKey.replace(scrubbed, "[REDACTED]")
        scrubbed = openAiOrOpenRouterKey.replace(scrubbed, "[REDACTED]")
        return scrubbed
    }
}
