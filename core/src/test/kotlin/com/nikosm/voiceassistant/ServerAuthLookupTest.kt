package com.nikosm.voiceassistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * findOllamaServer matches a resolved URL to its configured entry ignoring a trailing slash and
 * surrounding whitespace. The direct-Ollama helpers (streaming chat, spontaneous turns, the
 * scheduled skill runner, the /api/tags preflight) resolve the address first and then look the
 * entry up for its credentials — an exact `it.url == resolved` compare missed an entry saved as
 * "http://host:11434/" and sent the request without its Authorization header.
 */
class ServerAuthLookupTest {

    private fun entry(name: String, url: String) = ServerConfig(
        name = name,
        url = url,
        authType = AuthType.API_KEY,
        apiKey = "k",
    )

    @Test
    fun `trailing slash and whitespace still resolve the configured entry`() {
        val servers = listOf(entry("box", " http://host:11434/ "))
        assertEquals("box", findOllamaServer(servers, "http://host:11434")?.name)
        assertEquals("box", findOllamaServer(servers, "http://host:11434/")?.name)
        assertEquals(
            "Bearer k",
            serverAuthorizationHeader(findOllamaServer(servers, "http://host:11434")),
        )
    }

    @Test
    fun `display name is the fallback when no URL matches`() {
        val servers = listOf(entry("box", "http://host:11434"))
        assertEquals("box", findOllamaServer(servers, "http://other:11434", displayName = "box")?.name)
    }

    @Test
    fun `a different address is not matched`() {
        val servers = listOf(entry("box", "http://host:11434"))
        assertNull(findOllamaServer(servers, "http://host:11435"))
        assertNull(findOllamaServer(servers, "https://host:11434"))
        assertNull(findOllamaServer(servers, "http://host:11434/other"))
        assertNull(findOllamaServer(emptyList(), "http://host:11434"))
    }
}
