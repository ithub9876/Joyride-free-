package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.config.ProviderType
import inc.`fun`.joyride.agent.config.SecretRedactor

enum class CoordinateSpace {
    NORM_1000,
    PIXEL
}

fun modelCoordinateSpace(providerType: ProviderType, modelId: String): CoordinateSpace {
    if (providerType == ProviderType.GEMINI) return CoordinateSpace.NORM_1000
    val lower = modelId.lowercase()
    return if (
        "gemini" in lower ||
        "gemma" in lower ||
        "qwen" in lower ||
        "ui-tars" in lower ||
        "uitars" in lower ||
        "kimi" in lower ||
        "glm" in lower ||
        "deepseek" in lower
    ) {
        CoordinateSpace.NORM_1000
    } else {
        CoordinateSpace.PIXEL
    }
}

class ImageFrame(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val mimeType: String = "image/jpeg"
) {
    fun base64(): String = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)

    fun dataUrl(): String = "data:$mimeType;base64,${base64()}"
}

enum class ChatRole {
    SYSTEM,
    USER,
    ASSISTANT
}

data class ChatMessage(
    val role: ChatRole,
    val content: String
)

data class ModelInfo(
    val id: String,
    val displayName: String = id,
    val supportsVision: Boolean = true
)

class StreamTiming {
    var requestStartMs: Long = System.currentTimeMillis()
    var headersAtMs: Long? = null
    var firstTokenAtMs: Long? = null
    var doneAtMs: Long? = null
    var inputTokens: Int? = null
    var outputTokens: Int? = null
    var truncated: Boolean = false

    fun markHeaders() {
        if (headersAtMs == null) headersAtMs = System.currentTimeMillis()
    }

    fun markToken() {
        if (firstTokenAtMs == null) firstTokenAtMs = System.currentTimeMillis()
    }

    fun markDone() {
        if (doneAtMs == null) doneAtMs = System.currentTimeMillis()
    }
}

enum class ProviderErrorCategory {
    AUTH,
    FORBIDDEN,
    MODEL_NOT_FOUND,
    RATE_LIMIT,
    BAD_REQUEST,
    NETWORK,
    TIMEOUT,
    SERVER,
    CANCELLED
}

class ProviderException(
    rawMessage: String,
    val category: ProviderErrorCategory,
    val httpStatus: Int? = null,
    val retryAfterSeconds: Double? = null,
    knownSecrets: Collection<String> = emptyList(),
    cause: Throwable? = null
) : RuntimeException(SecretRedactor.redact(rawMessage, knownSecrets), cause) {

    fun isTransientBlip(): Boolean = when (category) {
        ProviderErrorCategory.RATE_LIMIT,
        ProviderErrorCategory.SERVER,
        ProviderErrorCategory.NETWORK,
        ProviderErrorCategory.TIMEOUT -> true
        else -> false
    }
}
