package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import inc.`fun`.joyride.agent.config.ProviderConfigStore
import inc.`fun`.joyride.art.HomeView
import inc.`fun`.joyride.art.SetupView
import inc.`fun`.joyride.art.WelcomeView
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private enum class Page { WELCOME, SIGN_IN, ACCESS, HOME }
    private enum class AccessStep { INTRO, GUIDE, RETRY }

    private val providerStore by lazy { ProviderConfigStore(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = goBack()
    }

    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page

    private var unwrapped = false
    private var accessStep = AccessStep.INTRO
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var pendingTask: String? = null
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null
    private var glPaused = false

    override fun onCreate(state: Bundle?) {
        inc.`fun`.joyride.art.warmUpSetupArt()
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or
                        WindowInsets.Type.ime()
                )
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2)
                    .coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        onBackPressedDispatcher.addCallback(this, back)

        unwrapped = state?.getBoolean("unwrapped") == true
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        pendingTask = state?.getString("pendingTask")
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)

        val saved = state?.getString("page")?.let(Page::valueOf)
        show(
            when {
                live -> Page.HOME
                saved != null -> saved
                !setup.getBoolean("welcomed", false) -> Page.WELCOME
                !providerStore.isConfigured -> Page.SIGN_IN
                !setup.getBoolean("finished", false) -> Page.ACCESS
                else -> Page.HOME
            }
        )
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putString("pendingTask", pendingTask)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.SIGN_IN && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(
                context = this,
                access = false,
                back = ::goBack,
                primary = {
                    if (providerStore.isConfigured) show(Page.ACCESS) else openProviderSetup()
                },
                skip = {}
            )
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(
                context = this,
                start = {
                    if (live) SkydiveForeground.active?.end() else startVoice()
                },
                options = ::options,
                configureProvider = ::openProviderSetup
            )
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        back.isEnabled = (next == Page.SIGN_IN || next == Page.ACCESS)
        refresh()
    }

    private fun goBack() {
        when (page) {
            Page.SIGN_IN -> {
                unwrapped = true
                show(Page.WELCOME)
            }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else show(Page.SIGN_IN)
                }
            }
            else -> Unit
        }
    }

    private fun refresh() {
        if ((page == Page.ACCESS || page == Page.HOME) && !providerStore.isConfigured && !live) {
            pendingStart = false
            pendingTask = null
            controlsWait.deadline = 0L
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) {
            return finishSetup()
        }
        when (val view = current) {
            is SetupView -> if (page == Page.SIGN_IN) {
                val cfg = providerStore.currentConfig()
                val ready = providerStore.isConfigured
                val title = if (ready) "AI provider ready" else "Choose an AI provider"
                val notice = getString(R.string.sharing_notice, cfg.disclosureVendor())
                view.show(
                    title = title,
                    body = notice,
                    button = if (ready) "Continue" else getString(R.string.configure_provider_cta),
                    canSkip = false,
                    busy = false,
                    secondaryLabel = if (ready) getString(R.string.switch_account) else null,
                    onSecondary = if (ready) ::openProviderSetup else null
                )
            } else {
                val title = "I can use any app you ask me to"
                val controlsName = getString(R.string.controls_name)
                if (controlsEnabled) {
                    view.show(title, "You can turn off $controlsName in Accessibility at any time.", "Continue")
                } else if (accessStep != AccessStep.INTRO) {
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide, accessGuide)
                } else {
                    view.show(
                        title,
                        getString(R.string.enable_controls, controlsName),
                        "Enable app access",
                        canSkip = true
                    )
                }
            }
            is HomeView -> {
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> proceedAfterControlsReady()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            pendingTask = null
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait) else message
                val summary = if (providerStore.isConfigured) providerStore.currentConfig().summaryLabel() else null
                view.show(
                    live = live,
                    pending = pendingStart,
                    message = status,
                    providerSummary = summary,
                    addWidget = if (offerWidget) ::addWidget else null
                )
            }
        }
    }

    private fun openProviderSetup() {
        dialog?.dismiss()
        dialog = ProviderSetupDialog.show(this, providerStore) {
            Toast.makeText(this, R.string.provider_saved, Toast.LENGTH_SHORT).show()
            if (page == Page.SIGN_IN) {
                show(Page.ACCESS)
            } else {
                refresh()
            }
        }
    }

    private fun showTaskPromptDialog() {
        if (live || pendingStart) return
        if (!providerStore.isConfigured) return show(Page.SIGN_IN)
        dialog?.dismiss()
        val input = EditText(this).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(0xff7d7d84.toInt())
            setHint(R.string.enter_task_hint)
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(false)
            maxLines = 4
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input)
        }
        dialog = AlertDialog.Builder(this, R.style.OptionsDialog)
            .setTitle(R.string.enter_task_title)
            .setView(box)
            .setPositiveButton(R.string.send_task) { _, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    startWithTask(text)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            )
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Joyride, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .putExtra(":settings:fragment_args_key", controls.flattenToString())
            )
            accessStep = AccessStep.GUIDE
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)), Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        pendingTask = null
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeTask = pendingTask
        val resumeStart = pendingStart
        pendingStart = false
        pendingTask = null
        show(Page.HOME)
        if (resumeStart) {
            if (resumeTask != null) startWithTask(resumeTask) else startVoice()
        }
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this, R.style.OptionsDialog)
                .setTitle(R.string.add_widget)
                .setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (Build.VERSION.SDK_INT < 33 || manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun options(anchor: View) {
        if (live || pendingStart || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        options.menu.add(R.string.type_task_option).setOnMenuItemClickListener {
            showTaskPromptDialog()
            true
        }
        options.menu.add(R.string.switch_account).setOnMenuItemClickListener {
            openProviderSetup()
            true
        }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            providerStore.clearAll()
            setup.edit().remove("finished").apply()
            message = ""
            show(Page.SIGN_IN)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice() {
        if (page != Page.HOME || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!providerStore.isConfigured) return show(Page.SIGN_IN)
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showTaskPromptDialog()
            return
        }
        pendingTask = null
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun startWithTask(task: String) {
        if (page != Page.HOME || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!providerStore.isConfigured) return show(Page.SIGN_IN)
        pendingTask = task
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun proceedAfterControlsReady() {
        if (pendingTask != null) {
            share()
        } else {
            requestVoicePermissions()
        }
    }

    private fun requestVoicePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        } else {
            share()
        }
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code != MICROPHONE || !pendingStart) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            share()
        } else {
            pendingStart = false
            pendingTask = null
            message = "Allow microphone access or use Type a task in More options."
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN || !pendingStart) return
        val taskToLaunch = pendingTask.orEmpty()
        pendingStart = false
        pendingTask = null
        if (result == RESULT_OK && data != null && providerStore.isConfigured && !live) {
            if (!connected) {
                message = getString(R.string.controls_timeout)
            } else {
                startForegroundService(
                    Intent(this, SkydiveForeground::class.java)
                        .putExtra("projection", data)
                        .putExtra("resultCode", result)
                        .putExtra("task", taskToLaunch)
                )
            }
        }
        refresh()
    }

    private fun isWidgetStart(source: Intent) =
        source.component?.className == "$packageName.WidgetStart" &&
            source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        if (glPaused) {
            glPaused = false
            forEachGlView(pages) { it.onResume() }
        }
        visible.value = this
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice()
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        if (!glPaused) {
            glPaused = true
            forEachGlView(pages) { it.onPause() }
        }
        super.onPause()
    }

    private fun forEachGlView(view: View, action: (android.opengl.GLSurfaceView) -> Unit) {
        if (view is android.opengl.GLSurfaceView) {
            action(view)
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                forEachGlView(view.getChildAt(i), action)
            }
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private val visible = MutableStateFlow<MainActivity?>(null)
        private var message = ""

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
