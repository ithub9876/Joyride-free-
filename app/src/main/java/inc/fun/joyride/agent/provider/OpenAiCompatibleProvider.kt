package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.config.ProviderConfig
import inc.`fun`.joyride.agent.config.ProviderType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

open class OpenAiCompatibleProvider(
    override val config: ProviderConfig
) : AiProvider {
    override val coordinateSpace: CoordinateSpace = config.coordinateSpace()
    override var lastTiming: StreamTiming = StreamTiming()
        protected set

    protected val model = config.effectiveModel()
    protected val baseUrl = config.normalizedBaseUrl()
    protected val apiKey = config.apiKey.trim()
    protected val secrets = if (apiKey.isNotEmpty()) listOf(apiKey) else emptyList()
    protected open val disableOllamaThinking: Boolean = isOllamaEndpoint(baseUrl)

    protected open fun authRequired(): Boolean = config.providerType.requiresApiKey

    protected open fun applyHeaders(builder: Request.Builder) {
        builder.addHeader("Content-Type", "application/json")
        if (apiKey.isNotEmpty()) {
            builder.addHeader("Authorization", "Bearer $apiKey")
        }
    }

    protected open fun customizePayload(payload: JSONObject, maxTokens: Int, suppressThinking: Boolean) {
        if (suppressThinking && disableOllamaThinking) {
            payload.put("reasoning_effort", "none")
            payload.put("think", false)
        }
    }

    override suspend fun stream(
        messages: List<ChatMessage>,
        images: List<ImageFrame>,
        maxTokens: Int,
        onDelta: suspend (String) -> Unit
    ) {
        if (!config.isValidUrl()) {
            throw ProviderException(
                "Invalid endpoint base URL: $baseUrl",
                ProviderErrorCategory.BAD_REQUEST,
                knownSecrets = secrets
            )
        }
        if (authRequired() && apiKey.isEmpty()) {
            throw ProviderException(
                "No API key configured for ${config.providerType.vendorDisplayName}.",
                ProviderErrorCategory.AUTH
            )
        }

        val url = "$baseUrl/chat/completions"
        val client = HttpClients.forUrl(url)
        var tryThinkOff = disableOllamaThinking

        while (true) {
            lastTiming = StreamTiming()
            val payload = buildChatPayload(model, messages, images, maxTokens)
            customizePayload(payload, maxTokens, tryThinkOff)
            var yielded = false

            try {
                withContext(Dispatchers.IO) {
                    val reqBuilder = Request.Builder().url(url)
                    applyHeaders(reqBuilder)
                    reqBuilder.post(payload.toString().toRequestBody(JSON_MEDIA))

                    client.newCall(reqBuilder.build()).execute().use { resp ->
                        lastTiming.markHeaders()
                        if (!resp.isSuccessful) {
                            throw HttpClients.httpFailure(url, resp, resp.body?.string().orEmpty(), model, secrets)
                        }
                        val body = resp.body ?: throw ProviderException(
                            "Server returned an empty response body.",
                            ProviderErrorCategory.SERVER,
                            knownSecrets = secrets
                        )
                        SseReader.readJsonEvents(body, url, secrets) { ev ->
                            val err = ev.opt("error")
                            if (err != null) {
                                val msg = when (err) {
                                    is JSONObject -> err.optString("message", err.toString())
                                    else -> err.toString()
                                }
                                throw ProviderException(
                                    "${config.providerType.vendorDisplayName} error: $msg",
                                    ProviderErrorCategory.SERVER,
                                    knownSecrets = secrets
                                )
                            }
                            val choices = ev.optJSONArray("choices")
                            if (choices != null) {
                                for (i in 0 until choices.length()) {
                                    val choice = choices.optJSONObject(i) ?: continue
                                    val delta = choice.optJSONObject("delta")
                                    val text = delta?.optString("content", "").orEmpty()
                                    if (text.isNotEmpty()) {
                                        lastTiming.markToken()
                                        yielded = true
                                        onDelta(text)
                                    }
                                    if (choice.optString("finish_reason") == "length") {
                                        lastTiming.truncated = true
                                    }
                                }
                            }
                            ev.optJSONObject("usage")?.let { usage ->
                                if (usage.has("prompt_tokens")) {
                                    lastTiming.inputTokens = usage.optInt("prompt_tokens")
                                }
                                if (usage.has("completion_tokens")) {
                                    lastTiming.outputTokens = usage.optInt("completion_tokens")
                                }
                            }
                        }
                    }
                }
                lastTiming.markDone()
                return
            } catch (exc: ProviderException) {
                if (!yielded && tryThinkOff && exc.httpStatus == 400 &&
                    (exc.message?.contains("think", ignoreCase = true) == true ||
                        exc.message?.contains("reasoning", ignoreCase = true) == true)
                ) {
                    tryThinkOff = false
                    continue
                }
                throw exc
            } catch (t: Throwable) {
                throw HttpClients.ioFailure(url, t, secrets)
            }
        }
    }

    override suspend fun listModels(): List<ModelInfo> {
        if (!config.isValidUrl()) {
            throw ProviderException("Invalid endpoint base URL.", ProviderErrorCategory.BAD_REQUEST)
        }
        val url = "$baseUrl/models"
        return withContext(Dispatchers.IO) {
            try {
                val builder = Request.Builder().url(url).get()
                if (apiKey.isNotEmpty()) {
                    builder.addHeader("Authorization", "Bearer $apiKey")
                }
                HttpClients.forUrl(url).newCall(builder.build()).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw HttpClients.httpFailure(url, resp, raw, model, secrets)
                    }
                    val data = JSONObject(raw).optJSONArray("data") ?: return@withContext emptyList()
                    buildList {
                        for (i in 0 until data.length()) {
                            val obj = data.optJSONObject(i) ?: continue
                            val id = obj.optString("id")
                            if (id.isNotBlank()) {
                                add(ModelInfo(id = id, displayName = obj.optString("name", id)))
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                throw HttpClients.ioFailure(url, t, secrets)
            }
        }
    }

    override suspend fun verifyConnection(): List<ModelInfo> {
        if (!config.isValidUrl()) {
            throw ProviderException("Invalid endpoint base URL: $baseUrl", ProviderErrorCategory.BAD_REQUEST)
        }
        if (authRequired() && apiKey.isEmpty()) {
            throw ProviderException(
                "No API key configured for ${config.providerType.vendorDisplayName}.",
                ProviderErrorCategory.AUTH
            )
        }
        return try {
            listModels()
        } catch (exc: ProviderException) {
            // Minimal local OpenAI-compatible servers may omit GET /models; verify POST /chat/completions directly
            if (config.providerType == ProviderType.LOCAL_SERVER && exc.httpStatus == 404) {
                val collected = StringBuilder()
                stream(
                    messages = listOf(ChatMessage(ChatRole.USER, "Reply with ok")),
                    images = emptyList(),
                    maxTokens = 8
                ) { collected.append(it) }
                listOf(ModelInfo(id = model))
            } else {
                throw exc
            }
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val OLLAMA_PORT = 11434

        internal fun isOllamaEndpoint(baseUrl: String): Boolean {
            val uri = runCatching { URI(baseUrl) }.getOrNull() ?: return false
            return uri.port == OLLAMA_PORT && HttpClients.isLoopbackUrl(baseUrl)
        }

        internal fun buildChatPayload(
            modelId: String,
            messages: List<ChatMessage>,
            images: List<ImageFrame>,
            maxTokens: Int
        ): JSONObject {
            val msgArray = JSONArray()
            for (msg in messages) {
                val roleStr = when (msg.role) {
                    ChatRole.SYSTEM -> "system"
                    ChatRole.USER -> "user"
                    ChatRole.ASSISTANT -> "assistant"
                }
                msgArray.put(JSONObject().put("role", roleStr).put("content", msg.content))
            }
            if (images.isNotEmpty()) {
                var last = if (msgArray.length() > 0) msgArray.optJSONObject(msgArray.length() - 1) else null
                if (last == null || last.optString("role") != "user") {
                    last = JSONObject().put("role", "user").put("content", "")
                    msgArray.put(last)
                }
                val text = last.optString("content", "")
                val parts = JSONArray()
                for (frame in images) {
                    parts.put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", frame.dataUrl()))
                    )
                }
                if (text.isNotEmpty()) {
                    parts.put(JSONObject().put("type", "text").put("text", text))
                }
                last.put("content", parts)
            }
            return JSONObject()
                .put("model", modelId)
                .put("messages", msgArray)
                .put("stream", true)
                .put("max_tokens", maxTokens)
                .put("temperature", 0.2)
                .put("stream_options", JSONObject().put("include_usage", true))
        }
    }
}
