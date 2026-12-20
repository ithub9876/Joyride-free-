package inc.`fun`.joyride.agent.config

import inc.`fun`.joyride.agent.provider.CoordinateSpace
import inc.`fun`.joyride.agent.provider.modelCoordinateSpace
import java.net.URI

data class ProviderConfig(
    val providerType: ProviderType,
    val modelId: String,
    val baseUrl: String,
    val apiKey: String
) {
    fun effectiveModel(): String =
        modelId.trim().ifEmpty { providerType.defaultModel }

    fun normalizedBaseUrl(): String {
        val raw = baseUrl.trim().ifEmpty { providerType.defaultBaseUrl }
        return raw.trimEnd('/')
    }

    fun isValidUrl(): Boolean {
        val url = normalizedBaseUrl()
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase() ?: return false
        val host = parsed.host?.lowercase() ?: return false
        if (host.isBlank()) return false
        if (scheme == "https") return true
        val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
        return scheme == "http" && (providerType == ProviderType.LOCAL_SERVER || isLoopback)
    }

    fun isReady(): Boolean {
        if (effectiveModel().isBlank()) return false
        if (!isValidUrl()) return false
        if (providerType.requiresApiKey && apiKey.trim().isEmpty()) return false
        return true
    }

    fun coordinateSpace(): CoordinateSpace =
        modelCoordinateSpace(providerType, effectiveModel())

    fun disclosureVendor(): String = when (providerType) {
        ProviderType.GEMINI -> "Google Gemini"
        ProviderType.OPENROUTER -> "OpenRouter"
        ProviderType.OPENAI_COMPATIBLE -> hostLabel() ?: "your configured API server"
        ProviderType.LOCAL_SERVER -> hostLabel() ?: "your local server"
    }

    fun summaryLabel(): String = "${providerType.vendorDisplayName} · ${effectiveModel()}"

    private fun hostLabel(): String? = runCatching { URI(normalizedBaseUrl()).host }.getOrNull()
}
