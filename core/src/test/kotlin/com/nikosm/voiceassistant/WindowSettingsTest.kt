package com.nikosm.voiceassistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The window's remembered size (2026-10-17, by request), and the only interesting part of it: what a
 * value this build cannot read does.
 *
 * It falls back to the default window rather than to a guess — the shape every other setting here
 * uses, and the one that matters for a value a person can edit by hand. A window opened at a
 * nonsensical size is not a crash, but it is a startup a user has to fix with no way to see why.
 */
class WindowSettingsTest {

    private val env = FakeAppEnv()
    private val store = InMemoryStore()
    private val manager = SettingsManager(env, store, NoImageCodec)

    @Test
    fun `a size round-trips, and remembering it is on unless turned off`() {
        assertNull("no size until one is saved", manager.getWindowSize())
        assertTrue("and remembering is the default", manager.getRememberWindowSize())

        manager.saveWindowSize(1024, 768)
        assertEquals(1024 to 768, manager.getWindowSize())

        manager.saveRememberWindowSize(false)
        assertFalse(manager.getRememberWindowSize())
        assertEquals("turning the switch off does not erase the size", 1024 to 768, manager.getWindowSize())
    }

    @Test
    fun `an unreadable size falls back to the default window, never to a broken one`() {
        listOf("", "garbage", "1024", "1024x", "x768", "abcxdef", "0x0", "10x10", "99999x99999").forEach { raw ->
            // The literal key, like the other settings tests here: the companion holding it is
            // private to the manager, which is the point of a settings key.
            store.edit().putString("window_size", raw).commit()
            assertNull("'$raw' must fall back, not open something unusable", manager.getWindowSize())
        }
    }

    // ---- the Live HUD (2026-11-08) -----------------------------------------------------------

    @Test
    fun `live hud geometry round-trips, including a monitor left of the primary`() {
        assertNull("no geometry until one is saved", manager.getLiveHudGeometry())

        manager.saveLiveHudGeometry(-120f, 40f, 1100f, 700f)
        val geometry = manager.getLiveHudGeometry()!!
        assertEquals(-120f, geometry.x, 0f)
        assertEquals(40f, geometry.y, 0f)
        assertEquals(1100f, geometry.width, 0f)
        assertEquals(700f, geometry.height, 0f)
    }

    @Test
    fun `unreadable live hud geometry falls back, never to an unreachable window`() {
        listOf(
            "", "1,2,3", "a,b,c,d", "0,0,100,700", "0,0,1100,99999",
            "NaN,0,1100,700", "Infinity,0,1100,700", "999999,0,1100,700",
        ).forEach { raw ->
            store.edit().putString("live_hud_geometry", raw).commit()
            assertNull("'$raw' must fall back to the monitor under the cursor", manager.getLiveHudGeometry())
        }
    }

    @Test
    fun `live hud always-on-top defaults off and round-trips`() {
        assertFalse("the application does not cover other windows by default", manager.getLiveHudAlwaysOnTop())
        manager.saveLiveHudAlwaysOnTop(true)
        assertTrue(manager.getLiveHudAlwaysOnTop())
        manager.saveLiveHudAlwaysOnTop(false)
        assertFalse(manager.getLiveHudAlwaysOnTop())
    }

    @Test
    fun `weather in the hud is off until a server is chosen`() {
        assertFalse("no weather call before the user opts in", manager.isWeatherInHudEnabled())
        assertNull("no server selected", manager.getWeatherServerId())
        assertEquals("", manager.getWeatherCity())

        manager.saveWeatherInHudEnabled(true)
        manager.saveWeatherServerId(" weather-1 ")
        manager.saveWeatherCity(" Athens ")

        assertTrue(manager.isWeatherInHudEnabled())
        assertEquals("the id is trimmed like every other keyed value", "weather-1", manager.getWeatherServerId())
        assertEquals("Athens", manager.getWeatherCity())
    }
}
