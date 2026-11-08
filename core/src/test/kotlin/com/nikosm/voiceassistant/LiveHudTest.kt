package com.nikosm.voiceassistant

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Live HUD's decisions, separated from its drawing.
 *
 * The drawing itself is exercised by [LiveHudRenderTest]; this class covers what the frame loop
 * decides: the persona-tinted state palette, the two measurements, the fallback cadence and the
 * level smoothing.
 */
class LiveHudTest {

    private fun luminance(color: Color): Float =
        0.2126f * color.red + 0.7152f * color.green + 0.0722f * color.blue

    @Test
    fun `each state is a distinct brightness of one persona hue`() {
        val theme = Color.Cyan
        val idle = liveHudAccent(AssistantState.IDLE, theme)
        val listening = liveHudAccent(AssistantState.LISTENING, theme)
        val thinking = liveHudAccent(AssistantState.THINKING, theme)
        val speaking = liveHudAccent(AssistantState.SPEAKING, theme)

        // The persona owns the hue; the state owns the brightness. A state that could only be
        // told apart by hue would put two meanings on one channel.
        listOf(idle, listening, thinking, speaking).forEach { colour ->
            assertTrue(
                "the cyan persona drifted to ${colour.value.toString(16)}",
                colour.green > colour.red && colour.blue > colour.red,
            )
        }
        assertTrue(luminance(idle) < luminance(listening))
        assertTrue(luminance(listening) < luminance(thinking))
        assertTrue(luminance(thinking) < luminance(speaking))
        assertNotEquals(idle, listening)
        assertNotEquals(listening, thinking)
        assertNotEquals(thinking, speaking)
    }

    @Test
    fun `a neutral persona stays neutral`() {
        val palette = liveHudPalette(Color(0xFF808080))
        listOf(palette.primary, palette.secondary).forEach { colour ->
            assertTrue("${colour.value.toString(16)} invented a hue", kotlin.math.abs(colour.red - colour.green) < 0.03f)
            assertTrue("${colour.value.toString(16)} invented a hue", kotlin.math.abs(colour.green - colour.blue) < 0.03f)
        }
        assertTrue("the grey cloud is too dark to see", luminance(palette.primary) > 0.55f)
    }

    @Test
    fun `a dark theme is lifted but keeps its hue`() {
        val dark = Color(0xFF101820)
        val palette = liveHudPalette(dark)
        assertTrue("a dark theme did not lift", luminance(palette.primary) > 0.35f)
        assertTrue("the lifted theme lost its cool hue", palette.primary.blue > palette.primary.green)
        assertTrue(palette.primary.green > palette.primary.red)
    }

    @Test
    fun `computing is the most turbulent state`() {
        assertTrue(liveHudEnergy(AssistantState.THINKING) > liveHudEnergy(AssistantState.SPEAKING))
        assertTrue(liveHudEnergy(AssistantState.SPEAKING) > liveHudEnergy(AssistantState.LISTENING))
        assertTrue(liveHudEnergy(AssistantState.LISTENING) > liveHudEnergy(AssistantState.IDLE))
    }

    @Test
    fun `the state labels are the HUD's vocabulary`() {
        assertEquals("STANDBY", liveHudStateLabel(AssistantState.IDLE))
        assertEquals("LISTENING", liveHudStateLabel(AssistantState.LISTENING))
        assertEquals("COMPUTING", liveHudStateLabel(AssistantState.THINKING))
        assertEquals("TRANSMITTING", liveHudStateLabel(AssistantState.SPEAKING))
    }

    @Test
    fun `listening and speaking read their own measurements`() {
        assertEquals(0.8f, liveHudLevel(AssistantState.LISTENING, 0.8f, 0.1f, 0.0), 0.0f)
        assertEquals(0.42f, liveHudLevel(AssistantState.SPEAKING, 0.9f, 0.42f, 0.0), 0.0f)
        // Both clamp an out-of-range producer rather than letting it paint past the ring.
        assertEquals(1f, liveHudLevel(AssistantState.LISTENING, 2f, 0f, 0.0), 0.0f)
        assertEquals(0f, liveHudLevel(AssistantState.LISTENING, -1f, 0f, 0.0), 0.0f)
    }

    @Test
    fun `idle and thinking do not react to a microphone they did not open`() {
        val idle = liveHudLevel(AssistantState.IDLE, micAmplitude = 1f, speechAmplitude = 1f, timeSeconds = 0.0)
        val thinking = liveHudLevel(AssistantState.THINKING, micAmplitude = 1f, speechAmplitude = 1f, timeSeconds = 0.0)
        assertEquals(0.08f, idle, 0.0001f)
        assertTrue("thinking is a decorative scan, in 0.04..0.55, was $thinking", thinking in 0.04f..0.55f)
    }

    @Test
    fun `the system-tts fallback is a bounded cadence, not a measurement claim`() {
        // speechAmplitude stays at zero for system TTS because there are no samples to measure.
        for (i in 0..40) {
            val t = i * 0.037
            val level = liveHudLevel(AssistantState.SPEAKING, 0f, 0f, t)
            assertTrue("fallback level at t=$t was $level", level in 0.06f..0.55f)
        }
    }

    @Test
    fun `the level meter attacks quickly and releases slowly`() {
        val meter = LevelMeter(attackPerSecond = 10f, releasePerSecond = 2f)
        assertEquals(0.5f, meter.next(1f, 0.05f), 0.0001f)
        assertEquals(1f, meter.next(1f, 0.05f), 0.0001f)
        assertEquals(0.8f, meter.next(0f, 0.1f), 0.0001f)
        assertEquals("a zero dt never moves the level", 0.8f, meter.next(2f, 0f), 0.0001f)
        assertEquals("a long frame is capped at 250 ms", 0.3f, meter.next(0f, 10f), 0.0001f)
    }

    @Test
    fun `the level meter clamps its target`() {
        val meter = LevelMeter(attackPerSecond = 100f, releasePerSecond = 100f)
        assertEquals(1f, meter.next(4f, 1f), 0.0f)
        assertEquals(0f, meter.next(-4f, 1f), 0.0f)
    }

    @Test
    fun `the history returns values newest first and wraps`() {
        val history = LevelHistory(4)
        history.push(0.1f)
        history.push(0.2f)
        history.push(0.3f)
        assertEquals(0.3f, history.at(0), 0.0f)
        assertEquals(0.2f, history.at(1), 0.0f)
        assertEquals(0.1f, history.at(2), 0.0f)
        assertEquals("a slot never written is silence", 0f, history.at(3), 0.0f)

        history.push(0.4f)
        history.push(0.5f)
        assertEquals(0.5f, history.at(0), 0.0f)
        assertEquals(0.4f, history.at(1), 0.0f)
        assertEquals(0.3f, history.at(2), 0.0f)
        assertEquals(0.2f, history.at(3), 0.0f)
    }

    // ---- controls and the host panel (2026-11-08) --------------------------------------------

    @Test
    fun `space is hold-to-talk and bare letters are the toggles`() {
        assertEquals(
            LiveHudShortcut.PUSH_TO_TALK_START,
            liveHudShortcutFor(Key.Spacebar, isKeyDown = true, spaceHeld = false),
        )
        assertEquals(
            LiveHudShortcut.PUSH_TO_TALK_STOP,
            liveHudShortcutFor(Key.Spacebar, isKeyDown = false, spaceHeld = true),
        )
        assertNull(
            "a held Space does not start a second capture",
            liveHudShortcutFor(Key.Spacebar, isKeyDown = true, spaceHeld = true),
        )
        assertNull(liveHudShortcutFor(Key.Spacebar, isKeyDown = false, spaceHeld = false))

        assertEquals(LiveHudShortcut.TOGGLE_MUTE, liveHudShortcutFor(Key.M, true, false))
        assertEquals(LiveHudShortcut.TOGGLE_HANDS_FREE, liveHudShortcutFor(Key.H, true, false))
        assertEquals(LiveHudShortcut.TOGGLE_SILENCE, liveHudShortcutFor(Key.S, true, false))
        assertNull("a key-up is not a toggle", liveHudShortcutFor(Key.M, isKeyDown = false, spaceHeld = false))
        assertNull("Ctrl+M belongs to the desktop", liveHudShortcutFor(Key.M, true, false, ctrl = true))
        assertNull("Shift+M is not ours", liveHudShortcutFor(Key.M, true, false, shift = true))
        assertNull("Ctrl+Space is not ours", liveHudShortcutFor(Key.Spacebar, true, false, ctrl = true))
    }

    @Test
    fun `the host panel formats what it has and omits what it does not`() {
        assertEquals("an empty reading hides the panel", emptyList<TelemetryRow>(), liveHudTelemetryRows(HostTelemetry()))

        val rows = liveHudTelemetryRows(
            HostTelemetry(
                cpuPercent = 42.4f,
                cpuTempC = 61.2f,
                gpuPercent = 17f,
                gpuTempC = 48f,
                gpuFanRpm = 797f,
                gpuPowerW = 9f,
                memoryPercent = 63f,
                loadAverage1m = 1.22f,
                systemTempC = 34f,
                vramUsedBytes = 781_213_696,
                vramTotalBytes = 12_868_124_672,
            ),
            modelName = "[Box] qwen3:8b",
        )
        assertEquals(
            listOf(
                "CPU  42% · 61°C",
                "GPU  17% · 48°C · 9 W · 797 rpm",
                "RAM 63% · LOAD 1.2 · SYS 34°C",
                "VRAM 6% (0.7/12.0 GB)",
                "MODEL qwen3:8b",
            ),
            rows.map { it.text },
        )

        // The first CPU sample has no percentage; its temperature still earns a row, and a machine
        // without a GPU sensor has no GPU row at all rather than a zero.
        assertEquals(listOf("CPU  38°C"), liveHudTelemetryRows(HostTelemetry(cpuTempC = 38f)).map { it.text })
        assertEquals(listOf("GPU  29°C"), liveHudTelemetryRows(HostTelemetry(gpuTempC = 29f)).map { it.text })
    }

    @Test
    fun `only the temperature segment carries a warning tone`() {
        assertEquals(TelemetryTone.NORMAL, liveHudTemperatureTone(74.9f))
        assertEquals(TelemetryTone.WARN, liveHudTemperatureTone(75f))
        assertEquals(TelemetryTone.WARN, liveHudTemperatureTone(84.9f))
        assertEquals(TelemetryTone.HOT, liveHudTemperatureTone(85f))

        val row = liveHudTelemetryRows(HostTelemetry(cpuPercent = 42f, cpuTempC = 90f)).single()
        assertEquals(
            listOf(TelemetryTone.NORMAL, TelemetryTone.NORMAL, TelemetryTone.NORMAL, TelemetryTone.HOT),
            row.segments.map { it.tone },
        )
    }

    @Test
    fun `the model label drops the routing prefix and keeps an empty one empty`() {
        assertEquals("qwen3:8b", liveHudModelLabel("[Box] qwen3:8b"))
        assertEquals("qwen3:8b", liveHudModelLabel("qwen3:8b"))
        assertNull(liveHudModelLabel("   "))
    }

    @Test
    fun `cinema mode hides the chrome only in fullscreen after the idle window`() {
        assertTrue(liveHudChromeVisible(isFullscreen = false, idleMillis = Long.MAX_VALUE))
        assertTrue(liveHudChromeVisible(isFullscreen = true, idleMillis = LIVE_HUD_CHROME_IDLE_MILLIS - 1))
        assertFalse(liveHudChromeVisible(isFullscreen = true, idleMillis = LIVE_HUD_CHROME_IDLE_MILLIS))
    }
}
