package com.nikosm.voiceassistant

// The `android.*` imports are gone. Two survive as packages rather than as imports, and both are
// deliberate:
//
//   * `android.util.Log` — every call in this file is either fully qualified or covered by the
//     import below, and both resolve against `core/src/main/kotlin/android/util/Log.kt`, the one
//     shim in this tree (PLAN.md §7a). It forwards to `LogSink`, which is how a file that upstream
//     logged through the platform's global logger reaches the project logger without a single call
//     site changing. That is the shim's whole purpose, and rewriting 60 logging calls to prove a
//     point would have hidden the diff that actually matters.
//   * `androidx.compose.ui.graphics.Color` — `Persona.themeColor` is a Compose `Color` and
//     `Models.kt` is byte-identical (PLAN.md §7), so `:core` pins `compose.ui:ui-graphics`.
//
// Everything else — `Service`, `Context`, `Uri`, `Toast`, `MediaPlayer`, `MediaRecorder`,
// `AudioManager`, the sensors, the telephony manager, `Notification*` — is either replaced by a
// seam or deleted by PLAN.md §8/§9. See docs/PROVENANCE.md for what each one became.
import android.util.Log
import androidx.compose.ui.graphics.Color
import com.nikosm.voiceassistant.ui.theme.DesktopStyle
import kotlinx.coroutines.*
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

private var vadDetector: VADDetector? = null
private var vadRecorder: VADAudioRecorder? = null

/**
 * One id for the microphone-lost notification, so a repeated loss replaces the standing card
 * rather than stacking. Numbered next to [REPLY_NOTIFICATION_ID] (7101) and clear of the
 * approval ids (2–4) and the spontaneous range (1_000+).
 */
internal const val MICROPHONE_LOST_NOTIFICATION_ID = 7102

// ---------------------------------------------------------------------------
// Cloud model list selection — tier diversity, not pure recency.
// Pure "top N by date" drops specialty tiers whenever several flagships launch
// close together. Two confirmed cases: Claude Haiku 4.5 (fast/cheap tier)
// vanished behind the Sonnet/Opus/Fable 5 releases, and DeepSeek R1-0528
// (reasoning specialist) is excluded by the newer V4 wave — neither competes
// on "newness", they serve different purposes. The selection below guarantees
// a slot for the most recent model of each available specialty tier alongside
// the most recent flagship-tier models.
// ---------------------------------------------------------------------------
private const val MAX_CLOUD_MODELS_SHOWN = 4

// Cross-provider "fast/small" tier signals in model names: Anthropic Haiku,
// OpenAI mini/nano, Google flash (incl. flash-lite), generic "lite".
private val SMALL_TIER_MODEL_PATTERNS = listOf("haiku", "mini", "nano", "flash", "lite")

// Cross-provider "reasoning specialist" signals: DeepSeek R1, "*-reasoner"
// style names, and explicit "thinking" variants.
private val REASONING_TIER_MODEL_PATTERNS = listOf("r1", "reasoner", "thinking")

private fun isSmallTierModel(name: String): Boolean {
    val n = name.lowercase()
    return SMALL_TIER_MODEL_PATTERNS.any { n.contains(it) }
}

private fun isReasoningTierModel(name: String): Boolean {
    val n = name.lowercase()
    return REASONING_TIER_MODEL_PATTERNS.any { n.contains(it) }
}

/**
 * Picks the subset shown per provider from a most-recent-first list: the most
 * recent model of each available specialty tier (fast/cheap, reasoning) is
 * always included when one exists, then the list is filled with the most
 * recent remaining models up to [maxCount]. Returned in the input (recency)
 * order.
 */
private fun <T> selectDiverseModelSubset(models: List<T>, maxCount: Int, nameOf: (T) -> String): List<T> {
    if (models.size <= maxCount) return models
    // Classify into three broad tiers. Reasoning takes precedence over the
    // small/fast check, since a name like "r1-lite" is first a reasoning model.
    val reasoningTier = mutableListOf<T>()
    val smallTier = mutableListOf<T>()
    val flagshipTier = mutableListOf<T>()
    for (m in models) {
        val n = nameOf(m).lowercase()
        when {
            isReasoningTierModel(n) -> reasoningTier.add(m)
            isSmallTierModel(n) -> smallTier.add(m)
            else -> flagshipTier.add(m)
        }
    }
    val chosen = LinkedHashSet<T>()
    flagshipTier.firstOrNull()?.let { chosen.add(it) }   // newest flagship
    smallTier.firstOrNull()?.let { chosen.add(it) }      // newest fast/cheap
    reasoningTier.firstOrNull()?.let { chosen.add(it) }  // newest reasoning specialist
    for (m in models) {
        if (chosen.size >= maxCount) break
        chosen.add(m)
    }
    return models.filter { chosen.contains(it) }
}

/**
 * The whole application core. PLAN.md §3/D1 decides what this is: **one JVM process**, so the
 * Compose UI holds this instance directly and there is no binder, no `Intent`, no second
 * executable, and no `Service` — the lifecycle is [start] and [shutdown].
 *
 * ## What it used to inherit, and where each piece went
 *
 * Upstream is `class AssistantService : Service()`, and the superclass was not decoration: `Service`
 * is a `Context`, so this class inherited the paths, the logger, the system services, the permission
 * check, the package manager and `startForeground` — and the ported member functions read all of it
 * bare. PLAN.md §3/D5 makes that [appEnv], and the seams below carry the rest.
 *
 * Two surfaces stay reachable *through this object* rather than as constructor parameters, and both
 * are forced by callers that cannot be edited:
 *
 *  - **`applicationContext`**, because the six m1 COPY files are byte-identical and
 *    `AssistantServiceSpontaneous.kt` passes exactly that name to four `:core` functions. It is
 *    typed as `AppEnv`, which is the only thing this platform has that a `Context` was standing in
 *    for, and it is the reason [AppEnv] itself carries [AppEnv.notifier]: the COPY file hands over
 *    the environment and nothing else, so anything the receiver needs has to be inside it.
 *  - **`cacheDir` / `dataDir` / `logger`**, because `AssistantServiceAudio.kt` and
 *    `AssistantServiceGateway.kt` read them bare inside member extensions. Keeping the names means
 *    the diff against upstream is about what changed rather than about a mechanical rename —
 *    which is the entire reason this file was seeded rather than retyped.
 *
 * Every other seam is a constructor parameter, per the rule this milestone pinned down: `AppEnv`
 * carries a seam only when a caller that cannot be edited forces it.
 *
 * ## What is deleted, and why none of it carries a marker
 *
 * PLAN.md §8 drops the update check and the `foregroundServiceType` machinery. §3/D8 drops echo
 * cancellation. §9 substitutes the audio-focus subsystem and the notification channel for seams
 * that do not need them. None of these is a deferral — nothing later restores them — so none
 * carries `DEFERRED TO M<n>`. See docs/PROVENANCE.md's adapted-files table for the full ledger.
 */
class AssistantService(
    /**
     * Paths, the logger, the process launcher, the notifier. D5's replacement for the `Context`
     * inheritance this class used to get from `Service`.
     */
    internal val appEnv: AppEnv,
    /**
     * Seam 2. Chunk playback, the eSpeak/TTS PCM path, and every "just play this file".
     *
     * `internal`, not `private`: the ported member functions that use it live in
     * `AssistantServiceAudio.kt`, and Kotlin's `private` on a class member is not visible to a
     * *top-level* extension — which is what those functions are, because that is the file shape
     * upstream has. This is the visibility upstream relied on too: everything it needed from the
     * service was reachable from the same package.
     */
    internal val audioPlayback: AudioPlayback,
    /** Seam 3. Which sink a playback goes to, and the earpiece toggle's device lookup. */
    internal val audioDevices: AudioDevices,
    /**
     * Seam 6, and upstream's own field name. It was `lateinit var tts: TextToSpeech` over Android's
     * engine, assigned in `onCreate`; making it a constructor parameter is what removes the
     * `lateinit` — there is no window in which the service exists without a voice.
     */
    internal val tts: TextToSpeech,
    /** Seam 1. Microphone access for push-to-talk and the hands-free loop. */
    internal val audioCapture: AudioCapture,
    /**
     * Seam 13. Every file the user chooses — persona artwork, a message attachment, an imported
     * ComfyUI workflow, an exported or imported backup.
     *
     * A constructor parameter and not a member of [AppEnv], by the rule this milestone pinned
     * down: `AppEnv` carries a seam only when a caller that cannot be edited forces it, and every
     * caller here is a Composable this port owns. Contrast [Notifier] and [Scheduler], which are
     * on `AppEnv` because a byte-identical COPY file hands over `applicationContext` and nothing
     * else.
     */
    internal val fileDialogs: FileDialogs,
    /**
     * Seams 7 and 15 already bound together: the settings blob, its corruption recovery, and the
     * image codec it needs for persona artwork.
     *
     * A parameter rather than something this class builds, because both of its seams are
     * `:platform` implementations and `:core` cannot name them. Upstream had
     * `lateinit var settingsManager: SettingsManager` assigned in `onCreate` for a different
     * reason — constructing a `Service` cannot do work — and the effect is the same: whoever owns
     * the process hands it over rather than having it built here.
     */
    internal val settingsManager: SettingsManager,
    /**
     * M9: the platform transports for MCP servers. Defaulted to [McpTransportFactory.NONE] — the
     * one that refuses every open in words — so a test that never configures MCP cannot spawn a
     * process or open a socket by accident, and a build without the implementation still compiles.
     */
    internal val mcpTransportFactory: McpTransportFactory = McpTransportFactory.NONE,
    /**
     * M16: the terminal seam. Defaulted to [CommandRunner.NONE], which refuses in words — the same
     * rule as [mcpTransportFactory]: a test that never configures commands cannot spawn a process by
     * accident, and a build without the platform implementation still compiles. Commands are also
     * off by default in settings, so reaching the refusal at all means the wiring is wrong.
     */
    internal val commandRunner: CommandRunner = CommandRunner.NONE,
    /**
     * M18.3: PDF text and page rendering. Defaulted to [DocumentTools.NONE] for the same rule as
     * the other platform seams: an ordinary turn, or a test, cannot spawn poppler by accident.
     * DOCX parsing is pure JDK code in `:core` and needs no seam.
     */
    internal val documentTools: DocumentTools = DocumentTools.NONE,
    /**
     * M19: the screen-capture seam. Defaulted to [ScreenCapture.NONE], which returns null — a test
     * that never configures screen vision cannot photograph the machine it runs on, and the tool
     * is off in settings by default as well.
     */
    internal val screenCapture: ScreenCapture = ScreenCapture.NONE,
    /**
     * M20 follow-up: the host's own CPU/GPU/memory readings for the Live HUD. Defaulted to
     * [SystemTelemetry.NONE] for the same rule as the other platform seams: a test (and a build
     * without the implementation) reports nothing rather than reading the machine it runs on.
     */
    internal val systemTelemetry: SystemTelemetry = SystemTelemetry.NONE,
) {

    /**
     * What upstream got from `Context` (PLAN.md §3/D5). There is no `Context` here, and these are
     * read bare by member extensions in the ported files — see the class note.
     */
    val applicationContext: AppEnv get() = appEnv

    /**
     * **A `java.io.File`, and that is the COPY files' doing rather than a preference.**
     *
     * `Context.cacheDir` returns a `File` upstream, so this member has always been one, and two of
     * the six m1 files are written against that type and may not be edited: `AssistantServiceComfy.kt`
     * opens with `File(cacheDir, "gen_….png")` and follows it with `destination.name`,
     * `FileOutputStream(partial)`, `partial.renameTo(destination)` and `partial.delete()`, and
     * `AssistantServiceImageGen.kt` takes a `File` into `publishGeneratedImage` and stores
     * `imageFile.absolutePath`. A `Path` here makes six lines of a byte-identical file fail to
     * compile, and demoting two COPY files to have a nicer type inside this one is the tail wagging
     * the dog.
     *
     * The ported code that wants a `Path` — and `:core`'s own convention is `Path`, per AGENTS.md §4
     * — says so with `.toPath()`, which is a view of this same directory rather than a second one.
     * [appEnv]'s own [AppEnv.cacheDir] stays a `Path`: it is the seam's type, and this is a view of
     * it kept for the callers that cannot be changed.
     */
    val cacheDir: File = appEnv.cacheDir.toFile()
    val dataDir: Path get() = appEnv.dataDir
    val logger: AppLogger get() = appEnv.logger

    val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * M9: the live MCP connections. Lazy in the only sense that matters — nothing is opened until a
     * turn asks for a configured server's tools, and a persona with no servers never asks.
     */
    internal val mcpRegistry = McpRegistry(mcpTransportFactory, appEnv.logger)

    /** M9: the confirmation an MCP call may need, and the state the dialog reads. */
    internal val mcpApprovalGate = McpApprovalGate()

    /**
     * M11: the model overrides chosen for this run, keyed by persona name. In memory only — see
     * `SessionModels.kt` — and consulted by the two manual-turn entry points, which copy the
     * persona so routing, tools, voice and the apply guards all see one effective persona.
     */
    private val _sessionModelOverrides = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val sessionModelOverrides = _sessionModelOverrides.asStateFlow()

    internal fun sessionModelOverrideFor(personaName: String): String? =
        sessionModelOverrideFor(_sessionModelOverrides.value, personaName)

    internal fun setSessionModel(personaName: String, model: String?) {
        _sessionModelOverrides.value = updatedSessionModels(_sessionModelOverrides.value, personaName, model)
    }

    internal fun withSessionModel(persona: Persona): Persona =
        withSessionModel(_sessionModelOverrides.value, persona)

    /**
     * Set by the first [shutdown]. Two callers now reach that teardown on an ordinary close — the
     * window's close handler and the process-exit hook — and a second pass would re-release the
     * TTS engine and re-close the VAD detector, which are only safe once.
     */
    @Volatile
    private var shutDown = false

    /**
     * The chunked-TTS sequencing, extracted from `AssistantServiceAudio.kt` (PLAN.md §5's extraction
     * rule; the reasoning is in `TtsChunkSequencer`'s own KDoc and in `docs/PROVENANCE.md`).
     * Constructed here because the service owns its lifetime, not the per-turn code.
     */
    internal val chunkSequencer = TtsChunkSequencer(audioPlayback)

    val _state = MutableStateFlow(AssistantState.IDLE)
    val assistantState = _state.asStateFlow()

    val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages = _messages.asStateFlow()

    // Stage-1 streaming (Direct-Ollama only): the progressive response text
    // while a stream is in flight. The UI renders this as a trailing
    // in-progress message (typing cursor). _messages is touched exactly ONCE
    // per turn — at genuine completion, a single final append — never during
    // the stream. Nulled on completion-apply, on any guard failure, and in the
    // chat flows' finally as a belt-and-braces reset.
    val _streamingText = MutableStateFlow<String?>(null)
    val streamingText = _streamingText.asStateFlow()

    // Stage-2 streaming TTS: live playback fraction (0.0→1.0) for the karaoke
    // highlight. Driven by the chunked player's polling coroutine (actual
    // MediaPlayer position + cumulative prior chunk durations, mapped against
    // a progressively refined total-duration estimate). Null when no chunked
    // TTS is active — the views then show their classic behavior (typewriter
    // reveal / plain text). Consumed by all three transcript views (HUD,
    // classic mini-box, text-mode ChatList) via ttsActiveWordRange().
    val _ttsPlaybackFraction = MutableStateFlow<Float?>(null)
    val ttsPlaybackFraction = _ttsPlaybackFraction.asStateFlow()

    // Stage-2 word timestamps: [{word, start, end}] in absolute seconds (from
    // the chunked player's synthesis responses, adjusted for cumulative
    // chunk offsets). Null when no timestamps available (eSpeak/System TTS,
    // synthesis without timestamps, etc.). Feeds ttsActiveWordRange() with
    // REAL Kokoro alignment data when available (estimated tail otherwise).
    val _ttsWordTimestamps = MutableStateFlow<String?>(null)
    val ttsWordTimestamps = _ttsWordTimestamps.asStateFlow()

    // Fix #3: one-shot "re-run the timed reveal for this message" signal, emitted
    // BEFORE a NON-chunked replay starts (device-voice engine or a stored file) so a
    // replay gets the same duration-synced typewriter reveal a live first response
    // gets. Null until the first replay is requested; the UI consumes each token
    // exactly once. Not emitted by the chunked Gateway path, which has its own
    // karaoke highlight. See RevealRestartRequest.
    val _revealRestartRequest = MutableStateFlow<RevealRestartRequest?>(null)
    val revealRestartRequest = _revealRestartRequest.asStateFlow()

    // Real-time microphone amplitude (0.0 - 1.0), used by the Celestial HUD
    // visualizer during LISTENING. Polled from MediaRecorder in startRecording()
    // and pushed from VADAudioRecorder in startVadListening(). Reset to 0f
    // whenever LISTENING ends.
    val _micAmplitude = MutableStateFlow(0f)
    val micAmplitude = _micAmplitude.asStateFlow()

    // Real-time assistant-voice amplitude (0.0 - 1.0), the output-side counterpart of
    // [_micAmplitude], used by the Live HUD. It is measured from PCM this process already holds —
    // the local engine's [SpeechSamples], the Gateway's per-chunk WAVs, a replayed file — rather
    // than by tapping the `pw-play` subprocess (seam 2 plays a file and never hands samples back).
    // The system TTS route owns its playback and exposes nothing to measure, so it stays at 0 and
    // the HUD falls back to its own cadence; see [AudioEnvelope] for why that is an honest
    // limitation rather than a second measurement path.
    val _speechAmplitude = MutableStateFlow(0f)
    val speechAmplitude = _speechAmplitude.asStateFlow()

    // Index of the in-flight Direct-Ollama streaming placeholder inside
    // _messages (appended on the stream's first chunk, replaced by the final
    // message at apply, removed if it ended up blank). Nullable — null when no
    // stream is in flight or the placeholder was already resolved.
    //
    // H3 (ownership): the index alone is service-global state, so a STALE turn
    // unwinding (superseded mid-stream, or Stop pressed while it was blocked on a
    // read) could read/clear the placeholder of whatever NEWER turn was streaming
    // by then — deleting that newer turn's in-progress bubble, or finalizing the
    // wrong index. Every placeholder therefore records the chat-request generation
    // it belongs to, and every read/write/clear is gated on the caller owning it
    // (see takeStreamedPlaceholderIfOwned / releaseStreamedPlaceholderIfOwned /
    // removeBlankPlaceholderSvc). Same treatment for the published streaming text:
    // _streamingText drives the trailing streaming bubble in the UI, and a stale
    // clear used to blank the newer turn's partially-streamed content (producing a
    // duplicated/empty bubble pair when the stale catch then also appended).
    internal var streamedPlaceholderIndex: Int? = null

    // Generation that owns `streamedPlaceholderIndex` (null ⇒ no live placeholder).
    @Volatile
    internal var streamedPlaceholderGeneration: Long? = null

    // Generation that owns the currently published `_streamingText`
    // (null ⇒ nothing published). Tracked separately from the placeholder index
    // because a stream publishes progressive text on every chunk while the
    // placeholder is only adopted once.
    @Volatile
    internal var streamingTextGeneration: Long? = null

    /**
     * H3: true when [generation] is the RECORDED owner of the placeholder — i.e. the
     * placeholder in `_messages` is this turn's own in-progress bubble.
     *
     * This single check is what excludes a stale turn from touching a NEWER turn's
     * placeholder: the newer turn's own `adoptStreamedPlaceholder` re-records ownership,
     * so the stale turn's recorded generation no longer matches and null is returned.
     *
     * Deliberately does NOT additionally require isChatRequestCurrent. Two reasons:
     *  - Cleanup of a turn's OWN artifacts (blank-bubble removal, releasing the index,
     *    clearing its published overlay text) must still happen when that turn was
     *    superseded or Stopped — Stop bumps the sequence synchronously, so the unwinding
     *    turn is *never* current, and a currency requirement would strand its blank
     *    bubble in the transcript and leave its streamed overlay text stuck on screen.
     *  - Recorded-ownership matching ALREADY makes cross-turn clobbering impossible,
     *    which is the property H3 is about.
     *
     * Currency is enforced where it actually matters — on WRITES into the live
     * transcript/UI — by [ownsStreamedPlaceholderSvc] for the progressive writers, and by
     * each flow's existing isChatRequestCurrent apply/catch/finally gates.
     */
    internal fun ownsStreamedPlaceholderRecord(generation: Long): Boolean =
        streamedPlaceholderGeneration == generation

    /**
     * H3: true when [generation] is the recorded placeholder owner AND still the current
     * request — i.e. this turn may still write into the LIVE transcript as if nothing had
     * happened. Used by the progressive writers (per-chunk placeholder text): those must
     * not repaint a bubble once the turn is dead.
     */
    internal fun ownsStreamedPlaceholderSvc(generation: Long): Boolean =
        isChatRequestCurrent(generation) && ownsStreamedPlaceholderRecord(generation)

    /** H3: true when [generation] is the recorded owner of the published streaming text. */
    internal fun ownsStreamingText(generation: Long): Boolean =
        streamingTextGeneration == generation

    /** H3: the recorded placeholder index of [generation], or null when it is not the owner. */
    internal fun streamedPlaceholderIndexIfRecorded(generation: Long): Int? =
        if (ownsStreamedPlaceholderRecord(generation)) streamedPlaceholderIndex else null

    /** H3: adopts [index] as [generation]'s in-progress placeholder (overwrites a stale owner). */
    internal fun adoptStreamedPlaceholder(generation: Long, index: Int) {
        streamedPlaceholderIndex = index
        streamedPlaceholderGeneration = generation
    }

    /**
     * H3: consumes this generation's placeholder index, or null when the caller no
     * longer owns it (a newer turn adopted its own placeholder, or the index was already
     * released). A null result means "do not touch the message list by index" — the
     * caller falls back to a plain append.
     *
     * Recorded-ownership gated: the callers (apply blocks) are already behind an
     * isChatRequestCurrent gate, and a claimed index can only ever be the caller's OWN.
     */
    internal fun takeStreamedPlaceholderIfOwned(generation: Long): Int? {
        if (!ownsStreamedPlaceholderRecord(generation)) return null
        val idx = streamedPlaceholderIndex
        streamedPlaceholderIndex = null
        streamedPlaceholderGeneration = null
        return idx
    }

    /** H3: drops this generation's placeholder ownership WITHOUT touching _messages. */
    internal fun releaseStreamedPlaceholderIfOwned(generation: Long) {
        if (!ownsStreamedPlaceholderRecord(generation)) return
        streamedPlaceholderIndex = null
        streamedPlaceholderGeneration = null
    }

    /** H3: publishes progressive streamed text on behalf of [generation]. */
    internal fun publishStreamingText(generation: Long, text: String?) {
        _streamingText.value = text
        streamingTextGeneration = if (text == null) null else generation
    }

    /** H3: clears the published streaming text only when [generation] owns it. */
    internal fun clearStreamingTextIfOwned(generation: Long) {
        if (!ownsStreamingText(generation)) return
        _streamingText.value = null
        streamingTextGeneration = null
    }

    /**
     * H3: removes this generation's placeholder from `_messages` if it is still blank.
     *
     * Recorded-ownership gated (NOT currency): a turn that was superseded or Stopped must
     * still clear its OWN blank bubble — Stop bumps the sequence synchronously, so the
     * unwinding turn is never "current" and a currency gate would strand the bubble. It
     * can still never reach a newer turn's placeholder, because that turn re-recorded
     * ownership. A placeholder holding partial text is deliberately KEPT (D2: a stopped
     * stream's partial response stays as real history).
     */
    internal fun removeBlankPlaceholderSvc(generation: Long) {
        if (!ownsStreamedPlaceholderRecord(generation)) return
        val idx = streamedPlaceholderIndex ?: run {
            streamedPlaceholderGeneration = null
            return
        }
        val current = _messages.value.toMutableList()
        if (idx in current.indices && current[idx].text.isBlank()) {
            current.removeAt(idx)
            _messages.value = current
        }
        streamedPlaceholderIndex = null
        streamedPlaceholderGeneration = null
    }

    // RAG knowledge-base upload progress/outcome. Hoisted to the service (instead of
    // dialog-local remember state) so it survives Settings-dialog closure: the uploads
    // run on serviceScope and the dialog just collects this flow for display.
    val _knowledgeUploadStatus = MutableStateFlow("")
    val knowledgeUploadStatus = _knowledgeUploadStatus.asStateFlow()

    // The active persona's NAME — the single source of truth for "who is selected".
    //
    // Backed by a flow rather than a plain field so the selection is *observable*. It was a
    // bare `var`, which meant nothing owned the selection: the service published the persona
    // LIST and the MESSAGES, while "which one is active" was only readable by polling. Every
    // consumer that needed to react therefore had to be told separately, by hand — which is
    // exactly how a persona switch could move the service while a UI mirror kept showing the
    // previous persona (the spontaneous-message deep-link bug).
    //
    // Deliberately still a `var` with the same name and type, backed by the flow: every
    // existing writer — switchPersona, the rename path, the delete fallback, the cold-start
    // seed — and every test that stages a scenario by assigning it keep working unchanged,
    // and each write now PUBLISHES automatically instead of having to remember to.
    // The backing flow is declared BEFORE the facade so the accessors can never touch a field
    // that has not been initialised yet: properties initialise in declaration order, and a
    // getter reading a later-declared field would read null (or throw) during construction.
    private val _currentPersonaName = MutableStateFlow<String?>(null)
    internal var currentPersonaName: String?
        get() = _currentPersonaName.value
        set(value) { _currentPersonaName.value = value }

    // L5: persona history lives in SharedPreferences as one JSON blob per persona, and both
    // switchPersona and clearMessages used to read/write it ON THE MAIN THREAD — a persona tap
    // serialized the outgoing history, wrote it, and parsed the incoming one inline. That IO now
    // runs on Dispatchers.IO, so a swap is no longer instantaneous and needs bookkeeping:
    //  - messagesOwnerName: the persona whose history `_messages` currently holds. It equals
    //    currentPersonaName in every settled state; the two differ only while a swap's load is
    //    still in flight (the name has already moved to the incoming persona while the outgoing
    //    messages are still on screen). persistSettings saves THIS pair — never "live name +
    //    live messages" — so a save from onTaskRemoved/onDestroy/the settings UI can never file
    //    one persona's messages under another persona's name. internal (like currentPersonaName)
    //    so tests can stage that mid-swap state.
    //  - personaHistoryLoadSeq: bumped when a swap/clear starts; a load only publishes if it is
    //    still the newest one, so fast A->B->A taps cannot show an older persona's messages.
    //  - historyIoJob: the running history operation. The next one joins it, so a clear and a
    //    swap (or two swaps) can never interleave their write/read — the old synchronous
    //    save-then-load ordering is preserved, just off Main.
    // All three are written only from Main — a Main-thread entry point or a job body that
    // resumes on Main — like currentPersonaName. The debounced persistSettings() reads
    // messagesOwnerName from Dispatchers.IO, exactly the (benign, best-effort) cross-thread
    // read it has always done for currentPersonaName.
    internal var messagesOwnerName: String? = null
    private var personaHistoryLoadSeq: Long = 0
    private var historyIoJob: Job? = null

    // L5: awaits the running persona-history operation (swap/clear). Persona-history IO is
    // asynchronous now, so anything that needs a SETTLED swap — an instrumented test asserting
    // that the outgoing history was saved, or that the incoming one was loaded — joins here
    // instead of racing the IO. No-op when no operation is in flight.
    internal suspend fun awaitPersonaHistoryIo() {
        historyIoJob?.join()
    }

    // A2/B1: monotonically increasing chat request sequence. Bumped every time a new
    // chat request starts; a response may only be APPLIED if it belongs to the most
    // recent request (isChatRequestCurrent) AND the active persona is unchanged
    // (isChatContextCurrent). State ownership (catch handling / finally resets)
    // follows the sequence only, so a persona switch mid-request still cleans up
    // state without polluting the new persona's history.
    private var chatRequestSeq: Long = 0

    /**
     * Advances the sequence — and **withdraws any write confirmation the superseded turn left open**
     * (M8).
     *
     * A bump *is* the definition of "that turn is over": Stop, a newer message, a room round taking
     * the floor, a voice turn starting. A question asked by a turn nobody is waiting for any more can
     * only be answered wrongly — the user would be approving a write for a conversation that has
     * moved on — so it is denied, and the model is told the write did not happen.
     *
     * One place rather than one per caller, deliberately: every path that ends a turn comes through
     * here, and the alternative was three call sites that a fourth would have forgotten.
     */
    internal fun nextChatRequestSeq(): Long {
        fsWriteGate.denyPending()
        mcpApprovalGate.denyPending()
        commandGate.denyPending()
        screenGate.denyPending()
        return ++chatRequestSeq
    }
    internal fun isChatRequestCurrent(seq: Long): Boolean = seq == chatRequestSeq
    // B4: read-only accessor for staleness guards outside the chat flows (e.g.
    // testGatewayVoice): capture the current generation WITHOUT bumping it, so a
    // non-chat action is invalidated by Stop or a newer chat request but never
    // invalidates anything else itself.
    internal fun currentChatRequestSeq(): Long = chatRequestSeq
    internal fun isChatContextCurrent(seq: Long, personaName: String): Boolean =
        seq == chatRequestSeq && currentPersonaName == personaName

    // M2 (ownership): the generation of the turn that currently OWNS a THINKING state —
    // and, through it, the audio focus a voice turn retains across THINKING
    // (stopRecording keeps it; only the owning turn's terminal path releases it).
    //
    // Recorded at every THINKING entry and released by the owning turn's own terminal
    // reset, so `owner != null && isChatRequestCurrent(owner)` is a GENUINE in-flight
    // check rather than a restatement of `state == THINKING`: a THINKING whose owner has
    // since been superseded or Stopped fails the currency half and is normalized to IDLE.
    //
    // Read by stopVadListening() (and its test) so toggling hands-free off can no longer
    // force IDLE underneath a live turn. That force-reset made the live turn's own
    // `_state.value == THINKING` finally guard fail, so the turn skipped abandoning the
    // focus it had retained through THINKING — with the UI already on IDLE, nothing could
    // ever release it and other apps stayed ducked indefinitely.
    @Volatile
    internal var thinkingOwnerGeneration: Long? = null

    /** M2: records [generation] as the owner of the THINKING state entered next. */
    internal fun recordThinkingOwner(generation: Long) {
        thinkingOwnerGeneration = generation
    }

    /** M2: releases THINKING ownership held by [generation] (no-op for a stale owner). */
    internal fun clearThinkingOwnerIfOwned(generation: Long) {
        if (thinkingOwnerGeneration == generation) thinkingOwnerGeneration = null
    }

    val _sessionUsage = MutableStateFlow(UsageInfo())
    val sessionUsage = _sessionUsage.asStateFlow()

    val _totalCost = MutableStateFlow(0.0)
    val totalCost = _totalCost.asStateFlow()

    val _voiceDuration = MutableStateFlow(0)
    val voiceDuration = _voiceDuration.asStateFlow()

    val _lastWorkingBase = MutableStateFlow<String?>(null)
    val lastWorkingBase = _lastWorkingBase.asStateFlow()

    val _earpieceMode = MutableStateFlow(false)
    val earpieceMode = _earpieceMode.asStateFlow()

    val _silenced = MutableStateFlow(false)
    val silenced = _silenced.asStateFlow()

    // ------------------------------------------------------------------ reply notifications (M14)

    /** Whether a settled reply notifies the user when the window is elsewhere. Default ON. */
    val _notifyRepliesWhenUnfocused = MutableStateFlow(true)
    val notifyRepliesWhenUnfocused = _notifyRepliesWhenUnfocused.asStateFlow()

    fun setNotifyRepliesWhenUnfocused(enabled: Boolean) {
        _notifyRepliesWhenUnfocused.value = enabled
        settingsManager.saveNotifyRepliesWhenUnfocused(enabled)
    }

    /**
     * The window's focus, reported by `Main`'s AWT focus listener. Volatile because the state
     * collector reads it from the service scope while the UI writes it from the EDT.
     */
    @Volatile
    internal var windowFocused: Boolean = false

    /**
     * Focus changes are also the moment to clear a standing notification: the user is back, and a
     * notification for what is now on screen is noise.
     */
    fun setWindowFocused(focused: Boolean) {
        windowFocused = focused
        if (focused) runCatching { appEnv.notifier.cancel(REPLY_NOTIFICATION_ID) }
    }

    /** Transcript size when the current turn entered THINKING; a stopped turn does not grow. */
    @Volatile
    private var turnStartTranscriptSize: Int = -1

    private var lastNotifiedReplyKey: String? = null

    /**
     * Called on the THINKING/SPEAKING → IDLE transition. Notifies the last assistant message if
     * nobody is looking, the feature is on, silent mode is off, and the turn actually replied.
     */
    private fun notifyReplyIfAway() {
        if (!_notifyRepliesWhenUnfocused.value || windowFocused || _silenced.value) return
        val messages = _messages.value
        if (messages.size <= turnStartTranscriptSize) return
        val body = replyNotificationBody(messages.lastOrNull() ?: return) ?: return
        val key = "${messages.size}:${body.hashCode()}"
        if (key == lastNotifiedReplyKey) return
        lastNotifiedReplyKey = key
        runCatching { appEnv.notifier.post(REPLY_NOTIFICATION_ID, "Celeste", body) }
            .onFailure { logger.d("ReplyNotify", "could not post the reply notification: ${it.message}") }
    }

    /**
     * The status line, published so a surface outside this class can show it (seam 11's tray).
     *
     * A flow rather than a callback because the tray is built by the composition root *after* the
     * service and may not exist at all: a collector that arrives late still sees the current value,
     * and a run with no tray costs one StateFlow write per transition.
     */
    val _statusLine = MutableStateFlow("")
    val statusLine = _statusLine.asStateFlow()

    val _micMuted = MutableStateFlow(false)
    val micMuted = _micMuted.asStateFlow()

    // Celestial UI (HUD voice-screen): a UI-choice toggle, not a voice behavior —
    // persisted in SettingsManager, exposed as a StateFlow so the main screen can
    // branch between the classic body and the HUD body reactively. The literal
    // initial below is only a placeholder: loadSettings() runs synchronously in
    // onCreate, before onBind can hand the binder to the Activity, and overwrites
    // it from prefs — whose default is now ON for a fresh install, and always the
    // explicitly saved value on a device that has one.
    val _celestialUi = MutableStateFlow(false)
    val celestialUi = _celestialUi.asStateFlow()

    fun setCelestialUi(enabled: Boolean) {
        _celestialUi.value = enabled
        settingsManager.saveCelestialUi(enabled)
    }

    // The application's light/dark choice. Default ON, so a fresh installation opens dark; the
    // root theme reads this flow, so flipping the Settings switch repaints the whole window at
    // once. It replaces `isSystemInDarkTheme()`, which cannot see a dark desktop here: Compose's
    // Linux path asks Skiko, whose probe returns UNKNOWN for an Xfce session (2026-10-17).
    val _darkTheme = MutableStateFlow(true)
    val darkTheme = _darkTheme.asStateFlow()

    fun setDarkTheme(enabled: Boolean) {
        _darkTheme.value = enabled
        settingsManager.saveDarkTheme(enabled)
    }

    // M17 follow-up (2026-10-18): the palette the root theme paints with. Persisted by name and
    // read at load, so the choice survives a restart; the root theme collects the flow, so
    // switching it in Settings repaints every window at once. GTK itself is probed in `:desktop`
    // (it needs a process launcher, which this module may not have).
    val _desktopStyle = MutableStateFlow(DesktopStyle.CELESTE)
    val desktopStyle = _desktopStyle.asStateFlow()

    fun setDesktopStyle(style: DesktopStyle) {
        _desktopStyle.value = style
        settingsManager.saveDesktopStyle(style)
    }

    val _chatFontSize = MutableStateFlow(14f)
    val chatFontSize = _chatFontSize.asStateFlow()

    fun setChatFontSize(size: Float) {
        _chatFontSize.value = size
        settingsManager.saveChatFontSize(size)
    }

    internal val _serverBases = MutableStateFlow<List<ServerConfig>>(emptyList())
    val serverBases = _serverBases.asStateFlow()

    internal val _cloudApis = MutableStateFlow<List<CloudApiSetting>>(emptyList())
    val cloudApis = _cloudApis.asStateFlow()

    internal val _customCloudApis = MutableStateFlow<List<CloudApiSetting>>(emptyList())
    val customCloudApis = _customCloudApis.asStateFlow()

    internal val _ollamaBaseUrls = MutableStateFlow<List<ServerConfig>>(emptyList())
    val ollamaBaseUrls = _ollamaBaseUrls.asStateFlow()

    internal val _imageGenBases = MutableStateFlow<List<ServerConfig>>(emptyList())
    val imageGenBases = _imageGenBases.asStateFlow()

    /**
     * Which image backend the app generates with — the switch on the Image Gen screen.
     *
     * A service-level flow rather than a per-persona choice, because the failure it fixes was
     * exactly that the backend depended on where a persona happened to point. Defaults to
     * [DEFAULT_IMAGE_GEN_BACKEND], so an install that never touches the switch behaves as before.
     */
    internal val _activeImageGenBackend = MutableStateFlow(DEFAULT_IMAGE_GEN_BACKEND)
    val activeImageGenBackend = _activeImageGenBackend.asStateFlow()

    /**
     * The ComfyUI generation that is in flight, if any — see `AssistantServiceComfy.kt`.
     *
     * Registered the moment a generation starts polling and cleared when it ends, so the Stop path
     * can cancel this one coroutine and tell the server to stop THAT job. A1111 generations never set
     * these, which is what makes Stop a no-op for them. [comfyGenPromptId] is only known after
     * `POST /prompt` answers, so during the submit window Stop cancels the local poll but rightly
     * takes no server-side action (there is no id to act on).
     */
    @Volatile internal var comfyGenJob: Job? = null
    @Volatile internal var comfyGenPromptId: String? = null
    @Volatile internal var comfyGenConfig: ServerConfig? = null

    private val _manualModels = MutableStateFlow<List<String>>(emptyList())
    val manualModels = _manualModels.asStateFlow()

    internal val _fetchedLocalModels = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val fetchedLocalModels = _fetchedLocalModels.asStateFlow()

    internal val _fetchedCloudModels = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val fetchedCloudModels = _fetchedCloudModels.asStateFlow()

    internal val _serverStatus = MutableStateFlow<Map<String, String>>(emptyMap())
    val serverStatus = _serverStatus.asStateFlow()

    internal val _availableModels = MutableStateFlow<List<String>>(emptyList())
    val availableModels = _availableModels.asStateFlow()

    private val _personas = MutableStateFlow<List<Persona>>(emptyList())
    val personas = _personas.asStateFlow()

    /**
     * The active persona, DERIVED from [currentPersonaName] and [personas] — the single value
     * every consumer observes instead of mirroring.
     *
     * The join itself is [resolveCurrentPersona], so it exists once. `distinctUntilChanged`
     * keeps an edit to an unrelated persona (the editor republishes the whole list on every
     * keystroke) from producing a new emission: what matters is whether the RESOLVED persona
     * changed, not whether the list did.
     *
     * `SharingStarted.Eagerly` rather than `WhileSubscribed`: the value has to be current
     * whether or not anyone is collecting, because a late subscriber (the UI after a rotation)
     * must not see a stale or null selection, and because it makes `.value` readable in tests
     * without a collector. The cost is one coroutine on the existing [serviceScope] for the
     * service's lifetime.
     *
     * Null is a real state — "no persona selected" — so this stays nullable rather than
     * inventing a fallback; picking a substitute persona is a policy decision (see
     * [resolveCurrentPersona]).
     *
     * Declared after [serviceScope] and [_personas] because its initialiser starts collecting
     * at construction.
     */
    val currentPersonaFlow: StateFlow<Persona?> =
        combine(_currentPersonaName, _personas) { name, list -> resolveCurrentPersona(name, list) }
            .distinctUntilChanged()
            .stateIn(serviceScope, SharingStarted.Eagerly, null)

    // ---------------------------------------------------------------- Skills
    // The shared, persona-independent instruction library. Deliberately ONE list every
    // persona references by id (Persona.enabledSkillIds), exactly like _serverBases is
    // referenced by a persona's backendUrl — a skill is authored once and edited once, and
    // every persona that enabled it sees the change at the next turn. Nothing is copied per
    // persona, so there is no fan-out write to keep in step.
    internal val _skills = MutableStateFlow<List<Skill>>(emptyList())
    val skills = _skills.asStateFlow()

    // ---------------------------------------------------------------- Lorebooks (M18.1)
    // The same library shape as Skills: authored once, referenced by id per persona through a
    // side map in SettingsManager. Models.kt is a COPY file, so the reference cannot live on
    // Persona itself.
    internal val _lorebooks = MutableStateFlow<List<Lorebook>>(emptyList())
    val lorebooks = _lorebooks.asStateFlow()

    // ---------------------------------------------------------------- Used context (M18.2)
    // What the current transcript's turns actually injected, keyed by the user message's
    // timestamp as text. A side record for the same COPY-file reason; the UI reads it to render
    // the chip row, and SettingsManager persists it per persona.
    internal val _usedContext = MutableStateFlow<Map<String, List<UsedContextItem>>>(emptyMap())
    val usedContext = _usedContext.asStateFlow()

    // ---------------------------------------------------------------- Scheduled skills
    // M15: the clock-driven half of the skill library. A [ScheduledSkill] references a skill by
    // id and a persona by name; the runner reads this flow on every poll, so an edit takes effect
    // on the next tick without a separate notification path. The record lives outside
    // Models.kt's Skill because that file is COPY and may not grow a field.
    internal val _scheduledSkills = MutableStateFlow<List<ScheduledSkill>>(emptyList())
    val scheduledSkills = _scheduledSkills.asStateFlow()

    /** The one schedule a skill has, if any. The editor edits at most one per skill. */
    fun scheduledSkillFor(skillId: String): ScheduledSkill? =
        _scheduledSkills.value.firstOrNull { it.skillId == skillId }

    /**
     * Create or replace the schedule for [schedule]'s skill.
     *
     * Replaces rather than adds: the editor's model is one schedule per skill (see
     * [ScheduledSkill]'s header), and the existing record's id is kept so a run in flight and the
     * runner's once-per-occurrence bookkeeping stay attached to the same entry.
     */
    fun setScheduledSkill(schedule: ScheduledSkill) {
        val existing = _scheduledSkills.value.firstOrNull { it.skillId == schedule.skillId }
        val normalized = schedule.copy(id = existing?.id ?: schedule.id)
        _scheduledSkills.value = _scheduledSkills.value.filterNot { it.skillId == schedule.skillId } + normalized
        saveSettings()
    }

    /** Remove a skill's schedule outright (the editor's delete, not its off switch). */
    fun removeScheduledSkill(skillId: String) {
        if (_scheduledSkills.value.none { it.skillId == skillId }) return
        _scheduledSkills.value = _scheduledSkills.value.filterNot { it.skillId == skillId }
        saveSettings()
    }

    // ------------------------------------------------------- Image Characters
    // The shared ComfyUI-workflow library every image-generator persona references by id
    // (Persona.imageWorkflowId) — the exact shape _skills has, and for the same reason: a
    // character is authored once and edited once, and every persona that picked it paints the
    // same face. Nothing is copied per persona, so there is no fan-out write to keep in step.
    internal val _imageWorkflows = MutableStateFlow<List<ImageWorkflow>>(emptyList())
    val imageWorkflows = _imageWorkflows.asStateFlow()

    // ---------------------------------------------------------------- Rooms
    // Room state is deliberately PARALLEL to, never merged into, the single-chat state
    // above: a room has its own identity, its own transcript, and its own round state,
    // and none of it may leak into a persona's individual history (or vice versa).
    //
    //  - _roomMessages holds the ACTIVE room's transcript only; other rooms load on
    //    entry (mirroring switchPersona), so switching rooms does not deserialize
    //    every room's history into memory.
    //  - roomHistoryIoJob is a SEPARATE IO lane from the single-chat historyIoJob.
    //    Room history is keyed by room UUID and owned by no persona, so there is no
    //    messagesOwnerName-equivalent bookkeeping to do — but it must still serialize
    //    its own writes, hence its own queue.
    internal val _rooms = MutableStateFlow<List<Room>>(emptyList())
    val rooms = _rooms.asStateFlow()

    internal val _roomMessages = MutableStateFlow<List<RoomMessage>>(emptyList())
    val roomMessages = _roomMessages.asStateFlow()

    /** The room currently open, or null when the user is in single-chat mode. */
    internal val _activeRoomId = MutableStateFlow<String?>(null)
    val activeRoomId = _activeRoomId.asStateFlow()

    val activeRoom: Room? get() = _activeRoomId.value?.let { id -> _rooms.value.find { it.id == id } }

    /** Non-null exactly while a room round is running; drives the Stop button. */
    internal val _roomRound = MutableStateFlow<RoomRoundState?>(null)
    val roomRound = _roomRound.asStateFlow()

    // Phase 2 (round ownership): the generation that currently OWNS `_roomRound`, and the
    // job running that round's loop. `_roomRound` is service-global while rooms are
    // switchable, so a round that was superseded mid-flight is still unwinding on its own
    // job when its replacement has already published its state — the same hazard H3 solved
    // for streamed placeholders, with the same answer: record the owner, and let only the
    // recorded owner mutate/clear the shared state (see settleRoomRound). A new round
    // records itself BEFORE the old one can observe the change, so the old round's late
    // settle is refused rather than allowed to blank its replacement's round state.
    internal var roomRoundGeneration: Long? = null
    internal var roomRoundJob: Job? = null

    // The room whose transcript _roomMessages currently holds, and the room-history IO
    // queue. Same settle-before-read discipline as messagesOwnerName/historyIoJob: a swap
    // snapshots the outgoing transcript synchronously (before the id moves), writes it in
    // the chained job, and only then loads the incoming one.
    internal var roomMessagesOwnerId: String? = null
    internal var roomHistoryLoadSeq: Long = 0
    internal var roomHistoryIoJob: Job? = null

    internal suspend fun awaitRoomHistoryIo() {
        roomHistoryIoJob?.join()
    }

    private val _favoriteModels = MutableStateFlow<List<String>>(emptyList())
    val favoriteModels = _favoriteModels.asStateFlow()

    internal val _isLoadingModels = MutableStateFlow(false)
    val isLoadingModels = _isLoadingModels.asStateFlow()

    /**
     * Model catalog per server URL, for the models screen (step 1). Keyed by URL
     * deliberately: that is the one server identifier already unique-enforced (name is
     * not), so it survives a rename without a migration.
     *
     * Runs BESIDE the existing `_fetchedLocalModels`/`availableModels` pair, which stay
     * exactly as they are; step 4 retires those in favour of this.
     */
    internal val _modelCatalog = MutableStateFlow<Map<String, ModelCatalogState>>(emptyMap())
    internal val modelCatalog = _modelCatalog.asStateFlow()

    // B3 (chat): concurrent model fetches must not let one finishing call leave
    // _isLoadingModels=false while another is still in flight. A single boolean can't
    // represent that; track the number of in-flight fetches instead and only clear the
    // flag when the count returns to zero. The counter is only ever touched on the
    // Main dispatcher: increments run on the callers' thread (always Main), and both
    // fetchers decrement inside withContext(Dispatchers.Main) — fetchModels in its
    // completion block, fetchCloudModels in its finally (which would otherwise run on
    // Dispatchers.IO). That Main confinement is the thread-safety contract for this
    // plain Int — no lock/atomic needed. Hard floor at 0 so a defensive decrement can
    // never go negative.
    @Volatile
    private var modelFetchInFlightCount = 0

    internal fun incrementModelFetchCount() {
        modelFetchInFlightCount++
        _isLoadingModels.value = modelFetchInFlightCount > 0
    }

    internal fun decrementModelFetchCount() {
        modelFetchInFlightCount = (modelFetchInFlightCount - 1).coerceAtLeast(0)
        _isLoadingModels.value = modelFetchInFlightCount > 0
    }

    val _lastPriceSyncTimestamp = MutableStateFlow(0L)
    val lastPriceSyncTimestamp = _lastPriceSyncTimestamp.asStateFlow()

    internal val _pendingCertApproval = MutableStateFlow<CertApprovalRequest?>(null)
    val pendingCertApproval = _pendingCertApproval.asStateFlow()

    private val _handsFreeMode = MutableStateFlow(false)
    val handsFreeMode = _handsFreeMode.asStateFlow()

    // -----------------------------------------------------------------------
    // Deleted here: the bundled-eSpeak engine, and the update check.
    //
    // **eSpeak.** `lateinit var tts: TextToSpeech` (Android's engine), `ttsReady`,
    // `_espeakEngine`, `espeakLock`, the double-checked `espeakEngine` getter and
    // `warmUpEspeakEngine()` all go, because seam 6 owns them: the constructor's `tts` is the
    // seam, and the once-only initialisation the lock existed to guarantee — eSpeak keeps its
    // state in process-global natives, and two concurrent constructors aborted the native side
    // with "pthread_mutex_lock called on a destroyed mutex" — is the implementation's obligation,
    // written down in `TextToSpeech`'s own KDoc so it is not lost with this comment.
    // `warmUpEspeakEngine()`'s body had a second job worth naming: it returned early unless some
    // persona actually voices through BUNDLED_ESPEAK, so a SYSTEM_TTS/GATEWAY/NONE-only setup paid
    // nothing. `TextToSpeech.releaseLocal()` is the matching teardown, called from [shutdown].
    //
    // **The update check (PLAN.md §8, "no update check").** `_updateAvailable`, `updateAvailable`,
    // `checkForAppUpdate()` and its daily throttle, `isNewerVersion()` and `dismissUpdate()` — the
    // whole feature, and `UPDATE_CHECK_INTERVAL_MS` and `UpdateInfo` with it. This is a *deletion*
    // rather than a deferral: nothing later restores it, so it carries no `DEFERRED TO M<n>`
    // marker, and it is recorded in docs/PROVENANCE.md's adapted-files table instead. Two reasons
    // the deletion is not just policy: the check called `api.github.com` unconditionally, which
    // §8's "no network call that the user did not configure" forbids, and the banner it drove is
    // UI that does not exist here.
    // -----------------------------------------------------------------------

    // -----------------------------------------------------------------------
    // Deleted here: the Android audio-focus machinery (PLAN.md §8/§9).
    //
    // `audioManager`, `audioFocusRequest`, `pausedByFocusLoss`, the request/abandon pair, the
    // DELAYED retry loop with its A4 test seam, `audioFocusChangeListener`, and the
    // mode / `setCommunicationDevice` routing that hung off them. There is no audio focus on this
    // platform: PipeWire has no such concept, playback is a helper process whose stream the
    // compositor already arbitrates, and §9 records the subsystem as a substitution rather than a
    // deferral. Nothing will restore it, so it carries no `DEFERRED TO M<n>` marker — a decision
    // and a deferral are different things, and this is the largest of the decisions.
    //
    // What the focus calls were doing *for the user* — picking a physical output device — survives
    // as seam 3 (`AudioDevices`), which `playbackTarget()` reads.
    //
    // The proximity barge-in subsystem that sat below it goes the same way and is named in §8's
    // dropped list: a hand waved over a phone's proximity sensor has no desktop counterpart, and
    // the action it triggered — stop playback — is the Stop button, which exists.
    // -----------------------------------------------------------------------

    // `recorder: MediaRecorder?` is gone: push-to-talk capture is [AudioCapture] (seam 1) and the
    // VAD loop owns its own stream (`VADAudioRecorder`). `currentPlayer: MediaPlayer?` and
    // `currentAudioTrack: AudioTrack?` are gone with it — they were the two things
    // `toggleSilence()` muted in place, and seam 2 replaced both with handles
    // (`PlaybackHandle`), which is what `TtsChunkSequencer` holds for its identity checks.
    //
    // internal (not private): stopEverything() in AssistantServiceAudio.kt discards
    // the partial recording file on the Stop-button path (Fix: the mic stayed hot and
    // the recorder leaked when STOP was pressed during an active recording).
    internal var outputFile: Path? = null

    /**
     * Push-to-talk capture state. `recorder`/`MediaRecorder` are gone (seam 1); what is left is
     * the flag that ends the capture loop and the blocks it has collected.
     *
     * [recordingChunks] is guarded by its own lock for the same reason `VADAudioRecorder`'s
     * `recordedData` is: the loop appends on IO while [stopActiveRecording] snapshots on Main, and
     * an unsynchronized snapshot of a list being appended to is the ConcurrentModificationException
     * that killed that coroutine upstream. The lock is held only for the copy and the clear.
     */
    @Volatile
    private var capturing = false
    private val recordingChunks = mutableListOf<ShortArray>()

    // M4-adjacent: written on Dispatchers.IO by the chat/gateway flows, cancelled/read
    // on Main by the Stop button — @Volatile guarantees the Main thread sees the
    // in-flight call instead of a stale null (a missed cancel is still harmless —
    // stopEverything()'s generation bump discards the turn — but visibility is free).
    @Volatile
    var currentCall: Call? = null

    // Stage-2 streaming TTS: generation counter for the chunked playback
    // sequence. Bumped by stopAudio() (which is called by Stop, barge-in,
    // and focus-loss). Each chunked playback captures the generation at
    // start; every onCompletion checks it. If it has advanced, the entire
    // sequence is stale and must not continue.
    internal var ttsGeneration: Long = 0
    // Fix #3: monotonic token for reveal-restart requests (see RevealRestartRequest).
    // Bumped by requestRevealRestart() on every non-chunked replay so the UI can
    // consume each request exactly once — replaying the same message twice in a row
    // must re-arm the reveal both times, which an index-only signal couldn't express.
    internal var revealRestartSeq: Long = 0
    // A3: utterance ID issued by the most recent speakTextOnDevice() call. TTS
    // onDone/onError callbacks only run their cleanup when their delivered ID still
    // matches this, so a stale callback from an older utterance can't cut off a
    // newer one that is still speaking.
    var currentUtteranceId: String? = null

    /**
     * Mutes the assistant, and unmutes it.
     *
     * **This diverges from upstream on the in-flight case, deliberately, and the divergence is
     * recorded.** Upstream muted the *playing* audio in place — `MediaPlayer.setVolume(0f, 0f)` for
     * the gateway route, `AudioTrack.setVolume(0f)` for eSpeak — so toggling silence off brought the
     * same utterance back mid-sentence. Seam 2 has no volume control, because its Linux
     * implementation is a `pw-play` child process: there is no live gain to set on a stream this
     * application does not own, and inventing a `setVolume` the implementation could only ignore
     * would be a worse lie than not having one.
     *
     * So the in-flight case **stops** instead: the current utterance ends and toggling silence off
     * does not resume it. What is preserved, and is what the flag is mostly for, is the gate — every
     * play entry point checks [silenced] before it starts anything, exactly as upstream does.
     *
     * M2 owns "mute and cancel-playback" (PLAN.md §10) and is where a real implementation belongs:
     * the honest version on this platform is a per-application volume the sound server applies, not
     * a call on a handle.
     */
    fun toggleSilence() {
        _silenced.value = !_silenced.value
        val silenced = _silenced.value
        if (silenced) {
            audioPlayback.stopAll()
            // A9, kept: Android's TextToSpeech had no live volume control on an already-started
            // utterance either, so upstream stopped it — and the same reasoning applies here
            // unchanged. `stopSystem()` is safe: the utterance reports `Stopped`, which runs the
            // standard cleanup path. No stuck state.
            tts.stopSystem()
        }
    }

    fun toggleMicMute() {
        _micMuted.value = !_micMuted.value
        vadRecorder?.muted = _micMuted.value
    }

    internal val client: OkHttpClient by lazy {
        buildPinnedClient(
            trustedCerts = { settingsManager.getTrustedCertificates() },
            onUntrusted = { _pendingCertApproval.value = it },
        )
    }
    internal val publicClient: OkHttpClient by lazy { OkHttpClient.Builder().build() }

    /**
     * M12's health requests. **Born from the pinned [client], not from a bare builder**: a
     * configured Voice Gateway may be HTTPS with a self-signed certificate the user has already
     * approved, and a health check that bypassed the trust seam reported it as failed while chat
     * worked. Measured on the user's gateway, 2026-10-17: `curl -k` answered 401, `curl` without
     * it failed the handshake, and the health row said Failed. A status page must ask the same
     * client the traffic uses, or it is reporting on a different connection.
     */
    internal val healthClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }
    internal val standardClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    internal val fastClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build() 
    }

    internal fun getDynamicClient(persona: Persona, useStandard: Boolean = persona.isCloud): OkHttpClient {
        // Scale read timeout with maxTokens to accommodate slow hardware on long responses
        // Floor of 120s, scales up for budgets above 1200 tokens
        // Thinking-aware multiplier: when the model genuinely reasons, thinking tokens and
        // answer tokens share num_predict and thinking generation is dramatically slower per
        // token on CPU-bound/partially-offloaded hardware, so a budget calibrated only for
        // normal-speed generation undershoots. The direct-Ollama path is non-streaming
        // (stream:false), so readTimeout is a total wall-clock deadline for prompt-eval plus
        // the whole generation — hence 3x whenever thinking is actually enabled.
        val thinkingMultiplier = if (persona.enableThinking && isKnownThinkingModel(persona.model)) 3L else 1L
        val timeout = maxOf(120L, persona.maxTokens / 10L) * thinkingMultiplier
        val baseClient = if (useStandard) standardClient else client
        return baseClient.newBuilder()
            .readTimeout(timeout, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Brings the service up. The `onCreate` of upstream's `Service`, minus the parts of that
     * lifecycle this platform does not have.
     *
     * **There is no `onBind` and no binder, and that is PLAN.md §3/D1 rather than an omission.** One
     * JVM process means the UI holds this instance directly: upstream's `AssistantBinder` existed to
     * hand a `Service` across an IPC boundary that Android forces and this does not, and an `Intent`
     * to describe the start has no counterpart. [shutdown] is the other half of the pair.
     *
     * Deleted along with the lifecycle:
     *
     *  - **`createNotificationChannel()`** — an Android channel is a per-concern permission bucket
     *    with no desktop equivalent. Seam 9 (`Notifier`) posts through `org.freedesktop.Notifications`,
     *    which has no channels to create; the seam's own KDoc says why.
     *  - **`checkForAppUpdate()`** — dropped by PLAN.md §8, "no update check". Recorded in
     *    docs/PROVENANCE.md rather than marked `DEFERRED TO M<n>`, because nothing restores it.
     *  - **the proximity arm/disarm branch in the state collector below** — part of the barge-in
     *    subsystem deleted with the focus machinery. What remains of that collector is the part that
     *    matters: pausing and resuming the VAD around playback.
     */
    fun start() {
        // Seam 10: an in-process scheduler has to be told what to run and where to run it. Attached
        // here rather than at construction because the delivery *is* this service, and this is the
        // first moment it exists. The scope is [serviceScope], so `shutdown()` cancels the timers with
        // everything else — nothing to stop twice.
        (appEnv.scheduler as? InProcessScheduler)?.attach(serviceScope) { personaName, slot ->
            runSpontaneousDelivery(personaName, slot)
        }
        loadSettings()
        // M15: the scheduled-skill loop, started after settings so its first tick sees the
        // persisted schedules. It lives on serviceScope like the spontaneous timer, so
        // shutdown() cancels it with everything else.
        startScheduledSkillLoop()
        // Deleted: `syncOpenRouterPricing()`, which fired here on every launch (throttled to once
        // a day by a stored timestamp, which on a fresh install is zero — so the first launch
        // always made the call).
        //
        // It is the one unconditional network call the port had left, and AGENTS.md §5 forbids it:
        // "No network call that the user did not configure, except the build's own dependency
        // resolution." It fetches `https://openrouter.ai/api/v1/models` — OpenRouter's whole model
        // catalogue, 465 entries of it — to price models by provider, which is only meaningful for
        // a cloud provider the user has actually configured and given a key to. The same reasoning
        // §8 used to drop the update check, applied to a call §8 did not catch.
        //
        // **The feature is not gone, only its trigger.** `SettingsScreens` already had a manual
        // "sync prices" button calling `syncOpenRouterPricing(force = true)`, and that is where a
        // fetch the user asked for belongs. What changed is that a run that only wanted to talk to
        // its own Ollama no longer reaches openrouter.ai first.

        serviceScope.launch {
            var previousState: AssistantState? = null
            assistantState.collect { state ->
                when (state) {
                    // M2 companion: the hands-free toggle releases the recorder, so this
                    // collector must not resurrect a stopped VAD session. Before M2 the
                    // unconditional IDLE write in stopVadListening() self-suppressed the
                    // resume (a resume() on a released AudioRecord is a no-op too), but
                    // with the ownership check that write is now skipped while a turn is
                    // in flight — so the guard has to live here where the recorder itself
                    // is decided.
                    AssistantState.IDLE -> {
                        if (_handsFreeMode.value) vadRecorder?.resume()
                        // M14: the single settle point every manual route shares. A room writes to
                        // its own transcript and a spontaneous turn never enters THINKING, so
                        // neither reaches this; both have their own surfaces.
                        if (previousState == AssistantState.THINKING || previousState == AssistantState.SPEAKING) {
                            notifyReplyIfAway()
                        }
                    }
                    AssistantState.THINKING -> turnStartTranscriptSize = _messages.value.size
                    AssistantState.SPEAKING -> vadRecorder?.pause()
                    else -> {}
                }
                previousState = state
            }
        }

        // Periodic Health Check
        serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                _ollamaBaseUrls.value.forEach { checkServerHealth(it, isGateway = false) }
                _serverBases.value.forEach { checkServerHealth(it, isGateway = true) }
                delay(30000) // Every 30 seconds
            }
        }

        // eSpeak warm-up: upstream built the engine off-Main here (the persona list is loaded just
        // above by loadSettings()) so the first BUNDLED_ESPEAK playback of a session found it
        // ready instead of stalling Main on lazy construction — and again in switchPersona() when
        // a persona with that voice mode was activated mid-session. Both are the seam's now.
        // `TextToSpeech`'s implementation constructs on its own thread and owns the
        // once-per-process rule, so there is nothing left for the service to schedule; doing it
        // here would be a second, competing construction path for the one thing that must happen
        // exactly once.
    }

    /**
     * Which microphone the assistant listens to — null for the sound server's default.
     *
     * Same UI-choice shape as [setCelestialUi]: persisted here, and read back by
     * `inputDeviceForCapture()` when a capture session opens. **A change applies to the next
     * session**, not to one already listening: the VAD loop holds its stream open, and swapping
     * the device underneath a running loop is how a turn ends up half on one microphone and half
     * on another. Switching hands-free off and on is what rebuilds the recorder, and the picker's
     * subtitle says so.
     */
    fun setAudioInputDevice(deviceId: String?) {
        settingsManager.saveAudioInputDevice(deviceId)
    }

    /**
     * Which output [personaName]'s replies play to — null for the system default. The persona
     * editor's *Output device* row, written under the editor's live name so a rename and a device
     * change in the same edit cannot orphan the entry.
     */
    fun setPersonaOutputDevice(personaName: String, deviceId: String?) {
        settingsManager.savePersonaOutputDevice(personaName, deviceId)
    }

    fun forceCheckHealth(target: ServerConfig, isGateway: Boolean, isImageGen: Boolean = false) {
        serviceScope.launch(Dispatchers.IO) {
            checkServerHealth(target, isGateway, isImageGen)
        }
    }

    private fun buildAuthorizationHeader(target: ServerConfig): String? {
        return when (target.effectiveAuthType) {
            AuthType.NONE -> null
            AuthType.BASIC -> if (!target.username.isNullOrBlank()) {
                Credentials.basic(target.username, target.password ?: "")
            } else null
            AuthType.API_KEY -> if (!target.apiKey.isNullOrBlank()) {
                "Bearer ${target.apiKey}"
            } else null
        }
    }

    private fun buildHealthCheckUrl(target: ServerConfig, isGateway: Boolean): String {
        val base = target.url.trim().removeSuffix("/")
        return when {
            isGateway -> "$base/"
            else -> {
                var b = base
                if (b.endsWith("/v1")) b = b.removeSuffix("/v1")
                if (b.endsWith("/api")) b = b.removeSuffix("/api")
                "$b/api/tags"
            }
        }
    }

    /**
     * The one place a probe request to a server is built WITH its credentials. Image-gen
     * servers (including Test Connection and the passive health re-check) go through
     * [imageGenRequestBuilder], which resolves the auth header through the shared
     * `effectiveAuthType` helper AND picks the probe endpoint for the entry's backend — A1111's
     * `GET /sdapi/v1/sd-models` or ComfyUI's `GET /system_stats` ([imageGenProbePath]); every
     * other server keeps the health-check URL plus [buildAuthorizationHeader].
     */
    private fun buildServerRequest(target: ServerConfig, isGateway: Boolean, isImageGen: Boolean): Request.Builder {
        if (isImageGen) return imageGenRequestBuilder(target, imageGenProbePath(target.backendType))
        val builder = Request.Builder().url(buildHealthCheckUrl(target, isGateway))
        buildAuthorizationHeader(target)?.let { builder.header("Authorization", it) }
        return builder
    }

    private suspend fun checkServerHealth(target: ServerConfig, isGateway: Boolean, isImageGen: Boolean = false) {

        // #3 (health) fix: this runs on Dispatchers.IO — the 30s periodic sweep below and
        // forceCheckHealth both launch there — but _serverStatus may only be
        // read-modify-written on Main, the contract every other writer relies on
        // (fetchCloudModels/#3 (cloud), fetchModels/B3 (chat)). It used to do that
        // read-modify-write inline, off-Main, which made it the last writer outside the
        // contract: a write landing on Main between its `toMutableMap()` and its
        // assignment (e.g. a provider fetch finishing in that window) was silently
        // dropped, and the clobbered entry stayed wrong until the next 30s tick.
        // So compute the outcome off-Main and apply it through a Main hop, one entry at a
        // time, exactly like the other writers.
        val outcome = try {
            val requestBuilder = buildServerRequest(target, isGateway, isImageGen)

            fastClient.newCall(requestBuilder.build()).execute().use { response ->
                if (response.isSuccessful || response.code == 401) {
                    "Online"
                } else {
                    "failed: ${response.code}"
                }
            }
        } catch (e: Exception) {
            "failed: offline"
        }

        withContext(Dispatchers.Main) {
            val statusMap = _serverStatus.value.toMutableMap()
            statusMap[target.url] = outcome
            _serverStatus.value = statusMap
        }
    }

    // Setup-context connection test for the Add/Edit Server dialogs ("Test Connection"
    // button, save flow, and status-dot re-check). Unlike checkServerHealth — which
    // deliberately treats 401 as "Online" for the passive status dot — this returns the
    // raw outcome so the setup UI can surface the specific problem (bad credentials vs
    // wrong URL vs unreachable host). Short 10s timeouts so the Test button fails fast;
    // built on `client` so self-signed gateway certs are accepted exactly as today.
    internal suspend fun testServerConnection(target: ServerConfig, isGateway: Boolean, isImageGen: Boolean = false): ServerConnectionResult {
        val probeClient = client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        return withContext(Dispatchers.IO) {
            try {
                val requestBuilder = buildServerRequest(target, isGateway, isImageGen)
                probeClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.isSuccessful) {
                        ServerConnectionResult(success = true)
                    } else {
                        // A 404/405 from an image-gen entry's own endpoint is the signature of the
                        // entry sitting in the wrong section (see imageGenBackendMismatchHint): the
                        // address is reachable and running another API. The probe is only sent for
                        // those two statuses, and only for image-gen entries.
                        ServerConnectionResult(
                            success = false,
                            httpCode = response.code,
                            detail = response.message.ifBlank { null },
                            backendMismatch = if (isImageGen) {
                                imageGenBackendMismatchHint(target, response.code)
                            } else null
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ServerConnectionResult(success = false, httpCode = null, detail = e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun loadSettings() {
        settingsManager.getServerBases()?.let { _serverBases.value = it }
        val loadedCloud = settingsManager.getCloudApis() ?: emptyList()
        // Migration: Move "OpenAI-Compatible" (icon "C") to custom list if found in fixed list
        _cloudApis.value = loadedCloud.filter { it.icon != "C" }
        val customFromFixed = loadedCloud.filter { it.icon == "C" }
        val allCustom = (settingsManager.getCustomCloudApis() ?: emptyList()) + customFromFixed
        _customCloudApis.value = allCustom
        
        val loadedPersonas = settingsManager.getPersonas() ?: emptyList()
        _personas.value = loadedPersonas

        // Skills load before the personas are used for anything, because a persona's
        // enabledSkillIds are resolved against this list. A persona referencing a skill that
        // no longer exists is not repaired here — enabledSkillsFor() simply drops the id, so
        // a stale reference can never inject anything or throw.
        _skills.value = settingsManager.getSkills() ?: emptyList()
        // M18.1: the lorebook library loads beside skills, for the same reason: a persona's
        // enabled ids are resolved against this list at turn time, and a stale id is dropped by
        // activation rather than repaired here.
        _lorebooks.value = settingsManager.getLorebooks() ?: emptyList()

        // M15: the schedules load beside the skills they point into. A schedule whose skill,
        // persona or server no longer resolves is NOT repaired here: the runner re-resolves every
        // reference at run time and skips what is gone, and the editor shows the dangling name, so
        // a stale record is visible rather than silently deleted.
        _scheduledSkills.value = settingsManager.getScheduledSkills()

        // Image Characters load beside the skills, for the same reason and with the same
        // tolerance: a persona's imageWorkflowId is resolved against this list at generation
        // time, and resolveImageWorkflow() simply falls back to the entry's workflow when the id
        // no longer resolves — so a dangling reference is never repaired here, and never throws.
        _imageWorkflows.value = settingsManager.getImageWorkflows() ?: emptyList()
        
        // If we have personas, initialize the first one as current if not already set
        if (currentPersonaName == null && loadedPersonas.isNotEmpty()) {
            switchPersona(loadedPersonas[0])
        }
        // M18.2: the per-turn context ledger belongs to the active transcript. A switch loads its
        // own copy asynchronously below; this immediate read covers a start where the name was
        // restored without a switch call.
        _usedContext.value = currentPersonaName?.let { settingsManager.getPersonaUsedContext(it) } ?: emptyMap()

        _ollamaBaseUrls.value = settingsManager.getOllamaBases() ?: emptyList()
        // Spontaneous cloud guard, load-time (supplementary). savePersonas already prevents
        // an enabled cloud persona from ever being WRITTEN, and add/updatePersona prevent
        // one being held in memory — this closes the remaining gap for a personas_v2 entry
        // authored outside the app (root/adb, or a hand-restored prefs blob). Runs here
        // because it needs both name sets, which is the first point they are all loaded.
        // Idempotent and equality-conflated, so a clean list re-assigns an equal list and
        // emits nothing.
        _personas.value = _personas.value.map {
            SpontaneousPolicy.sanitize(it, ollamaServerNames(), cloudProviderNames())
        }
        // Spontaneous scheduling (step 5): safety net, deliberately NEVER replacing work
        // that is already pending. WorkManager persists the request across process death
        // and reboot on its own, so re-arming unconditionally here would restart every
        // countdown on each service start (a user opening the app hourly would never see a
        // 4-hour gap elapse) and could REPLACE a run that is mid-turn. What this does catch
        // is personas that reached storage without passing through add/updatePersona — an
        // importBackup being the one that matters — where nothing has armed them at all.
        refreshAllSpontaneousSchedules()
        // M8: the workspaces the user has already told the write gate to stop asking about. Seeded
        // here, once, so a restart does not ask again — and *read back from the store*, which is what
        // makes the trust survive; the gate itself is in-memory by construction and stays that way.
        fsWriteGate.seedTrustedRoots(
            settingsManager.getTrustedFsRoots()
                .mapNotNull { runCatching { Path.of(it) }.getOrNull() }
                .filter { it.isAbsolute },
        )
        _imageGenBases.value = settingsManager.getImageGenBases()?.takeIf { it.isNotEmpty() } ?: listOf(ServerConfig("Local A1111", "http://0.0.0.0:7860"))
        // Loaded after the list so the two can never be momentarily inconsistent for a collector.
        _activeImageGenBackend.value = settingsManager.getActiveImageGenBackend()
        // Rooms load AFTER the Ollama/cloud server lists, because eligibility is judged
        // against them: a member whose backing server has since been deleted, or which is
        // a gateway-only/image-generator/translator persona, cannot speak, so it is
        // pruned from the member list on load (the transcript is kept — see loadRooms).
        loadRooms()
        // 2026-10-18: move any conversations still in the settings blob into the per-persona
        // folders under ~/.celeste-linux/ (the lazy getters would do this on first read; doing
        // it here means the settings file stops carrying transcripts even for personas that are
        // never opened this session). A failed write leaves that entry where it was.
        settingsManager.migrateConversationsToFolders()
        // 2026-10-18: and the pictures with them — artwork from the shared artwork directory,
        // attachments from wherever they were picked, generated images from the cache.
        settingsManager.migrateImagesToPersonaFolders()
        _totalCost.value = settingsManager.getTotalCost()
        _favoriteModels.value = settingsManager.getFavoriteModels() ?: emptyList()
        _lastPriceSyncTimestamp.value = settingsManager.getLastPriceSyncTimestamp()
        _celestialUi.value = settingsManager.getCelestialUi()
        _darkTheme.value = settingsManager.getDarkTheme()
        _desktopStyle.value = settingsManager.getDesktopStyle()
        _notifyRepliesWhenUnfocused.value = settingsManager.getNotifyRepliesWhenUnfocused()
        _chatFontSize.value = settingsManager.getChatFontSize()

        // Fetch models for all enabled cloud providers
        (_cloudApis.value + allCustom).forEach { api ->
            if (api.apiKey.isNotBlank() || api.icon == "C") {
                fetchCloudModels(api)
            }
        }
    }

    // C1: settings/history persistence is debounced and written on Dispatchers.IO.
    // saveSettings() is called on every message append (plus ~30 settings mutators),
    // so rapid calls coalesce into a single disk write SAVE_DEBOUNCE_MS after the
    // last call. The deferred write re-reads the StateFlows at write time, so it
    // always persists the LATEST state (never a stale snapshot). The mutex
    // serializes overlapping writers, and onDestroy() flushes synchronously so a
    // pending debounce window can never lose state on teardown.
    private val saveMutex = Mutex()
    private var saveSettingsJob: Job? = null

    fun saveSettings() {
        saveSettingsJob?.cancel()
        saveSettingsJob = serviceScope.launch(Dispatchers.IO) {
            delay(SAVE_DEBOUNCE_MS)
            saveMutex.withLock { persistSettings() }
        }
    }

    private fun persistSettings() {
        settingsManager.saveServerBases(_serverBases.value)
        settingsManager.saveCloudApis(_cloudApis.value)
        settingsManager.saveCustomCloudApis(_customCloudApis.value)
        // Ollama bases are written BEFORE the personas, deliberately: savePersonas reads
        // the server lists back out of this same store to evaluate the spontaneous cloud
        // guard, so the lists must already reflect this save. (Cloud lists are likewise
        // ahead of it; only ollama needed moving — it previously sat at the end.) Without
        // this, a server added and a persona saved inside one debounce window would be
        // judged against the previous ollama list and could silently strip a valid flag.
        settingsManager.saveOllamaBases(_ollamaBaseUrls.value)
        // The shared skill library rides the same debounced save. Written BEFORE the persona
        // list so a restore/export snapshot always sees skills and referencing personas in a
        // consistent pair, never a persona pointing at a library entry that wasn't saved.
        // (A crash between the two writes would otherwise leave personas referencing skill
        // ids that were never persisted, which the load path would drop as dangling and
        // silently disable every enabled skill.)
        settingsManager.saveSkills(_skills.value)
        // M18: the lorebook library rides beside skills and before the personas, because a
        // persona's side map references ids in this list.
        settingsManager.saveLorebooks(_lorebooks.value)
        // M15: schedules reference skills by id, so they ride immediately after the library — the
        // same crash-consistency pair skills and personas form a few lines down. A schedule naming
        // a persona that this save has not reached yet is tolerated by the load path and by the
        // runner, which re-resolves names live.
        settingsManager.saveScheduledSkills(_scheduledSkills.value)
        // The Image Characters library rides the same debounced save, and is written BEFORE the
        // persona list for the same reason skills are: a persona's imageWorkflowId must never be
        // persisted pointing at a character that wasn't saved alongside it.
        settingsManager.saveImageWorkflows(_imageWorkflows.value)
        settingsManager.savePersonas(_personas.value)
        // Rooms ride the same debounced save as everything else. Their transcripts do
        // NOT — those go through saveRoomHistory(), because a room transcript belongs to
        // no persona and must never be keyed off the single-chat owner bookkeeping below.
        settingsManager.saveRooms(_rooms.value)
        // L5: save the pair that actually belongs together. `currentPersonaName` and
        // `_messages` disagree only while a persona-history swap is in flight (the name has
        // already moved to the incoming persona while the outgoing messages are still on
        // screen), so the recorded owner of the visible messages wins; when no owner was ever
        // recorded the live name is the right key (the unchanged pre-L5 behavior). Keying off
        // the live name here would file one persona's messages under another's name — e.g. a
        // save from onTaskRemoved/onDestroy that lands mid-swap.
        (messagesOwnerName ?: currentPersonaName)?.let { name ->
            // 2026-10-18: a generated image is born in the cache; adopt it into the persona's
            // folder before the transcript records it, so the chat's pictures live beside the
            // chat. Only the newest few messages are checked, and only cache paths are moved.
            val adopted = settingsManager.adoptRecentMessageImages(name, _messages.value)
            if (adopted !== _messages.value) _messages.value = adopted
            settingsManager.savePersonaMessages(name, adopted)
            // M18.2: the context ledger belongs to the same transcript owner as the messages.
            settingsManager.savePersonaUsedContext(name, _usedContext.value)
        }
        settingsManager.saveImageGenBases(_imageGenBases.value)
        settingsManager.saveActiveImageGenBackend(_activeImageGenBackend.value)
        settingsManager.saveTotalCost(_totalCost.value)
        settingsManager.saveFavoriteModels(_favoriteModels.value)
    }

    fun addServerBase(name: String, url: String, username: String? = null, password: String? = null, authType: AuthType = AuthType.NONE, apiKey: String? = null) {
        if (_serverBases.value.none { it.url == url }) {
            _serverBases.value = _serverBases.value + ServerConfig(name, url, username, password, authType, apiKey)
            saveSettings()
            fetchModels()
        } else {
            // Fix #6 (parity with the update paths): the duplicate was already rejected
            // here, but silently — surface it the same way updateServerBase does.
            val existing = _serverBases.value.first { it.url == url }
            notifyUser("URL already used by server '${existing.name}' — add rejected")
        }
    }

    fun removeServerBase(config: ServerConfig) {
        _serverBases.value = _serverBases.value - config
        saveSettings()
    }

    fun updateServerBase(oldConfig: ServerConfig, newName: String, newUrl: String, newUsername: String? = null, newPassword: String? = null, newAuthType: AuthType = AuthType.NONE, newApiKey: String? = null) {
        val current = _serverBases.value.toMutableList()
        val idx = current.indexOf(oldConfig)
        if (idx != -1) {
            // Fix #6: the add path rejects duplicate URLs (none { it.url == url }), but this
            // update path skipped the check — editing an entry's URL to one another entry
            // already owned silently created a duplicate. Reject the edit instead and say
            // why via toast (the entry being edited is excluded from the check, so saving
            // with an unchanged URL — name/credential edits only — still works).
            val duplicate = current.withIndex().firstOrNull { (i, cfg) -> i != idx && cfg.url == newUrl }
            if (duplicate != null) {
                notifyUser("URL already used by server '${duplicate.value.name}' — edit rejected")
                return
            }
            current[idx] = ServerConfig(newName, newUrl, newUsername, newPassword, newAuthType, newApiKey)
            _serverBases.value = current
            // A persona addresses its gateway by URL too (backendUrl = gw.url), so an edited URL
            // must repoint the gateway/translator personas that named it — the same chokepoint as
            // the Ollama rename migration. Image-generator personas are deliberately skipped: their
            // backendUrl points at an image-gen server, which may share the host but is a different
            // registry.
            val oldUrl = oldConfig.url
            if (newUrl != oldUrl) {
                _personas.value = rewritePersonasBackendUrl(_personas.value, oldUrl, newUrl, forImageGenerators = false)
            }
            saveSettings()
            fetchModels(current[idx])
        }
    }

    fun toggleFavoriteModel(model: String) {
        if (_favoriteModels.value.contains(model)) {
            _favoriteModels.value = _favoriteModels.value - model
        } else {
            _favoriteModels.value = _favoriteModels.value + model
        }
        saveSettings()
    }

    /**
     * Every name a `"[Name] model"` string could currently mean: Ollama servers plus BOTH
     * cloud lists.
     *
     * Cloud providers are included deliberately. `PersonaRouting` decides cloud-vs-Ollama
     * by looking the same prefix string up in two different name sets, so a local server
     * named "OpenAI" would be indistinguishable from the OpenAI provider and would
     * silently take its personas. See ServerIdentity.kt.
     */
    private fun allServerAndProviderNames(): List<String> =
        _ollamaBaseUrls.value.map { it.name } +
            _cloudApis.value.map { it.name } +
            _customCloudApis.value.map { it.name }

    /** The toast text for a name collision, or null when the name is free. */
    private fun nameConflictMessage(
        candidate: String,
        exclude: Collection<String> = emptyList()
    ): String? {
        if (!isServerNameTaken(candidate, allServerAndProviderNames(), exclude)) return null
        return "'${candidate.trim()}' already used by another server or provider — not saved"
    }

    fun addOllamaBase(name: String, url: String, username: String? = null, password: String? = null, authType: AuthType = AuthType.NONE, apiKey: String? = null) {
        // Name first: a duplicate name makes every "[Name] model" string ambiguous, which is
        // strictly worse than a duplicate URL, and a URL clash is rejected below anyway.
        val conflict = nameConflictMessage(name)
        if (conflict != null) {
            Log.w("AssistantService", "addOllamaBase refused: $conflict")
            notifyUser(conflict)
            return
        }
        if (_ollamaBaseUrls.value.none { it.url == url }) {
            _ollamaBaseUrls.value = _ollamaBaseUrls.value + ServerConfig(name, url, username, password, authType, apiKey)
            saveSettings()
            fetchModels()
        } else {
            // Fix #6 (parity with the update paths): the duplicate was already rejected
            // here, but silently — surface it the same way updateOllamaBase does.
            val existing = _ollamaBaseUrls.value.first { it.url == url }
            notifyUser("URL already used by Ollama server '${existing.name}' — add rejected")
        }
    }

    fun removeOllamaBase(config: ServerConfig) {
        _ollamaBaseUrls.value = _ollamaBaseUrls.value - config
        // Drop this server's favorites: a "[Name] model" favorite for a server that no
        // longer exists can never be shown or toggled again, and would sit in storage
        // forever. Personas are deliberately NOT touched — see the note in the plan: a
        // persona pointing at a deleted server keeps its string and shows the existing
        // error, which is this step's "leave that behaviour alone".
        val kept = _favoriteModels.value.filterNot { serverPrefixOf(it) == config.name }
        if (kept.size != _favoriteModels.value.size) {
            _favoriteModels.value = kept
        }
        dropModelCatalog(config.url)
        saveSettings()
    }

    fun moveServerUp(config: ServerConfig, isOllama: Boolean) {
        val list = if (isOllama) _ollamaBaseUrls.value.toMutableList() else _serverBases.value.toMutableList()
        val idx = list.indexOf(config)
        if (idx > 0) {
            val temp = list[idx]
            list[idx] = list[idx - 1]
            list[idx - 1] = temp
            if (isOllama) _ollamaBaseUrls.value = list else _serverBases.value = list
            saveSettings()
        }
    }

    fun moveServerDown(config: ServerConfig, isOllama: Boolean) {
        val list = if (isOllama) _ollamaBaseUrls.value.toMutableList() else _serverBases.value.toMutableList()
        val idx = list.indexOf(config)
        if (idx != -1 && idx < list.size - 1) {
            val temp = list[idx]
            list[idx] = list[idx + 1]
            list[idx + 1] = temp
            if (isOllama) _ollamaBaseUrls.value = list else _serverBases.value = list
            saveSettings()
        }
    }

    fun updateOllamaBase(oldConfig: ServerConfig, newName: String, newUrl: String, newUsername: String? = null, newPassword: String? = null, newAuthType: AuthType = AuthType.NONE, newApiKey: String? = null) {
        val current = _ollamaBaseUrls.value.toMutableList()
        val idx = current.indexOf(oldConfig)
        if (idx != -1) {
            val oldUrl = current[idx].url
            // Fix #6: same dedup the add path enforces (none { it.url == url }) — see
            // updateServerBase for the full rationale. The edited entry is excluded,
            // so saving with an unchanged URL still works; a URL another entry owns
            // is rejected with a toast instead of creating a silent duplicate.
            val duplicate = current.withIndex().firstOrNull { (i, cfg) -> i != idx && cfg.url == newUrl }
            if (duplicate != null) {
                notifyUser("URL already used by Ollama server '${duplicate.value.name}' — edit rejected")
                return
            }
            // Name uniqueness, checked against every name a "[Name] model" string could
            // mean (Ollama servers plus both cloud lists). The entry being edited is
            // excluded, so saving without changing the name is not a self-collision, and
            // renaming one member of a pre-existing duplicate pair out is allowed.
            val oldName = current[idx].name
            val conflict = nameConflictMessage(newName, exclude = listOf(oldName))
            if (conflict != null) {
                Log.w("AssistantService", "updateOllamaBase refused: $conflict")
                notifyUser(conflict)
                return
            }

            current[idx] = ServerConfig(newName, newUrl, newUsername, newPassword, newAuthType, newApiKey)
            _ollamaBaseUrls.value = current

            // Rename migration, BEFORE the save below. A persona left pointing at the old
            // name reads as an UNCONFIGURED server, and SpontaneousPolicy.sanitize then
            // strips its spontaneousEnabled on the very next persist — a rename that
            // silently turns off a feature the user never touched.
            if (newName != oldName) {
                migrateServerNameReferences(oldName, newName)
            }

            // The catalog cache is keyed by URL, so only a URL change invalidates it; a
            // name-only edit keeps the models already fetched.
            if (newUrl != oldUrl) {
                dropModelCatalog(oldUrl)
            }

            saveSettings()
            fetchModels(current[idx])
        }
    }

    /**
     * Repoint everything that stores an Ollama server by NAME at its new name.
     *
     * Audited for other holders of a server name or a "[server] model" string:
     *  - [Persona.model] — rewritten here.
     *  - `favorite_models_v2` — rewritten here.
     *  - [Persona.backendUrl] — a URL, not a name, and untouched by a rename; an explicit
     *    backendUrl is the user's own override, not the resolved server.
     *  - [Room.memberNames] — PERSONA names, not server names. Nothing to do.
     *  - [Skill] — has no server or model field at all. Nothing to do.
     *  - `persona_messages_<name>` and SpontaneousState — keyed by PERSONA name, which is
     *    also why the armed WorkManager chain (keyed by persona name) is unaffected by a
     *    server rename.
     *  - Gateway and image-gen registries — addressed through `backendUrl`, not the
     *    "[Name] model" prefix. Out of scope here.
     *
     * Order matters: the persona list is rewritten in memory FIRST, so the `saveSettings()`
     * that follows persists the new strings and no later save can put the old ones back.
     */
    private fun migrateServerNameReferences(oldName: String, newName: String) {
        settingsManager.migrateFavoriteModelServerPrefix(oldName, newName)
        _favoriteModels.value = rewriteServerPrefixes(_favoriteModels.value, oldName, newName)
        _personas.value = rewritePersonasServerPrefix(_personas.value, oldName, newName)
    }

    /**
     * Switches the generator. The first entry of the new type becomes the one image requests use,
     * so this is the whole of the "which backend" decision — no per-entry flags.
     */
    fun setActiveImageGenBackend(backend: ImageGenBackend) {
        if (_activeImageGenBackend.value == backend) return
        _activeImageGenBackend.value = backend
        saveSettings()
    }

    fun addImageGenBase(name: String, url: String, username: String? = null, password: String? = null, authType: AuthType = AuthType.NONE, apiKey: String? = null, backendType: ImageGenBackend = DEFAULT_IMAGE_GEN_BACKEND, comfyWorkflow: String? = null, freeComfyMemoryAfterImage: Boolean = false) {
        if (_imageGenBases.value.none { it.url == url }) {
            _imageGenBases.value = _imageGenBases.value + ServerConfig(name, url, username, password, authType, apiKey, backendType, comfyWorkflow, freeComfyMemoryAfterImage)
            saveSettings()
        } else {
            val existing = _imageGenBases.value.first { it.url == url }
            notifyUser("URL already used by Image Gen server '${existing.name}' — add rejected")
        }
    }

    fun removeImageGenBase(config: ServerConfig) {
        _imageGenBases.value = _imageGenBases.value - config
        saveSettings()
    }

    fun updateImageGenBase(oldConfig: ServerConfig, newName: String, newUrl: String, newUsername: String? = null, newPassword: String? = null, newAuthType: AuthType = AuthType.NONE, newApiKey: String? = null, newBackendType: ImageGenBackend = oldConfig.backendType, newComfyWorkflow: String? = oldConfig.comfyWorkflow, newFreeComfyMemoryAfterImage: Boolean = oldConfig.freeComfyMemoryAfterImage) {
        val current = _imageGenBases.value.toMutableList()
        val idx = current.indexOf(oldConfig)
        if (idx != -1) {
            val duplicate = current.withIndex().firstOrNull { (i, cfg) -> i != idx && cfg.url == newUrl }
            if (duplicate != null) {
                notifyUser("URL already used by Image Gen server '${duplicate.value.name}' — edit rejected")
                return
            }
            // The backend type and the workflow default to the entry's existing values, so an edit
            // dialog that does not mention them (or a caller that only changes the URL) can never
            // silently reset a ComfyUI entry back to A1111 or drop its template.
            current[idx] = ServerConfig(newName, newUrl, newUsername, newPassword, newAuthType, newApiKey, newBackendType, newComfyWorkflow, newFreeComfyMemoryAfterImage)
            _imageGenBases.value = current
            // A persona references its image-gen server by URL (backendUrl = cfg.url), so an
            // edited URL must repoint every image-generator persona at the new address — the
            // same chokepoint as the Ollama rename migration. Without it the persona keeps
            // pointing at the old address, which no entry matches any more.
            val oldUrl = oldConfig.url
            if (newUrl != oldUrl) {
                _personas.value = rewritePersonasBackendUrl(_personas.value, oldUrl, newUrl, forImageGenerators = true)
            }
            saveSettings()
        }
    }

    fun moveImageGenUp(config: ServerConfig) {
        val list = _imageGenBases.value.toMutableList()
        val idx = list.indexOf(config)
        if (idx > 0) {
            val temp = list[idx]
            list[idx] = list[idx - 1]
            list[idx - 1] = temp
            _imageGenBases.value = list
            saveSettings()
        }
    }

    fun moveImageGenDown(config: ServerConfig) {
        val list = _imageGenBases.value.toMutableList()
        val idx = list.indexOf(config)
        if (idx != -1 && idx < list.size - 1) {
            val temp = list[idx]
            list[idx] = list[idx + 1]
            list[idx + 1] = temp
            _imageGenBases.value = list
            saveSettings()
        }
    }

    fun updateCloudApi(index: Int, api: CloudApiSetting) {
        val current = _cloudApis.value.toMutableList()
        if (index in current.indices) {
            current[index] = api
        } else {
            current.add(api)
        }
        _cloudApis.value = current
        saveSettings()
        // Saving a provider is one of the two user-initiated triggers PLAN.md §5 names (the other
        // is the connection test, which SettingsScreens calls directly). Adding a key or pointing
        // an OpenAI-compatible entry at a real server is exactly the moment its model list becomes
        // both fetchable and wanted, and it is what makes the unconfigured templates harmless:
        // they sit there silently until this line runs for them.
        //
        // `addCustomCloudApi` and `updateCustomCloudApi` already reached `fetchCloudModels`; this
        // was the one save path that did not, which is why a key added to a *built-in* provider
        // needed a manual refresh to show its models.
        fetchCloudModels(api)
    }

    fun moveCloudApiUp(api: CloudApiSetting) {
        val list = _cloudApis.value.toMutableList()
        val idx = list.indexOf(api)
        if (idx > 0) {
            val temp = list[idx]
            list[idx] = list[idx - 1]
            list[idx - 1] = temp
            _cloudApis.value = list
            saveSettings()
        }
    }

    fun moveCloudApiDown(api: CloudApiSetting) {
        val list = _cloudApis.value.toMutableList()
        val idx = list.indexOf(api)
        if (idx != -1 && idx < list.size - 1) {
            val temp = list[idx]
            list[idx] = list[idx + 1]
            list[idx + 1] = temp
            _cloudApis.value = list
            saveSettings()
        }
    }

    fun addCustomCloudApi(name: String, url: String, apiKey: String) {
        val newApi = CloudApiSetting(name, url, apiKey, "C", Color(0xFF808080), isEditableUrl = true)
        _customCloudApis.value = _customCloudApis.value + newApi
        saveSettings()
        fetchCloudModels(newApi)
    }

    fun removeCustomCloudApi(api: CloudApiSetting) {
        _customCloudApis.value = _customCloudApis.value - api
        saveSettings()
    }

    fun updateCustomCloudApi(oldApi: CloudApiSetting, newApi: CloudApiSetting) {
        val current = _customCloudApis.value.toMutableList()
        val idx = current.indexOf(oldApi)
        if (idx != -1) {
            current[idx] = newApi
            _customCloudApis.value = current
            saveSettings()
            fetchCloudModels(newApi)
        }
    }

    fun moveCustomCloudApiUp(api: CloudApiSetting) {
        val list = _customCloudApis.value.toMutableList()
        val idx = list.indexOf(api)
        if (idx > 0) {
            val temp = list[idx]
            list[idx] = list[idx - 1]
            list[idx - 1] = temp
            _customCloudApis.value = list
            saveSettings()
        }
    }

    fun moveCustomCloudApiDown(api: CloudApiSetting) {
        val list = _customCloudApis.value.toMutableList()
        val idx = list.indexOf(api)
        if (idx != -1 && idx < list.size - 1) {
            val temp = list[idx]
            list[idx] = list[idx + 1]
            list[idx + 1] = temp
            _customCloudApis.value = list
            saveSettings()
        }
    }

    fun addPersona(persona: Persona) {
        // Name uniqueness, in-memory chokepoint. Together with SettingsManager.savePersonas
        // (which persistSettings reaches below) this means a duplicate name can be neither
        // observed nor stored — not by the persona editor, not by the header button's
        // "add the translator if it's missing", not by the defaults migration, not by a
        // future path that never touches this screen.
        //
        // WHY a hard refusal rather than a cosmetic dedupe or an auto-renamed copy: the
        // name is the persona's identity in every key the app holds, not a label. History is
        // `persona_messages_<name>`, room membership is `memberNames: List<String>`, the
        // spontaneous state map is name-keyed, and the scheduler's WorkManager chain is named
        // after it. Two personas sharing one name would therefore share one history file
        // (each saving over the other's), make room membership ambiguous (removing "X" takes
        // both), and fight over one scheduler chain and one notification id. None of that is
        // repairable by showing the user a friendlier list, so the write is refused at the
        // door and named in the message, exactly like addOllamaBase's duplicate-URL refusal.
        //
        // Exact match, like every other name comparison here (the defaults migration, room
        // membership, the history keys): "Bob" and "Bob " are different keys, so pretending
        // they collide would refuse writes the storage layer would have kept apart.
        val clash = _personas.value.firstOrNull { it.name == persona.name }
        if (clash != null) {
            val message = "'${persona.name}' already exists — persona not added"
            Log.w("AssistantService", "addPersona refused: $message")
            notifyUser(message)
            return
        }
        // Spontaneous cloud guard (plan §6, location 3): in-memory chokepoint. Together
        // with SettingsManager.savePersonas (which persistSettings reaches below) this
        // means an ineligible persona can be neither observed nor stored as enabled.
        val guarded = SpontaneousPolicy.sanitize(persona, ollamaServerNames(), cloudProviderNames())
        // 2026-10-18: a window other than the seeded default is itself evidence of a choice (the
        // cloud trim honours it); only an explicit 8192 needs marking, so a cloud persona a user
        // deliberately kept small is not lifted by the provider floor.
        if (guarded.numCtx != DEFAULT_PERSONA_CONTEXT_WINDOW) {
            settingsManager.markPersonaContextWindowExplicit(guarded.name)
        }
        // 2026-10-18: artwork adopted while the editor still called the draft "New Persona"
        // belongs in the folder of the name it is actually being saved under.
        val stored = settingsManager.adoptPersonaArtwork(guarded)
        _personas.value = _personas.value + stored
        saveSettings()
        // A new persona may already be enabled (added by a restore, or created from a
        // template), and there is certainly no chain for it yet, so arm it outright.
        refreshSpontaneousSchedule(stored.name, force = true)
    }

    fun updatePersona(index: Int, persona: Persona) {
        val current = _personas.value.toMutableList()
        if (index in current.indices) {
            val previous = current[index]
            val oldName = previous.name
            // 2026-10-18: the moment the user moves Context Window Size, that value becomes
            // theirs — including moving it back to 8192, which is otherwise the seeded default
            // and indistinguishable from never having chosen. The cloud trim reads this flag.
            if (persona.numCtx != previous.numCtx) {
                settingsManager.markPersonaContextWindowExplicit(persona.name)
            }
            if (persona.name != oldName) {
                // A rename ONTO an existing name is the same collision as a duplicate add,
                // and strictly worse: `migratePersonaHistory` below would move this
                // persona's history onto the other one's name key — destroying the victim's
                // chat — and `renameRoomMemberEverywhere` would merge their memberships. So
                // the rename is refused before either runs.
                //
                // The whole save is refused rather than just the name: this is the editor's
                // single commit (it debounces every field into one call), so storing the new
                // fields under the old name is not an option either.
                val takenBy = current.withIndex().firstOrNull { (i, p) -> i != index && p.name == persona.name }
                if (takenBy != null) {
                    val message = "'${persona.name}' already exists — rename refused"
                    Log.w("AssistantService", "updatePersona refused: $message")
                    notifyUser(message)
                    return
                }
                // Home-screen shortcut: the shortcut id IS the persona name, so this rename
                // orphans the pinned icon — and an icon pointing at a name that no longer
                // exists would land the user on whichever persona is selected instead. Withdraw
                // it rather than leave a dead icon; the user can re-add it from the persona
                // list. Placed after the collision check so a REFUSED rename withdraws nothing.
                //
                // M4 restored the call, and its shape is upstream's: the withdrawal rides the
                // persona-update path, after the collision check, so a REFUSED rename withdraws
                // nothing. What changed is the medium — a `.desktop` file the application wrote
                // rather than a launcher shortcut it asked for — and the removal is therefore a
                // file delete that reports whether it did anything.
                serviceScope.launch(Dispatchers.IO) {
                    // A shortcut that could not be withdrawn must not fail the rename: the persona
                    // is renamed either way, and the worst case is a dead entry the user can see and
                    // delete — the same shape upstream used for its launcher call, which it also
                    // wrapped rather than let throw.
                    runCatching { removePersonaShortcut(oldName, appEnv.applicationsDir, appEnv.desktopDir) }
                        .onSuccess { removed ->
                            if (removed) Log.d("AssistantService", "persona shortcut for '$oldName' withdrawn")
                        }
                        .onFailure {
                            Log.w("AssistantService", "could not withdraw the shortcut for '$oldName': ${it.message}")
                        }
                }
                // Rename: move the persona's history to the new name-keyed storage
                // entry (it would otherwise be orphaned on disk forever), and when
                // the renamed persona is the active one, keep the selection pointing
                // at it — same in-memory conversation, just a new identity, so no
                // reload and no visible switch.
                // F1: migratePersonaHistory is the SHARED rename surface, so the persona's
                // spontaneous delivery state moves in this same call — lastSentAt and
                // sentTodayCount are PRESERVED under the new name, never reset, or a
                // freshly renamed persona could immediately re-message after its rename.
                settingsManager.migratePersonaHistory(oldName, persona.name)
                // L5: the migration itself stays synchronous — anything that saves right after
                // this rename (persistSettings below) must already see the new key. But a
                // persona-history swap that was already in flight may still be writing this
                // persona's outgoing history, and that write would recreate the very entry the
                // migration just removed. Re-running the migration inside the history-IO lane,
                // after that write, closes the window (safe and idempotent: it moves at most
                // the same snapshot again, and no-ops when the old entry is gone).
                historyIoJob?.let { inFlight ->
                    val renamedFrom = oldName
                    val renamedTo = persona.name
                    historyIoJob = serviceScope.launch {
                        inFlight.join()
                        withContext(Dispatchers.IO) {
                            settingsManager.migratePersonaHistory(renamedFrom, renamedTo)
                        }
                    }
                }
                // 2026-10-18: the rename moved the persona's folder, and the in-memory
                // conversation's image paths point inside it just like the disk transcript does.
                // Re-point them now, or the next save would write the old paths back into the new
                // folder. Only the conversation OWNED by the renamed persona is touched.
                if (messagesOwnerName == oldName) {
                    _messages.value = _messages.value.map { message ->
                        message.copy(
                            imagePath = settingsManager.rewrittenMediaPath(message.imagePath, oldName, persona.name),
                            generatedImagePath = settingsManager.rewrittenMediaPath(message.generatedImagePath, oldName, persona.name),
                        )
                    }
                }
                if (currentPersonaName == oldName) {
                    currentPersonaName = persona.name
                }
                // L5: the in-memory conversation keeps belonging to this persona — it was just
                // migrated to the new name-keyed entry — so the recorded owner must move with
                // it, or the next persistSettings would save it back under the old (now
                // orphaned) key and undo the migration.
                if (messagesOwnerName == oldName) {
                    messagesOwnerName = persona.name
                }
                // Room membership is name-keyed too, so a rename must re-point it —
                // otherwise `loadRooms` would prune the old name out of every room
                // the persona belonged to and the loss would become permanent.
                renameRoomMemberEverywhere(oldName, persona.name)
                // M15: a schedule names its speaking persona, so it re-points in the same
                // breath. The store is migrated SYNCHRONOUSLY as well (the migratePersonaHistory
                // contract) so an export taken before the next debounced save already carries the
                // new name; the flow is updated here so the UI and the runner see it immediately.
                renameScheduledSkillsForPersona(oldName, persona.name)
            }
            // Spontaneous cloud guard (plan §6, location 3): the editor is not the only
            // writer — this is. Sanitized at the moment of storage, so every downstream
            // consumer (persistSettings, the UI's personas flow, the worker's eventual
            // preflight) sees a persona that could actually send. Sanitizing only flips
            // spontaneousEnabled, so the rename/artwork handling above and below is
            // unaffected — those compare name and image paths, never this flag.
            // The persona's own artwork lived in the folder the rename just moved; the paths in
            // the editor's copy still name the old location. Re-point them before storing, so the
            // next launch finds the pictures (2026-10-18).
            val storedPersona = if (persona.name != oldName) persona.copy(
                iconImageUri = settingsManager.rewrittenMediaPath(persona.iconImageUri, oldName, persona.name),
                backgroundImageUri = settingsManager.rewrittenMediaPath(persona.backgroundImageUri, oldName, persona.name),
            ) else persona
            current[index] = SpontaneousPolicy.sanitize(storedPersona, ollamaServerNames(), cloudProviderNames())
            _personas.value = current
            // Spontaneous scheduling (step 5): touching WorkManager is not free — REPLACE
            // restarts the countdown AND cancels any run currently in flight — so it happens
            // only when the save actually changed something the schedule is derived from.
            // A prompt/temperature/artwork edit must leave the timer exactly where it was.
            // Compared against the PREVIOUS stored persona and the SANITIZED new one, so a
            // guard flipping spontaneousEnabled off counts as a change (and disarms).
            if (spontaneousScheduleDiffers(previous, current[index])) {
                // The unique-work key is the persona name, so a rename orphans the old
                // chain — drop it explicitly rather than waiting for its own guard to fire.
                if (oldName != current[index].name) removeSpontaneousSchedule(oldName)
                refreshSpontaneousSchedule(current[index].name, force = true)
            }
            // Artwork lifecycle: a save that REPLACED a slot points the persona at a
            // new file, and a save that CLEARED one points it at null — either way the
            // previously referenced file is now unreachable and would sit in filesDir
            // forever, so it is deleted here. Compared by PATH rather than by Persona
            // equality, because re-saving an unmodified persona must NOT delete its
            // artwork (the editor auto-saves on every keystroke). Filenames are unique
            // per save (SettingsManager.newArtworkFile), so a path is never shared
            // between two personas — nothing else can be pointing at it.
            if (previous.iconImageUri != persona.iconImageUri) {
                settingsManager.deleteArtworkFile(previous.iconImageUri)
            }
            if (previous.backgroundImageUri != persona.backgroundImageUri) {
                settingsManager.deleteArtworkFile(previous.backgroundImageUri)
            }
            saveSettings()
        }
    }

    // ---------------------------------------------------------------- Skills
    // Library edits follow the same mutate-then-saveSettings() shape as the server lists
    // (addServerBase/updateCloudApi/...): the flow is the single source of truth for the UI,
    // and persistence is the existing debounced save, not a bespoke one.
    fun addSkill(skill: Skill) {
        _skills.value = _skills.value + skill
        saveSettings()
    }

    fun updateSkill(index: Int, skill: Skill) {
        val current = _skills.value.toMutableList()
        if (index !in current.indices) return
        // The id is the reference every persona holds, so it is NOT editable: keep the
        // existing one even if the caller passes a different value, exactly as updateCloudApi
        // keeps a stable identity.
        current[index] = skill.copy(id = current[index].id)
        _skills.value = current
        saveSettings()
    }

    /**
     * Delete a skill AND drop its id from every persona that enabled it.
     *
     * Pruning here (rather than only at read time) keeps the persisted data honest: without
     * it a deleted skill leaves permanent dangling ids that every export would carry, and the
     * persona UI would have to render an enabled-but-missing entry forever. This is the same
     * obligation removePersona has toward Room.memberNames.
     */
    fun removeSkill(skill: Skill) {
        _skills.value = _skills.value - skill
        // M15: a deleted skill's schedule would be a record nothing can run — and worse, the
        // editor would have no way to reach it to delete it. Dropped here, in the same lane as
        // the personas' enabled ids below.
        if (_scheduledSkills.value.any { it.skillId == skill.id }) {
            _scheduledSkills.value = _scheduledSkills.value.filterNot { it.skillId == skill.id }
        }
        val referencing = _personas.value.filter { skill.id in it.enabledSkillIds }
        if (referencing.isNotEmpty()) {
            _personas.value = _personas.value.map { persona ->
                if (skill.id !in persona.enabledSkillIds) persona
                else persona.copy(enabledSkillIds = persona.enabledSkillIds - skill.id)
            }
        }
        saveSettings()
    }

    fun moveSkillUp(skill: Skill) {
        val list = _skills.value.toMutableList()
        val idx = list.indexOf(skill)
        if (idx > 0) {
            val temp = list[idx]
            list[idx] = list[idx - 1]
            list[idx - 1] = temp
            _skills.value = list
            saveSettings()
        }
    }

    fun moveSkillDown(skill: Skill) {
        val list = _skills.value.toMutableList()
        val idx = list.indexOf(skill)
        if (idx != -1 && idx < list.size - 1) {
            val temp = list[idx]
            list[idx] = list[idx + 1]
            list[idx + 1] = temp
            _skills.value = list
            saveSettings()
        }
    }

    // ------------------------------------------------------- Image Characters
    // Library edits follow the same mutate-then-saveSettings() shape as Skills and the server
    // lists: the flow is the single source of truth for the UI, and persistence is the existing
    // debounced save, not a bespoke one.
    fun addImageWorkflow(workflow: ImageWorkflow) {
        _imageWorkflows.value = _imageWorkflows.value + workflow
        saveSettings()
    }

    /**
     * Replace a character in place. Its id is the reference every persona holds, so it is NOT
     * editable: the existing one is kept even if the caller passes a different value, exactly as
     * [updateSkill] keeps a stable identity.
     */
    fun updateImageWorkflow(index: Int, workflow: ImageWorkflow) {
        val current = _imageWorkflows.value.toMutableList()
        if (index !in current.indices) return
        current[index] = workflow.copy(id = current[index].id)
        _imageWorkflows.value = current
        saveSettings()
    }

    /**
     * Delete a character AND clear it from every persona that selected it.
     *
     * The persona-facing twin of [removeSkill]: without the prune a deleted character leaves a
     * permanent dangling id that every export would carry, and the persona editor would show a
     * selection that no longer resolves. Generation itself already tolerates the dangling id
     * (resolveImageWorkflow falls back to the entry's workflow), so this keeps the DATA honest
     * rather than fixing a crash.
     */
    fun removeImageWorkflow(workflow: ImageWorkflow) {
        _imageWorkflows.value = _imageWorkflows.value - workflow
        val referencing = _personas.value.filter { it.imageWorkflowId == workflow.id }
        if (referencing.isNotEmpty()) {
            _personas.value = _personas.value.map { persona ->
                if (persona.imageWorkflowId != workflow.id) persona
                else persona.copy(imageWorkflowId = null)
            }
        }
        saveSettings()
    }

    /**
     * Turn a skill on/off for one persona.
     *
     * A separate entry point from [updatePersona] so the whole app mutates this field through
     * one place: it rebuilds the persona in place (preserving list order, which the persona
     * selector, deletion fallback and reorder all depend on) and saves immediately, rather
     * than leaving a caller to remember.
     */
    fun setSkillEnabledForPersona(personaName: String, skillId: String, enabled: Boolean) {
        val current = _personas.value
        val idx = current.indexOfFirst { it.name == personaName }
        if (idx == -1) return
        val persona = current[idx]
        val ids = persona.enabledSkillIds
        val updated = when {
            enabled && skillId !in ids -> ids + skillId
            !enabled && skillId in ids -> ids - skillId
            else -> return
        }
        // Rebuild rather than mutate in place: _personas.value hands out an immutable List.
        // Replacing only this index keeps every other persona's identity — and the list ORDER
        // the selector, reorder controls and deletion fallback depend on — untouched.
        _personas.value = current.toMutableList().also { it[idx] = persona.copy(enabledSkillIds = updated) }
        saveSettings()
    }

    // ---------------------------------------------------------------- Lorebooks (M18.1)
    // The same mutate-then-saveSettings shape as Skills. The library is a flow; the per-persona
    // enablement is a name-keyed side map in SettingsManager because Models.kt is a COPY file.

    fun addLorebook(lorebook: Lorebook) {
        _lorebooks.value = _lorebooks.value + lorebook
        saveSettings()
    }

    /** Replace in place; the id is the reference every persona holds, so it is not editable. */
    fun updateLorebook(index: Int, lorebook: Lorebook) {
        val current = _lorebooks.value.toMutableList()
        if (index !in current.indices) return
        current[index] = lorebook.copy(id = current[index].id)
        _lorebooks.value = current
        saveSettings()
    }

    /** Delete a book and drop its id from every persona's side map. */
    fun removeLorebook(lorebook: Lorebook) {
        _lorebooks.value = _lorebooks.value - lorebook
        _personas.value.forEach { persona ->
            val ids = settingsManager.getPersonaLorebooks(persona.name)
            if (lorebook.id in ids) {
                settingsManager.savePersonaLorebooks(persona.name, ids - lorebook.id)
            }
        }
        saveSettings()
    }

    fun setLorebookEnabledForPersona(personaName: String, lorebookId: String, enabled: Boolean) {
        if (_personas.value.none { it.name == personaName }) return
        val ids = settingsManager.getPersonaLorebooks(personaName)
        val updated = when {
            enabled && lorebookId !in ids -> ids + lorebookId
            !enabled && lorebookId in ids -> ids - lorebookId
            else -> return
        }
        settingsManager.savePersonaLorebooks(personaName, updated)
    }

    internal fun personaLorebooks(personaName: String): List<String> =
        settingsManager.getPersonaLorebooks(personaName)

    // ---------------------------------------------------------------- Used context (M18.2)

    /**
     * Record what one user message's turn actually injected. The key is the message timestamp,
     * because `ChatMessage` is a COPY file and the ledger is a side record; a turn with no context
     * writes nothing, and a room turn (whose persona is not the single-chat transcript owner) does
     * not pollute the single-chat ledger.
     */
    internal fun recordUsedContext(personaName: String, timestamp: Long, items: List<UsedContextItem>) {
        if (timestamp <= 0L || items.isEmpty()) return
        if (personaName != (messagesOwnerName ?: currentPersonaName)) return
        val key = timestamp.toString()
        if (_usedContext.value[key] == items) return
        _usedContext.value = _usedContext.value + (key to items)
        saveSettings()
    }

    /**
     * Outcome of a manual "send me a message now" request (the persona editor's button).
     *
     * This reports whether the request was ACCEPTED, not whether a message was produced: the
     * turn itself runs off the main thread afterwards, and may legitimately end in silence or
     * in a logged failure (see `runSpontaneousTurn`). Accepted means every guard passed and
     * the turn was dispatched — the same contract the scheduled path will have.
     */
    sealed interface SpontaneousNowOutcome {
        /** Every guard passed and the turn is running. */
        data object Accepted : SpontaneousNowOutcome

        /** Do not send. Shown verbatim in the editor, so it must read as UI text. */
        data class Refused(val reason: String) : SpontaneousNowOutcome
    }

    /**
     * The "send me a message now" entry point. Re-runs the whole guard chain against LIVE
     * service state at request time — the persona's own `spontaneousEnabled` flag, then
     * [`Persona.spontaneousEligibility`] against the current server lists — because the
     * commit that enabled the flag may predate a deleted server or a changed model.
     *
     * The guards are evaluated synchronously (they are in-memory reads, and the caller is a
     * UI click that needs an immediate answer); the turn itself is dispatched onto
     * [serviceScope], so the network round-trip never blocks the caller.
     */
    fun sendSpontaneousMessageNow(personaName: String): SpontaneousNowOutcome {
        // Fail-closed, by NAME: a rename that already committed misses the lookup and the
        // request refuses, rather than addressing the persona that now sits at the index
        // (see setSkillEnabled's note in PersonaEditor for the same lookup's caveat).
        val persona = personas.value.find { it.name == personaName }
            ?: return SpontaneousNowOutcome.Refused("This persona no longer exists.")
        // Master switch first: a persona never opted in must never send on demand.
        if (!persona.spontaneousEnabled) {
            return SpontaneousNowOutcome.Refused("Turn spontaneous messages on for this persona first.")
        }
        when (val verdict = persona.spontaneousEligibility(ollamaServerNames(), cloudProviderNames())) {
            is RoomEligibility.Eligible -> { /* fall through */ }
            is RoomEligibility.Blocked -> return SpontaneousNowOutcome.Refused(verdict.reason)
        }
        serviceScope.launch {
            try {
                // A turn for THIS persona only. Deliberately not routed through the chat
                // pipeline — see the isolation note at the top of AssistantServiceSpontaneous.kt.
                runSpontaneousTurn(persona)
            } catch (e: CancellationException) {
                // Service teardown / scope cancel: cooperative, nothing to report.
                throw e
            } catch (e: Exception) {
                // Silent by design: a background message that could not be produced must not
                // surface as an error bubble in a conversation the user never asked about.
                Log.e("AssistantService", "Spontaneous turn for '${persona.name}' failed: ${e.message}")
            }
        }
        return SpontaneousNowOutcome.Accepted
    }

    fun removePersona(index: Int) {
        val current = _personas.value.toMutableList()
        if (index in current.indices) {
            val removedPersona = current[index]
            val removedName = removedPersona.name
            current.removeAt(index)
            // Fix #4: deleting the ACTIVE persona used to leave currentPersonaName
            // pointing at a name that no longer existed — currentPersona then returned
            // null, sends ran on the UI's stale cached persona object, and the debounced
            // persistSettings() (plus switchPersona's outgoing-history save) re-persisted
            // the in-memory conversation under the deleted persona's now-orphaned
            // storage key. Re-point the selection BEFORE publishing the shrunken list
            // (same re-pointing precedent as updatePersona's rename handling above), so
            // at every observation point the active name exists in the list.
            if (currentPersonaName == removedName) {
                val fallback = current.firstOrNull()
                if (fallback != null) {
                    // Detach first: switchPersona saves the outgoing persona's in-memory
                    // history under its recorded owner, which while the removed persona is
                    // still selected IS the deleted persona — the save would write it to the
                    // deleted persona's orphaned key. Detached (name null, owner still the
                    // removed persona, L5), that save is skipped: the deleted conversation dies
                    // with its persona, and the fallback loads its OWN saved history.
                    currentPersonaName = null
                    switchPersona(fallback)
                } else {
                    // Removed the last persona: the documented no-selection state.
                    // The UI re-seeds the default personas on its next bind.
                    currentPersonaName = null
                    // L5: nothing is on screen for a persona any more, so the recorded owner
                    // goes with the name (persistSettings would otherwise keep keying the
                    // history saves off the deleted persona's name).
                    messagesOwnerName = null
                    _messages.value = emptyList()
                    _usedContext.value = emptyMap()
                }
            }
            _personas.value = current
            // Spontaneous scheduling (step 5): drop the chain for the name that no longer
            // exists. Without this the timer would keep ticking until its next run, at
            // which point the guard would end it anyway — this just makes it immediate.
            removeSpontaneousSchedule(removedName)
            // M15: schedules name a persona, and a name nothing can resolve again is a dead
            // switch in the skill editor. Dropped with the same immediacy as the spontaneous
            // chain (which would otherwise self-cancel on its next run), rather than left for
            // the runner's live-read guard.
            removeScheduledSkillsForPersona(removedName)
            // Home-screen shortcut: a pinned launcher icon is keyed by this name, so it would
            // otherwise outlive the persona it opens. Best-effort — a launcher that refuses
            // must not fail the deletion.
            //
            // The second of §9's two deletions, restored in M4 with the same reasoning as the
            // rename: a deleted persona must not leave an entry that opens whichever persona the
            // application happens to select. Deletion is already the path where "the name is the
            // id" costs something, so this joins the history drop it sits beside.
            serviceScope.launch(Dispatchers.IO) {
                runCatching { removePersonaShortcut(removedName, appEnv.applicationsDir, appEnv.desktopDir) }
                    .onSuccess { removed ->
                        if (removed) Log.d("AssistantService", "persona shortcut for '$removedName' withdrawn")
                    }
                    .onFailure {
                        Log.w("AssistantService", "could not withdraw the shortcut for '$removedName': ${it.message}")
                    }
            }
            // Followup to Fix #4: the removal must also drop the persona's persisted
            // history — a genuine deletion leaves no persona_messages_<name> entry
            // behind on disk. (Rename is handled by migratePersonaHistory in
            // updatePersona and MIGRATES rather than deletes, so this only ever fires
            // on true removal. Removing a name with no saved entry is a no-op.)
            // F1: deletePersonaHistory is the SHARED deletion surface, so the persona's
            // spontaneous delivery state dies in this same lane call — a leftover state
            // entry would keep counting toward the global daily cap, suppressing the
            // surviving personas' messages for the rest of the day.
            // L5: the delete runs in the persona-history IO lane (joining the swap/clear above
            // first), because the swap it just started — and the persistSettings() a few lines
            // below, which still keys off the removed persona's recorded owner — may write that
            // history entry; ordering the delete last guarantees nothing resurrects it
            // afterwards.
            val deletedHistoryName = removedName
            val previousHistoryIo = historyIoJob
            historyIoJob = serviceScope.launch {
                previousHistoryIo?.join()
                withContext(Dispatchers.IO) {
                    settingsManager.deletePersonaHistory(deletedHistoryName)
                }
            }
            // Artwork cleanup rides along with the history cleanup above: the persona's
            // app-owned icon/background JPEGs are unreachable once it is gone, so they
            // would sit in filesDir forever. Driven off the captured Persona object
            // rather than the name, because SettingsManager's stored persona list is
            // only rewritten by saveSettings() below — a name lookup would still find
            // (and therefore leave alone) the persona being removed.
            settingsManager.deletePersonaArtworkFiles(removedPersona)
            // Deleting a persona must also drop it from every room it belonged to —
            // same reasoning as the single-chat history delete above: a surviving
            // membership reference is a name that can never resolve again.
            removeRoomMemberEverywhere(removedName)
            saveSettings()
        }
    }

    fun movePersonaUp(index: Int) {
        val current = _personas.value.toMutableList()
        if (index in 1 until current.size) {
            val temp = current[index]
            current[index] = current[index - 1]
            current[index - 1] = temp
            _personas.value = current
            saveSettings()
        }
    }

    fun movePersonaDown(index: Int) {
        val current = _personas.value.toMutableList()
        if (index != -1 && index < current.size - 1) {
            val temp = current[index]
            current[index] = current[index + 1]
            current[index + 1] = temp
            _personas.value = current
            saveSettings()
        }
    }

    fun addManualModel(model: String) {
        if (!_manualModels.value.contains(model)) {
            _manualModels.value = _manualModels.value + model
            saveSettings()
        }
    }

    fun removeManualModel(model: String) {
        _manualModels.value = _manualModels.value - model
        saveSettings()
    }

    fun resetTotalCost() {
        _totalCost.value = 0.0
        _sessionUsage.value = UsageInfo()
        saveSettings()
    }

    fun isFirstRun(): Boolean = settingsManager.isFirstRun()
    fun setFirstRunComplete() = settingsManager.setFirstRunComplete()

    fun getSearxngUrl(): String? = settingsManager.getSearxngUrl()
    fun saveSearxngUrl(url: String) = settingsManager.saveSearxngUrl(url)

    fun getUserLocation(): String? = settingsManager.getUserLocation()
    fun saveUserLocation(location: String) = settingsManager.saveUserLocation(location)

    fun getRagServerUrl(): String? = settingsManager.getRagServerUrl()
    fun saveRagServerUrl(url: String) = settingsManager.saveRagServerUrl(url)

    fun getRagUsername(): String? = settingsManager.getRagUsername()
    fun saveRagUsername(username: String) = settingsManager.saveRagUsername(username)
    fun getRagPassword(): String? = settingsManager.getRagPassword()
    fun saveRagPassword(password: String) = settingsManager.saveRagPassword(password)

    fun exportBackup(): String = settingsManager.exportBackup()

    // Persona artwork import. Suspends on Dispatchers.IO because it decodes and
    // re-encodes a full-sized photo — far too heavy for the main thread. Returns the
    // app-owned path to persist on the Persona, or null when the pick was unreadable
    // (the caller then keeps the persona's previous artwork).
    //
    // `Uri` became `Path` throughout this group (PLAN.md §9). That is not a rename: an
    // `android.net.Uri` is a locator that may address a `content://` provider the application has
    // only a temporary grant to read, which is why three of these four methods exist at all — they
    // materialise the bytes into an app-owned file before the grant dies. On this platform a file
    // dialog hands back a real path on the filesystem, so there is nothing to materialise *from*,
    // and what is left is the copy: `SettingsManager` still writes its own re-encoded copy into
    // `dataDir`, because a persona's artwork has to survive the original being moved or deleted.
    // Seam 13 (`FileDialogs`) is where the picker returns such a path.
    suspend fun savePersonaImage(source: Path, slot: String, personaName: String): String? =
        withContext(Dispatchers.IO) { settingsManager.savePersonaImage(source, slot, personaName) }

    // Materializes [source] into a NEW app-owned message image — the "keep a copy before the
    // original moves" step, which is the part of the share-target path that survives. (The share
    // target itself does not: PLAN.md §2 leaves desktop drag-and-drop and share integration out of
    // v1, so the arrival path here is a file dialog or an already-owned path.)
    suspend fun saveMessageImage(source: Path, personaName: String): String? =
        withContext(Dispatchers.IO) { settingsManager.saveMessageImage(source, personaName) }

    // What a pending composer attachment is SENT as. An image that is already app-owned is reused
    // rather than re-encoded, so one attachment costs exactly one file for its whole life;
    // anything else is copied in first.
    suspend fun messageImagePath(source: Path, personaName: String): String? =
        withContext(Dispatchers.IO) { settingsManager.messageImagePath(source, personaName) }

    // The composer's remove button. Fire-and-forget on the service scope: the UI must not
    // wait on IO to drop an attachment, the deletion is idempotent, and this is the one
    // deletion that has to survive the composer going away (it is not the composer's file).
    fun discardMessageImage(source: Path?, personaName: String) {
        val target = source ?: return
        serviceScope.launch {
            withContext(Dispatchers.IO) { settingsManager.discardMessageImage(target, personaName) }
        }
    }
    fun importBackup(json: String): Boolean {
        // F2: the persona names that could currently be holding an armed spontaneous chain.
        // Snapshotted BEFORE the import because the restore rewrites the stored list and
        // loadSettings republishes it — after either, the vanished names are unrecoverable,
        // and they are exactly what the post-import reconciliation has to disarm.
        val preImportNames = personas.value.map { it.name }.toSet()
        val success = settingsManager.importBackup(json)
        if (success) {
            loadSettings()
            reconcileSpontaneousSchedulesAfterImport(preImportNames)
            warnOnImportedDuplicateNames()
        }
        return success
    }

    /**
     * Report duplicate server/provider names that arrived with a backup, WITHOUT changing
     * them.
     *
     * The uniqueness guard deliberately sits on the add/edit chokepoints and not in
     * `SettingsManager.importBackup`, because a restore is a verbatim copy of another
     * device's state: rejecting or renaming entries there would silently edit a backup the
     * user did not ask us to edit. So a backup written before this guard (or hand-edited)
     * can still load a duplicate pair.
     *
     * What happens with one is left as-is and made SAFE rather than corrected:
     *  - nothing throws, and no name is silently changed, so the restored state matches
     *    the file the user holds;
     *  - `isDirectOllama` / `routesToCloud` resolve such a name through whichever list is
     *    consulted first, so routing is ambiguous but stable, not intermittent;
     *  - the user is told which names collide, and can resolve it with one edit;
     *  - **a rename of either member of the pair is allowed**: the guard excludes the entry
     *    being edited, so it can be renamed out of the collision without touching the other.
     */
    private fun warnOnImportedDuplicateNames() {
        val seen = mutableSetOf<String>()
        val duplicates = mutableSetOf<String>()
        allServerAndProviderNames().forEach { name ->
            val key = name.trim().lowercase()
            if (key.isNotEmpty() && !seen.add(key)) duplicates.add(name.trim())
        }
        if (duplicates.isEmpty()) return
        val message = "Imported ${duplicates.size} duplicate server name(s): " +
            duplicates.joinToString(", ") + " — rename one of each to tell them apart"
        Log.w("AssistantService", message)
        notifyUser(message)
    }

    // ── Backup encryption (Fix #7) ───────────────────────────────────────────────
    // API keys, server credentials and RAG passwords used to leave the app as
    // plaintext JSON. Encrypted backups now wrap that JSON in an envelope:
    //   {"encrypted": true, "salt": b64, "iv": b64, "iterations": N, "ciphertext": b64}
    // Key derivation: PBKDF2WithHmacSHA256 (never the raw password as key), 16-byte
    // random salt unique per export. Cipher: AES-256-GCM with a 12-byte random IV —
    // the same AES-GCM family the app already uses for its encrypted preferences.
    // GCM's built-in authentication means a wrong password fails the tag check
    // (AEADBadTagException) instead of decrypting to garbage, which the import path
    // surfaces as a clear "Incorrect password" error.
    private val backupSecureRandom = SecureRandom()
    private val backupKdfIterations = 210_000

    private fun deriveBackupKey(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    private fun encryptBackupJson(plainJson: String, password: String): String {
        val salt = ByteArray(16).also { backupSecureRandom.nextBytes(it) }
        val iv = ByteArray(12).also { backupSecureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveBackupKey(password, salt, backupKdfIterations), GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("encrypted", true)
            .put("salt", Base64.getEncoder().encodeToString(salt))
            .put("iv", Base64.getEncoder().encodeToString(iv))
            .put("iterations", backupKdfIterations)
            .put("ciphertext", Base64.getEncoder().encodeToString(ciphertext))
            .toString()
    }

    private fun decryptBackupJson(envelopeJson: String, password: String): String {
        val envelope = JSONObject(envelopeJson)
        val salt = Base64.getDecoder().decode(envelope.getString("salt"))
        val iv = Base64.getDecoder().decode(envelope.getString("iv"))
        val ciphertext = Base64.getDecoder().decode(envelope.getString("ciphertext"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            deriveBackupKey(password, salt, envelope.optInt("iterations", backupKdfIterations)),
            GCMParameterSpec(128, iv)
        )
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    private fun isEncryptedBackup(json: String): Boolean = try {
        JSONObject(json).optBoolean("encrypted", false)
    } catch (e: Exception) {
        false // not JSON at all — the plain-import path will report the format error
    }

    // Encrypted-import handshake: when importBackupFromFile() hits an encrypted
    // envelope it needs the password, and only the UI can collect one. The pending
    // flag drives the UI's password prompt; the answer arrives via
    // submitBackupPassword()/cancelBackupPasswordPrompt() and resumes the SAME
    // serviceScope coroutine that read the file — so detection, decryption and the
    // import itself all stay in the dialog-closure-safe scope even while the prompt
    // is on screen. The identity guard in the finally block keeps a stale waiter
    // from clobbering a newer prompt's flag/deferred.
    /**
     * M8: the write confirmation's state. Session state on the service rather than in the
     * composition, so a pending question survives the window being closed and reopened — and
     * in-memory only, so a restart asks again (PLAN.md §10/M8).
     */
    internal val fsWriteGate = FsWriteApprovalGate()

    /**
     * M16: the confirmation a terminal command may need, and the state the dialog reads. Session
     * only, and one exact command per grant — see [CommandApprovalGate].
     */
    internal val commandGate = CommandApprovalGate()

    /**
     * M19: the confirmation a screen capture needs, and the state the dialog reads. Session only,
     * and unlike a command **no grant survives even the turn** — a screen changes between captures.
     */
    internal val screenGate = ScreenApprovalGate()
    private var backupPasswordDeferred: CompletableDeferred<String?>? = null
    private val _backupPasswordRequested = MutableStateFlow(false)
    val backupPasswordRequested = _backupPasswordRequested.asStateFlow()

    fun submitBackupPassword(password: String?) {
        backupPasswordDeferred?.complete(password)
    }

    fun cancelBackupPasswordPrompt() {
        backupPasswordDeferred?.complete(null)
    }

    // Backup export/import run on serviceScope — not the Settings dialog's UI scope —
    // so closing the dialog mid-operation can no longer cancel them and leave a
    // truncated export file or a half-applied import. Transient messages reach the UI
    // through [transientMessage] regardless of what is on screen.
    //
    // `Uri` became `Path`, and `contentResolver.openOutputStream` / `openInputStream` became
    // `Files` (PLAN.md §9). That is the whole difference: a `content://` URI needed a resolver
    // because the bytes might belong to another application and the grant to read them could be
    // revoked at any moment; a path from a save/open dialog is a file this process can simply open.
    // The one thing worth keeping from upstream's shape is that the write happens off Main and that
    // a failure is reported rather than thrown — both survive below.
    fun exportBackupToFile(target: Path, password: String? = null, excludeCredentials: Boolean) {
        serviceScope.launch {
            try {
                val backup = settingsManager.exportBackup(excludeSecrets = excludeCredentials)
                val output = if (password.isNullOrBlank()) backup
                else withContext(Dispatchers.IO) { encryptBackupJson(backup, password) }
                // Owner-only: unless the user asked for redaction, this file carries the same
                // provider keys and passwords settings.json does. The sibling-temp rename also
                // makes a killed export leave the old file rather than a truncated one.
                withContext(Dispatchers.IO) { writeOwnerOnlyFile(target, output.toByteArray()) }
                notifyUser(if (password.isNullOrBlank()) "Backup exported successfully"
                    else "Encrypted backup exported successfully")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notifyUser("Export failed: ${e.message}")
            }
        }
    }

    fun importBackupFromFile(source: Path) {
        serviceScope.launch {
            try {
                // Retire any stale password waiter from an abandoned import — it resumes
                // with null, and its finally's identity guard leaves this import's
                // prompt state alone.
                backupPasswordDeferred?.complete(null)
                // A read failure is reported rather than swallowed. Upstream's null return meant
                // "the resolver would not open it", and it returned silently — the user pressed
                // Import and nothing at all happened, with no message either way. That is worth
                // fixing rather than porting: the catch below now covers it.
                val json = withContext(Dispatchers.IO) {
                    Files.newBufferedReader(source).use { it.readText() }
                }

                // Fix #7: auto-detect the envelope. Plain backups (and legacy ones)
                // import exactly as before; encrypted ones pause here for the UI to
                // collect the password, then resume in this same coroutine.
                if (!isEncryptedBackup(json)) {
                    val success = importBackup(json)
                    notifyUser(if (success) "Import successful" else "Import failed: Invalid format")
                    return@launch
                }

                val deferred = CompletableDeferred<String?>()
                backupPasswordDeferred = deferred
                _backupPasswordRequested.value = true
                val password = try {
                    deferred.await()
                } finally {
                    if (backupPasswordDeferred === deferred) {
                        _backupPasswordRequested.value = false
                        backupPasswordDeferred = null
                    }
                }
                if (password.isNullOrBlank()) {
                    notifyUser("Import cancelled")
                    return@launch
                }

                val plainJson = try {
                    withContext(Dispatchers.IO) { decryptBackupJson(json, password) }
                } catch (e: Exception) {
                    // GCM authentication failure — wrong password (or a corrupted
                    // file). Never garbage data, never a partial import.
                    notifyUser("Import failed: Incorrect password")
                    return@launch
                }

                val success = importBackup(plainJson)
                notifyUser(if (success) "Import successful" else "Import failed: Invalid format")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notifyUser("Import failed: ${e.message}")
            }
        }
    }

    // -----------------------------------------------------------------------
    // Deleted here: everything `Service`-shaped, and the ongoing notification.
    //
    // `onStartCommand` and `promoteToForeground` existed to satisfy Android's foreground-service
    // rules — RECORD_AUDIO must be granted before a service may declare the `microphone` type, so
    // upstream started ordinary and promoted once the permission arrived. Neither a permission nor
    // a foreground service exists here (PLAN.md §3/D1: one process, and the process is the app).
    //
    // `createNotificationChannel` and `createNotification` build an Android `Notification` on a
    // channel with a `PendingIntent` back into `MainActivity`, and `CHANNEL_ID`, `NOTIFICATION_ID`
    // and `R.drawable.ic_launcher_foreground` go with them. Seam 9 is the replacement and it is
    // already ported (`NotifySendNotifier`) — but its first caller is spontaneous delivery in M4,
    // so nothing posts through it yet. [shutdown] is what `onDestroy` became.
    // -----------------------------------------------------------------------

    /**
     * Tears the service down. Upstream's `onDestroy`.
     *
     * The ordering is upstream's and matters: the settings flush is synchronous and serialized
     * against the debounced writer, `serviceScope.cancel()` stops anything still running, and the
     * audio teardown comes after the scope so no in-flight synthesis coroutine can outlive the
     * engine it is talking to. What changed is only the ends of it — `tts.stop()`/`tts.shutdown()`
     * and the locked eSpeak release became two calls on seam 6, and the proximity listener release
     * went with the subsystem it belonged to.
     */
    fun shutdown() {
        // Idempotent, because a normal close reaches here and the process-exit hook reaches it
        // again. See [shutDown].
        if (shutDown) return
        shutDown = true
        // C1: final synchronous flush — if the service is torn down inside the debounce
        // window, the pending state must reach disk before anything is cancelled.
        // Serialized against an in-flight debounced write via the same mutex.
        saveSettingsJob?.cancel()
        runBlocking { saveMutex.withLock { persistSettings() } }
        serviceScope.cancel()
        // M9: every MCP child process and HTTP connection ends with the service, before the
        // watchdog would have to end them for us.
        mcpRegistry.close()
        stopAudio()
        tts.stopSystem()
        // Upstream's `tts.shutdown()` and the `synchronized(espeakLock) { _espeakEngine?.release()
        // }` block after it are one call now. That block's two constraints travel with the seam,
        // written into `TextToSpeech`'s KDoc rather than left here: construction is once per
        // process because eSpeak keeps its state in process-global natives, and release must not go
        // through the lazy getter — the getter would *construct* an engine at teardown for every
        // user, which is also what made `warmUpEspeakEngine()`'s zero-cost promise work.
        tts.releaseLocal()
        vadRecorder?.stop()
        vadDetector?.close()
        // vadDetector is a file-level static, so it survives this teardown and would be
        // seen non-null by a recreated service's startVadListening() — silently reusing
        // this closed detector (isSpeech() would throw on the closed session on every
        // chunk, get caught, and return 0f forever: hands-free dead without any error
        // surface until the process dies). Null after close so a same-process restart
        // builds a fresh detector and session. (OrtEnvironment.getEnvironment() is a
        // process-wide singleton whose close() is a no-op in ORT 1.11+, so recreating
        // the detector is safe and cheap — only the session is genuinely per-instance.)
        vadDetector = null
    }

    /**
     * The status line, until M4's tray gives it somewhere to go.
     *
     * Upstream puts this string in the ongoing notification's content text — "Ready to help",
     * "Listening…", "Thinking…", "Speaking…" — and every state transition updates it. Every ported
     * call site keeps its call, because the string is what the UI reads and the notification was
     * only where it was displayed; here it goes to the log at debug level, where `--debug` shows it
     * and an ordinary run does not.
     *
     * **This carries no `DEFERRED TO M<n>` marker, and the distinction is deliberate.** The rule's
     * subject is a deleted *call* — a place where upstream does something and the port now does
     * nothing, which would otherwise be invisible. Here nothing is deleted from any caller: every
     * `updateNotification(...)` call is still made, with the same string, at the same moment. What
     * changed is where the function puts its argument, and that is a degradation of an
     * implementation rather than a hole in a call site. The two markers in this file are the two
     * deletions §9 records, and if a third ever appears it should be a third deletion.
     *
     * M4's tray (seam 11) is what gives this string a destination — [statusLine], which `AwtTray`
     * collects and shows as its tooltip and its first menu row — and the value it receives was
     * already the right one: not one ported call site had to change for it to be shown.
     */
    internal fun updateNotification(content: String) {
        // The tray reads this flow; the debug line stays because a run without a tray (a box with
        // no appindicator host, or `--debug` in a terminal) still needs the transitions to be
        // legible somewhere.
        _statusLine.value = content
        Log.d("AssistantService", "status: $content")
    }

    /**
     * The desktop counterpart of `Toast.makeText(...).show()` — PLAN.md §9's substitution table
     * reads "`Toast` to snackbar", and this is the half of it that lives in `:core`.
     *
     * Upstream showed eighteen of these, all in the settings and backup paths: a duplicate URL or
     * persona name that made an add or an edit refuse, an export that failed, an import that
     * succeeded or was refused for a wrong password. They are transient, user-facing, and about a
     * change the user just made, which is exactly what a snackbar is for — and a snackbar is drawn
     * by the UI, so what crosses the module boundary is the string.
     *
     * It is a `StateFlow<String?>` rather than a channel or an event object because that is how
     * everything else in this service reaches the UI, and because the consumer needs to be able to
     * read the current value without having been subscribed at the moment it was set. [consume]
     * clears it, so a message is shown once.
     *
     * `Toast.LENGTH_SHORT` versus `LENGTH_LONG` does **not** cross the boundary: upstream's nine
     * long ones are all errors and its nine short ones are all refusals, but the distinction is a
     * two-second difference in how long an OS toast lingers, and a desktop snackbar's dwell is the
     * UI's business — the user can read it for as long as they like.
     */
    private val _transientMessage = MutableStateFlow<String?>(null)
    val transientMessage = _transientMessage.asStateFlow()

    /** Publishes a transient user-facing message. See [transientMessage]. */
    internal fun notifyUser(message: String) {
        Log.i("AssistantService", "user message: $message")
        _transientMessage.value = message
    }

    /** Marks the current [transientMessage] as shown. Called by the UI. */
    fun consumeTransientMessage() {
        _transientMessage.value = null
    }

    /**
     * Push-to-talk capture, over seam 1.
     *
     * Upstream's version was a `MediaRecorder` writing AAC into an MP4 container and polling
     * `maxAmplitude` for the visualiser. Three things changed and none of them is the shape:
     *
     *  - **`MediaRecorder` → [AudioCapture].** Seam 1 hands over signed 16-bit frames and nothing
     *    else, so the container is a WAV at the same 16 kHz the hands-free path already sends to
     *    `/transcribe`. Introducing a second encoding for the same endpoint would be a second thing
     *    to get wrong for no gain.
     *  - **`maxAmplitude` → the samples themselves.** The peak of the block, which is the same
     *    number `VADAudioRecorder` computes for its own half of the visualiser.
     *  - **The audio-focus request is gone** (§9). Upstream refused to start without it, which is
     *    why this had a guard clause at the top; there is nothing here to refuse.
     *
     * The amplitude is published from the capture loop rather than by a second polling coroutine,
     * because the samples are already in hand — upstream polled because `MediaRecorder` owned them.
     */
    fun startRecording() {
        _voiceDuration.value = 0
        _state.value = AssistantState.LISTENING
        updateNotification("Listening...")

        // The selected INPUT, not the playback target: push-to-talk records, and on this platform
        // the two directions have independent devices.
        val target = inputDeviceForCapture()
        capturing = true
        recordingChunks.clear()
        serviceScope.launch(Dispatchers.IO) {
            // Null means no microphone could be opened — no sound server, no input device, or a
            // helper binary that is not installed. Same shape as the VAD loop's open failure:
            // give up and land the turn rather than retrying into a hot loop.
            val stream = audioCapture.open(RECORDING_SAMPLE_RATE, RECORDING_CHUNK_FRAMES, target)
            if (stream == null) {
                logger.e("AssistantService", "No capture stream could be opened")
                withContext(Dispatchers.Main) {
                    capturing = false
                    // `withContext`'s block is a `CoroutineScope` receiver, so the implicit `this`
                    // is no longer the service — the qualified form is required here, not stylistic.
                    if (assistantState.value == AssistantState.LISTENING) this@AssistantService.landInIdle()
                }
                return@launch
            }
            val buffer = ShortArray(RECORDING_CHUNK_FRAMES)
            try {
                while (capturing && isActive) {
                    val read = stream.read(buffer, RECORDING_CHUNK_FRAMES)
                    if (read != RECORDING_CHUNK_FRAMES) {
                        logger.w("AssistantService", "Unexpected read size: $read (expected $RECORDING_CHUNK_FRAMES)")
                        continue
                    }
                    // Peak of the block, which is what `MediaRecorder.maxAmplitude` returned.
                    var peak = 0
                    for (i in 0 until RECORDING_CHUNK_FRAMES) {
                        val abs = Math.abs(buffer[i].toInt())
                        if (abs > peak) peak = abs
                    }
                    withContext(Dispatchers.Main) {
                        _micAmplitude.value = (peak / 32767f).coerceIn(0f, 1f)
                    }
                    // Guarded by the same flag the loop is: a stop() that has already taken the
                    // snapshot must not have a late chunk appended to it afterwards.
                    if (capturing) recordingChunks.add(buffer.copyOf())
                }
            } catch (e: CancellationException) {
                // Push-to-talk ends by clearing `capturing`, so this loop normally exits through
                // its own condition. A cancellation means the *scope* went away underneath it —
                // teardown, or a superseded turn — which is not a recording error, and reporting
                // it as one put a SEVERE on every shutdown. Rethrown, because the coroutine is
                // cancelled and must stay cancelled; the `finally` below still releases the mic.
                throw e
            } catch (e: Exception) {
                logger.e("AssistantService", "Recording error: ${e.message}")
            } finally {
                stream.close()
            }
        }
    }

    fun stopRecording(currentPersona: Persona) {
        // Fix: the recorder cleanup is shared with stopEverything()'s discard path
        // via stopActiveRecording() — the identical stop/release sequence.
        stopActiveRecording()
        // Upstream had a long note here about *retaining* the audio-focus request through THINKING
        // when playback was going to follow, so that other applications' music did not un-duck for
        // the 2-5 s of transcription and then duck again. All of it went with the focus machinery
        // (§9): there is no ducking to keep continuous, so the question the note answered does not
        // arise. What it was *guarding* is worth stating, because it outlives its mechanism — a
        // turn that is not going to speak must not be left in THINKING. `sendAudioToServer` lands
        // it in IDLE for a persona with no model, and `playResponse`'s NONE branch lands it for
        // `VoiceMode.NONE`; those are the two paths the deleted branch covered.
        //
        // Fix #10: claim and clear the field BEFORE sending. stopRecording() can run
        // twice (double-tap on the stop control, or a state race re-invoking it) —
        // without this, every call after the first re-sent the same previously
        // recorded file as if it were a new user turn. A repeat call now finds a
        // null field and has nothing left to send.
        val fileToSend = outputFile
        outputFile = null
        fileToSend?.let { sendAudioToServer(it, currentPersona) }
    }

    /**
     * Stops an active push-to-talk capture, if there is one, and writes what was captured.
     *
     * Fix: stops and releases an active manual recording (the red STOP button is
     * reachable during LISTENING). The output file is left for the caller:
     * stopRecording() sends it, stopEverything() discards it.
     *
     * Upstream's version stopped and released a `MediaRecorder`, and swallowed a throw from
     * `stop()` because a too-short recording makes it fail. Here the equivalent is to end the
     * capture loop and write the WAV — and the "too short" case is handled the same way upstream
     * effectively handled it, by not treating silence as an error: an empty capture writes a
     * header-only file, which `wavDurationSeconds` reads as zero seconds and the transcription
     * endpoint answers with an empty transcript. That is the same outcome upstream produced, by a
     * route that does not need an exception to get there.
     *
     * The write happens on IO; `outputFile` is set before this returns only in the sense that
     * matters — the caller may read a null it can handle, never a half-written file, because the
     * path is only published once `WavFile.write` has closed it.
     */
    fun stopActiveRecording() {
        Log.d("MicAmplitude", "Reset to 0 (stopActiveRecording)")
        _micAmplitude.value = 0f
        if (!capturing) return
        capturing = false
        val chunks = synchronized(recordingChunks) { ArrayList(recordingChunks) }
        recordingChunks.clear()
        if (chunks.isEmpty()) return
        val file = cacheDir.toPath().resolve("recording_${System.currentTimeMillis()}.wav")
        runCatching { WavFile.write(file, chunks, RECORDING_SAMPLE_RATE) }
            .onSuccess { outputFile = file }
            .onFailure { logger.e("AssistantService", "Could not write the recording: ${it.message}") }
    }

    fun testAudio(text: String, mode: VoiceMode, backendUrl: String, targetLanguage: String, isTranslator: Boolean, engine: String = "kokoro", kokoroVoice: String = "af_heart") {
        when (mode) {
            VoiceMode.NONE -> {
                _state.value = AssistantState.IDLE
                updateNotification("Ready to help")
            }
            VoiceMode.SYSTEM_TTS -> speakTextOnDevice(text)
            VoiceMode.BUNDLED_ESPEAK -> {
                val dummy = Persona("test", Color.Gray, "", "", isTranslator = isTranslator, targetLanguage = targetLanguage)
                speakWithEspeak(text, dummy)
            }
            VoiceMode.GATEWAY -> {
                testGatewayVoice(text, backendUrl, targetLanguage, engine, kokoroVoice)
            }
        }
    }

    fun switchPersona(persona: Persona) {
        // Persona switch must not leave the OUTGOING persona's turn running underneath
        // the incoming persona's screen. Two things went wrong before this:
        //  - an in-flight chunked Gateway TTS sequence kept AUDIO playing (the sequence
        //    only ever halts on a ttsGeneration bump, and nothing bumped it here), and
        //  - its polling coroutine kept republishing _ttsPlaybackFraction every ~100ms
        //    against the NEW persona's message list — the wrong list entirely, so the
        //    UI could pin/highlight a bubble from a response it no longer displays.
        // stopEverything() (not just stopAudio()) matches the existing Stop-button
        // semantics: it stops playback AND bumps the chat generation, so an in-flight
        // chat/stream/synthesis turn can no longer append its reply into the outgoing
        // persona's history after the user moved on (isChatRequestCurrent/
        // isChatContextCurrent discard it at each apply-gate).
        // Deliberately ordered BEFORE the outgoing-history save below: stopEverything()
        // does not touch _messages, so that save still persists exactly the conversation
        // the user was looking at when they switched. (L5: that save is asynchronous now —
        // the IO runs on Dispatchers.IO — so the outgoing snapshot is still taken
        // synchronously HERE, at the same point in the sequence; only the IO moved.)
        // Idle switches (the common case)
        // are cheap — every teardown step self-guards: currentPlayer/currentAudioTrack/
        // recorder/outputFile/audioFocusRequest are all null and _state is already IDLE,
        // so the state+notification reset is skipped entirely (tts.stop() is still called
        // but is a no-op with nothing queued, and nextChatRequestSeq() is a bare ++).
        // The Stage-2 StateFlow writes are equality-conflated, so clearing already-null
        // values emits nothing to collectors. What an idle switch does leave behind is
        // only the two counter bumps (ttsGeneration, chatRequestSeq) — the same bumps the
        // Stop button makes, and harmless with no in-flight work for them to invalidate.
        stopEverything()
        // L5: capture the outgoing conversation and the incoming load in ONE asynchronous
        // operation, off Main:
        //  - the snapshot is taken synchronously here, before `currentPersonaName` moves, so it
        //    is still exactly the conversation the user was looking at;
        //  - outgoingOwner is the persona those visible messages BELONG to. It matches
        //    outgoingName in every settled state; when it does not (a previous swap's load never
        //    published, so what is on screen is somebody else's conversation), the outgoing
        //    write is skipped — that persona's stored history is still the authoritative one
        //    and overwriting it with a foreign list would corrupt it;
        //  - the write is chained BEFORE the incoming read inside the same job, and each job
        //    joins the previous one, so the original save-then-load ordering is preserved;
        //  - the load only publishes when it is still the newest swap (swapSeq), so a fast
        //    A->B->A tap sequence cannot end up showing the older persona's messages.
        val outgoingName = currentPersonaName
        val outgoingOwner = messagesOwnerName ?: outgoingName
        val outgoingHistory = _messages.value
        val outgoingLoaded = outgoingOwner != null && outgoingOwner == outgoingName
        // Non-null write target: the job below must not need a safe call (which would read
        // as "the save is optional") to prove what outgoingLoaded already proved.
        val outgoingSaveTarget = outgoingOwner?.takeIf { outgoingLoaded }
        val swapSeq = ++personaHistoryLoadSeq
        val previousHistoryIo = historyIoJob
        currentPersonaName = persona.name
        historyIoJob = serviceScope.launch {
            previousHistoryIo?.join()
            if (outgoingSaveTarget != null) {
                withContext(Dispatchers.IO) {
                    settingsManager.savePersonaMessages(outgoingSaveTarget, outgoingHistory)
                }
            }
            val restored = withContext(Dispatchers.IO) {
                settingsManager.getPersonaMessages(persona.name)
            }
            val restoredContext = withContext(Dispatchers.IO) {
                settingsManager.getPersonaUsedContext(persona.name)
            }
            if (swapSeq == personaHistoryLoadSeq) {
                _messages.value = restored ?: emptyList()
                _usedContext.value = restoredContext
                messagesOwnerName = persona.name
            }
        }
        // Just activated a persona mid-session. Upstream started building the bundled-eSpeak
        // engine here for a BUNDLED_ESPEAK persona, for the same reason as in start(); the seam
        // owns that now (see TextToSpeech), and there is no second warm-up path to keep in step.
    }

    // The persona the service currently considers active, DERIVED through the same
    // [resolveCurrentPersona] join that `currentPersonaFlow` uses, so the synchronous read and
    // the observable one can never disagree. Kept because service-internal logic needs a pull
    // read with no dispatch delay; observers should collect `currentPersonaFlow`. Null when no
    // persona is selected yet, or the selected name no longer exists in the list.
    val currentPersona: Persona?
        get() = resolveCurrentPersona(currentPersonaName, _personas.value)

    fun clearMessages() { 
        // Clear-chat is the same "move on" gesture as a persona switch: an in-flight
        // Gateway TTS sequence must not keep speaking underneath a conversation the user
        // just emptied, and its poll coroutine must not keep republishing playback state
        // against the now-empty list (stale highlight / wrong reveal), nor may the
        // discarded turn append a reply into the cleared history. stopEverything() gives
        // this the Stop-button semantics: audio halted + generation bumped so every
        // in-flight apply-gate discards. Ordered before the empty-list write below, which
        // is the only thing that touches _messages here.
        stopEverything()
        
        // File cleanup: delete all audio/image files in the transcript before clearing it.
        _messages.value.forEach { msg ->
            msg.audioFilePath?.let { path -> runCatching { Files.deleteIfExists(Path.of(path)) } }
            msg.imagePath?.let { path -> runCatching { Files.deleteIfExists(Path.of(path)) } }
            msg.generatedImagePath?.let { path -> runCatching { Files.deleteIfExists(Path.of(path)) } }
        }

        // L5: the empty-list write is what must be observed synchronously (the tests and the
        // UI both read it right after), but the persisted history is IO — so publish the empty
        // list here and clear the owner (nothing on screen belongs to a persona any more),
        // then write the empty history to disk off Main. saveSettings() below then saves the
        // live name + the empty list it just published, i.e. the same pair as before.
        personaHistoryLoadSeq++
        _messages.value = emptyList()
        _usedContext.value = emptyMap()
        messagesOwnerName = null
        val clearedName = currentPersonaName
        val previousHistoryIo = historyIoJob
        historyIoJob = serviceScope.launch {
            previousHistoryIo?.join()
            withContext(Dispatchers.IO) {
                clearedName?.let {
                    settingsManager.savePersonaMessages(it, emptyList())
                    settingsManager.savePersonaUsedContext(it, emptyMap())
                }
            }
        }
        saveSettings() 
    }
    fun updateMessage(index: Int, newText: String) {
        val current = _messages.value.toMutableList()
        if (index in current.indices) {
            current[index] = current[index].copy(text = newText)
            _messages.value = current
            saveSettings()
        }
    }

    fun deleteMessage(index: Int) {
        val current = _messages.value.toMutableList()
        if (index in current.indices) {
            val removed = current.removeAt(index)
            _messages.value = current
            // File cleanup: drop the message's cached audio/image now that it's
            // gone from the transcript, so they don't leak in filesDir.
            removed.audioFilePath?.let { path ->
                runCatching { Files.deleteIfExists(Path.of(path)) }
            }
            removed.imagePath?.let { path ->
                runCatching { Files.deleteIfExists(Path.of(path)) }
            }
            removed.generatedImagePath?.let { path ->
                runCatching { Files.deleteIfExists(Path.of(path)) }
            }
            saveSettings()
        }
    }


    /**
     * Has the user made this provider their own? — the gate on every *automatic* model fetch.
     *
     * **The rule (PLAN.md §5, AGENTS.md §5):** an automatic fetch requires a provider the user has
     * configured, and an unconfigured template waits for the button. "Configured" is a key, or a
     * base URL that differs from the template the application seeds.
     *
     * This replaced `if (api.apiKey.isBlank() && api.icon != "C" && api.icon != "CL") return`,
     * which was a check on the provider's *kind* rather than on the user's intent — and the
     * difference is a network call. `DEFAULT_CLOUD_APIS` seeds an `"OpenAI-Compatible"` entry with
     * an empty key and `icon == "C"`, so that guard let it through, and from the **second** launch
     * onward the application called `http://0.0.0.0:11434/v1/models`: Ollama's port on whatever
     * host answers there on the installed machine. It is loopback only in the sense that the
     * template says so; `0.0.0.0` is a template's placeholder, not a promise about the network.
     *
     * A provider that is not in [DEFAULT_CLOUD_APIS] at all counts as configured: the only way one
     * gets there is the user adding it.
     */
    internal fun CloudApiSetting.isUserConfigured(): Boolean {
        if (apiKey.isNotBlank()) return true
        val seeded = DEFAULT_CLOUD_APIS.firstOrNull { it.name == name } ?: return true
        return seeded.baseUrl.trim().trimEnd('/') != baseUrl.trim().trimEnd('/')
    }

    fun fetchCloudModels(api: CloudApiSetting) {
        // Automatic + unconfigured = no call. Note this also covers the *seeding* call:
        // `updateCloudApi` runs `DEFAULT_CLOUD_APIS` into the list on first run, and every one of
        // those is unconfigured by construction, so seeding cannot start a fetch.
        if (!api.isUserConfigured()) return
        incrementModelFetchCount()
        val baseUrl = api.baseUrl.trim().removeSuffix("/")
        serviceScope.launch(Dispatchers.IO) {
            // #3 (cloud) fix: do NOT snapshot _serverStatus at coroutine start and write
            // it back wholesale at the end — multiple cloud providers fetch concurrently
            // (one coroutine per provider from loadSettings), so the last provider to
            // finish would clobber every sibling's status entry with its own stale
            // snapshot. Same stale-snapshot bug the B3 fix removed from fetchModels.
            // Track JUST this provider's own outcome, and at write-time update only that
            // one entry in the LIVE map (read-modify-write), leaving concurrent updates
            // from other providers untouched.
            var status: String? = null
            try {
                // Cline Bot has no /models endpoint — use the static model list directly.
                if (api.icon == "CL") {
                    val models = CLINE_BOT_MODELS.map { "[${api.name}] $it" }
                    withContext(Dispatchers.Main) {
                        val current = _fetchedCloudModels.value.toMutableMap()
                        current[api.name] = models
                        _fetchedCloudModels.value = current
                        // Clear any previous error status on success
                        val statusMap = _serverStatus.value.toMutableMap()
                        statusMap.remove(api.name)
                        _serverStatus.value = statusMap
                    }
                    // M1: no explicit decrement here — the finally below is the single
                    // decrement point for every exit of this coroutine (this early
                    // return included). The old explicit decrement on this path
                    // double-decremented (one increment at the top, two decrements):
                    // under concurrent provider fetches the counter could hit zero
                    // while another fetch was still in flight, prematurely clearing
                    // _isLoadingModels — the exact stuck-spinner bug B3/M1 prevent.
                    return@launch
                }
                val models = when (api.icon) {
                    "G" -> { // Google
                        val url = "https://generativelanguage.googleapis.com/v1beta/models?key=${api.apiKey}"
                        standardClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                            if (!response.isSuccessful) {
                                status = "Google API Error: ${response.code}"
                                return@use emptyList<String>()
                            }
                            val json = JSONObject(response.body.string())
                            val array = json.getJSONArray("models")
                            val rawModels = mutableListOf<JSONObject>()
                            for (i in 0 until array.length()) {
                                rawModels.add(array.getJSONObject(i))
                            }

                            rawModels.filter { j ->
                                val methods = j.optJSONArray("supportedGenerationMethods")?.let { arr ->
                                    List(arr.length()) { i -> arr.getString(i) }
                                } ?: emptyList()
                                methods.contains("generateContent") && j.getString("name").contains("gemini", ignoreCase = true)
                            }
                            .sortedByDescending { j ->
                                val name = j.getString("name").substringAfter("models/")
                                val versionMatch = Regex("""\d+\.\d+""").find(name)
                                versionMatch?.value?.toDoubleOrNull() ?: 0.0
                            }
                            .let { selectDiverseModelSubset(it, MAX_CLOUD_MODELS_SHOWN) { j -> j.getString("name").substringAfter("models/") } }
                            .map { "[${api.name}] ${it.getString("name").substringAfter("models/")}" }
                        }
                    }
                    "A" -> { // Anthropic
                        val url = "$baseUrl/v1/models"
                        val request = Request.Builder()
                            .url(url)
                            .header("x-api-key", api.apiKey)
                            .header("anthropic-version", "2023-06-01")
                            .build()
                        standardClient.newCall(request).execute().use { response ->
                            if (!response.isSuccessful) {
                                status = "Anthropic Error: ${response.code}"
                                return@use emptyList<String>()
                            }
                            val json = JSONObject(response.body.string())
                            val array = json.getJSONArray("data")
                            val rawModels = mutableListOf<JSONObject>()
                            for (i in 0 until array.length()) {
                                rawModels.add(array.getJSONObject(i))
                            }

                            rawModels.sortedByDescending { it.optString("created_at", "") }
                                .let { selectDiverseModelSubset(it, MAX_CLOUD_MODELS_SHOWN) { m -> m.optString("id") } }
                                .map { "[${api.name}] ${it.getString("id")}" }
                        }
                    }
                    else -> { // OpenAI, DeepSeek, Custom
                        val url = if (baseUrl.endsWith("/models")) baseUrl else "$baseUrl/models"
                        standardClient.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${api.apiKey}").build()).execute().use { response ->
                            if (!response.isSuccessful) {
                                status = when(response.code) {
                                    401 -> "Invalid API Key"
                                    429 -> "Rate limit exceeded"
                                    else -> "Fetch failed: ${response.code}"
                                }
                                return@use emptyList<String>()
                            }
                            val json = JSONObject(response.body.string())
                            val array = json.getJSONArray("data")
                            val rawModels = mutableListOf<JSONObject>()
                            for (i in 0 until array.length()) {
                                rawModels.add(array.getJSONObject(i))
                            }

                            val filtered = if (api.icon == "C" || api.icon == "D") {
                                rawModels.map { "[${api.name}] ${it.getString("id")}" }
                            } else {
                                // OpenAI specific filtering
                                rawModels.filter { j ->
                                    val id = j.getString("id").lowercase()
                                    val isChat = id.startsWith("gpt-") || id.startsWith("o1") || id.startsWith("o3") || id.startsWith("o4")
                                    val isNonChat = id.contains("whisper") || id.contains("tts") || id.contains("embedding") || id.contains("dall-e") || id.contains("moderation")
                                    isChat && !isNonChat
                                }
                                .sortedByDescending { it.optLong("created", 0) }
                                .let { selectDiverseModelSubset(it, MAX_CLOUD_MODELS_SHOWN) { m -> m.optString("id") } }
                                .map { "[${api.name}] ${it.getString("id")}" }
                            }
                            filtered
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    val current = _fetchedCloudModels.value.toMutableMap()
                    current[api.name] = models
                    _fetchedCloudModels.value = current
                    // #3: apply ONLY this provider's entry into the LIVE status map —
                    // success clears it (as the old start-of-fetch snapshot.remove did),
                    // an error records it. Never a wholesale write: a sibling provider
                    // finishing concurrently keeps its own entry untouched.
                    val statusMap = _serverStatus.value.toMutableMap()
                    val ownStatus = status
                    if (ownStatus != null) statusMap[api.name] = ownStatus else statusMap.remove(api.name)
                    _serverStatus.value = statusMap
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // #3: read-modify-write the LIVE map here too — only our own entry.
                withContext(Dispatchers.Main) {
                    val statusMap = _serverStatus.value.toMutableMap()
                    statusMap[api.name] = e.message ?: "Cloud fetch failed"
                    _serverStatus.value = statusMap
                }
            } finally {
                // M1: the counter is Main-confined (see the block comment above) — this
                // finally runs on Dispatchers.IO, so hop back to Main before
                // decrementing. Matches how fetchModels decrements.
                withContext(Dispatchers.Main) { decrementModelFetchCount() }
            }
        }
    }


    companion object {
        // `PROXIMITY_DEBOUNCE_MS` and `PROXIMITY_ARM_DELAY_MS` went with the barge-in subsystem,
        // and `CHANNEL_ID` / `NOTIFICATION_ID` with the ongoing notification; the last surviving
        // piece of the update check, `UPDATE_CHECK_INTERVAL_MS`, was a file-level constant and is
        // gone from there too.

        private const val SAVE_DEBOUNCE_MS = 400L

        /**
         * Push-to-talk capture format: 16 kHz mono, in ~32 ms blocks.
         *
         * The same numbers `VADAudioRecorder` uses, and for the same reasons — `wavDurationSeconds`
         * and the transcription endpoint both assume 16 kHz, and a block size that is not a whole
         * number of VAD windows would make the two capture paths encode the same audio differently
         * for no benefit. Upstream's `MediaRecorder` chose them itself, which is the one thing about
         * the change worth noting: these are now ours to state rather than the framework's to
         * decide.
         */
        private const val RECORDING_SAMPLE_RATE = 16000
        private const val RECORDING_CHUNK_FRAMES = 512
    }

    fun startVadListening() {
        if (_serverBases.value.isEmpty()) {
            updateNotification("No server configured")
            return
        }

        if (vadDetector == null) {
            // No `Context` argument: the model is a classpath resource now, which is the only
            // thing that parameter was for (seam 4 — same `ai.onnxruntime` classes, different
            // artifact). See VADDetector's own KDoc.
            vadDetector = VADDetector()
        }

        if (vadRecorder == null) {
            vadRecorder = VADAudioRecorder(
                capture = audioCapture,
                detector = vadDetector!!,
                cacheDir = cacheDir.toPath(),
                // The user's microphone, resolved per start: switching hands-free off rebuilds
                // the recorder, so a choice changed in the meantime lands on the next session.
                inputDevice = inputDeviceForCapture(),
                // No input device is named, which is upstream's behaviour: it used the default
                // input too. Choosing one is M2's "source/sink selection", and the seam takes a
                // target when that arrives.
                scope = serviceScope,
                onSpeechStart = {
                    _state.value = AssistantState.LISTENING
                    updateNotification("Listening (VAD)...")
                },
                onSpeechEnd = { file ->
                    // Resolve the persona fresh at speech-end time: a hands-free session
                    // outlives persona switches, and the old start-of-session capture ran
                    // every utterance with (and then had it silently discarded by
                    // isChatContextCurrent against) whatever persona was first in the list.
                    // Shares the one join with currentPersona/currentPersonaFlow; the extra
                    // fallback is this path's own requirement — it must send SOMETHING.
                    val resolvedPersona = resolveCurrentPersona(currentPersonaName, personas.value)
                        ?: personas.value.firstOrNull() ?: DEFAULT_PERSONAS[0]
                    sendAudioToServer(file, resolvedPersona)
                },
                onAmplitudeUpdate = { amp ->
                    if (amp > 0.001f) Log.d("MicAmplitude", "VAD: $amp")
                    if (_state.value == AssistantState.LISTENING) {
                        _micAmplitude.value = amp
                    } else {
                        _micAmplitude.value = 0f
                    }
                },
                // The loop reports (on Main) when the capture stream ends or cannot be opened.
                // Without this the service kept `handsFreeMode` on over a recorder that had
                // already stopped itself: the tray said "listening", the IDLE watcher's resume()
                // was a no-op on a released stream, and nothing recovered or said why.
                onDied = { reason -> onVadDied(reason) }
            )
        }
        vadRecorder?.muted = _micMuted.value
        vadRecorder?.start()
        _handsFreeMode.value = true
    }

    /**
     * The hands-free recorder lost its microphone: `pw-record` exited, the device was unplugged,
     * the sound server restarted, or the loop failed before it could open a stream.
     *
     * **This is a state transition, not a retry.** The recorder is released through
     * [stopVadListening], which is the same path the user's toggle takes: hands-free switches off,
     * the tray stops claiming to listen, and IDLE is restored when no turn owns the state. The
     * user is told through the notification seam because a window in the tray may not be on
     * screen — the failure the review found was that the assistant simply went deaf until someone
     * noticed and toggled it.
     *
     * **No automatic reopen.** The upstream rule for a microphone that cannot be opened is "log
     * once and stop rather than retrying into a hot loop" (`AudioCapture.open`), and a device that
     * reappears may come back as a different node, so reopening needs a device re-resolution this
     * path does not have. Starting listening again is one press, and it is also what makes the
     * device choice apply. Recorded in docs/DECISIONS.md.
     *
     * Main-confined: the recorder calls this through `withContext(Dispatchers.Main)`, like
     * `onSpeechStart` and `onSpeechEnd`.
     */
    private fun onVadDied(reason: String) {
        // A late report from a recorder the user has already switched off. `stop()` cancels the
        // loop and the recorder checks `isActive` before reporting, so this is belt and braces —
        // but the cost of a stale report here is turning OFF a session the user just turned on.
        if (!_handsFreeMode.value) return
        Log.w("AssistantService", "Hands-free stopped: $reason")
        stopVadListening()
        runCatching {
            appEnv.notifier.post(
                MICROPHONE_LOST_NOTIFICATION_ID,
                "Celeste",
                "Hands-free listening stopped — $reason",
            )
        }.onFailure {
            logger.d("AssistantService", "could not post the microphone notification: ${it.message}")
        }
    }

    fun stopVadListening() {
        Log.d("MicAmplitude", "Reset to 0 (stopVadListening)")
        vadRecorder?.stop()
        vadRecorder = null
        _handsFreeMode.value = false
        _micAmplitude.value = 0f
        // M2 (ownership): this used to be an unconditional `_state.value = IDLE`.
        // Toggling hands-free off while a VAD-initiated turn was in flight therefore
        // force-reset THINKING even though that turn was still running, and its own
        // finally guard (`if (_state.value == THINKING && isChatRequestCurrent(gen))`)
        // then failed — skipping the abandonment of the audio focus the turn had
        // retained through THINKING (stopRecording keeps it; only an in-flight turn's
        // terminal path releases it). Other apps stayed ducked indefinitely, with the
        // UI already back on IDLE so nothing could ever release it.
        //
        // Deliberate behaviour: stopping hands-free does NOT discard a turn the user
        // already spoke. The turn's own gates publish its reply and release its focus;
        // the toggle only stops listening. (Bumping the generation would be the
        // rejected alternative: it supersedes the turn, so the apply-gates silently
        // throw the user's question away and the focus would have to be abandoned here
        // instead — an accidental answer to "which turn owns the focus", not a
        // deliberate one.)
        //
        // So the reset is gated on OWNERSHIP of the state the in-flight turn itself set:
        //  - THINKING is set exclusively by a chat turn that also recorded itself as the
        //    state's owner (`recordThinkingOwner(generation)`, called at all four THINKING
        //    entries: the voice/text/cloud flows in AssistantServiceChat.kt and Test Voice
        //    in AssistantServiceGateway.kt) and that retained the audio focus through it.
        //    The guard consults that OWNER's generation:
        //      * owner recorded and still current -> a live turn owns THINKING (and the
        //        focus it retained), so the toggle leaves both untouched;
        //      * owner recorded but since superseded/Stopped -> that turn's own finally
        //        deliberately skipped its reset, so the dead THINKING is normalized to IDLE;
        //      * no owner recorded -> this THINKING is not a chat turn's (the Gateway
        //        synthesis feedback path in AssistantServiceAudio.kt), so it is normalized
        //        to IDLE exactly as the unconditional write always did.
        //    Consulting the RECORDED owner (not a fresh snapshot of the sequence) is what
        //    makes this a genuine in-flight test: `currentChatRequestSeq()` is current by
        //    definition, so comparing against it would merely restate
        //    `state == THINKING`. (The sequence cannot advance inside this Main-confined
        //    method, so there is no interleaving to guard against here — only ownership.)
        //  - SPEAKING is playback: forcing the UI to IDLE mid-playback desynced it from the
        //    audio still coming out of the speaker (only playback's own teardown stops it
        //    and writes IDLE), so the toggle leaves it be as well.
        // Every other state (IDLE, and LISTENING — the armed-but-no-turn case) still
        // lands on IDLE with a fresh notification, exactly as the unconditional write
        // always did.
        val stateBeforeToggle = _state.value
        val thinkingOwner = thinkingOwnerGeneration
        val inFlightTurnOwnsState = stateBeforeToggle == AssistantState.THINKING &&
            thinkingOwner != null && isChatRequestCurrent(thinkingOwner)
        if (inFlightTurnOwnsState || stateBeforeToggle == AssistantState.SPEAKING) {
            android.util.Log.d(
                "AssistantService",
                "Hands-free stopped while a turn owns $stateBeforeToggle (owner generation $thinkingOwner) — " +
                    "leaving its state/focus lifecycle to the turn"
            )
        } else {
            if (stateBeforeToggle == AssistantState.THINKING) {
                // Normalizing a THINKING no live turn owns — drop the dead owner so
                // nothing can mistake it for a live turn later.
                thinkingOwnerGeneration = null
            }
            _state.value = AssistantState.IDLE
            updateNotification("Ready to help")
        }
    }
}

/**
 * The OkHttp client every ported call site uses — gateway, cloud, RAG, image generation — with
 * seam 14's TOFU pinning: a certificate is accepted when its SHA-256 fingerprint matches what the
 * user approved for that host, and is otherwise offered for approval and refused.
 *
 * Top-level and `internal` rather than a private member, because that is what makes it testable:
 * `PinnedClientTlsTest` stands up a loopback TLS server with a generated certificate and drives
 * real requests through this builder, which is the only way to exercise a trust decision. The two
 * service members it used to reach for directly are parameters now — the certificate map it reads
 * and the approval request it raises — so the builder holds no state of its own.
 *
 * ## The hostname verifier is OkHttp's default, and that is a fix (2026-10-16)
 *
 * Upstream's S1 fix installed `hostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier())`.
 * **That call names two different objects on the two platforms.** On Android it returns a
 * self-contained verifier — `OkHostnameVerifier`, strict, RFC 2818/6125 SANs including IP-address
 * hosts — which is what S1 wanted. On the JVM it returns
 * `javax.net.ssl.HttpsURLConnection$DefaultHostnameVerifier`, which is **not self-contained**: it
 * expects to be called from inside the JDK's own HTTPS connection machinery and returns *false*
 * when anyone else calls it.
 *
 * Measured, against the real gateway: `verify("192.0.2.73", session)` returned false for a
 * certificate whose SANs contain `IP Address:192.0.2.73`, and returned false for
 * `api.deepseek.com` against a `*.deepseek.com` SAN — a textbook match. Every HTTPS call through
 * this client therefore died in hostname verification while plain HTTP kept working, which is why
 * nothing noticed: every Ollama entry is HTTP, and the failure reads as a server problem.
 *
 * Leaving the verifier unset restores `OkHostnameVerifier` — the same verifier Android's call
 * returned — so the ported behaviour is what S1 meant and no strictness was given up. The shape is
 * not §5's usual one: nothing lost a property, the replacement kept the *name* and changed the
 * *object*.
 */
internal fun buildPinnedClient(
    trustedCerts: () -> Map<String, String>,
    onUntrusted: (CertApprovalRequest) -> Unit,
): OkHttpClient {
    val pinnedTrustManager = PinnedTrustManager(trustedCerts, onUntrusted)

    val sslContext = SSLContext.getInstance("TLS")
    sslContext.init(null, arrayOf(pinnedTrustManager), SecureRandom())

    return OkHttpClient.Builder()
        .sslSocketFactory(sslContext.socketFactory, pinnedTrustManager)
        // No `hostnameVerifier(...)` line: see the note above. OkHttp's default is the strict,
        // self-contained verifier this client must have.
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
}
