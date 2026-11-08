package com.nikosm.voiceassistant

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.nikosm.voiceassistant.ui.theme.VoiceAssistantTheme
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Live HUD's new controls (2026-11-08): the fifth button returns to the classic screen, the
 * star toggles always-on-top, and the persona name opens the persona list.
 *
 * The HUD owns a fixed-rate loop that never ends, so `autoAdvance` is off and the test clock is
 * advanced explicitly — the same reason [LiveHudRenderTest] drives it by hand.
 */
@OptIn(ExperimentalTestApi::class)
class LiveHudControlsTest {

    @Test
    fun `the fifth control opens the main window`() = runComposeUiTest {
        var opened = 0
        setHud(onOpenMain = { opened++ })

        onNodeWithContentDescription("Open the main window").performClick()
        mainClock.advanceTimeBy(100)
        assertEquals(1, opened)
    }

    @Test
    fun `the top bar toggles always-on-top`() = runComposeUiTest {
        var toggles = 0
        setHud(onToggleAlwaysOnTop = { toggles++ })

        onNodeWithContentDescription("Keep on top").performClick()
        mainClock.advanceTimeBy(100)
        assertEquals(1, toggles)
    }

    @Test
    fun `the persona name opens the list and selecting one switches persona`() = runComposeUiTest {
        val alpha = probePersona("Alpha")
        val beta = probePersona("Beta")
        var selected: String? = null
        setHud(
            personas = listOf(alpha, beta),
            onPersonaSelected = { selected = it.name },
        )

        onNodeWithTag("live_persona_name").performClick()
        mainClock.advanceTimeBy(100)
        onNodeWithText("Beta").performClick()
        mainClock.advanceTimeBy(100)
        assertEquals("Beta", selected)
    }

    private fun ComposeUiTest.setHud(
        personas: List<Persona> = emptyList(),
        onPersonaSelected: (Persona) -> Unit = {},
        onToggleAlwaysOnTop: () -> Unit = {},
        onOpenMain: () -> Unit = {},
    ) {
        mainClock.autoAdvance = false
        setContent {
            VoiceAssistantTheme(darkTheme = true) {
                LiveHudBody(
                    state = AssistantState.IDLE,
                    personaName = "HUD Probe",
                    personaColor = Color.Cyan,
                    personas = personas,
                    usage = UsageInfo(totalTokens = 0),
                    messages = emptyList(),
                    voiceDuration = 0,
                    ttsPlaybackFraction = 0f,
                    ttsWordTimestamps = null,
                    micAmplitude = 0f,
                    speechAmplitude = 0f,
                    muted = false,
                    silenced = false,
                    handsFree = false,
                    isFullscreen = false,
                    onMicClick = {},
                    onStopClick = {},
                    onMuteToggle = {},
                    onSilenceToggle = {},
                    onHandsFreeToggle = {},
                    onToggleFullscreen = {},
                    onClose = {},
                    onPersonaSelected = onPersonaSelected,
                    onToggleAlwaysOnTop = onToggleAlwaysOnTop,
                    onOpenMain = onOpenMain,
                )
            }
        }
        mainClock.advanceTimeBy(100)
    }

    private fun probePersona(name: String) = Persona(
        name = name,
        themeColor = Color.Cyan,
        model = "probe-model",
        systemPrompt = "probe",
    )
}
