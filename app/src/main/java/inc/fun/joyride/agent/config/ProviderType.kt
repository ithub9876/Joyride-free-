package inc.`fun`.joyride.agent.config

import inc.`fun`.joyride.R

enum class ProviderType(
    val id: String,
    val labelRes: Int,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val suggestedModels: List<String>,
    val requiresApiKey: Boolean,
    val editableBaseUrlByDefault: Boolean,
    val vendorDisplayName: String
) {
    GEMINI(
        id = "gemini",
        labelRes = R.string.provider_gemini,
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-3.5-flash-lite",
        suggestedModels = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.5-flash",
            "gemini-3.1-flash-lite-preview",
            "gemini-3-flash-preview",
            "gemini-3-pro-preview",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash",
            "gemini-2.5-pro",
            "gemini-2.0-flash",
            "gemma-3-27b-it"
        ),
        requiresApiKey = true,
        editableBaseUrlByDefault = false,
        vendorDisplayName = "Google Gemini"
    ),
    OPENROUTER(
        id = "openrouter",
        labelRes = R.string.provider_openrouter,
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-2.5-flash-lite",
        suggestedModels = listOf(
            "google/gemini-2.5-flash-lite",
            "google/gemini-3-flash-preview",
            "google/gemini-2.5-flash",
            "qwen/qwen2.5-vl-72b-instruct",
            "anthropic/claude-sonnet-4",
            "openai/gpt-4o-mini"
        ),
        requiresApiKey = true,
        editableBaseUrlByDefault = false,
        vendorDisplayName = "OpenRouter"
    ),
    OPENAI_COMPATIBLE(
        id = "openai_compatible",
        labelRes = R.string.provider_openai_compat,
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        suggestedModels = listOf(
            "gpt-4o-mini",
            "gpt-4o",
            "gpt-4.1-mini"
        ),
        requiresApiKey = true,
        editableBaseUrlByDefault = true,
        vendorDisplayName = "OpenAI-compatible endpoint"
    ),
    LOCAL_SERVER(
        id = "local_server",
        labelRes = R.string.provider_local,
        defaultBaseUrl = "http://127.0.0.1:11434/v1",
        defaultModel = "qwen2.5vl:7b",
        suggestedModels = listOf(
            "qwen2.5vl:7b",
            "qwen2.5vl:3b",
            "llama3.2-vision:11b",
            "gemma3:4b"
        ),
        requiresApiKey = false,
        editableBaseUrlByDefault = true,
        vendorDisplayName = "Local AI server"
    );

    companion object {
        fun fromId(id: String?): ProviderType =
            entries.firstOrNull { it.id == id } ?: GEMINI
    }
}
