package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.config.ProviderConfig
import okhttp3.Request
import org.json.JSONObject

class OpenRouterProvider(
    config: ProviderConfig
) : OpenAiCompatibleProvider(config) {

    @Volatile
    private var reasoningRequired: Boolean = false

    override val disableOllamaThinking: Boolean = false

    override fun applyHeaders(builder: Request.Builder) {
        super.applyHeaders(builder)
        builder.addHeader("HTTP-Referer", "https://joyride.local")
        builder.addHeader("X-Title", "Joyride")
    }

    override fun customizePayload(payload: JSONObject, maxTokens: Int, suppressThinking: Boolean) {
        if (reasoningRequired) {
            payload.put("max_tokens", maxTokens + REASONING_HEADROOM)
            payload.put(
                "reasoning",
                JSONObject().put("effort", "low").put("exclude", true)
            )
        } else {
            payload.put("reasoning", JSONObject().put("enabled", false))
        }
        payload.put("usage", JSONObject().put("include", true))
    }

    override suspend fun stream(
        messages: List<ChatMessage>,
        images: List<ImageFrame>,
        maxTokens: Int,
        onDelta: suspend (String) -> Unit
    ) {
        try {
            super.stream(messages, images, maxTokens, onDelta)
            return
        } catch (exc: ProviderException) {
            if (reasoningRequired || !isReasoningMandatory(exc)) throw exc
        }
        reasoningRequired = true
        super.stream(messages, images, maxTokens, onDelta)
    }

    companion object {
        private const val REASONING_HEADROOM = 2048

        internal fun isReasoningMandatory(exc: ProviderException): Boolean {
            if (exc.httpStatus != 400) return false
            val text = exc.message?.lowercase() ?: return false
            return "reasoning is mandatory" in text ||
                ("reasoning" in text && ("cannot be disabled" in text || "required" in text))
        }
    }
}
