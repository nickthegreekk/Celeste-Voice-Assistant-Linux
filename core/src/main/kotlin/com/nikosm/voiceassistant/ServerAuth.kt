package com.nikosm.voiceassistant

import okhttp3.Credentials
import okhttp3.Request

/**
 * The one place a configured server entry's credentials become an `Authorization` header.
 *
 * The three shapes match [AuthType]: NONE sends nothing, BASIC sends `Basic <base64 user:pass>`,
 * and API_KEY sends `Authorization: Bearer <key>` — the bearer-token mechanism an Ollama server
 * behind a token-checking reverse proxy (or any other authenticated host) expects.
 *
 * A blank credential of the selected shape also sends nothing. That is deliberate: the request
 * then earns the server's own 401, which reaches the user as "Unauthorized" or a health line,
 * instead of an `Authorization: Basic`/`Bearer ` header carrying an empty secret, which some
 * proxies reject with a different and misleading status.
 *
 * [ServerConfig.effectiveAuthType] is read rather than the raw field because a legacy entry that
 * has a username and the default NONE really means BASIC.
 */
internal fun serverAuthorizationHeader(config: ServerConfig?): String? {
    if (config == null) return null
    return when (config.effectiveAuthType) {
        AuthType.NONE -> null
        AuthType.BASIC -> config.username?.takeIf { it.isNotBlank() }?.let {
            Credentials.basic(it, config.password ?: "")
        }
        AuthType.API_KEY -> config.apiKey?.takeIf { it.isNotBlank() }?.let { "Bearer $it" }
    }
}

/**
 * Attach [serverAuthorizationHeader] to a request under construction.
 *
 * Every request that can target a user-configured server goes through this, so a call site
 * cannot silently send an unauthenticated request while the chat path works — the drift that
 * left model listing and vision credential-less while chat and health checks were authenticated.
 */
internal fun Request.Builder.applyServerAuth(config: ServerConfig?): Request.Builder = apply {
    serverAuthorizationHeader(config)?.let { header("Authorization", it) }
}

/**
 * The configured Ollama entry that owns [baseUrl], or null when the address is not one of the
 * configured entries. Matching ignores a trailing slash and is by URL first; [displayName] is
 * the `[Server] model` tag, consulted only when no entry's URL matches.
 */
internal fun findOllamaServer(
    servers: List<ServerConfig>,
    baseUrl: String,
    displayName: String? = null,
): ServerConfig? {
    val wanted = baseUrl.trim().trimEnd('/')
    val byUrl = if (wanted.isEmpty()) {
        null
    } else {
        servers.find { it.url.trim().trimEnd('/') == wanted }
    }
    return byUrl ?: displayName?.let { name -> servers.find { it.name == name } }
}
