package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.config.ProviderConfig

interface AiProvider {
    val config: ProviderConfig
    val coordinateSpace: CoordinateSpace
    val lastTiming: StreamTiming

    suspend fun stream(
        messages: List<ChatMessage>,
        images: List<ImageFrame> = emptyList(),
        maxTokens: Int = 800,
        onDelta: suspend (String) -> Unit
    )

    suspend fun listModels(): List<ModelInfo>

    suspend fun verifyConnection(): List<ModelInfo>
}
