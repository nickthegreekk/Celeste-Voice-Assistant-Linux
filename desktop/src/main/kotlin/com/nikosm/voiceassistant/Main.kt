package com.nikosm.voiceassistant

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.loadImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.nikosm.voiceassistant.linux.AwtFileDialogs
import com.nikosm.voiceassistant.linux.AwtTray
import com.nikosm.voiceassistant.linux.ImageIoCodec
import com.nikosm.voiceassistant.linux.JsonSettingsStore
import com.nikosm.voiceassistant.linux.LinuxAppEnv
import com.nikosm.voiceassistant.linux.LinuxCommandRunner
import com.nikosm.voiceassistant.linux.LinuxDocumentTools
import com.nikosm.voiceassistant.linux.LinuxMcpTransportFactory
import com.nikosm.voiceassistant.linux.LinuxScreenCapture
import com.nikosm.voiceassistant.linux.LinuxSystemTelemetry
import com.nikosm.voiceassistant.linux.ProcessAudioCapture
import com.nikosm.voiceassistant.linux.LinuxAudioDevices
import com.nikosm.voiceassistant.linux.PwPlayback
import com.nikosm.voiceassistant.linux.ProcessTextToSpeech
import com.nikosm.voiceassistant.linux.ShutdownWatchdog
import com.nikosm.voiceassistant.linux.SingleInstance
import com.nikosm.voiceassistant.linux.SystemLookAndFeel
import com.nikosm.voiceassistant.linux.probeGtkPalette
import com.nikosm.voiceassistant.linux.systemUiFontPath
import com.nikosm.voiceassistant.ui.theme.DesktopStyle
import com.nikosm.voiceassistant.ui.theme.GtkPalette
import com.nikosm.voiceassistant.ui.theme.VoiceAssistantTheme
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Toolkit
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.KeyStroke
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The GTK palette, probed at most once per process (2026-10-18).
 *
 * `lazy` rather than a probe at startup: a user on the Celeste style never starts a Python/GTK
 * process. The value is read the first time a window paints with the GTK style. A GTK theme
 * changed while the application is running is picked up at the next launch — the probe is a
 * process launch, and doing it per frame or per window would cost more than it buys.
 */
private val gtkPaletteOnce: GtkPalette? by lazy { probeGtkPalette() }

/** "Already running" notice (2026-10-18). Ids 1–3 and 7101 are in use. */
private const val ALREADY_RUNNING_NOTIFICATION_ID = 4

/**
 * Opens a URL in the desktop's browser (2026-10-18) — the update path's one action.
 *
 * AWT's `Desktop.browse` is the platform call here (it goes through xdg-open/gio on Linux), and
 * it lives in `:desktop` rather than `:platform` because only the About window needs it. A blank
 * URL is a no-op; a failure is logged and otherwise ignored — an About window must not throw
 * because a session has no browser.
 */
private fun openInBrowser(url: String, logger: AppLogger) {
    if (url.isBlank()) return
    runCatching {
        check(Desktop.isDesktopSupported()) { "no desktop integration" }
        Desktop.getDesktop().browse(URI(url))
    }.onFailure { logger.w("Main", "could not open $url: ${it.message}") }
}

/**
 * The one entry point. `--headless` is a flag on this program, not a second program — the service
 * core and the UI are the same process and talk through the same `StateFlow`s (PLAN.md §3, D1).
 *
 * `--listen` arms hands-free listening at launch, and it is seam 12's whole Linux implementation:
 * the plan's answer to Android's proximity barge-in is a desktop hotkey bound to this command
 * (PLAN.md §5), so what the application owes that hotkey is a flag that comes up listening. The
 * window opens with it — D1 keeps the service and the UI in one process, and `--headless` is the
 * separate question of running without one — and the bound key is documented per desktop in
 * `docs/DEVICES.md`.
 *
 * `--live` opens the Live HUD window at launch — the same window View → Live HUD and the main
 * header's menu open, for a desktop shortcut or hotkey that wants the immersive view directly.
 * `--live --listen` is the hands-free pair: the HUD comes up already listening.
 *
 * `--selftest` is the milestone's acceptance criterion and the shape M6's packaging smoke test
 * reuses (PLAN.md §11 runs `celeste-linux --selftest` against an installed artefact). It prints
 * what the application resolved about its environment and exits:
 *
 *   - **0** when the settings directory is writable — the only condition that is ever a failure;
 *   - **1** when it is not.
 *
 * A missing upstream pin is *not* a failure. It is printed as a warning, because a build with no
 * pin can still be perfectly usable, and a smoke test that fails for a reason unrelated to the
 * machine it is testing is worse than no smoke test.
 *
 * The flags: `--selftest`, `--listen` (M2), `--send-text` / `--send-file` (M3), `--headless` and
 * `--persona` (M4). There is no flag here that only pretends to work.
 */
fun main(args: Array<String>) {
    if (args.contains("--selftest")) exitProcess(selfTest())

    // Everything the service needs, built here and nowhere else. This is the one place in the
    // project that knows what a Linux machine is: the seams' implementations are chosen here, and
    // `:core` sees only their interfaces. D1 says one process, so there is no binder, no intent and
    // no `onCreate` — the service exists before the first frame and the UI reads it directly.
    val appEnv = LinuxAppEnv.resolve().installLogging()
    // Before the first Swing component exists — the file pickers and the tray menu are Swing, and
    // a look and feel installed after a component is created does not reach it. On a GTK desktop
    // this puts both on the system theme, dark variant included; on anything else it is one log
    // line and a fallback, never a failure.
    SystemLookAndFeel.install(appEnv.logger)
    val audioDevices = LinuxAudioDevices(appEnv.logger)

    // One copy of the program, because `--listen` makes a second launch easy: a hotkey fires
    // whether or not the window is already open, and two copies are two VAD loops on one
    // microphone — both transcribing the user and both answering. A second launch says who holds
    // the lock and exits non-zero, which is a real answer to "why did my hotkey do nothing".
    //
    // Held for the life of the process and held *reachably*: `FileLock` is released when its
    // channel is garbage-collected, so a guard that lived only in a local nothing reads again is a
    // guard the JIT may drop — and the second launch would then succeed at exactly the moment it
    // matters. The shutdown hook is what keeps it reachable; the close is tidiness, since the
    // kernel releases the lock at exit regardless.
    val instance = SingleInstance.acquire(appEnv.stateDir, appEnv.logger)
    if (instance == null) {
        // 2026-10-18, found on Debian: a headless systemd user unit held the lock, and a launch from
        // the menu did nothing visible — the refusal above goes to stderr, which a .desktop launch
        // never shows. Say it where the person who clicked is looking.
        runCatching {
            appEnv.notifier.post(
                ALREADY_RUNNING_NOTIFICATION_ID,
                "Celeste is already running",
                "A background instance holds the session. Stop the running instance " +
                    "(its tray's Quit, or the systemd unit if you enabled one) to open the window.",
            )
        }
        exitProcess(1)
    }
    Runtime.getRuntime().addShutdownHook(Thread({ instance.close() }, "instance-lock-release"))
    // A shutdown hook that never returns used to leave a wedged process with no window, no lock and
    // its service still alive — see ShutdownWatchdog's KDoc for the measured instance. Armed here,
    // before either the windowed path or `--headless` branches, so both are covered.
    ShutdownWatchdog.install()

    val settingsManager = SettingsManager(
        appEnv = appEnv,
        store = JsonSettingsStore(appEnv.configDir.resolve("settings.json"), appEnv.logger),
        imageCodec = ImageIoCodec(),
    )

    val service = AssistantService(
        appEnv = appEnv,
        // The four audio seams are real as of M2 — `PwPlayback`, `LinuxAudioDevices`,
        // `ProcessTextToSpeech` and `ProcessAudioCapture` — so there is no `Stub*` left here to
        // name a milestone. `grep -rn 'Stub' platform/src/main` found one file — the scheduler —
        // until M4 replaced it with a real timer, and now finds none.
        audioPlayback = PwPlayback(appEnv.logger),
        audioDevices = audioDevices,
        tts = ProcessTextToSpeech(appEnv.logger),
        audioCapture = ProcessAudioCapture(audioDevices, appEnv.logger),
        fileDialogs = AwtFileDialogs(appEnv.logger),
        settingsManager = settingsManager,
        mcpTransportFactory = LinuxMcpTransportFactory(appEnv.logger),
        // M16: the terminal tool's one implementation, and the only place in the application a
        // command is started. Commands are off by default; this makes them possible.
        commandRunner = LinuxCommandRunner(appEnv.logger),
        // M18.3: poppler's three readers live in :platform; the seam keeps :core free of paths
        // and processes. A missing poppler is a sentence in the attachment, not a crash.
        documentTools = LinuxDocumentTools(appEnv.cacheDir, appEnv.logger),
        // M19: one PNG of the whole screen through whichever capture tool the desktop has. The
        // seam keeps :core free of process launching, and the tool is off in settings by default.
        screenCapture = LinuxScreenCapture(appEnv.cacheDir, appEnv.logger),
        // M20 follow-up: the Live HUD's host panel reads /proc and /sys; no helper process and no
        // network, so it is honest only about this machine — the one Ollama runs on when local.
        systemTelemetry = LinuxSystemTelemetry(),
    )
    service.start()

    // After `start()`, and that ordering is load-bearing rather than tidy: `startVadListening`
    // refuses to arm when no server is configured, and the server list is filled by
    // `loadSettings()`, which `start()` runs synchronously. Arming first would ask the question
    // before the answer had been read.
    if (args.contains("--listen")) {
        appEnv.logger.i("Main", "--listen: arming hands-free listening")
        service.startVadListening()
        // Checked here rather than trusted, because the hotkey's most likely misconfiguration has
        // to be legible from outside the application: a bound key is pressed while looking at
        // something else, and the service's own refusal ("No server configured") goes out through
        // `updateNotification`, which is a DEBUG line — below the default threshold, so it reaches
        // neither the terminal nor journald. Measured on the development box, whose settings have
        // no gateway: `--listen` armed nothing and said nothing.
        //
        // Hands-free transcribes through the Voice Gateway, so a server is a prerequisite here and
        // not a preference; the Ollama entries are for chat and cannot hear. The tray's status line
        // is where this belongs once M4 builds it.
        if (service.serverBases.value.isEmpty()) {
            appEnv.logger.w(
                "Main",
                "--listen: no Voice Gateway server is configured, so nothing was armed — " +
                    "hands-free listening transcribes through the gateway (Settings → Servers). " +
                    "The window is open and push-to-talk needs a server for the same reason.",
            )
        }
    }

    // `--headless`: the same program with no window — D1's "a flag, not a separate program". This
    // is the half of M4's acceptance that reads "while only the tray process runs": the service is
    // up, seam 10 arms, and a spontaneous message arrives as a desktop notification with nothing on
    // screen. It is deliberately *not* a Compose application with an empty composition — AWT's
    // event thread exits when no window is displayable, which would take the process with it — but
    // the same JVM with the service running and a latch holding the main thread.
    //
    // Teardown is the JVM's shutdown hook, so Ctrl-C and `systemctl --user stop` run the very same
    // `shutdown()` the window's close button does: the settings flush and the audio teardown happen
    // on all three paths rather than only the one with a UI.
    // The tray is built here because its actions need the service, and the service needs `AppEnv`:
    // the same ordering problem seam 10 had, solved the same way — the surface is created by the
    // one place that can see both. In headless mode it is the *only* way to reach the application,
    // which is why Quit is never disabled (see `trayMenu`).
    fun trayState(windowAvailable: Boolean) = TrayMenuState(
        status = service.statusLine.value,
        listening = service.handsFreeMode.value,
        muted = service.micMuted.value,
        windowAvailable = windowAvailable,
    )

    fun handleTrayAction(
        action: TrayAction,
        onOpen: () -> Unit,
        onLiveHud: () -> Unit,
        onSettings: () -> Unit,
        onQuit: () -> Unit,
    ) {
        when (action) {
            TrayAction.LISTEN ->
                if (service.handsFreeMode.value) service.stopVadListening() else service.startVadListening()
            TrayAction.MUTE -> service.toggleMicMute()
            TrayAction.OPEN -> onOpen()
            TrayAction.LIVE_HUD -> onLiveHud()
            TrayAction.SETTINGS -> onSettings()
            TrayAction.QUIT -> {
                service.shutdown()
                onQuit()
            }
        }
    }

    if (args.contains("--headless")) {
        appEnv.logger.i(
            "Main",
            "--headless: no window; the service is up and spontaneous messages arrive as " +
                "notifications. Ctrl-C stops it, and so will the systemd unit M4 still owes."
        )
        Runtime.getRuntime().addShutdownHook(Thread({ service.shutdown() }, "service-teardown"))

        val tray = AwtTray(
            state = { trayState(windowAvailable = false) },
            onAction = { action ->
                handleTrayAction(action, onOpen = {}, onLiveHud = {}, onSettings = {}, onQuit = { exitProcess(0) })
            },
            logger = appEnv.logger,
        )
        if (tray.install()) {
            val trayScope = CoroutineScope(Dispatchers.Default)
            trayScope.launch {
                // The menu's labels depend on two flows that do not all change the status string,
                // so every change refreshes the tray rather than only the status ones.
                combine(service.statusLine, service.handsFreeMode, service.micMuted) { status, _, _ -> status }
                    .collect { tray.setStatus(it) }
            }
        } else {
            // AwtTray has said WHY above. The consequence is this branch's job, and it is the
            // difference between a background assistant and an unreachable process: with no tray
            // there is no Open, no Settings and no Quit (2026-10-18, Debian: the unit's session
            // had no display, so the icon never appeared and nothing could reach the process).
            appEnv.logger.e(
                "Main",
                "--headless: the tray could not be installed, so this process has no visible " +
                    "entry point. Stop it with `systemctl --user stop celeste-linux` (or Ctrl-C) " +
                    "and start the window instead.",
            )
        }
        CountDownLatch(1).await()
        return
    }

    // SIGTERM is how an upgrade, a terminal kill or a launcher restart ends this process, and it
    // does not call `onCloseRequest`. Without this hook the service would keep the microphone and
    // the ONNX session while the JVM shuts down — measured 2026-10-17: a SIGTERM'd windowed
    // instance was alive forty minutes later, with no window and no lock, while a relaunch was
    // accepted. The headless path has had the same teardown since M4; `shutdown()` is idempotent,
    // so the ordinary close (which calls it too) is unaffected.
    Runtime.getRuntime().addShutdownHook(Thread({ service.shutdown() }, "service-teardown"))

    // Before any window exists, and only on the path that opens one: tell AWT what to call this
    // application in X11's `WM_CLASS`, which is the name a dock matches a window against to find the
    // menu entry that owns it — and therefore which icon a running Celeste wears.
    claimTheWindowClass(appEnv.logger)

    application {
        // `--send-text` / `--send-file`: parsed once, before the window exists, and handed to the
        // composition. Deliberately a *cold start* affordance — a second launch while one is running
        // is refused by the instance lock and names the holding pid (seam 12, 2026-10-16), so a
        // payload that arrived afterwards would have nowhere to land and no way to say so.
        // `user.home` rather than anything from `AppEnv`: the CLI is where a user types `~`, and a
        // `~` is a shell convention the application has to expand for itself — see parseShareArgs.
        val sharedRequest = parseShareArgs(args.toList(), Path.of(System.getProperty("user.home")))
        // `--persona <name>`: what a per-persona `.desktop` entry runs (see PersonaShortcuts.kt).
        // It feeds the same one-shot deep link the spontaneous notifications use, so a shortcut
        // inherits that path's behaviour — including consuming a persona that has since been
        // deleted without crashing.
        val personaArg = args.toList().let { list ->
            val index = list.indexOf("--persona")
            list.getOrNull(index + 1)?.takeIf { index >= 0 && it.isNotBlank() }
        }
        // M20: open the Live HUD at launch. A presence flag, like `--headless`; `--live --listen`
        // is the pair a desktop shortcut uses for an already-listening immersive view.
        val liveAtLaunch = args.any { it == "--live" }
        if (sharedRequest != null) {
            appEnv.logger.i("Main", "sharing into the composer: ${sharedRequest::class.simpleName}")
        }

        // Hoisted so the tray's Open can raise the same window the composition draws: two
        // `rememberWindowState()` calls would be two states, and the tray would be nudging one
        // nothing is listening to.
        //
        // **The size is remembered** (Settings → General, 2026-10-17, by request): restored in dp —
        // the unit `rememberWindowState` takes — and read through a tolerant parser, so a stored value
        // this build cannot read is the default window rather than a crash. The *placement* is not
        // stored: a maximized window saves nothing, so un-maximizing later still finds the last
        // normal size.
        val savedWindowSize = if (settingsManager.getRememberWindowSize()) settingsManager.getWindowSize() else null
        val windowState = rememberWindowState(
            width = (savedWindowSize?.first ?: 460).dp,
            height = (savedWindowSize?.second ?: 880).dp,
        )

        // M20 follow-up: the Live HUD remembers its floating geometry, and is hoisted above
        // closeTheApplication so quitting with the HUD open saves it too. 1100x700 rather than
        // 1280x800: the first live run on the 2x-scale 2560x1440 desktop turned 1280x800 dp into
        // a window larger than the screen, so the WM clamped it and "windowed" was fullscreen by
        // accident. This size fits at both scales. With nothing saved, it opens centred on the
        // monitor under the cursor — a HUD belongs where the user is looking.
        val savedLiveHudGeometry = settingsManager.getLiveHudGeometry()
        val liveHudWidth = savedLiveHudGeometry?.width?.dp ?: 1100.dp
        val liveHudHeight = savedLiveHudGeometry?.height?.dp ?: 700.dp
        val liveHudWindowState = rememberWindowState(
            width = liveHudWidth,
            height = liveHudHeight,
            position = liveHudStartPosition(savedLiveHudGeometry, liveHudWidth, liveHudHeight),
        )
        var liveHudOpen by remember { mutableStateOf(liveAtLaunch) }
        var liveHudAlwaysOnTop by remember { mutableStateOf(settingsManager.getLiveHudAlwaysOnTop()) }
        var hudSpaceHeld by remember { mutableStateOf(false) }
        var hudSpacePushToTalk by remember { mutableStateOf(false) }
        var hudChromeVisible by remember { mutableStateOf(true) }
        var hudLastActivityAt by remember { mutableLongStateOf(System.currentTimeMillis()) }
        var mainWindow by remember { mutableStateOf<ComposeWindow?>(null) }

        /** Any pointer movement or key press in the HUD brings its chrome back. */
        fun wakeHudChrome() {
            hudLastActivityAt = System.currentTimeMillis()
            hudChromeVisible = true
        }

        /** Remember where the HUD was left, if it is in a state worth restoring. */
        fun saveLiveHudGeometryNow() {
            if (liveHudWindowState.placement != WindowPlacement.Floating || liveHudWindowState.isMinimized) return
            val position = liveHudWindowState.position as? WindowPosition.Absolute ?: return
            val width = liveHudWindowState.size.width.value
            val height = liveHudWindowState.size.height.value
            if (width < 320f || height < 320f) return
            settingsManager.saveLiveHudGeometry(position.x.value, position.y.value, width, height)
        }

        /** The one way out of the HUD: settle a Space press, remember geometry, hide the window. */
        fun closeLiveHud() {
            if (hudSpacePushToTalk) {
                hudSpacePushToTalk = false
                if (service.assistantState.value == AssistantState.LISTENING) {
                    service.currentPersona?.let { service.stopRecording(it) }
                }
            }
            hudSpaceHeld = false
            hudChromeVisible = true
            saveLiveHudGeometryNow()
            liveHudOpen = false
        }

        /** What Close and the tray's Quit both do: remember the size, then tear down. */
        fun closeTheApplication() {
            if (settingsManager.getRememberWindowSize() && windowState.placement == WindowPlacement.Floating) {
                val width = windowState.size.width.value.toInt()
                val height = windowState.size.height.value.toInt()
                if (width > 0 && height > 0) settingsManager.saveWindowSize(width, height)
            }
            if (liveHudOpen) saveLiveHudGeometryNow()
            // Persist and tear down before the process goes: the settings write is debounced, so an
            // unflushed window close would lose the last edit. The same call has to be the one Stop
            // uses, so there is one teardown path rather than two that can drift. The tray's Quit
            // used to skip it and could lose whatever the debounce had not written.
            service.shutdown()
            exitApplication()
        }

        // M17: Settings and About are windows of their own, not screens pushed inside the chat —
        // the Android shape the user asked to leave behind. The settings window is non-modal and
        // independent: it can sit beside the chat, move to another workspace and close without
        // touching the conversation. D1 is untouched: one process, many Compose windows.
        var settingsOpen by remember { mutableStateOf(false) }
        var aboutOpen by remember { mutableStateOf(false) }
        var settingsPersonaRequest by remember { mutableStateOf<String?>(null) }
        var searchRequest by remember { mutableStateOf(0L) }
        val settingsWindowState = rememberWindowState(width = 980.dp, height = 760.dp)
        val aboutWindowState = rememberWindowState(width = 460.dp, height = 340.dp)

        // M20: reply notifications are a property of "no Celeste window is focused", not of the
        // main window alone. Two windows can be focused in sequence, and the HUD's lost-focus
        // event currently arrives after the main window's gained-focus one; a single Boolean
        // would therefore enable notifications while the user is watching the HUD. The set is
        // the truth and the service gets its emptiness.
        var focusedWindowIds by remember { mutableStateOf(emptySet<String>()) }
        fun reportWindowFocus(id: String, focused: Boolean) {
            val next = if (focused) focusedWindowIds + id else focusedWindowIds - id
            focusedWindowIds = next
            service.setWindowFocused(next.isNotEmpty())
        }

        // M17: the desktop's own UI font, resolved once through fontconfig. Skiko's default is
        // not the system UI font, and that difference is the largest single "ported" tell after
        // the layout. Null (no fontconfig, a broken font file) keeps Compose's default family.
        val appFontFamily = remember {
            runCatching {
                systemUiFontPath()?.let { path ->
                    FontFamily(androidx.compose.ui.text.platform.Font(path.toFile()))
                }
            }.getOrNull()
        }

        Window(
            onCloseRequest = ::closeTheApplication,
            title = "Celeste",
            state = windowState,
            // The taskbar and alt-tab icon, from the same PNG the packages install into hicolor and
            // jpackage embeds as the launcher's (`desktop/build.gradle.kts` puts `packaging/icons`
            // on the resource path). See `windowIcon` for why this is not `painterResource`.
            icon = remember { windowIcon() },
        ) {
            // M14: tell the service when the window has focus, so a reply that settles while it
            // does not can notify. AWT focus (not a Compose local) because losing focus to another
            // application — the case this feature is for — is exactly what the listener reports;
            // regaining it also clears any standing notification. M20: the answer is aggregated
            // with the Live HUD's focus, so watching the HUD does not count as being away.
            DisposableEffect(window) {
                val listener = object : java.awt.event.WindowAdapter() {
                    override fun windowGainedFocus(e: java.awt.event.WindowEvent?) = reportWindowFocus("main", true)
                    override fun windowLostFocus(e: java.awt.event.WindowEvent?) = reportWindowFocus("main", false)
                }
                window.addWindowListener(listener)
                reportWindowFocus("main", window.isFocused)
                onDispose {
                    window.removeWindowListener(listener)
                    reportWindowFocus("main", false)
                }
            }

            // The HUD's "Open the main window" control needs the AWT window to raise it: Compose
            // state can hide and restore the window, but only AWT can bring it to the front.
            DisposableEffect(window) {
                mainWindow = window
                onDispose { if (mainWindow === window) mainWindow = null }
            }

            // The application's own dark/light choice, not the desktop's: Compose's
            // `isSystemInDarkTheme()` cannot see an Xfce theme (Skiko returns UNKNOWN, mapped to
            // light), so the setting is the source of truth. Collected here, at the root, so the
            // Settings switch repaints the whole window immediately.
            val darkTheme by service.darkTheme.collectAsState()
            val desktopStyle by service.desktopStyle.collectAsState()
            VoiceAssistantTheme(
                darkTheme = darkTheme,
                fontFamily = appFontFamily,
                desktopStyle = desktopStyle,
                gtkPalette = if (desktopStyle == DesktopStyle.GTK) gtkPaletteOnce else null,
            ) {
                // Held in composition state so the landing can clear it. Nothing else clears it, and
                // nothing needs to: the payload is a start-up argument, and this window is the only
                // one there will be.
                // The window's own tray: same menu, with Open (which has somewhere to go here)
                // and a Quit that closes the application rather than the process.
                val tray = remember {
                    AwtTray(
                        state = { trayState(windowAvailable = true) },
                        onAction = { action ->
                            handleTrayAction(
                                action,
                                onOpen = {
                                    windowState.isMinimized = false
                                    windowState.placement = WindowPlacement.Floating
                                },
                                onLiveHud = { liveHudOpen = true },
                                onSettings = {
                                    settingsPersonaRequest = null
                                    settingsOpen = true
                                },
                                onQuit = ::closeTheApplication,
                            )
                        },
                        logger = appEnv.logger,
                    )
                }
                DisposableEffect(Unit) {
                    tray.install()
                    onDispose { tray.remove() }
                }
                LaunchedEffect(service) {
                    combine(service.statusLine, service.handsFreeMode, service.micMuted) { status, _, _ -> status }
                        .collect { tray.setStatus(it) }
                }

                // M17: the native menu bar. AWT/Swing draws it with the system look-and-feel,
                // installed before any Swing component existed (SystemLookAndFeel.install above),
                // so it follows the desktop theme rather than Compose's. The listeners fire on the
                // AWT thread; writing Compose snapshot state from there is safe, and the actions
                // read the service's own flows rather than a captured snapshot.
                DisposableEffect(window) {
                    window.jMenuBar = applicationMenuBar(
                        onSearch = { searchRequest++ },
                        onToggleDarkTheme = { service.setDarkTheme(!service.darkTheme.value) },
                        onLiveHud = { liveHudOpen = true },
                        onSettings = {
                            settingsPersonaRequest = null
                            settingsOpen = true
                        },
                        onAbout = { aboutOpen = true },
                        onQuit = { closeTheApplication() },
                    )
                    onDispose { window.jMenuBar = null }
                }

                var pendingShare by remember { mutableStateOf(sharedRequest) }
                var pendingPersona by remember { mutableStateOf(personaArg) }
                MainScreen(
                    service = service,
                    sharedRequest = pendingShare,
                    onSharedHandled = { pendingShare = null },
                    deepLinkPersona = pendingPersona,
                    onDeepLinkHandled = { pendingPersona = null },
                    openSettingsExternally = { personaName ->
                        settingsPersonaRequest = personaName
                        settingsOpen = true
                    },
                    openSearchRequest = searchRequest,
                    onOpenLiveHud = { liveHudOpen = true },
                )
            }
        }

        if (settingsOpen) {
            Window(
                onCloseRequest = { settingsOpen = false },
                title = "Celeste Settings",
                state = settingsWindowState,
                icon = remember { windowIcon() },
            ) {
                val darkTheme by service.darkTheme.collectAsState()
                val desktopStyle by service.desktopStyle.collectAsState()
                VoiceAssistantTheme(
                    darkTheme = darkTheme,
                    fontFamily = appFontFamily,
                    desktopStyle = desktopStyle,
                    gtkPalette = if (desktopStyle == DesktopStyle.GTK) gtkPaletteOnce else null,
                ) {
                    val personaColor = service.currentPersonaFlow.collectAsState().value?.themeColor
                        ?: MaterialTheme.colorScheme.primary
                    // `embedded = true` is the half that matters: the content renders directly in
                    // this window instead of opening an AlertDialog on top of it.
                    SettingsDialog(
                        service = service,
                        onDismiss = { settingsOpen = false },
                        personaColor = personaColor,
                        openPersonaEditorFor = settingsPersonaRequest,
                        onOpenPersonaEditorConsumed = { settingsPersonaRequest = null },
                        embedded = true,
                        onOpenUrl = { url -> openInBrowser(url, appEnv.logger) },
                    )
                }
            }
        }

        if (aboutOpen) {
            Window(
                onCloseRequest = { aboutOpen = false },
                title = "About Celeste",
                state = aboutWindowState,
                resizable = false,
                icon = remember { windowIcon() },
            ) {
                val darkTheme by service.darkTheme.collectAsState()
                val desktopStyle by service.desktopStyle.collectAsState()
                VoiceAssistantTheme(
                    darkTheme = darkTheme,
                    fontFamily = appFontFamily,
                    desktopStyle = desktopStyle,
                    gtkPalette = if (desktopStyle == DesktopStyle.GTK) gtkPaletteOnce else null,
                ) {
                    AboutContent(
                        version = APP_VERSION,
                        upstreamCommit = upstreamPin(),
                        onOpenUrl = { url -> openInBrowser(url, appEnv.logger) },
                    )
                }
            }
        }

        // M20: the Live HUD. A window of its own rather than a fullscreen restyle of the chat, so
        // the main window stays usable and the HUD can sit on another monitor. The body lives in
        // :core (`LiveHudContent`) because it reads the service's flows; the window shell, the
        // fullscreen keys and the focus aggregation are desktop concerns and stay here.
        if (liveHudOpen) {
            fun toggleLiveFullscreen() {
                liveHudWindowState.placement =
                    if (liveHudWindowState.placement == WindowPlacement.Fullscreen) {
                        WindowPlacement.Floating
                    } else {
                        WindowPlacement.Fullscreen
                    }
            }

            Window(
                onCloseRequest = { closeLiveHud() },
                title = "Celeste Live",
                state = liveHudWindowState,
                icon = remember { windowIcon() },
                alwaysOnTop = liveHudAlwaysOnTop,
                onPreviewKeyEvent = { event ->
                    if (event.type == KeyEventType.KeyDown) wakeHudChrome()
                    val shortcut = liveHudShortcutFor(
                        key = event.key,
                        isKeyDown = event.type == KeyEventType.KeyDown,
                        spaceHeld = hudSpaceHeld,
                        ctrl = event.isCtrlPressed,
                        alt = event.isAltPressed,
                        meta = event.isMetaPressed,
                        shift = event.isShiftPressed,
                    )
                    if (shortcut != null) {
                        when (shortcut) {
                            LiveHudShortcut.PUSH_TO_TALK_START -> {
                                hudSpaceHeld = true
                                if (service.assistantState.value == AssistantState.IDLE) {
                                    service.startRecording()
                                    hudSpacePushToTalk = true
                                }
                            }
                            LiveHudShortcut.PUSH_TO_TALK_STOP -> {
                                hudSpaceHeld = false
                                if (hudSpacePushToTalk) {
                                    hudSpacePushToTalk = false
                                    if (service.assistantState.value == AssistantState.LISTENING) {
                                        service.currentPersona?.let { service.stopRecording(it) }
                                    }
                                }
                            }
                            LiveHudShortcut.TOGGLE_MUTE -> service.toggleMicMute()
                            LiveHudShortcut.TOGGLE_HANDS_FREE ->
                                if (service.handsFreeMode.value) service.stopVadListening()
                                else service.startVadListening()
                            LiveHudShortcut.TOGGLE_SILENCE -> service.toggleSilence()
                        }
                        true
                    } else if (event.type != KeyEventType.KeyDown) {
                        false
                    } else when (event.key) {
                        Key.F11 -> {
                            toggleLiveFullscreen()
                            true
                        }
                        Key.Escape -> {
                            // First Escape leaves fullscreen; a second closes the window. The
                            // on-screen close button is always there, so this is a convenience
                            // rather than the only way out.
                            if (liveHudWindowState.placement == WindowPlacement.Fullscreen) {
                                toggleLiveFullscreen()
                            } else {
                                closeLiveHud()
                            }
                            true
                        }
                        else -> false
                    }
                },
            ) {
                // Cinema mode: in fullscreen the chrome fades after four idle seconds and the
                // cursor hides; pointer movement or any key wakes both. Windowed mode always
                // keeps its chrome, because there is no immersive surface to protect.
                LaunchedEffect(liveHudWindowState.placement) {
                    while (true) {
                        delay(500)
                        hudChromeVisible = liveHudChromeVisible(
                            isFullscreen = liveHudWindowState.placement == WindowPlacement.Fullscreen,
                            idleMillis = System.currentTimeMillis() - hudLastActivityAt,
                        )
                    }
                }
                DisposableEffect(window) {
                    val motion = object : java.awt.event.MouseMotionAdapter() {
                        override fun mouseMoved(e: java.awt.event.MouseEvent?) = wakeHudChrome()
                        override fun mouseDragged(e: java.awt.event.MouseEvent?) = wakeHudChrome()
                    }
                    window.addMouseMotionListener(motion)
                    onDispose { window.removeMouseMotionListener(motion) }
                }
                val blankCursor = remember {
                    Toolkit.getDefaultToolkit().createCustomCursor(
                        java.awt.image.BufferedImage(
                            1,
                            1,
                            java.awt.image.BufferedImage.TYPE_INT_ARGB,
                        ),
                        java.awt.Point(0, 0),
                        "celeste-hidden",
                    )
                }
                LaunchedEffect(hudChromeVisible, liveHudWindowState.placement) {
                    window.cursor = if (
                        liveHudWindowState.placement == WindowPlacement.Fullscreen && !hudChromeVisible
                    ) {
                        blankCursor
                    } else {
                        java.awt.Cursor.getDefaultCursor()
                    }
                }

                // M20: the HUD's own frame budget. A focused window animates at 30 fps and an
                // unfocused one at 10; minimising freezes it. The focus flag is also part of the
                // reply-notification set, so it is reported to the service in the same listener.
                var liveHudFocused by remember { mutableStateOf(window.isFocused) }
                DisposableEffect(window) {
                    val listener = object : java.awt.event.WindowAdapter() {
                        override fun windowGainedFocus(e: java.awt.event.WindowEvent?) {
                            liveHudFocused = true
                            reportWindowFocus("live", true)
                        }

                        override fun windowLostFocus(e: java.awt.event.WindowEvent?) {
                            liveHudFocused = false
                            reportWindowFocus("live", false)
                            // A Space held while the window loses focus never delivers its key-up;
                            // stopping here keeps a push-to-talk capture from staying open.
                            hudSpaceHeld = false
                            if (hudSpacePushToTalk) {
                                hudSpacePushToTalk = false
                                if (service.assistantState.value == AssistantState.LISTENING) {
                                    service.currentPersona?.let { service.stopRecording(it) }
                                }
                            }
                        }
                    }
                    window.addWindowListener(listener)
                    liveHudFocused = window.isFocused
                    reportWindowFocus("live", window.isFocused)
                    onDispose {
                        window.removeWindowListener(listener)
                        reportWindowFocus("live", false)
                    }
                }

                val darkTheme by service.darkTheme.collectAsState()
                val desktopStyle by service.desktopStyle.collectAsState()
                VoiceAssistantTheme(
                    darkTheme = darkTheme,
                    fontFamily = appFontFamily,
                    desktopStyle = desktopStyle,
                    gtkPalette = if (desktopStyle == DesktopStyle.GTK) gtkPaletteOnce else null,
                ) {
                    LiveHudContent(
                        service = service,
                        isFullscreen = liveHudWindowState.placement == WindowPlacement.Fullscreen,
                        isFocused = liveHudFocused,
                        isMinimized = liveHudWindowState.isMinimized,
                        alwaysOnTop = liveHudAlwaysOnTop,
                        chromeVisible = hudChromeVisible,
                        onToggleFullscreen = { toggleLiveFullscreen() },
                        onToggleAlwaysOnTop = {
                            val next = !liveHudAlwaysOnTop
                            liveHudAlwaysOnTop = next
                            settingsManager.saveLiveHudAlwaysOnTop(next)
                        },
                        onOpenMain = {
                            windowState.isMinimized = false
                            mainWindow?.toFront()
                            mainWindow?.requestFocus()
                        },
                        onClose = { closeLiveHud() },
                    )
                }
            }
        }
    }
}

/**
 * What this machine's audio layer actually offers, through seam 3 rather than around it.
 *
 * `AudioDeviceProbe` used to print a line saying the seam was a stub, and its own KDoc said the two
 * would collapse "in M2, when there is a real device list for the selftest to describe". This is
 * that collapse. The ids are printed beside the labels because the id is the string the pickers
 * store and the players are pointed at — a label alone would tell a reader what was found and not
 * whether it could be used.
 *
 * An empty list is reported as empty rather than as silence, which is the distinction the stub
 * existed to preserve: "no devices were found" and "nothing was asked" must not look the same.
 */
private fun reportAudio(devices: AudioDevices) {
    fun line(prefix: String, list: List<AudioDevice>) {
        if (list.isEmpty()) {
            println("  ${prefix}: none found")
            return
        }
        list.forEachIndexed { i, d ->
            println("  ${if (i == 0) prefix else " ".repeat(prefix.length)}: ${d.label}")
            println("           ${d.id}")
        }
    }
    line("output", devices.outputs())
    line("input ", devices.inputs())
    val earpiece = devices.earpiece()
    println("  earpiece: ${earpiece?.label ?: "none - the ordinary desktop answer, and not a failure (seam 3)"}")
}

/** The pin the sync script writes on every successful copy (PLAN.md §7a). */
/**
 * The window's taskbar and alt-tab icon, or null when it cannot be loaded.
 *
 * **Why not `painterResource`:** that resolves through Compose's *resources* mechanism, which looks
 * for a generated resource path rather than a plain classpath entry, and it null-dereferences when
 * it finds nothing — inside the composition that opens the window, so the failure is an exception
 * before the first frame. Measured on the installed package: `NullPointerException` at
 * `ClassLoaderResourceLoader.load`, from this exact line, in the first build that carried the icon.
 * The PNG *was* in the jar; the lookup was the thing that was wrong, which is a distinction worth
 * keeping — verifying the file is present is not verifying that anything can find it.
 *
 * So the lookup is the plain classloader one and every failure is survivable: an absent icon is a
 * generic taskbar icon, which is where this started. The half that decides *which entry* a window
 * belongs to is the `WM_CLASS` claim above and the `StartupWMClass` line in the `.desktop` files,
 * and neither of those depends on this.
 */
private fun windowIcon(): Painter? = runCatching {
    val bytes = object {}.javaClass.getResourceAsStream("/celeste-linux.png")?.use { it.readBytes() }
        ?: return null
    BitmapPainter(loadImageBitmap(bytes.inputStream()))
}.getOrNull()

/**
 * The name X11's `WM_CLASS` reports for this application's window, and the name the `.desktop`
 * entries claim with `StartupWMClass=` — see [claimTheWindowClass] for why it takes reflection to
 * make the window say it.
 */
private const val WINDOW_CLASS = "celeste-linux"

/**
 * Tell AWT what this application is called in X11's `WM_CLASS`, which is what a dock matches a
 * window against to find the menu entry that owns it — and therefore which icon a running Celeste
 * wears next to its window.
 *
 * ## The derivation this overrides, and the bug it caused
 *
 * `sun.awt.X11.XToolkit`'s constructor takes the **bottom frame of the stack trace that constructed
 * it** and sanitizes it into `awtAppClassName`; `XWindow.postInit` then hands that to
 * `XSetClassHint`. Compose starts AWT from a coroutine on a Swing thread, so the bottom frame is
 * `java.lang.Thread` — measured on the installed application, `WM_CLASS(STRING) =
 * "java-lang-Thread", "java-lang-Thread"` — and no dock can match that to `celeste-linux.desktop`.
 * The window came up with a generic taskbar icon while the menu entry beside it had the right one.
 *
 * ## Why this is reflection and not a system property
 *
 * The obvious fix is `-Dsun.awt.X11.XWMClassName=…`. **That property does not exist in stock
 * OpenJDK**: it is a JetBrains Runtime feature, and grepping the JDK's own `java.desktop` X11
 * sources for it finds nothing — which is how this was caught, after a first version of this
 * function set the property and would have changed nothing. The *field* is what exists, it
 * is read when a window is created rather than when the toolkit is, and
 * `--add-opens java.desktop/sun.awt.X11=ALL-UNNAMED` (declared in `desktop/build.gradle.kts` beside
 * the native-access flag) is what makes it reachable.
 *
 * Order matters twice: the toolkit is forced into existence first, because its constructor is what
 * *writes* the field — set it earlier and the constructor would overwrite it — and the window has
 * yet to exist, which is why this runs before `application { }`.
 *
 * Failure is logged and survivable: a JDK that renames the field leaves the window with whatever
 * class AWT chose, which is the behaviour before this function existed, and the `Window(icon = …)`
 * icon still reaches the taskbar through `_NET_WM_ICON`.
 */
private fun claimTheWindowClass(logger: AppLogger) {
    val field = runCatching {
        Toolkit.getDefaultToolkit() // constructs XToolkit, which assigns the field itself
        Class.forName("sun.awt.X11.XToolkit").getDeclaredField("awtAppClassName").apply { isAccessible = true }
    }.getOrElse {
        logger.w("Main", "could not reach AWT's WM class field, so the window keeps AWT's own name: ${it.message}")
        return
    }
    runCatching { field.set(null, WINDOW_CLASS) }
        .onFailure { logger.w("Main", "could not name the window class $WINDOW_CLASS: ${it.message}") }
}

// APP_VERSION and upstreamPin() live in :core (AppInfo.kt): Settings renders the same information
// in its About section, and :core may not import this module.

/**
 * M17: the main window's native menu bar.
 *
 * Swing rather than a Compose-drawn bar, because `SystemLookAndFeel.install` has already told
 * Swing which look and feel the desktop uses (GTK on a GTK desktop, dark variant included), and
 * a Compose bar would have to re-implement that decision. The accelerators are the desktop
 * conventions for these actions; Escape and the in-window controls remain the primary paths.
 */
private fun applicationMenuBar(
    onSearch: () -> Unit,
    onToggleDarkTheme: () -> Unit,
    onLiveHud: () -> Unit,
    onSettings: () -> Unit,
    onAbout: () -> Unit,
    onQuit: () -> Unit,
): JMenuBar {
    fun item(label: String, accelerator: KeyStroke? = null, action: () -> Unit): JMenuItem =
        JMenuItem(label).apply {
            if (accelerator != null) this.accelerator = accelerator
            addActionListener { action() }
        }

    return JMenuBar().apply {
        add(JMenu("File").apply {
            add(item("Quit", KeyStroke.getKeyStroke(KeyEvent.VK_Q, InputEvent.CTRL_DOWN_MASK), onQuit))
        })
        add(JMenu("Edit").apply {
            add(item("Search chats…", KeyStroke.getKeyStroke(KeyEvent.VK_F, InputEvent.CTRL_DOWN_MASK), onSearch))
        })
        add(JMenu("View").apply {
            add(item("Toggle dark theme", action = onToggleDarkTheme))
            add(item(
                "Live HUD",
                KeyStroke.getKeyStroke(
                    KeyEvent.VK_L,
                    InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK,
                ),
                onLiveHud,
            ))
        })
        add(JMenu("Settings").apply {
            add(
                item(
                    "Preferences…",
                    KeyStroke.getKeyStroke(KeyEvent.VK_COMMA, InputEvent.CTRL_DOWN_MASK),
                    onSettings
                )
            )
        })
        add(JMenu("Help").apply {
            add(item("About Celeste", action = onAbout))
        })
    }
}

private fun selfTest(): Int {
    // The environment the rest of the process would run on, with its logger installed first —
    // so anything logged from here on lands where it will land in a real session, rather than in
    // a default that only `--selftest` ever sees.
    val appEnv = LinuxAppEnv.resolve().installLogging()
    val audioDevices = LinuxAudioDevices(appEnv.logger)

    println("celeste-linux self-test")
    println()
    println("upstream commit")
    println("  ${upstreamPin()}")
    println()
    println("XDG paths")
    println("  config : ${appEnv.configDir}")
    println("  data   : ${appEnv.dataDir}")
    println("  state  : ${appEnv.stateDir}")
    println("  cache  : ${appEnv.cacheDir}")
    println()
    // Printed rather than assumed because it is a privacy switch, not a verbosity one: it gates
    // logging of prompts, model output and message history (AppEnv.debugLogging). A run that
    // believes it is quiet and is not is the failure this line exists to make visible.
    println("debug logging: ${if (appEnv.debugLogging) "ON — conversation content will be logged" else "off"}")
    println()
    println("audio devices")
    reportAudio(audioDevices)
    println()

    return reportSettingsDir(appEnv.configDir)
}

/**
 * Creates the application's own config directory if it is not there yet and writes a temporary
 * file into it. That directory is one the application creates and writes on its own account, so
 * probing it leaves nothing behind that was not going to exist anyway; the probe file is deleted
 * immediately, and on a failure the `catch` below is the only thing that runs.
 */
private fun reportSettingsDir(configDir: Path): Int {
    println("settings directory")
    val problem = try {
        Files.createDirectories(configDir)
        Files.deleteIfExists(Files.createTempFile(configDir, ".selftest-", ".tmp"))
        null
    } catch (e: IOException) {
        e.message ?: e::class.java.name
    } catch (e: SecurityException) {
        e.message ?: e::class.java.name
    }

    // Only IOException and SecurityException are caught on purpose. A bare `catch (Exception)`
    // would turn a bug in this file into "the directory is not writable", which is a wrong answer
    // to the one question this command exists to answer.
    if (problem == null) {
        println("  writable : $configDir")
        return 0
    }
    println("  NOT WRITABLE : $configDir")
    println("  $problem")
    return 1
}

/**
 * Where the Live HUD opens: the saved geometry when it is still on a connected screen, otherwise
 * the monitor under the cursor, otherwise Compose's platform default.
 *
 * The "still on a screen" check matters because a saved position can come from a monitor that is
 * gone; opening a window at coordinates no display contains is a window the user cannot reach.
 */
private fun liveHudStartPosition(
    saved: LiveHudGeometry?,
    width: Dp,
    height: Dp,
): WindowPosition {
    if (saved != null && liveHudGeometryOnScreen(saved)) {
        return WindowPosition(saved.x.dp, saved.y.dp)
    }
    return defaultLiveHudPosition(width.value, height.value) ?: WindowPosition.PlatformDefault
}

private fun liveHudGeometryOnScreen(geometry: LiveHudGeometry): Boolean {
    val environment = GraphicsEnvironment.getLocalGraphicsEnvironment()
    return environment.screenDevices.any { device ->
        val bounds = device.defaultConfiguration.bounds
        val scale = device.defaultConfiguration.defaultTransform.scaleX.toFloat()
            .takeIf { it > 0f } ?: 1f
        val left = bounds.x / scale
        val top = bounds.y / scale
        val right = (bounds.x + bounds.width) / scale
        val bottom = (bounds.y + bounds.height) / scale
        geometry.x + geometry.width > left && geometry.x < right &&
            geometry.y + geometry.height > top && geometry.y < bottom
    }
}

/** Centred on the monitor under the cursor, in dp; null when AWT cannot say (platform default). */
private fun defaultLiveHudPosition(widthDp: Float, heightDp: Float): WindowPosition? {
    val pointer = MouseInfo.getPointerInfo()?.location ?: return null
    val device = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
        .firstOrNull { it.defaultConfiguration.bounds.contains(pointer) } ?: return null
    val bounds = device.defaultConfiguration.bounds
    val scale = device.defaultConfiguration.defaultTransform.scaleX.toFloat()
        .takeIf { it > 0f } ?: 1f
    val screenWidth = bounds.width / scale
    val screenHeight = bounds.height / scale
    val x = bounds.x / scale + (screenWidth - widthDp) / 2f
    val y = bounds.y / scale + (screenHeight - heightDp) / 2f
    return WindowPosition(x.dp, y.dp)
}
