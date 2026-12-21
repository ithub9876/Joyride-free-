package inc.`fun`.joyride.skydive

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import inc.`fun`.joyride.agent.AccessibilityTreeSnapshot
import inc.`fun`.joyride.agent.AgentCommand
import inc.`fun`.joyride.agent.AgentEngine
import inc.`fun`.joyride.agent.CommandParser
import inc.`fun`.joyride.agent.KillSwitch
import inc.`fun`.joyride.agent.SafetyConfirmationRequester
import inc.`fun`.joyride.agent.SafetyGate
import inc.`fun`.joyride.agent.ScreenCapturer
import inc.`fun`.joyride.agent.ScreenNodeContext
import inc.`fun`.joyride.agent.VoiceInputManager
import inc.`fun`.joyride.agent.WakeWordMatcher
import inc.`fun`.joyride.agent.config.ProviderConfig
import inc.`fun`.joyride.agent.config.ProviderConfigStore
import inc.`fun`.joyride.agent.provider.CoordinateSpace
import inc.`fun`.joyride.agent.provider.ProviderFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.math.roundToInt

class SkydiveForeground : Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value

        private const val EXTRA_PROJECTION = "projection"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_TASK = "task"
        private const val ANNOUNCEMENT_MS = 4_000L
        private const val HOLD_LIMIT_MS = 8_000L
        private const val MAX_TASK_MS = 180_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var agentJob: Job? = null
    private val killSwitch = KillSwitch()

    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var capturer: ScreenCapturer? = null
    private var voiceInput: VoiceInputManager? = null
    private var target: SkydiveWindows.Target? = null

    private var serial = 0L
    private var frameCount = 0
    private var ending = false
    @Volatile
    private var manualListenRequested = false
    private val startedAt = SystemClock.elapsedRealtime()

    @Volatile
    var generation: Long = -1L
        private set

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            end("Screen locked")
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            end()
            stopSelf()
            return START_NOT_STICKY
        }
        if (active != null) return START_NOT_STICKY

        val projection = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_PROJECTION, Intent::class.java) }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_OK) ?: Activity.RESULT_OK
        val task = intent?.getStringExtra(EXTRA_TASK)
        val access = SkydiveWindows.instance
        if (access == null || projection == null || task == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val configStore = ProviderConfigStore(this)
        val providerConfig = configStore.currentConfig()
        if (!configStore.isConfigured || !providerConfig.isReady()) {
            MainActivity.update("Configure an AI provider before starting.")
            stopSelf()
            return START_NOT_STICKY
        }

        ax = access
        ax.dismissEndAlert()
        killSwitch.reset()

        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(
            NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val stopPending = PendingIntent.getService(
            this,
            0,
            Intent(this, javaClass).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE
        )
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val note = Notification.Builder(this, "session")
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active))
            .setContentText(
                if (hasMic) getString(R.string.session_standby_note)
                else "Tap to stop sharing and control"
            )
            .setContentIntent(stopPending)
            .setOngoing(true)
            .build()

        val fgType = if (hasMic) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        startForeground(1, note, fgType)
        current.value = this
        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(
                ax = ax,
                announcementMs = ANNOUNCEMENT_MS,
                onIslandTapListen = {
                    manualListenRequested = true
                    voiceInput?.cancel()
                },
                onIslandTapStop = { end() }
            )
            gesture = SkydiveGesture(ax, screen, controls!!, HOLD_LIMIT_MS)
            capturer = ScreenCapturer(
                context = this,
                resultCode = resultCode,
                projectionData = projection,
                screenWidth = screen.width(),
                screenHeight = screen.height(),
                onStopped = { main.post { end("Screen sharing stopped") } }
            )
            voiceInput = VoiceInputManager(this)
            StartWidget.refresh(this)
            MainActivity.update(getString(R.string.connecting))

            agentJob = serviceScope.launch {
                runContinuousSession(initialTypedTask = task, config = providerConfig, hasMic = hasMic)
            }
        } catch (exc: Exception) {
            Log.e("Joyride", "Session startup failed", exc)
            end("Could not start screen sharing. Check app control and try again.")
        }

        return START_NOT_STICKY
    }

    private suspend fun runContinuousSession(
        initialTypedTask: String,
        config: ProviderConfig,
        hasMic: Boolean
    ) {
        val provider = ProviderFactory.create(config)
        val safetyRequester = object : SafetyConfirmationRequester {
            override suspend fun requestConfirmation(summary: String): Boolean {
                return withContext(Dispatchers.Main) {
                    val overlays = controls ?: return@withContext false
                    suspendCancellableCoroutine { cont ->
                        overlays.showSafetyConfirmation(summary) { allowed ->
                            if (cont.isActive) cont.resume(allowed)
                        }
                        cont.invokeOnCancellation {
                            main.post { overlays.dismissSafetyConfirmation() }
                        }
                    }
                }
            }
        }

        // If started with a typed task, run it right away first.
        if (initialTypedTask.isNotBlank()) {
            withContext(Dispatchers.Main) {
                controls?.connected(voice = false)
                controls?.setIslandState(DynamicIslandView.State.WORKING, initialTypedTask.trim())
                MainActivity.update(getString(R.string.working))
                observe()
                goHomeIfInSelf()
            }
            delay(180L)
            executeSingleTask(initialTypedTask.trim(), provider, safetyRequester)
            if (!hasMic || voiceInput?.isAvailable() != true) {
                main.post { end(reason = null, timedOut = false) }
                return
            }
        } else {
            // Voice launch: immediately greet & capture one first command, then stay in "Joyride" standby.
            withContext(Dispatchers.Main) {
                controls?.connected(voice = true)
                controls?.setIslandState(DynamicIslandView.State.LISTENING)
                MainActivity.update(getString(R.string.listening))
                observe()
                goHomeIfInSelf()
            }
            val firstCommand = captureDirectCommand()
            if (firstCommand != null) {
                val cleaned = when (val m = WakeWordMatcher.match(firstCommand)) {
                    is WakeWordMatcher.Match.WithCommand -> m.command
                    WakeWordMatcher.Match.WakeOnly -> captureDirectCommand()
                    WakeWordMatcher.Match.None -> firstCommand
                }
                if (!cleaned.isNullOrBlank()) {
                    executeSingleTask(cleaned, provider, safetyRequester)
                }
            } else if (!ending) {
                withContext(Dispatchers.Main) {
                    controls?.setIslandState(DynamicIslandView.State.NOT_LISTENING)
                }
                delay(900L)
            }
        }

        // Continuous always-on "Joyride" wake-word loop until stopped or screen locked.
        var consecutiveErrors = 0
        while (serviceScope.isActive && !ending && active === this) {
            capturer?.setPaused(true)

            if (manualListenRequested) {
                manualListenRequested = false
                delay(180L)
                val cmd = captureDirectCommand()
                if (!cmd.isNullOrBlank()) {
                    val resolved = when (val m = WakeWordMatcher.match(cmd)) {
                        is WakeWordMatcher.Match.WithCommand -> m.command
                        WakeWordMatcher.Match.WakeOnly -> captureDirectCommand()
                        WakeWordMatcher.Match.None -> cmd
                    }
                    if (!resolved.isNullOrBlank()) {
                        executeSingleTask(resolved, provider, safetyRequester)
                        continue
                    }
                }
                withContext(Dispatchers.Main) {
                    controls?.setIslandState(DynamicIslandView.State.NOT_LISTENING)
                }
                delay(900L)
                continue
            }

            withContext(Dispatchers.Main) {
                controls?.setIslandState(DynamicIslandView.State.STANDBY)
                MainActivity.update(getString(R.string.session_standby_note))
            }

            var wakePopped = false
            val outcome = voiceInput?.listenOnce(
                preferOnDevice = true,
                onRmsDb = { rms ->
                    if (wakePopped) main.post { controls?.updateIslandAudio(rms) }
                },
                onPartial = { partial ->
                    if (!wakePopped && WakeWordMatcher.match(partial) != WakeWordMatcher.Match.None) {
                        wakePopped = true
                        main.post {
                            controls?.setIslandState(DynamicIslandView.State.LISTENING)
                            ax.windowRootFeedback()
                        }
                    } else if (wakePopped) {
                        val trailing = when (val m = WakeWordMatcher.match(partial)) {
                            is WakeWordMatcher.Match.WithCommand -> m.command
                            else -> ""
                        }
                        if (trailing.isNotEmpty()) {
                            main.post { controls?.setIslandState(DynamicIslandView.State.LISTENING, trailing) }
                        }
                    }
                }
            )

            if (ending || active !== this) break
            if (manualListenRequested) continue

            when (outcome) {
                is VoiceInputManager.VoiceOutcome.Transcript -> {
                    consecutiveErrors = 0
                    when (val match = WakeWordMatcher.match(outcome.text)) {
                        is WakeWordMatcher.Match.WithCommand -> {
                            executeSingleTask(match.command, provider, safetyRequester)
                        }
                        WakeWordMatcher.Match.WakeOnly -> {
                            val followUp = captureDirectCommand()
                            if (!followUp.isNullOrBlank()) {
                                val resolved = when (val m = WakeWordMatcher.match(followUp)) {
                                    is WakeWordMatcher.Match.WithCommand -> m.command
                                    WakeWordMatcher.Match.WakeOnly -> null
                                    WakeWordMatcher.Match.None -> followUp
                                }
                                if (!resolved.isNullOrBlank()) {
                                    executeSingleTask(resolved, provider, safetyRequester)
                                } else {
                                    showNotListeningBrief()
                                }
                            } else {
                                showNotListeningBrief()
                            }
                        }
                        WakeWordMatcher.Match.None -> Unit
                    }
                }
                is VoiceInputManager.VoiceOutcome.Failure -> {
                    if (outcome.recognizerMissing ||
                        outcome.errorCode == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                    ) {
                        withContext(Dispatchers.Main) {
                            controls?.setIslandState(DynamicIslandView.State.NOT_LISTENING, outcome.reason)
                        }
                        // Stay in tap-to-listen Standby instead of killing the session.
                        while (!manualListenRequested && !ending && active === this) {
                            delay(400L)
                        }
                        continue
                    }
                    val silence = outcome.errorCode == SpeechRecognizer.ERROR_NO_MATCH ||
                        outcome.errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    if (silence) {
                        if (wakePopped) showNotListeningBrief()
                        consecutiveErrors = 0
                        delay(260L)
                    } else {
                        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(4)
                        val backoff = (350L shl consecutiveErrors).coerceAtMost(4_000L)
                        delay(backoff)
                    }
                }
                null -> break
            }
        }
    }

    private suspend fun showNotListeningBrief() {
        withContext(Dispatchers.Main) {
            controls?.setIslandState(DynamicIslandView.State.NOT_LISTENING)
        }
        delay(1_100L)
    }

    private suspend fun captureDirectCommand(): String? {
        withContext(Dispatchers.Main) {
            controls?.setIslandState(DynamicIslandView.State.LISTENING)
            MainActivity.update(getString(R.string.listening))
            ax.windowRootFeedback()
        }
        val outcome = voiceInput?.listenOnce(
            preferOnDevice = false,
            onRmsDb = { rms -> main.post { controls?.updateIslandAudio(rms) } },
            onPartial = { partial ->
                main.post { controls?.setIslandState(DynamicIslandView.State.LISTENING, partial) }
            }
        )
        return when (outcome) {
            is VoiceInputManager.VoiceOutcome.Transcript -> outcome.text
            else -> null
        }
    }

    private suspend fun executeSingleTask(
        task: String,
        provider: inc.`fun`.joyride.agent.provider.AiProvider,
        safetyRequester: SafetyConfirmationRequester
    ) {
        capturer?.setPaused(false)
        killSwitch.reset()

        val movedHome = withContext(Dispatchers.Main) {
            controls?.dismissGreeting()
            controls?.setIslandState(DynamicIslandView.State.WORKING, task)
            MainActivity.update(getString(R.string.working))
            observe()
            goHomeIfInSelf()
        }
        if (movedHome) delay(160L)

        val engine = AgentEngine(
            provider = provider,
            safetyGate = SafetyGate(safetyRequester, killSwitch),
            maxSessionMs = MAX_TASK_MS
        )

        val env = object : AgentEngine.Environment {
            override suspend fun captureObservation(space: CoordinateSpace): AgentEngine.Observation? {
                val cap = capturer ?: return null
                val captured = cap.awaitFreshFrame(timeoutMs = 1_400L) ?: return null
                frameCount++
                val snap = withContext(Dispatchers.Main) {
                    observe()
                    val bounds = Rect(screen)
                    AccessibilityTreeSnapshot.capture(
                        ax = ax,
                        screen = bounds,
                        space = space,
                        frameWidth = captured.frame.width,
                        frameHeight = captured.frame.height
                    )
                }
                return AgentEngine.Observation(
                    frame = captured.frame,
                    grayThumb = captured.grayThumb,
                    accessibilitySummary = snap.summaryText,
                    screenWidth = screen.width(),
                    screenHeight = screen.height()
                )
            }

            override suspend fun findNodeAt(screenX: Float, screenY: Float): ScreenNodeContext? =
                withContext(Dispatchers.Main) {
                    AccessibilityTreeSnapshot.findNodeAt(ax, screenX, screenY)
                }

            override suspend fun focusedNode(): ScreenNodeContext? =
                withContext(Dispatchers.Main) {
                    val root = runCatching { ax.rootInActiveWindow }.getOrNull() ?: return@withContext null
                    val focused = runCatching {
                        root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
                    }.getOrNull() ?: return@withContext null
                    AccessibilityTreeSnapshot.toContext(focused)
                }

            override suspend fun executeCommand(
                command: AgentCommand,
                coordinateSpace: CoordinateSpace,
                frameWidth: Int,
                frameHeight: Int,
                screenWidth: Int,
                screenHeight: Int
            ): Boolean = withContext(Dispatchers.Main) {
                dispatchCommand(command, coordinateSpace, frameWidth, frameHeight, screenWidth, screenHeight)
            }
        }

        var completionSummary: String? = null
        var failureReason: String? = null

        engine.run(
            task = task,
            env = env,
            observer = object : AgentEngine.Observer {
                override fun onStatus(message: String) {
                    main.post {
                        controls?.setIslandState(DynamicIslandView.State.WORKING, message)
                        MainActivity.update(message)
                    }
                }

                override fun onCompleted(summary: String) {
                    completionSummary = summary
                }

                override fun onFailed(reason: String) {
                    failureReason = reason
                }
            }
        )

        if (ending || active !== this) return

        capturer?.setPaused(true)
        withContext(Dispatchers.Main) {
            target = null
            controls?.targetChanged(false)
            if (completionSummary != null) {
                val msg = completionSummary!!.ifBlank { getString(R.string.island_done) }
                controls?.setIslandState(DynamicIslandView.State.DONE, msg)
                MainActivity.update(msg)
            } else if (failureReason != null) {
                controls?.setIslandState(DynamicIslandView.State.NOT_LISTENING, failureReason)
                MainActivity.update(failureReason)
            }
        }
        delay(1_600L)
    }

    private fun goHomeIfInSelf(): Boolean {
        val currentPkg = runCatching { ax.rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (currentPkg == packageName) {
            ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            return true
        }
        return false
    }

    private fun SkydiveWindows.windowRootFeedback() {
        controls?.performWakeHaptic()
    }

    private suspend fun dispatchCommand(
        cmd: AgentCommand,
        space: CoordinateSpace,
        frameW: Int,
        frameH: Int,
        screenW: Int,
        screenH: Int
    ): Boolean {
        if (active !== this || ending) return false
        observe()
        val g = gesture ?: return false

        fun toFrameCoords(rawX: Float, rawY: Float): Pair<Int, Int> {
            val sx = CommandParser.scaleCoordinate(rawX, space, frameW, screenW)
            val sy = CommandParser.scaleCoordinate(rawY, space, frameH, screenH)
            val fx = ((sx / screenW.coerceAtLeast(1)) * frameW).roundToInt().coerceIn(0, (frameW - 1).coerceAtLeast(0))
            val fy = ((sy / screenH.coerceAtLeast(1)) * frameH).roundToInt().coerceIn(0, (frameH - 1).coerceAtLeast(0))
            return fx to fy
        }

        suspend fun runGesture(method: String, params: JSONObject): Boolean =
            suspendCancellableCoroutine { cont ->
                g.apply(method, params, frameW, frameH) { ok ->
                    if (cont.isActive) cont.resume(ok)
                }
            }

        return when (cmd) {
            is AgentCommand.Move -> {
                val (fx, fy) = toFrameCoords(cmd.x, cmd.y)
                runGesture("skydive_cursor", JSONObject().put("x", fx).put("y", fy))
            }
            is AgentCommand.Click -> {
                val (fx, fy) = toFrameCoords(cmd.x, cmd.y)
                val p = JSONObject().put("x", fx).put("y", fy)
                if (cmd.longPress) p.put("mouse_button", "right")
                runGesture("click", p)
            }
            is AgentCommand.DoubleClick -> {
                val (fx, fy) = toFrameCoords(cmd.x, cmd.y)
                val p = JSONObject().put("x", fx).put("y", fy)
                val first = runGesture("click", p)
                if (first) {
                    delay(60L)
                    runGesture("click", p)
                } else false
            }
            is AgentCommand.Drag -> {
                val (x1, y1) = toFrameCoords(cmd.x1, cmd.y1)
                val (x2, y2) = toFrameCoords(cmd.x2, cmd.y2)
                runGesture(
                    "drag",
                    JSONObject().put("from_x", x1).put("from_y", y1).put("to_x", x2).put("to_y", y2)
                )
            }
            is AgentCommand.Scroll -> {
                val (x1, y1) = toFrameCoords(cmd.x, cmd.y)
                val (dxFrame, dyFrame) = when (space) {
                    CoordinateSpace.NORM_1000 ->
                        ((cmd.dx / 1000f) * frameW).roundToInt() to ((cmd.dy / 1000f) * frameH).roundToInt()
                    CoordinateSpace.PIXEL -> cmd.dx.roundToInt() to cmd.dy.roundToInt()
                }
                val x2 = (x1 - dxFrame).coerceIn(0, (frameW - 1).coerceAtLeast(0))
                val y2 = (y1 - dyFrame).coerceIn(0, (frameH - 1).coerceAtLeast(0))
                runGesture(
                    "drag",
                    JSONObject().put("from_x", x1).put("from_y", y1).put("to_x", x2).put("to_y", y2)
                )
            }
            is AgentCommand.TypeText -> {
                controls?.dismissGreeting()
                val currentTarget = target ?: return false
                SkydiveEditor.apply(ax, currentTarget, JSONObject(), cmd.text)
            }
            is AgentCommand.PressKey -> {
                controls?.dismissGreeting()
                val currentTarget = target ?: return false
                SkydiveEditor.apply(ax, currentTarget, JSONObject().put("key", cmd.key), null)
            }
            is AgentCommand.Back -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            is AgentCommand.Home -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            is AgentCommand.Apps -> {
                val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                val pkg = home?.activityInfo?.packageName ?: return false
                runCatching {
                    ax.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
            }
            is AgentCommand.Say -> controls?.announce(cmd.message) == true
            is AgentCommand.Wait, is AgentCommand.Done, is AgentCommand.Fail -> true
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this || !::screen.isInitialized) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            screen.set(bounds)
            capturer?.resize(screen.width(), screen.height())
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
    }

    fun end(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this || ending) return
        ending = true
        current.value = null
        killSwitch.trigger()
        agentJob?.cancel()
        voiceInput?.cancel()
        ax.clearBinding()
        generation = -1L
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        runCatching { unregisterReceiver(screenOffReceiver) }
        capturer?.close()
        capturer = null

        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Joyride", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        controls = null

        StartWidget.refresh(this)
        if (reason == null && frameCount > 0) {
            StartWidget.sessionCompleted(this)
        }
        if (reason != null) {
            MainActivity.update(reason)
            if (!pillShown) {
                Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
            }
        }
        Log.i("Joyride", "${reason ?: "Session ended"} · $frameCount captures · ${SystemClock.elapsedRealtime() - startedAt} ms")
        stopForeground(STOP_FOREGROUND_REMOVE)
        serviceScope.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
