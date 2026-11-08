package com.nikosm.voiceassistant

import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The room context slice (2026-11-08): a room turn uses the SAME injection point single chat and
 * voice use, so a speaker brings its lorebooks and gets skill/lorebook placeholders resolved —
 * while the persona's private memory stays out, as M10 recorded.
 *
 * The assertions read the captured request body, because that is where injection is supposed to
 * be visible. Each test drives the production entry points (`startRoomRound` on a room opened
 * through `switchRoom`); only the provider is a loopback stub.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RoomContextInjectionTest {

    private val mainDispatcher = StandardTestDispatcher()
    private val env = FakeAppEnv(notifier = RecordingNotifier())
    private val store = InMemoryStore()
    private val settings = SettingsManager(env, store, NoImageCodec)
    private val services = mutableListOf<AssistantService>()

    private lateinit var service: AssistantService

    /** One instance, so `addRoom`, `switchRoom` and `startRoomRound` see the same object. */
    private val room = probeRoom()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        services.forEach { runCatching { it.shutdown() } }
        drainServiceScopes(services, mainDispatcher.scheduler)
        services.clear()
        Dispatchers.resetMain()
    }

    // ---- lorebooks ---------------------------------------------------------------------------

    @Test
    fun `a room turn injects the speaker's lorebook after the room preamble`() = runTest {
        RoomTurnServer().use { server ->
            enterRoom(server)
            installBook(
                Lorebook(
                    id = "room-always-book",
                    name = "Room Always Book",
                    entries = listOf(
                        LorebookEntry(
                            id = "room-always-entry",
                            name = "Always",
                            content = ALWAYS_MARKER,
                            activation = LorebookActivation.ALWAYS,
                        )
                    )
                )
            )

            assertTrue("the probe round never started", startRound("hello there"))
            awaitRoundSettled()
            server.awaitRequests(1)

            val systemPrompt = systemPromptAt(server, 0)
            assertTrue(
                "the ALWAYS lorebook entry was missing from the room request:\n$systemPrompt",
                systemPrompt.contains(ALWAYS_MARKER),
            )
            assertTrue(
                "the block must be labelled as context, not instructions:\n$systemPrompt",
                systemPrompt.contains("## Lorebook (user-authored context)"),
            )
            assertTrue(
                "the room preamble must survive:\n$systemPrompt",
                systemPrompt.contains("GROUP conversation"),
            )
            assertTrue(
                "the room preamble must precede injected context:\n$systemPrompt",
                systemPrompt.indexOf("GROUP conversation") < systemPrompt.indexOf(ALWAYS_MARKER),
            )
            assertTrue(
                "the speaker's own prompt must survive:\n$systemPrompt",
                systemPrompt.contains(systemPromptTag(PERSONA)),
            )
            assertFalse(
                "the lorebook content leaked into the room transcript",
                service.roomMessages.value.any { it.text.contains(ALWAYS_MARKER) },
            )
        }
    }

    @Test
    fun `a keyword lorebook fires from the user's room message`() = runTest {
        RoomTurnServer().use { server ->
            enterRoom(server)
            installBook(keywordBook())

            assertTrue("the probe round never started", startRound("Vee appears"))
            awaitRoundSettled()
            server.awaitRequests(1)

            assertTrue(
                "the keyword entry did not fire from the user's room message:\n" +
                    systemPromptAt(server, 0),
                systemPromptAt(server, 0).contains(KEYWORD_MARKER),
            )
        }
    }

    @Test
    fun `a non-matching keyword injects nothing in a room`() = runTest {
        RoomTurnServer().use { server ->
            enterRoom(server)
            installBook(keywordBook())

            assertTrue("the probe round never started", startRound("unrelated chatter"))
            awaitRoundSettled()
            server.awaitRequests(1)

            assertFalse(
                "a non-matching room turn must not inject the lorebook:\n" +
                    systemPromptAt(server, 0),
                systemPromptAt(server, 0).contains(KEYWORD_MARKER),
            )
        }
    }

    // ---- memory ------------------------------------------------------------------------------

    @Test
    fun `room turns never carry the persona's private memory`() = runTest {
        RoomTurnServer().use { server ->
            enterRoom(server)
            settings.setPersonaMemoryEnabled(PERSONA, true)
            settings.savePersonaMemory(PERSONA, listOf(MEMORY_MARKER))

            assertTrue("the probe round never started", startRound("hello there"))
            awaitRoundSettled()
            server.awaitRequests(1)

            val systemPrompt = systemPromptAt(server, 0)
            assertFalse(
                "M10's exclusion was broken: a room turn carried a private memory note:\n" +
                    systemPrompt,
                systemPrompt.contains(MEMORY_MARKER),
            )
            assertFalse(
                "the memory block heading reached a room turn:\n$systemPrompt",
                systemPrompt.contains("What you remember about this user"),
            )
        }
    }

    // ---- placeholders ------------------------------------------------------------------------

    @Test
    fun `placeholder text in an injected room block resolves per persona`() = runTest {
        RoomTurnServer().use { server ->
            enterRoom(server)
            settings.saveUserNickname("Nick")
            installBook(
                Lorebook(
                    id = "room-placeholder-book",
                    name = "Room Placeholder Book",
                    entries = listOf(
                        LorebookEntry(
                            id = "room-placeholder-entry",
                            name = "Names",
                            content = "PLACEHOLDER-{{char}}-{{user}}-{{cur_date}}",
                            activation = LorebookActivation.ALWAYS,
                        )
                    )
                )
            )

            assertTrue("the probe round never started", startRound("hello there"))
            awaitRoundSettled()
            server.awaitRequests(1)

            val systemPrompt = systemPromptAt(server, 0)
            assertTrue(
                "{{char}} must resolve to the speaking persona:\n$systemPrompt",
                systemPrompt.contains("PLACEHOLDER-$PERSONA-Nick-"),
            )
            assertFalse(
                "an injected room block kept an unresolved placeholder:\n$systemPrompt",
                systemPrompt.contains("{{char}}") || systemPrompt.contains("{{user}}"),
            )
        }
    }

    // ---- harness -----------------------------------------------------------------------------

    /**
     * Open the probe room through the production `switchRoom`, with the stub as the persona's
     * Ollama server. A fresh service owns a fresh store, so each test starts clean.
     */
    private fun TestScope.enterRoom(server: RoomTurnServer) {
        service = AssistantService(
            appEnv = env,
            audioPlayback = SilentAudioPlayback,
            audioDevices = NoAudioDevices,
            tts = NoTextToSpeech,
            audioCapture = NoAudioCapture,
            fileDialogs = NoFileDialogs,
            settingsManager = settings,
        ).also { services += it }

        mainSync {
            service._ollamaBaseUrls.value = listOf(ServerConfig(PROBE_SERVER_NAME, server.url))
            service.addPersona(probePersona())
            service.addRoom(room)
            service.switchRoom(room)
        }
        awaitService(30_000, "the probe room's transcript was never loaded") {
            service.activeRoomId.value == room.id && service.roomMessagesOwnerId == room.id
        }
        assertTrue(
            "the probe room must start from an empty transcript",
            service.roomMessages.value.isEmpty(),
        )
    }

    private fun installBook(book: Lorebook) {
        service.addLorebook(book)
        settings.savePersonaLorebooks(PERSONA, listOf(book.id))
    }

    private fun TestScope.startRound(text: String): Boolean {
        var started = false
        mainSync { started = service.startRoomRound(room, text) }
        return started
    }

    private fun TestScope.awaitRoundSettled(timeoutMs: Long = 60_000) {
        awaitService(timeoutMs, "the room round never settled (round=${service.roomRound.value})") {
            service.roomRound.value == null
        }
    }

    private fun systemPromptAt(server: RoomTurnServer, index: Int): String =
        server.requests[index].body

    private fun TestScope.awaitService(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            runCurrent()
            if (condition()) return
            Thread.sleep(20)
        }
        runCurrent()
        assertTrue("timed out after ${timeoutMs}ms waiting until $what", condition())
    }

    /** Run a production entry point the way the UI's main-thread call does, then pump Main. */
    private fun TestScope.mainSync(block: () -> Unit) {
        block()
        runCurrent()
    }

    private companion object {
        /** The `[Name]` tag the probe persona's model resolves against. */
        const val PROBE_SERVER_NAME = "RoomContextProbeServer"

        /** Not an `isKnownThinkingModel` match, so `think` is never requested. */
        const val PROBE_MODEL = "room-context-probe-model"

        const val PERSONA = "RoomContextProbePersona"
        const val PROBE_ROOM_ID = "room-context-probe-room"

        const val ALWAYS_MARKER = "ROOM-LORE-ALWAYS-MARKER"
        const val KEYWORD_MARKER = "ROOM-LORE-KEYWORD-MARKER"
        const val MEMORY_MARKER = "ROOM-MEMORY-PRIVATE-MARKER"

        fun probeRoom(): Room = Room(
            id = PROBE_ROOM_ID,
            name = "Room Context Probe",
            memberNames = listOf(PERSONA),
            autoReplyCap = 0,
        )

        fun probePersona(): Persona = Persona(
            name = PERSONA,
            themeColor = Color(0xFF4ADE80),
            model = "[$PROBE_SERVER_NAME] $PROBE_MODEL",
            systemPrompt = systemPromptTag(PERSONA),
            isCloud = false,
            backendUrl = "",
            allowGatewayFailover = false,
            voiceMode = VoiceMode.NONE,
            maxTokens = 256,
            numCtx = 8192,
            enableThinking = false,
            webSearchEnabled = false,
            ragEnabled = false,
        )

        fun keywordBook(): Lorebook = Lorebook(
            id = "room-keyword-book",
            name = "Room Keyword Book",
            entries = listOf(
                LorebookEntry(
                    id = "room-keyword-entry",
                    name = "Vee",
                    content = KEYWORD_MARKER,
                    activation = LorebookActivation.KEYWORDS,
                    keywords = listOf("Vee"),
                )
            ),
        )

        fun systemPromptTag(name: String) = "ROOM-PROBE-$name"
    }
}
