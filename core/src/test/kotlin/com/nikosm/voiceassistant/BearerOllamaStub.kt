package com.nikosm.voiceassistant

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/** One recorded request: method, path, lowercased header names, raw body. */
internal data class RecordedBearerRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String,
)

internal const val BEARER_PROBE_TOKEN = "probe-bearer-token"
internal const val BEARER_PROBE_MODEL = "bearer-probe:latest"
internal const val BEARER_PROBE_CHAT_CONTENT = "vision-ok"

/**
 * Loopback Ollama stand-in that requires `Authorization: Bearer <token>` on every route.
 *
 * This is the shape an `AuthType.API_KEY` entry produces and the shape a token-checking
 * reverse proxy in front of a real Ollama accepts. The app's Ollama paths that do not stream
 * are all here: `GET /api/tags` (model lists), `POST /api/show` (catalog enrichment),
 * `POST /api/chat` (the non-streaming vision/OCR call) and `GET /api/version` (health).
 * `/v1/models` answers 404 like an Ollama that has no OpenAI-shaped façade, so a caller
 * falls through to it rather than reading a fabricated success.
 *
 * Every request is recorded with its headers, so a test can prove which credential reached
 * the endpoint — and, in the negative cases, that NO Authorization header was sent.
 */
internal class BearerOllamaStub(
    private val token: String = BEARER_PROBE_TOKEN,
    private val modelName: String = BEARER_PROBE_MODEL,
    private val chatContent: String = BEARER_PROBE_CHAT_CONTENT,
) : AutoCloseable {
    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))

    val url: String = "http://127.0.0.1:${socket.localPort}"
    val requests = CopyOnWriteArrayList<RecordedBearerRequest>()

    /** The exact header an authorised request must carry. */
    val expectedHeader: String = "Bearer $token"

    init {
        val port = socket.localPort
        Thread({
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    break
                }
                Thread({ handle(client) }, "bearer-ollama-stub-$port").apply { isDaemon = true }.start()
            }
        }, "bearer-ollama-stub-accept-$port").apply { isDaemon = true }.start()
    }

    override fun close() {
        runCatching { socket.close() }
    }

    private fun handle(connection: Socket) {
        try {
            connection.use { client ->
                val input = BufferedInputStream(client.inputStream)
                val requestLine = readStubLine(input) ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0) ?: return
                val path = parts.getOrNull(1) ?: "/"
                val headers = mutableMapOf<String, String>()
                var contentLength = 0
                while (true) {
                    val line = readStubLine(input) ?: return
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val name = line.substring(0, idx).trim().lowercase()
                        val value = line.substring(idx + 1).trim()
                        headers[name] = value
                        if (name == "content-length") contentLength = value.toIntOrNull() ?: 0
                    }
                }
                val bodyBytes = ByteArray(contentLength.coerceAtLeast(0))
                var read = 0
                while (read < bodyBytes.size) {
                    val n = input.read(bodyBytes, read, bodyBytes.size - read)
                    if (n <= 0) break
                    read += n
                }
                val body = String(bodyBytes, Charsets.UTF_8)
                requests += RecordedBearerRequest(method, path, headers, body)

                val authorised = headers["authorization"] == expectedHeader
                val (status, responseBody) = if (!authorised) {
                    401 to "{\"error\":\"unauthorized\"}"
                } else {
                    respond(method, path)
                }
                writeResponse(client, status, responseBody)
            }
        } catch (_: Exception) {
            // A stub that dies mid-test must not take the test process with it.
        }
    }

    private fun respond(method: String, path: String): Pair<Int, String> {
        if (path.endsWith("/api/tags") && method == "GET") {
            return 200 to "{\"models\":[{\"name\":\"$modelName\"}]}"
        }
        if (path.endsWith("/v1/models") && method == "GET") {
            return 404 to "{\"error\":\"no route\"}"
        }
        if (path.endsWith("/api/show") && method == "POST") {
            return 200 to """
                {"capabilities":["completion","vision"],
                 "details":{"parameter_size":"1.0B","quantization_level":"Q4_K_M"},
                 "model_info":{"llama.context_length":8192}}
            """.trimIndent()
        }
        if (path.endsWith("/api/chat") && method == "POST") {
            return 200 to "{\"message\":{\"role\":\"assistant\",\"content\":\"$chatContent\"}}"
        }
        if (path.endsWith("/api/version") && method == "GET") {
            return 200 to "{\"version\":\"0.0-bearer-probe\"}"
        }
        return 404 to "{\"error\":\"no route\"}"
    }

    private fun writeResponse(client: Socket, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = if (status == 200) "OK" else "Error"
        client.getOutputStream().apply {
            write(
                (
                    "HTTP/1.1 $status $reason\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
            )
            write(bytes)
            flush()
        }
    }

    private fun readStubLine(input: InputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val next = input.read()
            if (next == -1) return if (builder.isEmpty()) null else builder.toString()
            if (next == '\n'.code) return builder.toString().trimEnd('\r')
            builder.append(next.toChar())
        }
    }
}
