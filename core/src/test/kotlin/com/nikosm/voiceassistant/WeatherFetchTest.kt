package com.nikosm.voiceassistant

import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * The Live HUD's weather client (2026-11-08), through a fake MCP transport: the configured server
 * is the only one opened, its Athens-specific tools are used when no city is set, the generic
 * tools and the city when one is, and "off" never opens a connection at all.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WeatherFetchTest {

    private val mainDispatcher = StandardTestDispatcher()
    private val env = FakeAppEnv(notifier = RecordingNotifier())
    private val store = InMemoryStore()
    private val settings = SettingsManager(env, store, NoImageCodec)
    private val services = mutableListOf<AssistantService>()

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

    private fun serviceWith(factory: McpTransportFactory): AssistantService =
        AssistantService(
            appEnv = env,
            audioPlayback = SilentAudioPlayback,
            audioDevices = NoAudioDevices,
            tts = NoTextToSpeech,
            audioCapture = NoAudioCapture,
            fileDialogs = NoFileDialogs,
            settingsManager = settings,
            mcpTransportFactory = factory,
        ).also { services += it }

    private fun weatherServer() = McpServerConfig(
        id = "weather",
        name = "Weather",
        transport = McpTransportKind.HTTP,
        url = "http://weather.invalid/mcp",
    )

    private fun configure(service: AssistantService, enabled: Boolean = true, city: String = "") {
        service.saveMcpServersSetting(listOf(weatherServer()))
        settings.saveWeatherInHudEnabled(enabled)
        settings.saveWeatherServerId("weather")
        settings.saveWeatherCity(city)
    }

    @Test
    fun `athens tools are used when no city is set`() = runTest {
        val transport = FakeWeatherTransport { request ->
            val id = request.getLong("id")
            when (request.getString("method")) {
                "initialize" -> result(id, initResult())
                "tools/list" -> result(id, toolsResult("get_athens_weather", "get_athens_forecast"))
                "tools/call" -> {
                    when (val name = request.getJSONObject("params").getString("name")) {
                        "get_athens_weather" -> result(id, textResult("Athens, Greece: 10.2°C, Clear sky"))
                        "get_athens_forecast" -> {
                            assertEquals(
                                "the forecast asks for three days so today can be skipped",
                                3,
                                request.getJSONObject("params").getJSONObject("arguments").getInt("days"),
                            )
                            result(id, textResult("Athens, Greece — 2-day forecast:\n2026-11-08: 7.6–14.4°C, Mainly clear"))
                        }
                        else -> error(id, "unexpected tool $name")
                    }
                }
                else -> error(id, "unexpected method")
            }
        }
        val service = serviceWith(FakeFactory { transport })
        configure(service)

        val snapshot = service.fetchWeatherSnapshot()!!

        assertEquals("Athens, Greece: 10.2°C, Clear sky", snapshot.current)
        assertEquals(
            listOf("Athens, Greece — 2-day forecast:", "2026-11-08: 7.6–14.4°C, Mainly clear"),
            snapshot.forecast,
        )
        assertEquals(
            listOf("Athens, Greece: 10.2°C, Clear sky", "2026-11-08: 7.6–14.4°C, Mainly clear"),
            liveHudWeatherLines(snapshot, LocalDate.of(2026, 11, 7)),
        )
    }

    @Test
    fun `a city selects the generic tools and travels in the arguments`() = runTest {
        val transport = FakeWeatherTransport { request ->
            val id = request.getLong("id")
            when (request.getString("method")) {
                "initialize" -> result(id, initResult())
                "tools/list" -> result(id, toolsResult("get_weather", "get_forecast"))
                "tools/call" -> {
                    val arguments = request.getJSONObject("params").getJSONObject("arguments")
                    assertEquals("Thessaloniki", arguments.getString("city"))
                    result(id, textResult("Thessaloniki: 12°C, Clear"))
                }
                else -> error(id, "unexpected method")
            }
        }
        val service = serviceWith(FakeFactory { transport })
        configure(service, city = "Thessaloniki")

        val snapshot = service.fetchWeatherSnapshot()!!

        assertEquals("Thessaloniki: 12°C, Clear", snapshot.current)
        assertEquals(
            "both calls carried the city",
            2,
            transport.calls.count { it },
        )
    }

    @Test
    fun `weather off never opens a configured server`() = runTest {
        var opens = 0
        val service = serviceWith(
            object : McpTransportFactory {
                override fun open(server: McpServerConfig): McpTransport {
                    opens++
                    return FakeWeatherTransport { null }
                }
            }
        )
        configure(service, enabled = false)

        assertNull(service.fetchWeatherSnapshot())
        assertEquals("a disabled weather panel must not open a socket", 0, opens)
    }

    // ---- the fake transport and its protocol -------------------------------------------------

    private class FakeWeatherTransport(
        private val handler: (JSONObject) -> JSONObject?,
    ) : McpTransport {
        val calls = mutableListOf<Boolean>()
        private var onMessage: ((String) -> Unit)? = null

        override fun start(onMessage: (String) -> Unit, onClosed: (String) -> Unit) {
            this.onMessage = onMessage
        }

        override fun send(message: String) {
            val request = JSONObject(message)
            if (!request.has("id")) return
            if (request.getString("method") == "tools/call") calls += true
            handler(request)?.let { onMessage?.invoke(it.toString()) }
        }

        override fun close() = Unit
    }

    private class FakeFactory(private val create: () -> McpTransport) : McpTransportFactory {
        override fun open(server: McpServerConfig): McpTransport = create()
    }

    private fun initResult(): JSONObject = JSONObject()
        .put("protocolVersion", McpProtocol.VERSION)
        .put("capabilities", JSONObject().put("tools", JSONObject()))
        .put("serverInfo", JSONObject().put("name", "weather").put("version", "1.0"))

    private fun toolsResult(vararg names: String): JSONObject = JSONObject().put(
        "tools",
        JSONArray().apply {
            names.forEach { name ->
                put(JSONObject().put("name", name).put("description", "about $name").put("inputSchema", JSONObject()))
            }
        },
    )

    private fun textResult(text: String): JSONObject = JSONObject().put(
        "content",
        JSONArray().put(JSONObject().put("type", "text").put("text", text)),
    )

    private fun result(id: Long, body: JSONObject): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", body)

    private fun error(id: Long, message: String): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("error", JSONObject().put("code", -32603).put("message", message))
}
