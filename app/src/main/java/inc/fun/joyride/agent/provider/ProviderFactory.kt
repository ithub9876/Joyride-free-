package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.config.ProviderConfig
import inc.`fun`.joyride.agent.config.ProviderType

object ProviderFactory {
    fun create(config: ProviderConfig): AiProvider = when (config.providerType) {
        ProviderType.GEMINI -> GeminiProvider(config)
        ProviderType.OPENROUTER -> OpenRouterProvider(config)
        ProviderType.OPENAI_COMPATIBLE,
        ProviderType.LOCAL_SERVER -> OpenAiCompatibleProvider(config)
    }
}
