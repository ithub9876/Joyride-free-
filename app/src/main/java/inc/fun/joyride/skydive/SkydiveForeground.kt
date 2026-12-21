package inc.`fun`.joyride.skydive

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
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
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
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
import inc.`fun`.joyride.agent.LocalFastPath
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

class SkydiveForeground : Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value

        private const val EXTRA_PROJECTION = "projection"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_TASK = "task"
        private const val ANNOUNCEMENT_MS = 3_000L
        private const val HOLD_LIMIT_MS = 8_000L
        private const val MAX_TASK_MS = 180_000L
        private const val FOLLOW_UP_DIRECT_WINDOW_MS = 10_000L
    }

    private sealed interface CoordinatorEvent {
        data class RunTask(val task: String) : CoordinatorEvent
        data object StopCurrentTask : CoordinatorEvent
    }

    private val main = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var coordinatorJob: Job? = null
    private var voiceLoopJob: Job? = null
    @Volatile
    private var activeTaskJob: Job? = null
    private val events = Channel<CoordinatorEvent>(Channel.UNLIMITED)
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
    private var lastActivityAtMs = 0L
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
            controls = SkydiveOverlays(ax, ANNOUNCEMENT_MS)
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
            lastActivityAtMs = SystemClock.elapsedRealtime()
            StartWidget.refresh(this)
            MainActivity.update(getString(R.string.connecting))

            startLiveSession(initialTypedTask = task, config = providerConfig, hasMic = hasMic)
        } catch (exc: Exception) {
            Log.e("Joyride", "Session startup failed", exc)
            end("Could not start screen sharing. Check app control and try again.")
        }

        return START_NOT_STICKY
    }

    private fun startLiveSession(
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

        coordinatorJob = serviceScope.launch {
            for (ev in events) {
                if (ending || active !== this@SkydiveForeground) break
                // Always preempt any running task cleanly before launching the next one.
                killSwitch.trigger()
                withContext(Dispatchers.Main) { gesture?.cancel() }
                activeTaskJob?.cancelAndJoin()
                activeTaskJob = null
                killSwitch.reset()

                when (ev) {
                    CoordinatorEvent.StopCurrentTask -> {
                        capturer?.setPaused(true)
                        lastActivityAtMs = SystemClock.elapsedRealtime()
                        withContext(Dispatchers.Main) {
                            target = null
                            controls?.targetChanged(false)
                            controls?.announce("Stopped")
                            MainActivity.update(getString(R.string.session_standby_note))
                        }
                    }
                    is CoordinatorEvent.RunTask -> {
                        if (ending || active !== this@SkydiveForeground) break
                        lastActivityAtMs = SystemClock.elapsedRealtime()
                        val job = serviceScope.launch {
                            executeSingleTask(ev.task, provider, safetyRequester)
                        }
                        activeTaskJob = job
                    }
                }
            }
        }

        if (initialTypedTask.isNotBlank()) {
            serviceScope.launch {
                withContext(Dispatchers.Main) {
                    controls?.connected(voice = false)
                    observe()
                }
                events.trySend(CoordinatorEvent.RunTask(initialTypedTask.trim()))
                if (!hasMic || voiceInput?.isAvailable() != true) {
                    activeTaskJob?.join()
                    // Wait one beat for task startup if coordinator just launched it.
                    while (activeTaskJob == null && !ending && serviceScope.isActive) {
                        delay(40L)
                    }
                    activeTaskJob?.join()
                    if (!ending) main.post { end(reason = null, timedOut = false) }
                }
            }
        } else {
            serviceScope.launch {
                withContext(Dispatchers.Main) {
                    controls?.connected(voice = true)
                    MainActivity.update(getString(R.string.listening))
                    observe()
                }
            }
        }

        if (hasMic && voiceInput?.isAvailable() == true) {
            voiceLoopJob = serviceScope.launch {
                runConcurrentVoiceLoop()
            }
        }
    }

    private suspend fun runConcurrentVoiceLoop() {
        val audioManager = getSystemService(AudioManager::class.java)
        var consecutiveErrors = 0

        while (serviceScope.isActive && !ending && active === this) {
            val taskRunning = activeTaskJob?.isActive == true
            val withinFollowUpWindow =
                SystemClock.elapsedRealtime() - lastActivityAtMs < FOLLOW_UP_DIRECT_WINDOW_MS

            // If idle past the follow-up window and a podcast/music is playing, wait quietly with
            // non-focus AudioRecord energy detection so background media is never ducked.
            if (!taskRunning && !withinFollowUpWindow && audioManager?.isMusicActive == true) {
                capturer?.setPaused(true)
                val woke = awaitVoiceWhileMediaPlays(audioManager)
                if (!woke || ending || active !== this) {
                    delay(200L)
                    continue
                }
            }

            val preferOnDevice = !taskRunning && !withinFollowUpWindow
            val outcome = voiceInput?.listenOnce(
                preferOnDevice = preferOnDevice,
                commitOnPause = true
            )
            if (ending || active !== this) break

            when (outcome) {
                is VoiceInputManager.VoiceOutcome.Transcript -> {
                    consecutiveErrors = 0
                    lastActivityAtMs = SystemClock.elapsedRealtime()
                    when (val intent = WakeWordMatcher.resolveIntent(outcome.text)) {
                        WakeWordMatcher.SpokenIntent.Ignore -> Unit
                        WakeWordMatcher.SpokenIntent.WakeOnly -> {
                            withContext(Dispatchers.Main) {
                                controls?.announce(getString(R.string.listening))
                                MainActivity.update(getString(R.string.listening))
                            }
                        }
                        WakeWordMatcher.SpokenIntent.StopCurrentTask -> {
                            if (activeTaskJob?.isActive == true) {
                                killSwitch.trigger()
                                events.trySend(CoordinatorEvent.StopCurrentTask)
                            }
                        }
                        WakeWordMatcher.SpokenIntent.EndSession -> {
                            main.post { end("Stopped") }
                            return
                        }
                        is WakeWordMatcher.SpokenIntent.RunTask -> {
                            killSwitch.trigger()
                            withContext(Dispatchers.Main) {
                                controls?.dismissGreeting()
                                controls?.announce(intent.task)
                            }
                            events.trySend(CoordinatorEvent.RunTask(intent.task))
                        }
                    }
                }
                is VoiceInputManager.VoiceOutcome.Failure -> {
                    if (outcome.recognizerMissing ||
                        outcome.errorCode == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                    ) {
                        main.post { end(outcome.reason) }
                        return
                    }
                    val silence = outcome.errorCode == SpeechRecognizer.ERROR_NO_MATCH ||
                        outcome.errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                        outcome.errorCode == -1
                    if (silence) {
                        consecutiveErrors = 0
                        delay(150L)
                    } else {
                        consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(4)
                        delay((280L shl consecutiveErrors).coerceAtMost(3_200L))
                    }
                }
                null -> break
            }
        }
    }

    /**
     * Passive AudioRecord listener used when idle while a podcast/music is playing so we never duck
     * media with repeated SpeechRecognizer restarts. Returns true if media stopped or clear speech
     * onset was detected.
     */
    @SuppressLint("MissingPermission")
    private suspend fun awaitVoiceWhileMediaPlays(audioManager: AudioManager): Boolean =
        withContext(Dispatchers.IO) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                while (currentCoroutineContext().isActive && !ending && audioManager.isMusicActive) {
                    delay(400L)
                }
                return@withContext !ending
            }

            val rate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                while (currentCoroutineContext().isActive && !ending && audioManager.isMusicActive) {
                    delay(400L)
                }
                return@withContext !ending
            }

            val record = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, rate / 2)
                )
            }.getOrNull()

            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                record?.release()
                while (currentCoroutineContext().isActive && !ending && audioManager.isMusicActive) {
                    delay(400L)
                }
                return@withContext !ending
            }

            val buf = ShortArray(rate / 25) // 40ms chunks
            var baseline = 420.0
            var hotFrames = 0
            try {
                record.startRecording()
                while (currentCoroutineContext().isActive && !ending && active === this@SkydiveForeground) {
                    if (!audioManager.isMusicActive) {
                        return@withContext true
                    }
                    val read = record.read(buf, 0, buf.size)
                    if (read <= 0) {
                        delay(40L)
                        continue
                    }
                    var peak = 0
                    for (i in 0 until read) {
                        val s = abs(buf[i].toInt())
                        if (s > peak) peak = s
                    }
                    baseline = baseline * 0.95 + minOf(peak.toDouble(), baseline * 1.6) * 0.05
                    val threshold = maxOf(950.0, baseline * 1.9)
                    if (peak > threshold) {
                        hotFrames++
                        if (hotFrames >= 2) {
                            return@withContext true
                        }
                    } else {
                        hotFrames = 0
                    }
                }
                false
            } catch (_: Throwable) {
                false
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
            }
        }

    private suspend fun executeSingleTask(
        task: String,
        provider: inc.`fun`.joyride.agent.provider.AiProvider,
        safetyRequester: SafetyConfirmationRequester
    ) {
        try {
            var effectiveTask = task
            val quick = withContext(Dispatchers.Main) {
                LocalFastPath.tryExecute(this@SkydiveForeground, ax, task)
            }
            when (quick) {
                is LocalFastPath.ExecutionResult.Completed -> {
                    lastActivityAtMs = SystemClock.elapsedRealtime()
                    withContext(Dispatchers.Main) {
                        controls?.dismissGreeting()
                        controls?.announce(quick.summary)
                        MainActivity.update(quick.summary)
                    }
                    return
                }
                is LocalFastPath.ExecutionResult.PreLaunched -> {
                    effectiveTask = quick.remainingTask
                    withContext(Dispatchers.Main) {
                        controls?.dismissGreeting()
                        controls?.announce("Opening ${quick.appLabel}")
                        MainActivity.update(getString(R.string.working))
                    }
                    delay(200L)
                }
                null -> {
                    val movedHome = withContext(Dispatchers.Main) {
                        controls?.dismissGreeting()
                        MainActivity.update(getString(R.string.working))
                        observe()
                        goHomeIfInSelf()
                    }
                    if (movedHome) delay(140L)
                }
            }

            capturer?.setPaused(false)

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
                task = effectiveTask,
                env = env,
                observer = object : AgentEngine.Observer {
                    override fun onStatus(message: String) {
                        main.post {
                            controls?.announce(message)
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

            if (ending || active !== this || killSwitch.aborted) return

            lastActivityAtMs = SystemClock.elapsedRealtime()
            capturer?.setPaused(true)
            withContext(Dispatchers.Main) {
                target = null
                controls?.targetChanged(false)
                if (completionSummary != null) {
                    val msg = completionSummary!!.trim()
                    if (msg.isNotEmpty()) {
                        controls?.announce(msg)
                        MainActivity.update(msg)
                    }
                } else if (failureReason != null) {
                    controls?.announce(failureReason!!)
                    MainActivity.update(failureReason!!)
                }
            }
        } catch (c: CancellationException) {
            throw c
        } finally {
            capturer?.setPaused(true)
        }
    }

    private fun goHomeIfInSelf(): Boolean {
        val currentPkg = runCatching { ax.rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (currentPkg == packageName) {
            ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            return true
        }
        return false
    }

    private suspend fun dispatchCommand(
        cmd: AgentCommand,
        space: CoordinateSpace,
        frameW: Int,
        frameH: Int,
        screenW: Int,
        screenH: Int
    ): Boolean {
        if (active !== this || ending || killSwitch.aborted) return false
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
        events.close()
        voiceLoopJob?.cancel()
        coordinatorJob?.cancel()
        activeTaskJob?.cancel()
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
