package com.nikosm.voiceassistant

import androidx.compose.ui.graphics.Color
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The bearer-token half of "authenticated Ollama servers": an entry with
 * `authType = API_KEY` must carry `Authorization: Bearer <key>` on EVERY request the app
 * sends to that server, not only on the streaming chat turn.
 *
 * The bug these pin: chat, spontaneous turns, scheduled skills, health checks and suggested
 * replies already sent the bearer token, while the model list, the per-server catalog
 * (`/api/tags` + `/api/show`) and vision/OCR sent none — or Basic auth only. Against
 * [BearerOllamaStub], which 401s anything without the exact header, those paths looked like
 * an unreachable or broken server even though the same entry chatted fine.
 *
 * The negative cases are as important as the positive ones: a blank key, or a stored key on
 * an entry whose auth type is NONE, must not put an Authorization header on the wire.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OllamaBearerAuthTest {

    private val env = FakeAppEnv(notifier = RecordingNotifier())
    private val store = InMemoryStore()
    private val settings = SettingsManager(env, store, NoImageCodec)
    private val mainDispatcher = StandardTestDispatcher()
    private val services = mutableListOf<AssistantService>()

    private lateinit var service: AssistantService

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        Files.createDirectories(env.cacheDir)
        service = AssistantService(
            appEnv = env,
            audioPlayback = SilentAudioPlayback,
            audioDevices = NoAudioDevices,
            tts = NoTextToSpeech,
            audioCapture = NoAudioCapture,
            fileDialogs = NoFileDialogs,
            settingsManager = settings,
        ).also { services += it }
    }

    @After
    fun tearDown() {
        services.forEach { runCatching { it.shutdown() } }
        drainServiceScopes(services, mainDispatcher.scheduler)
        services.clear()
        Dispatchers.resetMain()
    }

    private fun bearerEntry(stub: BearerOllamaStub) = ServerConfig(
        name = PROBE_NAME,
        url = stub.url,
        authType = AuthType.API_KEY,
        apiKey = BEARER_PROBE_TOKEN,
    )

    /**
     * Pump Main while a service coroutine does real loopback I/O. No fixed sleeps: the
     * predicate is the condition, the wait is a bound.
     */
    private fun pumpUntil(timeoutMs: Long = 20_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            mainDispatcher.scheduler.runCurrent()
            if (predicate()) return true
            Thread.sleep(25)
        }
        mainDispatcher.scheduler.runCurrent()
        return predicate()
    }

    @Test
    fun `fetchModels sends the configured bearer token`() {
        BearerOllamaStub().use { stub ->
            val entry = bearerEntry(stub)
            service._ollamaBaseUrls.value = listOf(entry)

            service.fetchModels(entry)

            assertTrue(
                "the model list never arrived: requests=${stub.requests.map { it.path }} " +
                    "status=${service.serverStatus.value[stub.url]}",
                // `_fetchedLocalModels` is keyed by the entry's NAME, not its URL.
                pumpUntil { service.fetchedLocalModels.value[PROBE_NAME] != null }
            )
            assertEquals(
                listOf("[$PROBE_NAME] $BEARER_PROBE_MODEL"),
                service.fetchedLocalModels.value[PROBE_NAME]
            )
            val tags = stub.requests.first { it.path.endsWith("/api/tags") }
            assertEquals(stub.expectedHeader, tags.headers["authorization"])
        }
    }

    @Test
    fun `the model catalog sends the bearer token to tags and show`() {
        BearerOllamaStub().use { stub ->
            val entry = bearerEntry(stub)

            service.fetchModelCatalog(entry)

            // Loaded is published with every model PENDING before /api/show answers; wait
            // for the enrichment to settle so the assertion below covers the show requests.
            val state = run {
                pumpUntil {
                    (service.modelCatalogFor(stub.url) as? ModelCatalogState.Loaded)?.pending?.isEmpty() == true
                }
                service.modelCatalogFor(stub.url)
            }
            val loaded = state as? ModelCatalogState.Loaded
                ?: throw AssertionError("catalog did not load: $state")
            assertEquals(listOf(BEARER_PROBE_MODEL), loaded.entries.map { it.name })

            val tags = stub.requests.filter { it.path.endsWith("/api/tags") }
            val shows = stub.requests.filter { it.path.endsWith("/api/show") }
            assertTrue("no /api/tags request reached the stub", tags.isNotEmpty())
            assertTrue("no /api/show request reached the stub", shows.isNotEmpty())
            assertTrue(
                "every catalog request must carry the bearer token",
                tags.all { it.headers["authorization"] == stub.expectedHeader } &&
                    shows.all { it.headers["authorization"] == stub.expectedHeader }
            )
        }
    }

    @Test
    fun `vision and OCR send the bearer token`() {
        BearerOllamaStub().use { stub ->
            service._ollamaBaseUrls.value = listOf(bearerEntry(stub))
            val persona = Persona(
                name = "BearerVisionProbe",
                themeColor = Color(0xFF4ADE80),
                model = "[$PROBE_NAME] $BEARER_PROBE_MODEL",
                systemPrompt = "probe persona",
                isCloud = false,
            )

            val text = runBlocking { service.ocrPng(byteArrayOf(1, 2, 3), persona) }

            assertEquals(BEARER_PROBE_CHAT_CONTENT, text)
            val chat = stub.requests.first { it.path.endsWith("/api/chat") }
            assertEquals(stub.expectedHeader, chat.headers["authorization"])
        }
    }

    @Test
    fun `an API-key entry with no key sends no Authorization header`() {
        BearerOllamaStub().use { stub ->
            val entry = ServerConfig(
                name = PROBE_NAME,
                url = stub.url,
                authType = AuthType.API_KEY,
                apiKey = null,
            )
            service._ollamaBaseUrls.value = listOf(entry)

            service.fetchModels(entry)

            assertTrue(
                "the fetch never settled",
                pumpUntil { service.serverStatus.value[stub.url] != null }
            )
            assertEquals("Unauthorized", service.serverStatus.value[stub.url])
            assertTrue(stub.requests.isNotEmpty())
            assertTrue(
                "an empty key must not become an empty Bearer header",
                stub.requests.all { it.headers["authorization"] == null }
            )
        }
    }

    @Test
    fun `a stored key on a NONE entry is never sent`() {
        BearerOllamaStub().use { stub ->
            val entry = ServerConfig(
                name = PROBE_NAME,
                url = stub.url,
                authType = AuthType.NONE,
                apiKey = BEARER_PROBE_TOKEN,
            )
            service._ollamaBaseUrls.value = listOf(entry)

            service.fetchModels(entry)

            assertTrue(
                "the fetch never settled",
                pumpUntil { service.serverStatus.value[stub.url] != null }
            )
            assertEquals("Unauthorized", service.serverStatus.value[stub.url])
            assertTrue(
                "auth type NONE must win over a stale stored key",
                stub.requests.all { it.headers["authorization"] == null }
            )
        }
    }

    @Test
    fun `a direct chat vision target carries the entry's config`() {
        // A trailing slash on the configured entry must not make the lookup miss: the
        // credential follows the URL, not the exact spelling.
        BearerOllamaStub().use { stub ->
            val entry = ServerConfig(
                name = PROBE_NAME,
                url = stub.url + "/",
                authType = AuthType.API_KEY,
                apiKey = BEARER_PROBE_TOKEN,
            )
            val persona = Persona(
                name = "BearerVisionUrlProbe",
                themeColor = Color(0xFF4ADE80),
                model = BEARER_PROBE_MODEL,
                systemPrompt = "probe persona",
                isCloud = false,
                backendUrl = stub.url,
            )

            val target = resolveVisionTarget(persona, listOf(entry))

            assertEquals(stub.url, target?.baseUrl)
            assertEquals(entry, target?.config)
        }
    }

    private companion object {
        const val PROBE_NAME = "BearerProbe"
    }
}
