package inc.`fun`.joyride.agent

import com.sun.net.httpserver.HttpServer
import inc.`fun`.joyride.agent.config.ProviderConfig
import inc.`fun`.joyride.agent.config.ProviderType
import inc.`fun`.joyride.agent.provider.ChatMessage
import inc.`fun`.joyride.agent.provider.ChatRole
import inc.`fun`.joyride.agent.provider.CoordinateSpace
import inc.`fun`.joyride.agent.provider.GeminiProvider
import inc.`fun`.joyride.agent.provider.ImageFrame
import inc.`fun`.joyride.agent.provider.OpenAiCompatibleProvider
import inc.`fun`.joyride.agent.provider.OpenRouterProvider
import inc.`fun`.joyride.agent.provider.ProviderErrorCategory
import inc.`fun`.joyride.agent.provider.ProviderException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProvidersHttpTest {
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String

    @Before fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After fun tearDown() {
        server.stop(0)
    }

    @Test fun geminiStreamsSseAndRetriesWithoutThinkingConfigOnHttp400() = runTest {
        val attempts = AtomicInteger(0)
        val bodiesSeen = mutableListOf<String>()
        server.createContext("/models/gemini-2.5-flash:streamGenerateContent") { ex ->
            val reqBody = ex.requestBody.bufferedReader().readText()
            bodiesSeen += reqBody
            val count = attempts.incrementAndGet()
            if (count == 1) {
                val err = """{"error":{"message":"thinkingBudget unsupported","status":"INVALID_ARGUMENT"}}"""
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(400, err.toByteArray().size.toLong())
                ex.responseBody.use { it.write(err.toByteArray()) }
            } else {
                val sse = buildString {
                    append("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"click 500 500\\n\"}]}}]}\n\n")
                    append("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"done \\\"ok\\\"\\n\"}]},\"finishReason\":\"STOP\"}]}\n\n")
                }
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, sse.toByteArray().size.toLong())
                ex.responseBody.use { it.write(sse.toByteArray()) }
            }
        }

        val provider = GeminiProvider(
            ProviderConfig(ProviderType.GEMINI, "gemini-2.5-flash", baseUrl, "AIzaSyFakeSecretKey1234567890abcd")
        )
        val chunks = mutableListOf<String>()
        provider.stream(
            messages = listOf(ChatMessage(ChatRole.USER, "tap center")),
            images = listOf(ImageFrame(byteArrayOf(1, 2, 3), 100, 200))
        ) { chunks += it }

        assertEquals(2, attempts.get())
        assertTrue(bodiesSeen[0].contains("thinkingConfig"))
        assertFalse(bodiesSeen[1].contains("thinkingConfig"))
        assertEquals("click 500 500\ndone \"ok\"\n", chunks.joinToString(""))
        assertEquals(CoordinateSpace.NORM_1000, provider.coordinateSpace)
    }

    @Test fun openRouterRetriesWithMandatoryReasoningAndClassifiesUnauthorized() = runTest {
        val attempts = AtomicInteger(0)
        val payloads = mutableListOf<String>()
        server.createContext("/chat/completions") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (auth == "Bearer sk-or-v1-badtoken1234567890") {
                val err = """{"error":{"message":"Invalid key sk-or-v1-badtoken1234567890","code":401}}"""
                ex.sendResponseHeaders(401, err.toByteArray().size.toLong())
                ex.responseBody.use { it.write(err.toByteArray()) }
                return@createContext
            }
            payloads += ex.requestBody.bufferedReader().readText()
            val n = attempts.incrementAndGet()
            if (n == 1) {
                val err = """{"error":{"message":"Reasoning is mandatory for this endpoint"}}"""
                ex.sendResponseHeaders(400, err.toByteArray().size.toLong())
                ex.responseBody.use { it.write(err.toByteArray()) }
            } else {
                val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"home\\n\"}}]}\n\ndata: [DONE]\n\n"
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, sse.toByteArray().size.toLong())
                ex.responseBody.use { it.write(sse.toByteArray()) }
            }
        }

        val good = OpenRouterProvider(
            ProviderConfig(ProviderType.OPENROUTER, "google/gemini-2.5-flash", baseUrl, "sk-or-v1-goodtoken1234567890")
        )
        val out = StringBuilder()
        good.stream(listOf(ChatMessage(ChatRole.USER, "go home"))) { out.append(it) }
        assertEquals(2, attempts.get())
        assertTrue(payloads[0].contains("\"enabled\":false"))
        assertTrue(payloads[1].contains("\"effort\":\"low\""))
        assertEquals("home\n", out.toString())

        val bad = OpenRouterProvider(
            ProviderConfig(ProviderType.OPENROUTER, "google/gemini-2.5-flash", baseUrl, "sk-or-v1-badtoken1234567890")
        )
        val thrown = try {
            bad.stream(listOf(ChatMessage(ChatRole.USER, "go home"))) {}
            null
        } catch (e: ProviderException) {
            e
        }
        assertNotNull(thrown)
        assertEquals(ProviderErrorCategory.AUTH, thrown!!.category)
        assertFalse(thrown.message!!.contains("badtoken1234567890"))
    }

    @Test fun localServerStreamsWithoutApiKeyAndFallsBackWhenModelsMissing() = runTest {
        server.createContext("/models") { ex ->
            ex.sendResponseHeaders(404, 0)
            ex.responseBody.close()
        }
        server.createContext("/chat/completions") { ex ->
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n"
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, sse.toByteArray().size.toLong())
            ex.responseBody.use { it.write(sse.toByteArray()) }
        }

        val local = OpenAiCompatibleProvider(
            ProviderConfig(ProviderType.LOCAL_SERVER, "qwen2.5vl:7b", baseUrl, "")
        )
        val verified = local.verifyConnection()
        assertEquals(listOf("qwen2.5vl:7b"), verified.map { it.id })
        assertEquals(CoordinateSpace.NORM_1000, local.coordinateSpace)
    }

    @Test fun geminiDefaultThinkingCoversAllGenerationsAndGemma() {
        assertNull(GeminiProvider.defaultThinking("gemini-1.5-pro"))
        assertNull(GeminiProvider.defaultThinking("gemini-2.0-flash"))
        assertNull(GeminiProvider.defaultThinking("gemini-2.5-pro"))
        assertEquals(0, GeminiProvider.defaultThinking("gemini-2.5-flash")!!.optInt("thinkingBudget"))
        assertEquals(0, GeminiProvider.defaultThinking("gemini-2.5-flash-lite")!!.optInt("thinkingBudget"))
        assertEquals("minimal", GeminiProvider.defaultThinking("gemini-3.5-flash-lite")!!.optString("thinkingLevel"))
        assertEquals("minimal", GeminiProvider.defaultThinking("gemini-3-flash-preview")!!.optString("thinkingLevel"))
        assertEquals("low", GeminiProvider.defaultThinking("gemini-3-pro-preview")!!.optString("thinkingLevel"))
        assertEquals("low", GeminiProvider.defaultThinking("gemini-4-hydrogen")!!.optString("thinkingLevel"))
        assertNull(GeminiProvider.defaultThinking("gemma-3-27b-it"))
    }

    @Test fun geminiListModelsPaginatesAndFiltersNonAgentModels() = runTest {
        server.createContext("/models") { ex ->
            val query = ex.requestURI.query.orEmpty()
            val json = if ("pageToken=p2" in query) {
                """
                {
                  "models": [
                    {"name":"models/gemma-3-27b-it","displayName":"Gemma 3 27B","supportedGenerationMethods":["generateContent"]},
                    {"name":"models/gemini-4-hydrogen","displayName":"Gemini 4 Hydrogen","supportedGenerationMethods":["generateContent"]},
                    {"name":"models/gemini-2.0-flash","displayName":"Gemini 2.0 Flash","supportedGenerationMethods":["generateContent"]},
                    {"name":"models/text-embedding-004","displayName":"Embedding","supportedGenerationMethods":["embedContent"]}
                  ]
                }
                """.trimIndent()
            } else {
                """
                {
                  "models": [
                    {"name":"models/gemini-3.5-flash-lite","displayName":"Gemini 3.5 Flash-Lite","supportedGenerationMethods":["generateContent"]},
                    {"name":"models/imagen-3.0-generate-002","displayName":"Imagen 3","supportedGenerationMethods":["generateContent"]},
                    {"name":"models/gemini-2.5-flash-preview-tts","displayName":"TTS","supportedGenerationMethods":["generateContent"]}
                  ],
                  "nextPageToken": "p2"
                }
                """.trimIndent()
            }
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, json.toByteArray().size.toLong())
            ex.responseBody.use { it.write(json.toByteArray()) }
        }

        val provider = GeminiProvider(
            ProviderConfig(ProviderType.GEMINI, "gemini-4-hydrogen", baseUrl, "AIzaSyFakeSecretKey1234567890abcd")
        )
        val ids = provider.listModels().map { it.id }
        assertEquals(listOf("gemini-4-hydrogen", "gemini-3.5-flash-lite", "gemini-2.0-flash", "gemma-3-27b-it"), ids)
    }

    @Test fun geminiVerifyConnectionCatchesDeprecatedInference404AndStreamsGemmaWithoutSystemInstruction() = runTest {
        val listJson = """{"models":[{"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent"]}]}"""
        server.createContext("/models") { ex ->
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, listJson.toByteArray().size.toLong())
            ex.responseBody.use { it.write(listJson.toByteArray()) }
        }
        server.createContext("/models/gemini-2.5-flash:generateContent") { ex ->
            val err = """{"error":{"code":404,"message":"This model models/gemini-2.5-flash is no longer available to new users.","status":"NOT_FOUND"}}"""
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(404, err.toByteArray().size.toLong())
            ex.responseBody.use { it.write(err.toByteArray()) }
        }

        val deprecated = GeminiProvider(
            ProviderConfig(ProviderType.GEMINI, "gemini-2.5-flash", baseUrl, "AIzaSyFakeSecretKey1234567890abcd")
        )
        val thrown = try {
            deprecated.verifyConnection()
            null
        } catch (e: ProviderException) {
            e
        }
        assertNotNull(thrown)
        assertEquals(ProviderErrorCategory.MODEL_NOT_FOUND, thrown!!.category)

        // Gemma merges system instruction into user turn cleanly
        val capturedBodies = mutableListOf<String>()
        server.createContext("/models/gemma-3-27b-it:streamGenerateContent") { ex ->
            capturedBodies += ex.requestBody.bufferedReader().readText()
            val sse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"done \\\"ok\\\"\\n\"}]},\"finishReason\":\"STOP\"}]}\n\n"
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, sse.toByteArray().size.toLong())
            ex.responseBody.use { it.write(sse.toByteArray()) }
        }
        val gemma = GeminiProvider(
            ProviderConfig(ProviderType.GEMINI, "gemma-3-27b-it", baseUrl, "AIzaSyFakeSecretKey1234567890abcd")
        )
        val out = StringBuilder()
        gemma.stream(
            messages = listOf(
                ChatMessage(ChatRole.SYSTEM, "System rules"),
                ChatMessage(ChatRole.USER, "Tap button")
            )
        ) { out.append(it) }

        assertEquals("done \"ok\"\n", out.toString())
        assertEquals(1, capturedBodies.size)
        assertFalse(capturedBodies[0].contains("systemInstruction"))
        assertFalse(capturedBodies[0].contains("thinkingConfig"))
        assertTrue(capturedBodies[0].contains("System rules"))
    }
}
