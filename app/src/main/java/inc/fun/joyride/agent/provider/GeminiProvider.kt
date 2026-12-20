package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.config.ProviderConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class GeminiProvider(
    override val config: ProviderConfig
) : AiProvider {
    override val coordinateSpace: CoordinateSpace = CoordinateSpace.NORM_1000
    override var lastTiming: StreamTiming = StreamTiming()
        private set

    private val model = config.effectiveModel().removePrefix("models/")
    private val baseUrl = config.normalizedBaseUrl()
    private val apiKey = config.apiKey.trim()
    private val secrets = listOf(apiKey)

    @Volatile
    private var thinking: JSONObject? = defaultThinking(model)

    @Volatile
    private var supportsSystemInstruction: Boolean = supportsSystemInstructionByDefault(model)

    @Volatile
    private var supportsVision: Boolean = true

    override suspend fun stream(
        messages: List<ChatMessage>,
        images: List<ImageFrame>,
        maxTokens: Int,
        onDelta: suspend (String) -> Unit
    ) {
        if (apiKey.isEmpty()) {
            throw ProviderException(
                "No Gemini API key configured.",
                ProviderErrorCategory.AUTH
            )
        }
        val url = "$baseUrl/models/$model:streamGenerateContent?alt=sse"
        val client = HttpClients.forUrl(url)
        var currentThinking = thinking
        var currentSystem = supportsSystemInstruction
        var currentImages = if (supportsVision) images else emptyList()
        var attempt = 0

        while (true) {
            lastTiming = StreamTiming()
            val payload = buildPayload(
                modelId = model,
                messages = messages,
                images = currentImages,
                maxTokens = maxTokens,
                thinking = currentThinking,
                includeSystemInstruction = currentSystem
            )
            var yielded = false

            try {
                withContext(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url(url)
                        .addHeader("x-goog-api-key", apiKey)
                        .addHeader("Content-Type", "application/json")
                        .post(payload.toString().toRequestBody(JSON_MEDIA))
                        .build()

                    client.newCall(req).execute().use { resp ->
                        lastTiming.markHeaders()
                        if (!resp.isSuccessful) {
                            val errBody = resp.body?.string().orEmpty()
                            throw HttpClients.httpFailure(url, resp, errBody, model, secrets)
                        }
                        val body = resp.body ?: throw ProviderException(
                            "Gemini returned an empty response body.",
                            ProviderErrorCategory.SERVER,
                            knownSecrets = secrets
                        )
                        SseReader.readJsonEvents(body, url, secrets) { ev ->
                            val err = ev.optJSONObject("error")
                            if (err != null) {
                                val status = err.optString("status", "ERROR")
                                val msg = err.optString("message", "Unknown Gemini error")
                                throw ProviderException(
                                    "Gemini error ($status): $msg",
                                    category = ProviderErrorCategory.SERVER,
                                    knownSecrets = secrets
                                )
                            }
                            val candidates = ev.optJSONArray("candidates")
                            if (candidates != null) {
                                for (i in 0 until candidates.length()) {
                                    val cand = candidates.optJSONObject(i) ?: continue
                                    val content = cand.optJSONObject("content")
                                    val parts = content?.optJSONArray("parts")
                                    if (parts != null) {
                                        for (p in 0 until parts.length()) {
                                            val part = parts.optJSONObject(p) ?: continue
                                            val text = part.optString("text", "")
                                            val isThought = part.optBoolean("thought", false)
                                            if (text.isNotEmpty() && !isThought) {
                                                lastTiming.markToken()
                                                if (!yielded && (attempt == 0 || text.isNotBlank())) {
                                                    yielded = true
                                                }
                                                onDelta(text)
                                            }
                                        }
                                    }
                                    if (cand.optString("finishReason") == "MAX_TOKENS") {
                                        lastTiming.truncated = true
                                    }
                                }
                            }
                            ev.optJSONObject("usageMetadata")?.let { usage ->
                                if (usage.has("promptTokenCount")) {
                                    lastTiming.inputTokens = usage.optInt("promptTokenCount")
                                }
                                if (usage.has("candidatesTokenCount")) {
                                    lastTiming.outputTokens = usage.optInt("candidatesTokenCount")
                                }
                            }
                        }
                    }
                }
                if (yielded || attempt > 0) {
                    thinking = currentThinking
                    supportsSystemInstruction = currentSystem
                    if (images.isNotEmpty() && currentImages.isEmpty()) {
                        supportsVision = false
                    }
                }
                lastTiming.markDone()
                return
            } catch (exc: ProviderException) {
                if (!yielded && attempt < MAX_COMPAT_RETRIES &&
                    exc.category == ProviderErrorCategory.BAD_REQUEST && exc.httpStatus == 400
                ) {
                    attempt++
                    val msg = exc.message.orEmpty().lowercase()
                    when {
                        currentSystem && isSystemInstructionError(msg) -> {
                            currentSystem = false
                            continue
                        }
                        currentImages.isNotEmpty() && isImageUnsupportedError(msg) -> {
                            currentImages = emptyList()
                            continue
                        }
                        currentThinking != null -> {
                            currentThinking = nextThinkingFallback(currentThinking, msg)
                            continue
                        }
                        currentSystem -> {
                            currentSystem = false
                            continue
                        }
                    }
                }
                throw exc
            } catch (t: Throwable) {
                throw HttpClients.ioFailure(url, t, secrets)
            }
        }
    }

    override suspend fun listModels(): List<ModelInfo> {
        if (apiKey.isEmpty()) {
            throw ProviderException("No Gemini API key configured.", ProviderErrorCategory.AUTH)
        }
        return withContext(Dispatchers.IO) {
            val discovered = LinkedHashMap<String, ModelInfo>()
            var pageToken: String? = null
            var page = 0
            while (page < MAX_MODEL_PAGES) {
                page++
                val pageUrl = buildString {
                    append("$baseUrl/models?pageSize=1000")
                    if (!pageToken.isNullOrBlank()) {
                        append("&pageToken=")
                        append(URLEncoder.encode(pageToken, StandardCharsets.UTF_8.name()))
                    }
                }
                try {
                    val req = Request.Builder()
                        .url(pageUrl)
                        .addHeader("x-goog-api-key", apiKey)
                        .get()
                        .build()
                    HttpClients.forUrl(pageUrl).newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            throw HttpClients.httpFailure(pageUrl, resp, raw, model, secrets)
                        }
                        val root = JSONObject(raw)
                        val models = root.optJSONArray("models")
                        if (models != null) {
                            for (i in 0 until models.length()) {
                                val obj = models.optJSONObject(i) ?: continue
                                val methods = obj.optJSONArray("supportedGenerationMethods")
                                var canGenerate = false
                                if (methods != null) {
                                    for (m in 0 until methods.length()) {
                                        if (methods.optString(m) == "generateContent") {
                                            canGenerate = true
                                            break
                                        }
                                    }
                                }
                                if (!canGenerate) continue
                                val id = obj.optString("name").removePrefix("models/")
                                if (id.isBlank() || isExcludedNonAgentModel(id)) continue
                                val display = obj.optString("displayName").takeIf { it.isNotBlank() } ?: id
                                discovered.putIfAbsent(id, ModelInfo(id = id, displayName = display))
                            }
                        }
                        pageToken = root.optString("nextPageToken").takeIf { it.isNotBlank() }
                    }
                } catch (t: Throwable) {
                    throw HttpClients.ioFailure(pageUrl, t, secrets)
                }
                if (pageToken == null) break
            }
            discovered.values.sortedBy { modelSortRank(it.id) }
        }
    }

    override suspend fun verifyConnection(): List<ModelInfo> {
        val available = listModels()
        probeSelectedModel()
        return available
    }

    private suspend fun probeSelectedModel() {
        val probeUrl = "$baseUrl/models/$model:generateContent"
        val messages = listOf(ChatMessage(ChatRole.USER, "Reply with ok"))
        var currentThinking = thinking
        var currentSystem = supportsSystemInstruction
        var attempt = 0

        while (true) {
            val payload = buildPayload(
                modelId = model,
                messages = messages,
                images = emptyList(),
                maxTokens = 8,
                thinking = currentThinking,
                includeSystemInstruction = currentSystem
            )
            try {
                withContext(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url(probeUrl)
                        .addHeader("x-goog-api-key", apiKey)
                        .addHeader("Content-Type", "application/json")
                        .post(payload.toString().toRequestBody(JSON_MEDIA))
                        .build()
                    HttpClients.forUrl(probeUrl).newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            throw HttpClients.httpFailure(probeUrl, resp, raw, model, secrets)
                        }
                    }
                }
                thinking = currentThinking
                supportsSystemInstruction = currentSystem
                return
            } catch (exc: ProviderException) {
                if (attempt < MAX_COMPAT_RETRIES &&
                    exc.category == ProviderErrorCategory.BAD_REQUEST && exc.httpStatus == 400
                ) {
                    attempt++
                    val msg = exc.message.orEmpty().lowercase()
                    when {
                        currentSystem && isSystemInstructionError(msg) -> {
                            currentSystem = false
                            continue
                        }
                        currentThinking != null -> {
                            currentThinking = nextThinkingFallback(currentThinking, msg)
                            continue
                        }
                    }
                }
                throw exc
            } catch (t: Throwable) {
                throw HttpClients.ioFailure(probeUrl, t, secrets)
            }
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val THINKING_HEADROOM = 2048
        private const val MAX_OUTPUT_CAP = 32768
        private const val MAX_COMPAT_RETRIES = 4
        private const val MAX_MODEL_PAGES = 10
        private val GEMINI_VERSION_REGEX = Regex("""gemini-(\d+)(?:\.(\d+))?""")

        internal fun supportsSystemInstructionByDefault(model: String): Boolean {
            val lower = model.lowercase()
            return !lower.startsWith("gemma") && "gemma-" !in lower
        }

        internal fun isExcludedNonAgentModel(modelId: String): Boolean {
            val lower = modelId.lowercase()
            return listOf(
                "embedding",
                "aqa",
                "imagen",
                "veo",
                "lyria",
                "-tts",
                "native-audio",
                "-live"
            ).any { it in lower }
        }

        internal fun modelSortRank(modelId: String): Int {
            val lower = modelId.lowercase()
            if (lower.startsWith("gemma")) {
                val ver = Regex("""gemma-(\d+)""").find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                return 9000 - ver * 10
            }
            val match = GEMINI_VERSION_REGEX.find(lower)
            if (match != null) {
                val major = match.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
                val minor = match.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
                val variantBonus = when {
                    "flash-lite" in lower -> 0
                    "flash" in lower -> 1
                    "pro" in lower -> 2
                    else -> 3
                }
                val previewPenalty = if ("preview" in lower || "exp" in lower) 5 else 0
                return (50 - major) * 100 + (20 - minor) * 10 + variantBonus + previewPenalty
            }
            return when {
                lower.startsWith("gemini-flash-latest") -> 7000
                lower.startsWith("gemini-flash") -> 7100
                lower.startsWith("gemini-pro-latest") -> 7200
                lower.startsWith("gemini-") -> 7500
                else -> 9500
            }
        }

        internal fun defaultThinking(model: String): JSONObject? {
            val lower = model.lowercase()
            if (lower.startsWith("gemma") || "gemma-" in lower) return null
            if (listOf("live", "image", "tts", "embedding", "decision", "robotics").any { it in lower }) return null
            val match = GEMINI_VERSION_REGEX.find(lower) ?: return null
            val major = match.groupValues.getOrNull(1)?.toIntOrNull() ?: return null
            val minor = match.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            return when {
                major < 2 -> null
                major == 2 && minor == 0 -> null
                major == 2 -> if ("flash" in lower) JSONObject().put("thinkingBudget", 0) else null
                major == 3 && (minor >= 8 || "pro" in lower) -> JSONObject().put("thinkingLevel", "low")
                major == 3 -> JSONObject().put("thinkingLevel", "minimal")
                else -> JSONObject().put("thinkingLevel", "low")
            }
        }

        private fun nextThinkingFallback(current: JSONObject, lowerError: String): JSONObject? {
            val level = current.optString("thinkingLevel")
            if (level == "minimal" && ("thinking" in lowerError || "level" in lowerError) && "budget" !in lowerError) {
                return JSONObject().put("thinkingLevel", "low")
            }
            return null
        }

        private fun isSystemInstructionError(lowerError: String): Boolean =
            "developer instruction" in lowerError ||
                "systeminstruction" in lowerError ||
                "system instruction" in lowerError

        private fun isImageUnsupportedError(lowerError: String): Boolean =
            "inline_data" in lowerError ||
                "multimodal" in lowerError ||
                "vision" in lowerError ||
                ("image" in lowerError && "not support" in lowerError) ||
                ("mime" in lowerError && "not support" in lowerError)

        internal fun outputBudget(maxTokens: Int, thinking: JSONObject?): Int {
            if (thinking != null && (thinking.optInt("thinkingBudget", -1) == 0 ||
                    thinking.optString("thinkingLevel") == "minimal")
            ) {
                return maxTokens
            }
            return maxOf(maxTokens, minOf(maxTokens + THINKING_HEADROOM, MAX_OUTPUT_CAP))
        }

        internal fun buildPayload(
            modelId: String,
            messages: List<ChatMessage>,
            images: List<ImageFrame>,
            maxTokens: Int,
            thinking: JSONObject?,
            includeSystemInstruction: Boolean = true
        ): JSONObject {
            val systemParts = messages.filter { it.role == ChatRole.SYSTEM && it.content.isNotBlank() }
            val systemText = systemParts.joinToString("\n\n") { it.content }
            val contents = JSONArray()
            var prependedSystem = false

            for (msg in messages) {
                if (msg.role == ChatRole.SYSTEM) continue
                val role = if (msg.role == ChatRole.ASSISTANT) "model" else "user"
                val contentText = if (!includeSystemInstruction && !prependedSystem && role == "user" && systemText.isNotEmpty()) {
                    prependedSystem = true
                    "$systemText\n\n${msg.content}"
                } else {
                    msg.content
                }
                val parts = JSONArray().put(JSONObject().put("text", contentText))
                contents.put(JSONObject().put("role", role).put("parts", parts))
            }
            if (!includeSystemInstruction && !prependedSystem && systemText.isNotEmpty()) {
                val updated = JSONArray()
                updated.put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", systemText)))
                )
                for (i in 0 until contents.length()) {
                    updated.put(contents.get(i))
                }
                while (contents.length() > 0) contents.remove(contents.length() - 1)
                for (i in 0 until updated.length()) contents.put(updated.get(i))
            }
            if (images.isNotEmpty()) {
                var lastObj = if (contents.length() > 0) contents.optJSONObject(contents.length() - 1) else null
                if (lastObj == null || lastObj.optString("role") != "user") {
                    lastObj = JSONObject().put("role", "user").put("parts", JSONArray())
                    contents.put(lastObj)
                }
                val newParts = JSONArray()
                for (frame in images) {
                    newParts.put(
                        JSONObject().put(
                            "inline_data",
                            JSONObject()
                                .put("mime_type", frame.mimeType)
                                .put("data", frame.base64())
                        )
                    )
                }
                val existingParts = lastObj.optJSONArray("parts") ?: JSONArray()
                for (i in 0 until existingParts.length()) {
                    newParts.put(existingParts.get(i))
                }
                lastObj.put("parts", newParts)
            }
            val genConfig = JSONObject()
                .put("maxOutputTokens", outputBudget(maxTokens, thinking))
                .put("temperature", 0.2)
            if (thinking != null) {
                genConfig.put("thinkingConfig", thinking)
            }
            val root = JSONObject()
                .put("contents", contents)
                .put("generationConfig", genConfig)
            if (includeSystemInstruction && systemText.isNotEmpty()) {
                root.put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(
                            JSONObject().put("text", systemText)
                        )
                    )
                )
            }
            return root
        }
    }
}
