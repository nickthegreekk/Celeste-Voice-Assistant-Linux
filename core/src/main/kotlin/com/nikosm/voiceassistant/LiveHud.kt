package com.nikosm.voiceassistant

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay

/**
 * The Live HUD: an immersive, audio-driven second view of the same voice surface.
 *
 * ## Why it is a separate composable, not a restyle of [CelestialHudBody]
 *
 * The Celestial HUD is an accepted feature with its own layout, controls and tests. The Live HUD
 * is a different composition: it fills a window instead of a voice body, it has its own chrome
 * (clock, persona, state, usage), and its visuals are built around a live nebula rather than a
 * planet. Keeping it separate means neither screen has to grow a mode flag, and the Celestial
 * toggle in Settings keeps meaning exactly what it meant before.
 *
 * ## What drives the motion
 *
 * One frame loop owns time, the level and a short level history. Time drives the cloud's drift
 * and turbulence; the level is smoothed with separate attack and release so a syllable is visible
 * without a silent gap collapsing the cloud. The loop writes Compose state that the draw lambdas
 * read, so the per-frame cost is a redraw of the canvases rather than a recomposition of the
 * transcript and controls. When [state] is IDLE or THINKING there is no input to measure, and the
 * level is a deliberately small decorative cadence — never presented as microphone activity.
 *
 * ## Colour and the cloud
 *
 * The cloud takes its hue from the active persona's `themeColor` ([liveHudPalette] lifts a dark
 * or neutral theme into a visible range without inventing a hue). The state changes brightness
 * and turbulence, not hue. The cloud itself is one SkSL fragment shader ([NebulaRenderer]); when
 * Skia rejects it, [LiveCore] draws a layered-gradient fallback, so a failed shader degrades the
 * look rather than the feature.
 *
 * ## The two audio sources
 *
 * LISTENING reads [AssistantService.micAmplitude], the same real peak level the Celestial HUD
 * uses. SPEAKING reads [AssistantService.speechAmplitude], measured from the TTS PCM the process
 * already holds (see [AudioEnvelope]). The system TTS route has no samples to measure, so when
 * that flow is zero the HUD uses its own cadence — a visible pulse that does not claim to be a
 * measurement. The core never opens the microphone: tapping it runs the same service start/stop
 * path as the classic screen.
 */
@Composable
fun LiveHudContent(
    service: AssistantService,
    isFullscreen: Boolean,
    isFocused: Boolean,
    isMinimized: Boolean,
    alwaysOnTop: Boolean,
    chromeVisible: Boolean = true,
    onToggleFullscreen: () -> Unit,
    onToggleAlwaysOnTop: () -> Unit,
    onOpenMain: () -> Unit,
    onClose: () -> Unit,
) {
    val state by service.assistantState.collectAsState()
    val persona by service.currentPersonaFlow.collectAsState()
    val personas by service.personas.collectAsState()
    val usage by service.sessionUsage.collectAsState()
    val messages by service.messages.collectAsState()
    val voiceDuration by service.voiceDuration.collectAsState()
    val fraction by service.ttsPlaybackFraction.collectAsState()
    val timestamps by service.ttsWordTimestamps.collectAsState()
    val micAmplitude by service.micAmplitude.collectAsState()
    val speechAmplitude by service.speechAmplitude.collectAsState()
    val muted by service.micMuted.collectAsState()
    val silenced by service.silenced.collectAsState()
    val handsFree by service.handsFreeMode.collectAsState()

    // The host panel: sampled only while the window is visible. A minimised HUD asks the kernel
    // nothing; an unfocused one asks every 10 s rather than every 3, so a window left on a second
    // monitor does not keep a sensor poll running at full rate.
    var telemetry by remember { mutableStateOf(HostTelemetry()) }
    LaunchedEffect(isFocused, isMinimized) {
        if (isMinimized) return@LaunchedEffect
        while (true) {
            telemetry = service.systemTelemetry.sample()
            delay(if (isFocused) 3_000L else 10_000L)
        }
    }

    // Weather, only when the user opted in and selected an MCP server. Fifteen minutes is live
    // enough for a forecast; the panel's refresh control restarts this loop immediately. A null
    // answer (feature off, server gone, both calls failed) hides the panel.
    var weather by remember { mutableStateOf<WeatherSnapshot?>(null) }
    var weatherRefresh by remember { mutableStateOf(0) }
    LaunchedEffect(isMinimized, weatherRefresh) {
        if (isMinimized) return@LaunchedEffect
        var nextFetchAt = 0L
        while (true) {
            // The setting is checked often (so switching it off hides the panel promptly) but the
            // server is asked only every 15 minutes. A failed fetch keeps the last reading; the
            // panel marks it stale after 30 minutes rather than pretending it is live.
            if (!service.settingsManager.isWeatherInHudEnabled()) {
                weather = null
                nextFetchAt = 0L
            } else if (System.currentTimeMillis() >= nextFetchAt) {
                service.fetchWeatherSnapshot()?.let { weather = it }
                nextFetchAt = System.currentTimeMillis() + 15 * 60 * 1000L
            }
            delay(5_000L)
        }
    }

    LiveHudBody(
        state = state,
        personaName = persona?.name ?: "Celeste",
        personaColor = persona?.themeColor ?: Color.Cyan,
        personas = personas,
        modelName = persona?.model,
        usage = usage,
        messages = messages,
        voiceDuration = voiceDuration,
        ttsPlaybackFraction = fraction,
        ttsWordTimestamps = timestamps,
        micAmplitude = micAmplitude,
        speechAmplitude = speechAmplitude,
        muted = muted,
        silenced = silenced,
        handsFree = handsFree,
        isFullscreen = isFullscreen,
        isFocused = isFocused,
        isMinimized = isMinimized,
        telemetry = telemetry,
        weather = weather,
        alwaysOnTop = alwaysOnTop,
        chromeVisible = chromeVisible,
        onPersonaSelected = { service.switchPersona(it) },
        onMicClick = {
            when (state) {
                AssistantState.IDLE -> service.startRecording()
                AssistantState.LISTENING -> service.currentPersona?.let { service.stopRecording(it) }
                // THINKING/SPEAKING are the Stop button's job; a core tap does not surprise-stop
                // a turn that is already answering.
                else -> Unit
            }
        },
        onStopClick = { service.stopEverything() },
        onMuteToggle = { service.toggleMicMute() },
        onSilenceToggle = { service.toggleSilence() },
        onHandsFreeToggle = {
            if (handsFree) service.stopVadListening() else service.startVadListening()
        },
        onToggleFullscreen = onToggleFullscreen,
        onToggleAlwaysOnTop = onToggleAlwaysOnTop,
        onOpenMain = onOpenMain,
        onRefreshWeather = { weatherRefresh++ },
        onClose = onClose,
    )
}

@Composable
internal fun LiveHudBody(
    state: AssistantState,
    personaName: String,
    personaColor: Color,
    personas: List<Persona> = emptyList(),
    modelName: String? = null,
    usage: UsageInfo,
    messages: List<ChatMessage>,
    voiceDuration: Int,
    ttsPlaybackFraction: Float?,
    ttsWordTimestamps: String?,
    micAmplitude: Float,
    speechAmplitude: Float,
    muted: Boolean,
    silenced: Boolean,
    handsFree: Boolean,
    isFullscreen: Boolean,
    isFocused: Boolean = true,
    isMinimized: Boolean = false,
    telemetry: HostTelemetry = HostTelemetry(),
    weather: WeatherSnapshot? = null,
    alwaysOnTop: Boolean = false,
    chromeVisible: Boolean = true,
    onMicClick: () -> Unit,
    onStopClick: () -> Unit,
    onMuteToggle: () -> Unit,
    onSilenceToggle: () -> Unit,
    onHandsFreeToggle: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onClose: () -> Unit,
    onPersonaSelected: (Persona) -> Unit = {},
    onToggleAlwaysOnTop: () -> Unit = {},
    onOpenMain: () -> Unit = {},
    onRefreshWeather: () -> Unit = {},
) {
    val time = remember { mutableFloatStateOf(0f) }
    val level = remember { mutableFloatStateOf(0f) }
    val meter = remember { LevelMeter() }
    val history = remember { LevelHistory(128) }
    val palette = remember(personaColor) { liveHudPalette(personaColor) }
    val nebula = remember { NebulaRenderer() }
    DisposableEffect(nebula) {
        onDispose { nebula.close() }
    }

    // `rememberUpdatedState` is load-bearing: the frame loop is launched once, and without these
    // it would keep reading the state, mic and speech values captured by the first composition.
    val latestState by rememberUpdatedState(state)
    val latestMic by rememberUpdatedState(micAmplitude)
    val latestSpeech by rememberUpdatedState(speechAmplitude)
    val latestFocused by rememberUpdatedState(isFocused)
    val latestMinimized by rememberUpdatedState(isMinimized)

    // A fixed-rate loop rather than `withFrameNanos`. Continuous frame-clock updates make a
    // full-screen canvas render as fast as the compositor accepts; the lattice and waveform do
    // not need display-rate updates, and a background HUD should not compete with the foreground
    // app. 30 fps focused and 10 fps unfocused is deliberately below the compositor's rate.
    // Minimised means no time and no draws at all.
    LaunchedEffect(Unit) {
        var lastNanos = System.nanoTime()
        while (true) {
            if (latestMinimized) {
                lastNanos = System.nanoTime()
                delay(250)
                continue
            }
            delay(if (latestFocused) 33L else 100L)
            val now = System.nanoTime()
            val dt = ((now - lastNanos) / 1_000_000_000.0).coerceIn(0.0, 0.1)
            lastNanos = now
            time.floatValue += dt.toFloat()
            val target = liveHudLevel(latestState, latestMic, latestSpeech, time.floatValue.toDouble())
            val smoothed = meter.next(target, dt.toFloat())
            level.floatValue = smoothed
            history.push(smoothed)
        }
    }

    val accent by animateColorAsState(
        targetValue = liveHudAccent(state, personaColor),
        animationSpec = tween(durationMillis = 650),
        label = "live-hud-accent",
    )
    val energy by animateFloatAsState(
        targetValue = liveHudEnergy(state),
        animationSpec = tween(durationMillis = 900),
        label = "live-hud-energy",
    )
    // Cinema mode: in fullscreen the chrome fades out after a few idle seconds. The layout keeps
    // its space so the nebula does not jump when it returns; the cursor is a desktop concern.
    val chromeAlpha by animateFloatAsState(
        targetValue = if (chromeVisible) 1f else 0f,
        animationSpec = tween(durationMillis = 500),
        label = "live-hud-chrome",
    )

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0402))
            .testTag("live_hud")
    ) {
        val compact = maxWidth < 900.dp || maxHeight < 640.dp
        val outerPadding = if (compact) 18.dp else 30.dp
        val contentWidth = maxWidth - outerPadding * 2
        // The HUD is a desktop window, so the transcript sits beside the cloud rather than under
        // it. A third of the width is enough for a 70-character reading line; the cap keeps it
        // from becoming the whole window on an ultrawide display.
        val transcriptWidth = (contentWidth * 0.36f).coerceIn(320.dp, 480.dp)

        LiveBackdrop(
            palette = palette,
            accent = accent,
            modifier = Modifier.fillMaxSize(),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(outerPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.alpha(chromeAlpha)) {
                LiveTopBar(
                    state = state,
                    personaName = personaName,
                    personas = personas,
                    usage = usage,
                    accent = accent,
                    palette = palette,
                    muted = muted,
                    silenced = silenced,
                    handsFree = handsFree,
                    isFullscreen = isFullscreen,
                    alwaysOnTop = alwaysOnTop,
                    compact = compact,
                    onPersonaSelected = onPersonaSelected,
                    onToggleFullscreen = onToggleFullscreen,
                    onToggleAlwaysOnTop = onToggleAlwaysOnTop,
                    onClose = onClose,
                )
            }

            val onCoreTap = {
                if (state == AssistantState.IDLE || state == AssistantState.LISTENING) {
                    onMicClick()
                } else {
                    onStopClick()
                }
            }

            if (compact) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    LiveCore(
                        state = state,
                        accent = accent,
                        palette = palette,
                        time = time,
                        level = level,
                        history = history,
                        energy = energy,
                        nebula = nebula,
                        compact = true,
                        onTap = onCoreTap,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                weather?.let {
                    LiveWeatherPanel(
                        weather = it,
                        accent = accent,
                        palette = palette,
                        compact = true,
                        onRefresh = onRefreshWeather,
                    )
                    Spacer(Modifier.height(6.dp))
                }
                LiveStatsPanel(
                    telemetry = telemetry,
                    modelName = modelName,
                    accent = accent,
                    palette = palette,
                    compact = true,
                )
                Spacer(Modifier.height(8.dp))
                LiveTranscript(
                    state = state,
                    accent = accent,
                    palette = palette,
                    messages = messages,
                    voiceDuration = voiceDuration,
                    ttsPlaybackFraction = ttsPlaybackFraction,
                    ttsWordTimestamps = ttsWordTimestamps,
                    compact = true,
                    panel = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        contentAlignment = Alignment.Center,
                    ) {
                        LiveCore(
                            state = state,
                            accent = accent,
                            palette = palette,
                            time = time,
                            level = level,
                            history = history,
                            energy = energy,
                            nebula = nebula,
                            compact = false,
                            onTap = onCoreTap,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Column(
                        modifier = Modifier.width(transcriptWidth).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        weather?.let {
                            LiveWeatherPanel(
                                weather = it,
                                accent = accent,
                                palette = palette,
                                compact = false,
                                onRefresh = onRefreshWeather,
                            )
                        }
                        LiveStatsPanel(
                            telemetry = telemetry,
                            modelName = modelName,
                            accent = accent,
                            palette = palette,
                            compact = false,
                        )
                        LiveTranscript(
                            state = state,
                            accent = accent,
                            palette = palette,
                            messages = messages,
                            voiceDuration = voiceDuration,
                            ttsPlaybackFraction = ttsPlaybackFraction,
                            ttsWordTimestamps = ttsWordTimestamps,
                            compact = false,
                            panel = true,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                        )
                    }
                }
            }

            Spacer(Modifier.height(if (compact) 10.dp else 16.dp))

            Box(Modifier.alpha(chromeAlpha)) {
                LiveControls(
                    state = state,
                    accent = accent,
                    muted = muted,
                    silenced = silenced,
                    handsFree = handsFree,
                    compact = compact,
                    onMicClick = onMicClick,
                    onStopClick = onStopClick,
                    onMuteToggle = onMuteToggle,
                    onSilenceToggle = onSilenceToggle,
                    onHandsFreeToggle = onHandsFreeToggle,
                    onOpenMain = onOpenMain,
                )
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────── state and level math

internal fun liveHudStateLabel(state: AssistantState): String = when (state) {
    AssistantState.IDLE -> "STANDBY"
    AssistantState.LISTENING -> "LISTENING"
    AssistantState.THINKING -> "COMPUTING"
    AssistantState.SPEAKING -> "TRANSMITTING"
}

/** What a Live HUD key press means, separated from the desktop window that dispatches it. */
enum class LiveHudShortcut {
    PUSH_TO_TALK_START,
    PUSH_TO_TALK_STOP,
    TOGGLE_MUTE,
    TOGGLE_HANDS_FREE,
    TOGGLE_SILENCE,
}

/**
 * The HUD's keyboard shortcuts, as a pure mapping so the window handler stays a dispatcher and
 * the mapping is testable on the JVM.
 *
 * Space is hold-to-talk: a fresh press starts a capture, and the release stops it. Bare M, H and S
 * toggle mute, hands-free and silence. A modifier makes any of them an ordinary key press, so
 * Ctrl+M and friends are not stolen from whatever else the desktop may want them for.
 */
/** How long the fullscreen HUD stays untouched before its chrome fades out. */
const val LIVE_HUD_CHROME_IDLE_MILLIS = 4_000L

/** Cinema mode: the chrome is visible whenever the window is not fullscreen, or after activity. */
fun liveHudChromeVisible(isFullscreen: Boolean, idleMillis: Long): Boolean =
    !isFullscreen || idleMillis < LIVE_HUD_CHROME_IDLE_MILLIS

fun liveHudShortcutFor(
    key: Key,
    isKeyDown: Boolean,
    spaceHeld: Boolean,
    ctrl: Boolean = false,
    alt: Boolean = false,
    meta: Boolean = false,
    shift: Boolean = false,
): LiveHudShortcut? {
    if (ctrl || alt || meta) return null
    if (key == Key.Spacebar) {
        return when {
            isKeyDown && !spaceHeld -> LiveHudShortcut.PUSH_TO_TALK_START
            !isKeyDown && spaceHeld -> LiveHudShortcut.PUSH_TO_TALK_STOP
            else -> null
        }
    }
    if (!isKeyDown || shift) return null
    return when (key) {
        Key.M -> LiveHudShortcut.TOGGLE_MUTE
        Key.H -> LiveHudShortcut.TOGGLE_HANDS_FREE
        Key.S -> LiveHudShortcut.TOGGLE_SILENCE
        else -> null
    }
}

/** How a telemetry value is coloured. Only temperatures use anything but [NORMAL]. */
internal enum class TelemetryTone { NORMAL, WARN, HOT }

internal data class TelemetrySegment(val text: String, val tone: TelemetryTone = TelemetryTone.NORMAL)

internal data class TelemetryRow(val segments: List<TelemetrySegment>) {
    /** The row as plain text, for tests and the compact one-line panel. */
    val text: String get() = segments.joinToString("") { it.text }
}

internal fun liveHudTemperatureTone(celsius: Float): TelemetryTone = when {
    celsius >= 85f -> TelemetryTone.HOT
    celsius >= 75f -> TelemetryTone.WARN
    else -> TelemetryTone.NORMAL
}

/** Drop the `[Server] ` routing prefix the model picker stores in a persona. */
internal fun liveHudModelLabel(model: String): String? =
    model.trim().replace(Regex("^\\[[^\\]]+]\\s*"), "").trim().takeIf { it.isNotEmpty() }

/** `VRAM 6% (0.7/12.0 GB)`, or null when the driver does not publish both counters. */
internal fun liveHudVramLabel(usedBytes: Long?, totalBytes: Long?): String? {
    if (usedBytes == null || totalBytes == null || totalBytes <= 0L) return null
    val percent = (usedBytes.toFloat() / totalBytes * 100f).roundToInt().coerceIn(0, 100)
    val gib = 1024.0 * 1024.0 * 1024.0
    val used = usedBytes / gib
    val total = totalBytes / gib
    return "VRAM $percent% (" +
        "${String.format(java.util.Locale.US, "%.1f", used)}/" +
        "${String.format(java.util.Locale.US, "%.1f", total)} GB)"
}

/**
 * The host panel's rows, in the order the HUD reads them.
 *
 * A missing reading removes its piece rather than printing a confident zero — the first CPU sample
 * has no previous counter to diff, and a machine without an amdgpu sensor has no GPU row at all.
 * An all-missing reading (and no model) returns an empty list, which hides the panel entirely.
 * Temperature segments carry a tone so the panel can colour them without parsing its own text.
 */
internal fun liveHudTelemetryRows(
    telemetry: HostTelemetry,
    modelName: String? = null,
): List<TelemetryRow> {
    val rows = mutableListOf<TelemetryRow>()

    fun add(label: String?, parts: List<TelemetrySegment>) {
        if (parts.isEmpty()) return
        val separated = parts.flatMapIndexed { index, segment ->
            if (index == 0) listOf(segment) else listOf(TelemetrySegment(" · "), segment)
        }
        rows += TelemetryRow(
            if (label == null) separated else listOf(TelemetrySegment(label)) + separated
        )
    }

    add("CPU  ", listOfNotNull(
        telemetry.cpuPercent?.let { TelemetrySegment("${it.roundToInt()}%") },
        telemetry.cpuTempC?.let {
            TelemetrySegment("${it.roundToInt()}°C", liveHudTemperatureTone(it))
        },
    ))
    add("GPU  ", listOfNotNull(
        telemetry.gpuPercent?.let { TelemetrySegment("${it.roundToInt()}%") },
        telemetry.gpuTempC?.let {
            TelemetrySegment("${it.roundToInt()}°C", liveHudTemperatureTone(it))
        },
        telemetry.gpuPowerW?.let { TelemetrySegment("${it.roundToInt()} W") },
        telemetry.gpuFanRpm?.let { TelemetrySegment("${it.roundToInt()} rpm") },
    ))
    add(null, listOfNotNull(
        telemetry.memoryPercent?.let { TelemetrySegment("RAM ${it.roundToInt()}%") },
        telemetry.loadAverage1m?.let {
            TelemetrySegment(String.format(java.util.Locale.US, "LOAD %.1f", it))
        },
        telemetry.systemTempC?.let {
            TelemetrySegment("SYS ${it.roundToInt()}°C", liveHudTemperatureTone(it))
        },
    ))
    liveHudVramLabel(telemetry.vramUsedBytes, telemetry.vramTotalBytes)?.let {
        rows += TelemetryRow(listOf(TelemetrySegment(it)))
    }
    liveHudModelLabel(modelName.orEmpty())?.let {
        rows += TelemetryRow(listOf(TelemetrySegment("MODEL $it")))
    }
    return rows
}

/**
 * The level the ring should chase at [timeSeconds].
 *
 * LISTENING and SPEAKING are measurements. IDLE and THINKING are intentionally decorative: there
 * is no open microphone to measure in either, and a HUD that moved as if it heard something while
 * it did not would be a lie about the microphone. The SPEAKING fallback is the system-TTS route,
 * which exposes no samples; it is a speech-shaped cadence, not an amplitude claim.
 */
internal fun liveHudLevel(
    state: AssistantState,
    micAmplitude: Float,
    speechAmplitude: Float,
    timeSeconds: Double,
): Float {
    val mic = micAmplitude.coerceIn(0f, 1f)
    val speech = speechAmplitude.coerceIn(0f, 1f)
    return when (state) {
        AssistantState.IDLE ->
            0.08f + 0.04f * sin(timeSeconds * 0.8).toFloat()
        AssistantState.LISTENING -> mic
        AssistantState.THINKING ->
            (0.28f + 0.12f * sin(timeSeconds * 2.4).toFloat() +
                0.10f * sin(timeSeconds * 6.1).toFloat()).coerceIn(0.04f, 0.55f)
        AssistantState.SPEAKING ->
            if (speech > 0.02f) speech else {
                val cadence = (sin(timeSeconds * 9.3) * sin(timeSeconds * 3.1)).toFloat()
                (0.26f + 0.22f * cadence).coerceIn(0.06f, 0.52f)
            }
    }
}

/**
 * Attack/release smoothing for the ring.
 *
 * The VAD publishes a peak per capture chunk, and speech peaks and gaps alternate within tens of
 * milliseconds. A raw level makes the ring strobe; a symmetric filter makes it lag the voice. The
 * two rates are the usual compromise: fast enough that a syllable is visible, slow enough that the
 * gaps between words do not collapse the ring to a point.
 */
internal class LevelMeter(
    private val attackPerSecond: Float = 18f,
    private val releasePerSecond: Float = 4.5f,
) {
    private var current = 0f

    fun next(target: Float, dtSeconds: Float): Float {
        val wanted = target.coerceIn(0f, 1f)
        val dt = dtSeconds.coerceIn(0f, 0.25f)
        val rate = if (wanted >= current) attackPerSecond else releasePerSecond
        val step = rate * dt
        current = if (wanted >= current) {
            minOf(wanted, current + step)
        } else {
            maxOf(wanted, current - step)
        }
        return current
    }
}

/** The last [size] levels, newest first, for the travelling waveform ring. */
internal class LevelHistory(private val size: Int) {
    private val values = FloatArray(size)
    private var head = 0

    fun push(value: Float) {
        values[head] = value
        head = (head + 1) % size
    }

    /** The value [age] frames ago, where 0 is the most recently pushed. */
    fun at(age: Int): Float = values[((head - 1 - age) % size + size) % size]
}

// ─────────────────────────────────────────────────────────────── chrome

@Composable
private fun LiveTopBar(
    state: AssistantState,
    personaName: String,
    personas: List<Persona>,
    usage: UsageInfo,
    accent: Color,
    palette: LiveHudPalette,
    muted: Boolean,
    silenced: Boolean,
    handsFree: Boolean,
    isFullscreen: Boolean,
    alwaysOnTop: Boolean,
    compact: Boolean,
    onPersonaSelected: (Persona) -> Unit,
    onToggleFullscreen: () -> Unit,
    onToggleAlwaysOnTop: () -> Unit,
    onClose: () -> Unit,
) {
    var personaMenuOpen by remember { mutableStateOf(false) }
    var now by remember { mutableStateOf(LocalTime.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = LocalTime.now()
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            Box {
                Text(
                    text = "◆ ${personaName.take(if (compact) 14 else 28).uppercase()} ▾",
                    fontFamily = FontFamily.Monospace,
                    fontSize = if (compact) 10.sp else 12.sp,
                    letterSpacing = 3.sp,
                    color = accent.copy(alpha = 0.95f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clickable { personaMenuOpen = true }
                        .testTag("live_persona_name"),
                )
                DropdownMenu(
                    expanded = personaMenuOpen,
                    onDismissRequest = { personaMenuOpen = false },
                ) {
                    personas.forEach { persona ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    persona.name,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                )
                            },
                            onClick = {
                                personaMenuOpen = false
                                onPersonaSelected(persona)
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = buildString {
                    append(liveHudStateLabel(state))
                    if (handsFree) append(" · HANDS-FREE")
                    if (muted) append(" · MUTED")
                    if (silenced) append(" · SILENT")
                },
                fontFamily = FontFamily.Monospace,
                fontSize = if (compact) 8.sp else 9.sp,
                letterSpacing = 2.sp,
                color = palette.muted.copy(alpha = 0.72f),
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = now.format(HUD_TIME),
                    fontFamily = FontFamily.Monospace,
                    fontSize = if (compact) 10.sp else 12.sp,
                    letterSpacing = 2.sp,
                    color = palette.muted.copy(alpha = 0.88f),
                )
                Text(
                    text = if (usage.totalTokens > 0) "TOK ${usage.totalTokens}" else "STANDBY",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 8.sp,
                    letterSpacing = 1.5.sp,
                    color = palette.muted.copy(alpha = 0.55f),
                )
            }
            Spacer(Modifier.width(if (compact) 10.dp else 18.dp))
            LiveIconButton(
                icon = Icons.Default.Star,
                description = if (alwaysOnTop) "Stop keeping on top" else "Keep on top",
                tint = accent,
                active = alwaysOnTop,
                size = if (compact) 38.dp else 44.dp,
                onClick = onToggleAlwaysOnTop,
            )
            Spacer(Modifier.width(8.dp))
            LiveIconButton(
                icon = if (isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                description = if (isFullscreen) "Exit fullscreen" else "Fullscreen",
                tint = accent,
                size = if (compact) 38.dp else 44.dp,
                onClick = onToggleFullscreen,
            )
            Spacer(Modifier.width(8.dp))
            LiveIconButton(
                icon = Icons.Default.Close,
                description = "Close Live HUD",
                tint = palette.muted.copy(alpha = 0.78f),
                size = if (compact) 38.dp else 44.dp,
                onClick = onClose,
            )
        }
    }
}

@Composable
private fun LiveControls(
    state: AssistantState,
    accent: Color,
    muted: Boolean,
    silenced: Boolean,
    handsFree: Boolean,
    compact: Boolean,
    onMicClick: () -> Unit,
    onStopClick: () -> Unit,
    onMuteToggle: () -> Unit,
    onSilenceToggle: () -> Unit,
    onHandsFreeToggle: () -> Unit,
    onOpenMain: () -> Unit,
) {
    val iconSize = if (compact) 40.dp else 48.dp
    val gap = if (compact) 10.dp else 16.dp
    val active = state == AssistantState.LISTENING ||
        state == AssistantState.THINKING ||
        state == AssistantState.SPEAKING

    // A centred cluster rather than the old SpaceEvenly row: five controls spread to the window
    // edges read as five unrelated buttons, and the primary button needs its neighbours near it.
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LiveIconButton(
            icon = if (muted) Icons.Default.MicOff else Icons.Default.Mic,
            description = if (muted) "Unmute microphone" else "Mute microphone",
            tint = accent,
            active = muted,
            size = iconSize,
            onClick = onMuteToggle,
        )
        Spacer(Modifier.width(gap))
        LiveIconButton(
            icon = Icons.Default.Hearing,
            description = if (handsFree) "Hands-free on" else "Hands-free off",
            tint = accent,
            active = handsFree,
            size = iconSize,
            onClick = onHandsFreeToggle,
        )
        Spacer(Modifier.width(gap))
        LivePrimaryButton(
            active = active,
            tint = accent,
            size = if (compact) 54.dp else 64.dp,
            onClick = if (active) onStopClick else onMicClick,
        )
        Spacer(Modifier.width(gap))
        LiveIconButton(
            icon = if (silenced) Icons.AutoMirrored.Filled.VolumeOff
            else Icons.AutoMirrored.Filled.VolumeUp,
            description = if (silenced) "Enable speaking" else "Silence replies",
            tint = accent,
            active = silenced,
            size = iconSize,
            onClick = onSilenceToggle,
        )
        Spacer(Modifier.width(gap))
        // The fifth slot used to stay empty to keep the primary button centred. Filling it with
        // the way back to the classic screen keeps the geometry and gives the HUD a second exit
        // that does not close the voice surface.
        LiveIconButton(
            icon = Icons.Default.Home,
            description = "Open the main window",
            tint = accent,
            size = iconSize,
            onClick = onOpenMain,
        )
    }
}

@Composable
private fun LiveIconButton(
    icon: ImageVector,
    description: String,
    tint: Color,
    size: Dp,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(size * 0.32f)
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(tint.copy(alpha = if (active) 0.16f else 0.05f))
            .border(1.dp, tint.copy(alpha = if (active) 0.55f else 0.18f), shape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = tint.copy(alpha = if (active) 1f else 0.65f),
            modifier = Modifier.size(size * 0.45f),
        )
    }
}

@Composable
private fun LivePrimaryButton(
    active: Boolean,
    tint: Color,
    size: Dp,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(
                brush = Brush.radialGradient(
                    listOf(tint.copy(alpha = 0.34f), tint.copy(alpha = 0.06f)),
                ),
                shape = CircleShape,
            )
            .border(1.dp, tint.copy(alpha = 0.55f), CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = if (active) "Stop" else "Start listening" },
        contentAlignment = Alignment.Center,
    ) {
        if (active) {
            Box(
                modifier = Modifier
                    .size(size * 0.30f)
                    .background(tint, RoundedCornerShape(4.dp))
            )
        } else {
            Icon(
                Icons.Default.Mic,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(size * 0.38f),
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────── host stats

/**
 * The machine's own load and temperatures, above the transcript.
 *
 * Deliberately silent when [HostTelemetry] has no values (a test, an unsupported machine, a first
 * CPU sample) and labelled HOST rather than the model server's name: the seam reads this machine,
 * so claiming a remote Ollama host's numbers here would be a lie.
 */
@Composable
private fun LiveStatsPanel(
    telemetry: HostTelemetry,
    modelName: String?,
    accent: Color,
    palette: LiveHudPalette,
    compact: Boolean,
) {
    val rows = liveHudTelemetryRows(telemetry, modelName)
    if (rows.isEmpty()) return

    val shape = RoundedCornerShape(if (compact) 8.dp else 12.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(accent.copy(alpha = 0.05f))
            .border(1.dp, accent.copy(alpha = 0.16f), shape)
            .padding(
                horizontal = if (compact) 10.dp else 14.dp,
                vertical = if (compact) 5.dp else 9.dp,
            )
            .testTag("live_stats"),
    ) {
        if (compact) {
            Text(
                text = buildAnnotatedString {
                    rows.forEachIndexed { index, row ->
                        if (index > 0) append("   ")
                        row.segments.forEach { segment ->
                            withStyle(SpanStyle(color = telemetryColor(segment.tone, palette))) {
                                append(segment.text)
                            }
                        }
                    }
                },
                fontFamily = FontFamily.Monospace,
                fontSize = 8.sp,
                letterSpacing = 0.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "HOST",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 8.sp,
                    letterSpacing = 2.sp,
                    color = accent.copy(alpha = 0.8f),
                )
                rows.forEach { row ->
                    Text(
                        text = buildAnnotatedString {
                            row.segments.forEach { segment ->
                                withStyle(SpanStyle(color = telemetryColor(segment.tone, palette))) {
                                    append(segment.text)
                                }
                            }
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        letterSpacing = 0.4.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun telemetryColor(tone: TelemetryTone, palette: LiveHudPalette): Color = when (tone) {
    TelemetryTone.NORMAL -> palette.muted.copy(alpha = 0.9f)
    TelemetryTone.WARN -> Color(0xFFFFB74D)
    TelemetryTone.HOT -> Color(0xFFFF5252)
}

/**
 * The weather the configured MCP server answered, above the host panel.
 *
 * The text is shown as the server wrote it; the header carries the fetch time so a stale reading
 * is visible as a time rather than silently pretending to be live. The refresh control restarts
 * the poll immediately.
 */
@Composable
private fun LiveWeatherPanel(
    weather: WeatherSnapshot,
    accent: Color,
    palette: LiveHudPalette,
    compact: Boolean,
    onRefresh: () -> Unit,
) {
    val lines = liveHudWeatherLines(weather)
    if (lines.isEmpty()) return

    val fetched = java.time.Instant.ofEpochMilli(weather.fetchedAtMillis)
        .atZone(java.time.ZoneId.systemDefault())
        .toLocalTime()
        .format(HUD_TIME)
    val stale = liveHudWeatherStale(weather, System.currentTimeMillis())
    val shape = RoundedCornerShape(if (compact) 8.dp else 12.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(accent.copy(alpha = 0.05f))
            .border(1.dp, accent.copy(alpha = 0.16f), shape)
            .padding(
                horizontal = if (compact) 10.dp else 14.dp,
                vertical = if (compact) 5.dp else 9.dp,
            )
            .testTag("live_weather"),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "WEATHER · $fetched" + if (stale) " · STALE" else "",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 8.sp,
                    letterSpacing = 2.sp,
                    color = if (stale) Color(0xFFFFB74D) else accent.copy(alpha = 0.8f),
                )
                Icon(
                    Icons.Default.Refresh,
                    contentDescription = "Refresh weather",
                    tint = accent.copy(alpha = 0.7f),
                    modifier = Modifier
                        .size(if (compact) 12.dp else 14.dp)
                        .clickable(onClick = onRefresh),
                )
            }
            if (compact) {
                Text(
                    text = lines.take(2).joinToString("   "),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 8.sp,
                    color = palette.muted.copy(alpha = 0.9f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                lines.forEach { line ->
                    Text(
                        text = line,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        letterSpacing = 0.3.sp,
                        color = palette.muted.copy(alpha = 0.9f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────── transcript

@Composable
private fun LiveTranscript(
    state: AssistantState,
    accent: Color,
    palette: LiveHudPalette,
    messages: List<ChatMessage>,
    voiceDuration: Int,
    ttsPlaybackFraction: Float?,
    ttsWordTimestamps: String?,
    compact: Boolean,
    panel: Boolean,
    modifier: Modifier,
) {
    val scroll = rememberScrollState()
    val lastAssistant = messages.lastOrNull { it.role == "assistant" && !it.isError }
    val lastUser = messages.lastOrNull { it.role == "user" }
    val speaking = state == AssistantState.SPEAKING
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }

    // Arriving content jumps to the newest text; while the player owns a highlight the
    // teleprompter below owns the scrollbar instead. Two owners fighting for it is how the
    // spoken word ends up off-screen.
    LaunchedEffect(messages.size, state) {
        if (speaking && ttsPlaybackFraction != null) return@LaunchedEffect
        if (scroll.maxValue > 0) scroll.scrollTo(scroll.maxValue)
    }

    val activeRange = if (speaking && lastAssistant != null && ttsPlaybackFraction != null) {
        ttsActiveWordRange(
            lastAssistant.text,
            ttsWordTimestamps,
            ttsPlaybackFraction,
            voiceDuration,
        )
    } else null

    // The old version mapped the playback fraction onto the whole scroll range. That is not
    // where the word is: a reply's scroll range depends on its font and wrapping, not on how long
    // the voice takes, so the box stayed pinned at the end. Measure the highlighted word in the
    // laid-out text and keep it a third of a viewport below the top.
    LaunchedEffect(activeRange, speaking, textLayout) {
        val range = activeRange ?: return@LaunchedEffect
        val layout = textLayout ?: return@LaunchedEffect
        if (!speaking || scroll.isScrollInProgress) return@LaunchedEffect
        if (layout.layoutInput.text.text != lastAssistant?.text) return@LaunchedEffect
        if (range.first !in 0 until layout.layoutInput.text.length) return@LaunchedEffect
        if (scroll.maxValue <= 0 || scroll.viewportSize <= 0) return@LaunchedEffect
        val wordTop = layout.getBoundingBox(range.first).top
        val target = (wordTop - scroll.viewportSize / 3f).roundToInt()
        scroll.scrollTo(target.coerceIn(0, scroll.maxValue))
    }

    val labelAlign = if (compact) TextAlign.Center else TextAlign.Start
    val columnAlign = if (compact) Alignment.CenterHorizontally else Alignment.Start
    val shape = RoundedCornerShape(if (compact) 12.dp else 18.dp)

    Column(
        modifier = modifier
            .clip(shape)
            .background(palette.deep.copy(alpha = 0.58f))
            .border(1.dp, accent.copy(alpha = 0.18f), shape)
            .padding(
                horizontal = if (compact) 12.dp else 18.dp,
                vertical = if (compact) 10.dp else 16.dp,
            ),
        horizontalAlignment = columnAlign,
    ) {
        Text(
            text = if (speaking) "TRANSCRIPT · SPEAKING" else "TRANSCRIPT",
            fontFamily = FontFamily.Monospace,
            fontSize = 8.sp,
            letterSpacing = 3.sp,
            color = if (speaking) accent.copy(alpha = 0.88f) else palette.muted.copy(alpha = 0.62f),
            modifier = Modifier.fillMaxWidth(),
            textAlign = labelAlign,
        )
        Spacer(Modifier.height(if (compact) 4.dp else 8.dp))

        if (lastUser != null) {
            Text(
                text = "YOU · ${lastUser.text.replace('\n', ' ')}",
                fontFamily = FontFamily.Monospace,
                fontSize = if (compact) 8.sp else 9.sp,
                letterSpacing = 1.5.sp,
                color = palette.muted.copy(alpha = 0.55f),
                maxLines = if (panel) 2 else 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = labelAlign,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(if (compact) 6.dp else 12.dp))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (panel) {
                        Modifier.weight(1f)
                    } else {
                        Modifier.heightIn(min = 44.dp, max = 110.dp)
                    }
                )
                .verticalScroll(scroll),
        ) {
            when {
                lastAssistant != null && lastAssistant.text.isNotBlank() -> Text(
                    text = highlightedAnnotated(lastAssistant.text, activeRange, accent),
                    fontFamily = FontFamily.Monospace,
                    fontSize = if (compact) 13.sp else 17.sp,
                    lineHeight = if (compact) 19.sp else 26.sp,
                    color = if (state == AssistantState.IDLE) {
                        palette.hot.copy(alpha = 0.56f)
                    } else {
                        palette.hot.copy(alpha = 0.95f)
                    },
                    textAlign = if (compact) TextAlign.Center else TextAlign.Start,
                    onTextLayout = { textLayout = it },
                    modifier = Modifier.fillMaxWidth(),
                )
                state == AssistantState.THINKING -> Text(
                    text = "COMPUTING …",
                    fontFamily = FontFamily.Monospace,
                    fontSize = if (compact) 13.sp else 15.sp,
                    letterSpacing = 3.sp,
                    color = accent.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = labelAlign,
                )
                state == AssistantState.LISTENING -> Text(
                    text = "LISTENING — SPEAK NOW",
                    fontFamily = FontFamily.Monospace,
                    fontSize = if (compact) 11.sp else 13.sp,
                    letterSpacing = 3.sp,
                    color = accent.copy(alpha = 0.75f),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = labelAlign,
                )
                else -> Text(
                    text = "STANDBY — AWAITING INPUT",
                    fontFamily = FontFamily.Monospace,
                    fontSize = if (compact) 11.sp else 13.sp,
                    letterSpacing = 3.sp,
                    color = palette.muted.copy(alpha = 0.42f),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = labelAlign,
                )
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────── drawing

@Composable
private fun LiveBackdrop(
    palette: LiveHudPalette,
    accent: Color,
    modifier: Modifier,
) {
    val stars = remember {
        val rng = kotlin.random.Random(20)
        List(120) { Triple(rng.nextFloat(), rng.nextFloat(), rng.nextFloat()) }
    }
    Canvas(modifier = modifier) {
        // Static on purpose. The backdrop is scenery; the cloud is the thing that moves.
        drawRect(Brush.verticalGradient(listOf(palette.background, palette.backgroundDeep)))
        drawRect(
            Brush.radialGradient(
                colors = listOf(accent.copy(alpha = 0.18f), Color.Transparent),
                center = center,
                radius = size.minDimension * 0.80f,
            )
        )
        // A few large, almost invisible tinted clouds: the backdrop is hazy rather than a clean
        // black field. Static, so they cost one draw per accent change.
        listOf(
            Triple(0.24f, 0.30f, 0.30f),
            Triple(0.76f, 0.62f, 0.34f),
            Triple(0.62f, 0.20f, 0.22f),
            Triple(0.14f, 0.74f, 0.26f),
        ).forEach { (x, y, fraction) ->
            val cloudR = size.minDimension * fraction
            val centre = Offset(x * size.width, y * size.height)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(palette.primary.copy(alpha = 0.05f), Color.Transparent),
                    center = centre,
                    radius = cloudR,
                ),
                radius = cloudR,
                center = centre,
            )
        }

        stars.forEach { (x, y, phase) ->
            val twinkle = 0.10f + 0.36f * (0.5f + 0.5f * sin(phase * 10f))
            drawCircle(
                color = if (phase > 0.86f) {
                    palette.hot.copy(alpha = twinkle)
                } else {
                    Color.White.copy(alpha = twinkle * 0.7f)
                },
                radius = if (phase > 0.93f) 2.0f else 1.2f,
                center = Offset(x * size.width, y * size.height),
            )
        }

        // A horizon grid in the lower third: enough to read as a HUD surface, faint enough not to
        // compete with the transcript. Drawn as lines rather than a bitmap so it scales with the
        // window and costs nothing to keep crisp.
        for (i in 0..24) {
            val y = size.height * (0.66f + i * 0.014f)
            drawLine(
                color = accent.copy(alpha = 0.045f),
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1f,
            )
        }
        for (i in 1..12) {
            val x = size.width * i / 13f
            drawLine(
                color = accent.copy(alpha = 0.028f),
                start = Offset(x, size.height * 0.66f),
                end = Offset(x, size.height),
                strokeWidth = 1f,
            )
        }

        drawRect(
            Brush.radialGradient(
                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f)),
                center = center,
                radius = size.minDimension * 0.78f,
            )
        )
    }
}

@Composable
private fun LiveCore(
    state: AssistantState,
    accent: Color,
    palette: LiveHudPalette,
    time: State<Float>,
    level: State<Float>,
    history: LevelHistory,
    energy: Float,
    nebula: NebulaRenderer,
    compact: Boolean,
    onTap: () -> Unit,
    modifier: Modifier,
) {
    Box(
        modifier = modifier
            .clickable(onClick = onTap)
            .semantics { contentDescription = "Live HUD core" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val t = time.value
            val lvl = level.value
            val c = center

            // The cloud is the subject now: no rings, spokes, lattice or equator. Those were the
            // "spinning wheel" the user rejected; this is one volume of light with a hot centre.
            val drawn = if (nebula.available) {
                var painted = false
                drawIntoCanvas { canvas ->
                    painted = nebula.draw(
                        canvas = canvas.skiaCanvas,
                        width = size.width,
                        height = size.height,
                        timeSeconds = t,
                        level = lvl,
                        energy = energy,
                        primary = accent.rgb(),
                        secondary = palette.secondary.rgb(),
                        hot = palette.hot.rgb(),
                        deep = palette.deep.rgb(),
                    )
                }
                painted
            } else {
                false
            }
            if (!drawn) drawNebulaFallback(accent, palette, t, lvl)

            // The stage is a centred square inside the left pane. The shader fades the cloud
            // before the square's edge, and this is the square the brackets and the voice trace
            // frame, so a wide window does not stretch the HUD's geometry into a letterbox.
            val stage = minOf(size.width, size.height)
            val stageLeft = (size.width - stage) / 2f
            val stageTop = (size.height - stage) / 2f
            val stageRight = stageLeft + stage
            val stageBottom = stageTop + stage

            // A horizontal voice trace under the cloud. It is the shape a voice visualiser is
            // recognised by, and it keeps the audio interaction legible without turning the
            // cloud into a ring. The amplitude follows the smoothed level so a spoken syllable
            // visibly reaches the trace; silence leaves a nearly flat line.
            if (state != AssistantState.THINKING) {
                val samples = 64
                val waveY = stageTop + stage * 0.86f
                val halfWidth = stage * 0.38f
                val amplitude = stage * (0.05f + 0.14f * lvl)
                val minY = stageTop + stage * 0.02f
                val maxY = stageBottom - stage * 0.02f
                val path = Path()
                for (i in 0 until samples) {
                    val v = history.at(i * 2)
                    val x = c.x - halfWidth + (i / (samples - 1f)) * halfWidth * 2f
                    val y = (waveY - v * amplitude).coerceIn(minY, maxY)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    color = accent.copy(alpha = 0.16f + 0.20f * lvl),
                    style = Stroke(width = maxOf(2f, stage * 0.012f)),
                )
                drawPath(
                    path = path,
                    color = accent.copy(alpha = 0.72f),
                    style = Stroke(width = maxOf(1f, stage * 0.0028f)),
                )
            }

            // Four corner brackets: the HUD's frame, not an orbit.
            val inset = stage * 0.035f
            val bracket = stage * 0.10f
            val cornerColor = accent.copy(alpha = 0.22f)
            val lineWidth = maxOf(1f, stage * 0.0025f)
            fun bracketAt(x: Float, y: Float, dx: Float, dy: Float) {
                drawLine(cornerColor, Offset(x, y), Offset(x + dx, y), lineWidth)
                drawLine(cornerColor, Offset(x, y), Offset(x, y + dy), lineWidth)
            }
            bracketAt(stageLeft + inset, stageTop + inset, bracket, bracket)
            bracketAt(stageRight - inset, stageTop + inset, -bracket, bracket)
            bracketAt(stageLeft + inset, stageBottom - inset, bracket, -bracket)
            bracketAt(stageRight - inset, stageBottom - inset, -bracket, -bracket)
        }

        Column(
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = liveHudStateLabel(state),
                fontFamily = FontFamily.Monospace,
                fontSize = if (compact) 8.sp else 10.sp,
                letterSpacing = 3.sp,
                color = accent.copy(alpha = 0.82f),
            )
            if (state == AssistantState.IDLE) {
                Text(
                    text = "TAP CORE TO TALK",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 7.sp,
                    letterSpacing = 2.sp,
                    color = palette.muted.copy(alpha = 0.50f),
                )
            }
        }
    }
}

/**
 * The shader-free cloud, used only when Skia rejects the SkSL. It is deliberately simpler than
 * the shader — a tinted core with three offset lobes — but it still reads as a living volume, so
 * a failed compile degrades the look rather than the feature.
 */
private fun DrawScope.drawNebulaFallback(
    accent: Color,
    palette: LiveHudPalette,
    timeSeconds: Float,
    level: Float,
) {
    val breath = 1f + 0.04f * sin(timeSeconds * 0.6f) + 0.22f * level
    val radius = size.minDimension * 0.36f * breath
    val centre = center
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                accent.copy(alpha = 0.42f),
                palette.secondary.copy(alpha = 0.20f),
                Color.Transparent,
            ),
            center = centre,
            radius = radius * 1.8f,
        ),
        radius = radius * 1.8f,
        center = centre,
    )
    for (i in 0..2) {
        val angle = timeSeconds * 0.11f + i * 2.094f
        val offset = Offset(
            centre.x + cos(angle) * radius * 0.28f,
            centre.y + sin(angle * 1.3f) * radius * 0.20f,
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    palette.primary.copy(alpha = 0.32f),
                    palette.secondary.copy(alpha = 0.10f),
                    Color.Transparent,
                ),
                center = offset,
                radius = radius * 0.85f,
            ),
            radius = radius * 0.85f,
            center = offset,
        )
    }
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                palette.hot.copy(alpha = 0.75f + 0.25f * level),
                accent.copy(alpha = 0.30f + 0.25f * level),
                Color.Transparent,
            ),
            center = centre,
            radius = radius * (0.52f + 0.10f * level),
        ),
        radius = radius * (0.52f + 0.10f * level),
        center = centre,
    )
}

/** The shader wants three floats; Compose colours are float components already. */
private fun Color.rgb(): FloatArray = floatArrayOf(red, green, blue)

private val HUD_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
