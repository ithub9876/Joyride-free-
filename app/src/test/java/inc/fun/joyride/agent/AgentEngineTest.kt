package inc.`fun`.joyride.agent

import inc.`fun`.joyride.agent.config.ProviderConfig
import inc.`fun`.joyride.agent.config.ProviderType
import inc.`fun`.joyride.agent.provider.AiProvider
import inc.`fun`.joyride.agent.provider.ChatMessage
import inc.`fun`.joyride.agent.provider.CoordinateSpace
import inc.`fun`.joyride.agent.provider.ImageFrame
import inc.`fun`.joyride.agent.provider.ModelInfo
import inc.`fun`.joyride.agent.provider.ProviderErrorCategory
import inc.`fun`.joyride.agent.provider.ProviderException
import inc.`fun`.joyride.agent.provider.StreamTiming
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AgentEngineTest {
    private class FakeProvider(
        private val turns: MutableList<Result<List<String>>>
    ) : AiProvider {
        override val config = ProviderConfig(ProviderType.GEMINI, "gemini-2.5-flash", "https://example.test", "key")
        override val coordinateSpace = CoordinateSpace.NORM_1000
        override var lastTiming = StreamTiming()
        var calls = 0

        override suspend fun stream(
            messages: List<ChatMessage>,
            images: List<ImageFrame>,
            maxTokens: Int,
            onDelta: suspend (String) -> Unit
        ) {
            lastTiming = StreamTiming()
            val idx = calls.coerceAtMost(turns.lastIndex)
            calls++
            val turn = turns[idx]
            val chunks = turn.getOrThrow()
            for (c in chunks) {
                lastTiming.markToken()
                onDelta(c)
            }
            lastTiming.markDone()
        }

        override suspend fun listModels(): List<ModelInfo> = emptyList()
        override suspend fun verifyConnection(): List<ModelInfo> = emptyList()
    }

    private class FakeEnv(
        private val changeEveryFrame: Boolean = true,
        private val riskyTarget: Boolean = false
    ) : AgentEngine.Environment {
        var tick = 0
        val executed = mutableListOf<AgentCommand>()

        override suspend fun captureObservation(space: CoordinateSpace): AgentEngine.Observation {
            tick++
            val fill = if (changeEveryFrame) (tick * 40).toByte() else 10.toByte()
            val thumb = ByteArray(ChangeGate.THUMB_WIDTH * ChangeGate.THUMB_HEIGHT) { fill }
            return AgentEngine.Observation(
                frame = ImageFrame(byteArrayOf(1, 2, 3), 540, 1080),
                grayThumb = thumb,
                accessibilitySummary = "clickable \"Action\" @(500,500)",
                screenWidth = 1080,
                screenHeight = 2160
            )
        }

        override suspend fun findNodeAt(screenX: Float, screenY: Float): ScreenNodeContext? =
            if (riskyTarget) ScreenNodeContext("Send money", "com.bank:id/send") else ScreenNodeContext("Open", "com.app:id/open")

        override suspend fun focusedNode(): ScreenNodeContext? = null

        override suspend fun executeCommand(
            command: AgentCommand,
            coordinateSpace: CoordinateSpace,
            frameWidth: Int,
            frameHeight: Int,
            screenWidth: Int,
            screenHeight: Int
        ): Boolean {
            executed += command
            return true
        }
    }

    @Test fun completesMultiStepTaskAndRetriesTransientBlip() = runTest {
        val provider = FakeProvider(
            mutableListOf(
                Result.failure(ProviderException("busy", ProviderErrorCategory.RATE_LIMIT, httpStatus = 429, retryAfterSeconds = 0.01)),
                Result.success(listOf("click 500 ", "400\n")),
                Result.success(listOf("say \"Done\"\ndone \"Opened settings\"\n"))
            )
        )
        val env = FakeEnv()
        val safety = SafetyGate(object : SafetyConfirmationRequester {
            override suspend fun requestConfirmation(summary: String) = true
        })
        var completed: String? = null
        var failed: String? = null

        AgentEngine(provider, safety, sleeper = {}).run(
            "Open Settings",
            env,
            object : AgentEngine.Observer {
                override fun onCompleted(summary: String) { completed = summary }
                override fun onFailed(reason: String) { failed = reason }
            }
        )

        assertNull(failed)
        assertEquals("Opened settings", completed)
        assertEquals(3, provider.calls)
        assertEquals(listOf(AgentCommand.Click(500f, 400f), AgentCommand.Say("Done")), env.executed)
    }

    @Test fun stopsOnRepeatedUnchangingActions() = runTest {
        val provider = FakeProvider(
            mutableListOf(Result.success(listOf("click 100 100\n")))
        )
        val env = FakeEnv(changeEveryFrame = false)
        val safety = SafetyGate(object : SafetyConfirmationRequester {
            override suspend fun requestConfirmation(summary: String) = true
        })
        var failed: String? = null

        AgentEngine(provider, safety, sleeper = {}).run(
            "Tap missing button",
            env,
            object : AgentEngine.Observer {
                override fun onCompleted(summary: String) {}
                override fun onFailed(reason: String) { failed = reason }
            }
        )

        assertNotNull(failed)
        assertTrue(failed!!.contains("repeated"))
        assertEquals(4, provider.calls)
    }

    @Test fun abortsWhenUserDeniesSafetyConfirmation() = runTest {
        val provider = FakeProvider(
            mutableListOf(Result.success(listOf("click 500 500\n")))
        )
        val env = FakeEnv(riskyTarget = true)
        val safety = SafetyGate(object : SafetyConfirmationRequester {
            override suspend fun requestConfirmation(summary: String) = false
        })
        var failed: String? = null

        AgentEngine(provider, safety, sleeper = {}).run(
            "Send payment",
            env,
            object : AgentEngine.Observer {
                override fun onCompleted(summary: String) {}
                override fun onFailed(reason: String) { failed = reason }
            }
        )

        assertTrue(env.executed.isEmpty())
        assertTrue(failed?.contains("safety confirmation") == true)
    }
}
