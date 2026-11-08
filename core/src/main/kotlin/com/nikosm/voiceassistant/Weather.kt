package com.nikosm.voiceassistant

import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * One weather reading for the Live HUD, as the configured MCP server answered it.
 *
 * [current] is the server's own current-conditions sentence (possibly empty when only the forecast
 * answered); [forecast] is the day lines it returned. The HUD shows the text rather than parsing
 * it into fields: this is a read-only panel, and a parser that guessed at a server's wording would
 * be a second thing to keep in sync with it.
 */
data class WeatherSnapshot(
    val current: String,
    val forecast: List<String>,
    val fetchedAtMillis: Long,
)

/**
 * Read the weather from the MCP server the user selected in Settings → Live HUD.
 *
 * Null means "nothing to show": the feature is off, no server is selected, the server is gone, or
 * both calls failed. It never throws for a server-side failure — the panel hides, and the next
 * poll tries again.
 *
 * The tool names are the contract of the server this was written against: `get_athens_weather` /
 * `get_athens_forecast` when no city is set, `get_weather(city)` / `get_forecast(city, days)`
 * otherwise. They are names, not URLs: the server is the user's own configuration, and no address
 * is written into `:core`.
 */
internal suspend fun AssistantService.fetchWeatherSnapshot(): WeatherSnapshot? {
    if (!settingsManager.isWeatherInHudEnabled()) return null
    val serverId = settingsManager.getWeatherServerId() ?: return null
    val server = settingsManager.getMcpServers()
        .firstOrNull { it.id == serverId && it.enabled } ?: return null

    val tools = try {
        mcpRegistry.toolsFor(server)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }
    if (tools.isEmpty()) return null

    fun tool(name: String): McpTool? = tools.firstOrNull { it.toolName == name }

    val city = settingsManager.getWeatherCity().trim()
    val (currentTool, forecastTool) = if (city.isEmpty()) {
        tool("get_athens_weather") to tool("get_athens_forecast")
    } else {
        tool("get_weather") to tool("get_forecast")
    }
    if (currentTool == null && forecastTool == null) return null

    val arguments = JSONObject().apply { if (city.isNotEmpty()) put("city", city) }
    val forecastArguments = JSONObject().apply {
        if (city.isNotEmpty()) put("city", city)
        // Three days so the panel can skip today and still show tomorrow and the day after.
        put("days", 3)
    }

    val current = currentTool?.let { callWeather(it, arguments) }
    val forecast = forecastTool?.let { callWeather(it, forecastArguments) }
    if (current == null && forecast == null) return null

    return WeatherSnapshot(
        current = current.orEmpty(),
        forecast = forecast.orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList(),
        fetchedAtMillis = System.currentTimeMillis(),
    )
}

private suspend fun AssistantService.callWeather(tool: McpTool, arguments: JSONObject): String? =
    try {
        mcpRegistry.call(tool, arguments).takeIf { it.ok }?.text?.trim()?.takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

/** How old a weather reading may be before the panel labels it stale. */
internal const val WEATHER_STALE_MILLIS = 30 * 60 * 1000L

/**
 * The HUD rows for a snapshot: the current sentence first, then up to two forecast days.
 *
 * Today's forecast is skipped when its ISO date is present — the current line already describes
 * today, and tomorrow plus the day after is the more useful pair. A server that does not put an
 * ISO date first keeps its own order. The server's "— 3-day forecast:" header is dropped because
 * the panel has its own heading.
 */
internal fun liveHudWeatherLines(
    snapshot: WeatherSnapshot,
    today: LocalDate = LocalDate.now(),
): List<String> {
    val current = snapshot.current
        .lineSequence()
        .firstOrNull { it.isNotBlank() }
        ?.trim()
        .orEmpty()
    val days = snapshot.forecast
        .filterNot { it.contains("forecast", ignoreCase = true) }
    val future = days.filter { line -> dayOf(line)?.isAfter(today) ?: true }
    val chosen = (future.ifEmpty { days }).take(2)
    return listOfNotNull(current.takeIf { it.isNotBlank() }) + chosen
}

/** The ISO date a forecast line starts with, when it has one. */
private fun dayOf(line: String): LocalDate? {
    val prefix = line.take(10)
    if (!prefix.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) return null
    return runCatching { LocalDate.parse(prefix) }.getOrNull()
}

internal fun liveHudWeatherStale(snapshot: WeatherSnapshot, nowMillis: Long): Boolean =
    nowMillis - snapshot.fetchedAtMillis > WEATHER_STALE_MILLIS
