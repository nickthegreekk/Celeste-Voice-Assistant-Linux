package com.nikosm.voiceassistant

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Live HUD's weather rows (2026-11-08): the server's text is shown, its own header is dropped,
 * and at most two forecast days are kept.
 */
class WeatherTest {

    @Test
    fun `the current line and two forecast days are shown, the server header is not`() {
        val snapshot = WeatherSnapshot(
            current = "Athens, Greece: 10.2°C, humidity 66%, wind 7.9 km/h, Clear sky",
            forecast = listOf(
                "Athens, Greece — 2-day forecast:",
                "2026-11-08: 7.6–14.4°C, Mainly clear, rain 0.0mm (0%), wind up to 15.3 km/h",
                "2026-11-09: 7.4–13.8°C, Slight rain, rain 2.0mm (50%), wind up to 6.4 km/h",
                "2026-11-10: a third day the panel has no room for",
            ),
            fetchedAtMillis = 0,
        )
        assertEquals(
            listOf(
                "Athens, Greece: 10.2°C, humidity 66%, wind 7.9 km/h, Clear sky",
                "2026-11-08: 7.6–14.4°C, Mainly clear, rain 0.0mm (0%), wind up to 15.3 km/h",
                "2026-11-09: 7.4–13.8°C, Slight rain, rain 2.0mm (50%), wind up to 6.4 km/h",
            ),
            liveHudWeatherLines(snapshot),
        )
    }

    @Test
    fun `a forecast with only its header leaves nothing to show`() {
        assertEquals(
            emptyList<String>(),
            liveHudWeatherLines(
                WeatherSnapshot(
                    current = "",
                    forecast = listOf("Athens, Greece — 2-day forecast:"),
                    fetchedAtMillis = 0,
                )
            ),
        )
    }

    @Test
    fun `a forecast without a current reading still shows the days`() {
        assertEquals(
            listOf("2026-11-08: clear"),
            liveHudWeatherLines(
                WeatherSnapshot(
                    current = "",
                    forecast = listOf("2026-11-08: clear"),
                    fetchedAtMillis = 0,
                )
            ),
        )
    }
}
