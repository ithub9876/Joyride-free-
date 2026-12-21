package inc.`fun`.joyride.agent

import inc.`fun`.joyride.agent.provider.AiProvider
import inc.`fun`.joyride.agent.provider.ChatMessage
import inc.`fun`.joyride.agent.provider.ChatRole
import inc.`fun`.joyride.agent.provider.CoordinateSpace
import inc.`fun`.joyride.agent.provider.ImageFrame
import inc.`fun`.joyride.agent.provider.ProviderException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToLong

class AgentEngine(
    private val provider: AiProvider,
    private val safetyGate: SafetyGate,
    private val changeGate: ChangeGate = ChangeGate(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val maxSteps: Int = 24,
    private val maxSessionMs: Long = 180_000L
) {
    data class Observation(
        val frame: ImageFrame,
        val grayThumb: ByteArray?,
        val accessibilitySummary: String,
        val screenWidth: Int,
        val screenHeight: Int
    )

    interface Environment {
        suspend fun captureObservation(space: CoordinateSpace): Observation?
        suspend fun findNodeAt(screenX: Float, screenY: Float): ScreenNodeContext?
        suspend fun focusedNode(): ScreenNodeContext?
        suspend fun executeCommand(
            command: AgentCommand,
            coordinateSpace: CoordinateSpace,
            frameWidth: Int,
            frameHeight: Int,
            screenWidth: Int,
            screenHeight: Int
        ): Boolean
    }

    interface Observer {
        fun onTurnStarted(step: Int) {}
        fun onCommandParsed(command: AgentCommand) {}
        fun onStatus(message: String) {}
        fun onCompleted(summary: String)
        fun onFailed(reason: String)
    }

    suspend fun run(
        task: String,
        env: Environment,
        observer: Observer
    ) {
        val cleanTask = task.trim()
        if (cleanTask.isEmpty()) {
            observer.onFailed("No task provided.")
            return
        }

        val startedAt = clockMs()
        val turnLogs = ArrayDeque<String>()
        var lastTurnSignature = ""
        var repeatCount = 0
        var lastScreenChanged = true

        for (step in 1..maxSteps) {
            currentCoroutineContext().ensureActive()
            if (safetyGate.killSwitch.aborted) {
                observer.onFailed("Stopped.")
                return
            }
            if (clockMs() - startedAt >= maxSessionMs) {
                observer.onFailed("Reached maximum session duration.")
                return
            }

            observer.onTurnStarted(step)
            val obs = env.captureObservation(provider.coordinateSpace)
            if (obs == null) {
                observer.onFailed("Screen capture became unavailable.")
                return
            }

            val gateNote = obs.grayThumb?.let { thumb ->
                val dec = changeGate.check(thumb, clockMs())
                lastScreenChanged = dec.changed
                if (step > 1 && !dec.changed) {
                    "Note: Screen visual pixels did not noticeably change after the last step."
                } else {
                    ""
                }
            } ?: ""

            val messages = buildMessages(
                task = cleanTask,
                step = step,
                obs = obs,
                turnLogs = turnLogs,
                gateNote = gateNote,
                lastScreenChanged = lastScreenChanged
            )

            val rawReply = StringBuilder()
            val executed = mutableListOf<AgentCommand>()
            var terminalCommand: AgentCommand? = null
            var safetyAborted = false

            val streamOk = runWithBlipRetry(observer) {
                rawReply.setLength(0)
                val lineBuffer = StreamLineBuffer()

                suspend fun processLine(line: String): Boolean {
                    val cmd = CommandParser.parseLine(line) ?: return true
                    observer.onCommandParsed(cmd)
                    when (cmd) {
                        is AgentCommand.Done -> {
                            terminalCommand = cmd
                            return false
                        }
                        is AgentCommand.Fail -> {
                            terminalCommand = cmd
                            return false
                        }
                        else -> Unit
                    }

                    val targetNode = resolveTargetNode(cmd, env, obs)
                    val focusedNode = if (needsFocusedNodeCheck(cmd)) env.focusedNode() else null
                    val allowed = safetyGate.checkAndConfirm(
                        command = cmd,
                        screenText = obs.accessibilitySummary,
                        targetNode = targetNode,
                        focusedNode = focusedNode
                    )
                    if (!allowed) {
                        safetyAborted = true
                        return false
                    }

                    if (cmd is AgentCommand.Wait) {
                        sleeper(cmd.durationMs)
                        executed.add(cmd)
                        return true
                    }

                    val ok = env.executeCommand(
                        command = cmd,
                        coordinateSpace = provider.coordinateSpace,
                        frameWidth = obs.frame.width,
                        frameHeight = obs.frame.height,
                        screenWidth = obs.screenWidth,
                        screenHeight = obs.screenHeight
                    )
                    if (cmd is AgentCommand.Say) {
                        observer.onStatus(cmd.message)
                    }
                    executed.add(cmd)
                    if (!ok && cmd !is AgentCommand.Move) {
                        turnLogs.addLast("Step $step: ${cmd.signature} -> failed to dispatch")
                    }
                    sleeper(COMMAND_GAP_MS)
                    return true
                }

                var haltEarly = false
                provider.stream(
                    messages = messages,
                    images = listOf(obs.frame),
                    maxTokens = 320
                ) { delta ->
                    if (haltEarly || safetyGate.killSwitch.aborted) return@stream
                    rawReply.append(delta)
                    for (line in lineBuffer.pushDelta(delta)) {
                        if (!processLine(line)) {
                            haltEarly = true
                            break
                        }
                    }
                }
                if (!haltEarly && !safetyGate.killSwitch.aborted) {
                    for (line in lineBuffer.flush(skipPartialIfTruncated = provider.lastTiming.truncated)) {
                        if (!processLine(line)) break
                    }
                }
            }

            if (!streamOk) return
            if (safetyGate.killSwitch.aborted) {
                observer.onFailed("Stopped.")
                return
            }
            if (safetyAborted) {
                observer.onFailed("Action cancelled by user safety confirmation.")
                return
            }

            when (val end = terminalCommand) {
                is AgentCommand.Done -> {
                    observer.onCompleted(end.summary)
                    return
                }
                is AgentCommand.Fail -> {
                    observer.onFailed(end.reason)
                    return
                }
                else -> Unit
            }

            val turnSig = if (executed.isEmpty()) "noop" else executed.joinToString(";") { it.signature }
            if (turnSig == lastTurnSignature && !lastScreenChanged) {
                repeatCount++
                if (repeatCount >= 3) {
                    observer.onFailed("Stopped because the agent repeated the same action without progress.")
                    return
                }
            } else {
                lastTurnSignature = turnSig
                repeatCount = if (executed.isEmpty()) 1 else 0
            }

            val summaryLine = if (executed.isEmpty()) {
                "Step $step: model produced no executable command (reply=${rawReply.toString().take(80).replace('\n', ' ')})"
            } else {
                "Step $step ran: ${executed.joinToString(", ") { it.signature }}"
            }
            turnLogs.addLast(summaryLine)
            while (turnLogs.size > MAX_HISTORY_TURNS) turnLogs.removeFirst()

            sleeper(TURN_SETTLE_MS)
        }

        observer.onFailed("Reached the maximum number of steps ($maxSteps).")
    }

    private suspend fun runWithBlipRetry(
        observer: Observer,
        block: suspend () -> Unit
    ): Boolean {
        var attempt = 0
        while (true) {
            try {
                block()
                return true
            } catch (c: CancellationException) {
                throw c
            } catch (exc: ProviderException) {
                if (exc.isTransientBlip() && attempt < MAX_BLIP_RETRIES && !safetyGate.killSwitch.aborted) {
                    attempt++
                    val waitSec = (exc.retryAfterSeconds ?: 1.2).coerceIn(0.4, 5.0)
                    observer.onStatus("Retrying connection (${attempt}/$MAX_BLIP_RETRIES)…")
                    sleeper((waitSec * 1000.0).roundToLong())
                    continue
                }
                observer.onFailed(exc.message ?: "Provider request failed.")
                return false
            } catch (t: Throwable) {
                observer.onFailed(t.message ?: "Unexpected agent error.")
                return false
            }
        }
    }

    private fun needsFocusedNodeCheck(cmd: AgentCommand): Boolean = when (cmd) {
        is AgentCommand.Click,
        is AgentCommand.DoubleClick,
        is AgentCommand.TypeText,
        is AgentCommand.PressKey -> true
        else -> false
    }

    private suspend fun resolveTargetNode(
        cmd: AgentCommand,
        env: Environment,
        obs: Observation
    ): ScreenNodeContext? {
        val (nx, ny) = when (cmd) {
            is AgentCommand.Click -> cmd.x to cmd.y
            is AgentCommand.DoubleClick -> cmd.x to cmd.y
            else -> return null
        }
        val sx = CommandParser.scaleCoordinate(nx, provider.coordinateSpace, obs.frame.width, obs.screenWidth)
        val sy = CommandParser.scaleCoordinate(ny, provider.coordinateSpace, obs.frame.height, obs.screenHeight)
        return env.findNodeAt(sx, sy)
    }

    private fun buildMessages(
        task: String,
        step: Int,
        obs: Observation,
        turnLogs: ArrayDeque<String>,
        gateNote: String,
        lastScreenChanged: Boolean
    ): List<ChatMessage> {
        val system = ChatMessage(
            role = ChatRole.SYSTEM,
            content = AgentPrompts.buildSystemPrompt(
                coordinateSpace = provider.coordinateSpace,
                screenWidth = obs.frame.width,
                screenHeight = obs.frame.height
            )
        )
        val historyBlock = if (turnLogs.isEmpty()) "" else buildString {
            append("Recent steps:\n")
            for (entry in turnLogs) append("- ").append(entry).append('\n')
        }
        val a11yBlock = if (obs.accessibilitySummary.isBlank()) {
            "Visible accessibility elements: unavailable"
        } else {
            "Visible accessibility elements:\n${obs.accessibilitySummary}"
        }
        val userPrompt = buildString {
            append("Goal: ").append(task).append("\n")
            append("Step: ").append(step).append('/').append(maxSteps).append("\n")
            if (historyBlock.isNotEmpty()) append(historyBlock).append("\n")
            if (gateNote.isNotEmpty()) append(gateNote).append("\n")
            if (step > 1 && !lastScreenChanged) {
                append("If the previous action did nothing, try a different element, swipe/scroll, or use apps/home/back.\n")
            }
            append(a11yBlock).append("\n\n")
            append("Respond with the next command line(s) only.")
        }
        return listOf(system, ChatMessage(ChatRole.USER, userPrompt))
    }

    companion object {
        private const val MAX_HISTORY_TURNS = 8
        private const val MAX_BLIP_RETRIES = 2
        private const val COMMAND_GAP_MS = 30L
        private const val TURN_SETTLE_MS = 100L
    }
}
