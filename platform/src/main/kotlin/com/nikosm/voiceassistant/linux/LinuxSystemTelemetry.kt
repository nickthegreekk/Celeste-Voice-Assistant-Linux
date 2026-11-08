package com.nikosm.voiceassistant.linux

import com.nikosm.voiceassistant.HostTelemetry
import com.nikosm.voiceassistant.SystemTelemetry
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The host's own health from the kernel's interfaces: `/proc` for CPU, memory and load, `/sys` for
 * the hwmon temperatures and the amdgpu busy percentage.
 *
 * No helper process and no network. The values are the machine the application runs on — which is
 * the same machine as the model only when the persona routes to a local Ollama; for a remote
 * server this panel is deliberately silent rather than claiming another host's numbers.
 *
 * The first [sample] has no previous CPU counter to diff, so [HostTelemetry.cpuPercent] is null
 * then; the Live HUD polls every few seconds, so the row appears on the second reading.
 */
class LinuxSystemTelemetry(
    private val procRoot: Path = Path.of("/proc"),
    private val sysRoot: Path = Path.of("/sys"),
) : SystemTelemetry {

    private var previousCpu: CpuTimes? = null

    override suspend fun sample(): HostTelemetry = withContext(Dispatchers.IO) {
        val currentCpu = readText(procRoot.resolve("stat"))?.let(::parseProcStatCpu)
        val cpuPercent = previousCpu?.let { previous -> currentCpu?.let { cpuPercentBetween(previous, it) } }
        if (currentCpu != null) previousCpu = currentCpu
        val vram = readVram()

        HostTelemetry(
            cpuPercent = cpuPercent,
            loadAverage1m = readText(procRoot.resolve("loadavg"))?.let(::parseLoadAverage1m),
            cpuTempC = hwmonTempC(CPU_SENSOR_NAMES),
            memoryPercent = readText(procRoot.resolve("meminfo"))?.let(::parseMemoryPercent),
            gpuPercent = readGpuBusyPercent(),
            gpuTempC = hwmonTempC(GPU_SENSOR_NAMES),
            systemTempC = readSystemTempC(),
            vramUsedBytes = vram?.used,
            vramTotalBytes = vram?.total,
            gpuFanRpm = readHwmonValue(GPU_SENSOR_NAMES, "fan1_input")?.let(::parseFanRpm),
            gpuPowerW = readHwmonValue(GPU_SENSOR_NAMES, "power1_average")?.let(::parsePowerWatts),
        )
    }

    private fun readText(path: Path): String? =
        runCatching { Files.readString(path) }.getOrNull()

    private fun hwmonEntry(names: Set<String>): Path? =
        hwmonEntries().firstOrNull { entry ->
            val name = readText(entry.resolve("name"))?.trim() ?: return@firstOrNull false
            name in names
        }

    private fun hwmonTempC(names: Set<String>): Float? =
        hwmonEntry(names)?.let { readText(it.resolve("temp1_input"))?.let(::parseMilliCelsius) }

    private fun readHwmonValue(names: Set<String>, file: String): String? =
        hwmonEntry(names)?.let { readText(it.resolve(file)) }

    private fun readSystemTempC(): Float? {
        val entries = hwmonEntries()
        // Motherboard sensors first: on a desktop they are the "system" temperature that is not
        // the CPU or the GPU. The fallback keeps a machine whose board driver is named something
        // else from showing nothing at all.
        val preferred = entries.firstOrNull { entry ->
            val name = readText(entry.resolve("name"))?.trim() ?: return@firstOrNull false
            SYSTEM_SENSOR_PREFIXES.any { name.startsWith(it) } &&
                readText(entry.resolve("temp1_input")) != null
        }
        val chosen = preferred ?: entries.firstOrNull { entry ->
            val name = readText(entry.resolve("name"))?.trim() ?: return@firstOrNull false
            name !in CPU_SENSOR_NAMES && name !in GPU_SENSOR_NAMES &&
                name !in IGNORED_SENSOR_NAMES && readText(entry.resolve("temp1_input")) != null
        }
        return chosen?.let { readText(it.resolve("temp1_input"))?.let(::parseMilliCelsius) }
    }

    private data class Vram(val used: Long, val total: Long)

    private fun drmEntries(): List<Path>? = runCatching {
        Files.newDirectoryStream(sysRoot.resolve("class/drm"), "card*").use { it.toList() }
    }.getOrNull()

    private fun readGpuBusyPercent(): Float? {
        for (entry in drmEntries().orEmpty()) {
            val value = readText(entry.resolve("device/gpu_busy_percent")) ?: continue
            return parsePercent(value)
        }
        return null
    }

    /**
     * The GPU's dedicated memory from the kernel's own counters. `amdgpu` publishes used and total
     * per card; a driver without them simply has no VRAM row.
     */
    private fun readVram(): Vram? {
        for (entry in drmEntries().orEmpty()) {
            val used = readText(entry.resolve("device/mem_info_vram_used"))?.let(::parseVramBytes) ?: continue
            val total = readText(entry.resolve("device/mem_info_vram_total"))?.let(::parseVramBytes) ?: continue
            if (total > 0L) return Vram(used, total)
        }
        return null
    }

    private fun hwmonEntries(): List<Path> = runCatching {
        Files.newDirectoryStream(sysRoot.resolve("class/hwmon"), "hwmon*").use { it.toList() }
    }.getOrNull().orEmpty()

    private companion object {
        val CPU_SENSOR_NAMES = setOf("zenpower", "k10temp", "coretemp")
        val GPU_SENSOR_NAMES = setOf("amdgpu", "nouveau", "nvidia")
        val IGNORED_SENSOR_NAMES = setOf("nvme", "r8169")
        val SYSTEM_SENSOR_PREFIXES = listOf("nct", "it87", "asus", "gigabyte", "msi")
    }
}

/** The two counters `/proc/stat`'s aggregate `cpu` line is reduced to. */
internal data class CpuTimes(val idle: Long, val total: Long)

/**
 * Parse the aggregate `cpu` line of `/proc/stat`.
 *
 * `total` is the first eight fields (user..steal); `idle` is idle+iowait. The guest fields are
 * already included in user and nice, so adding them would double-count.
 */
internal fun parseProcStatCpu(text: String): CpuTimes? {
    val line = text.lineSequence().firstOrNull { it.startsWith("cpu ") } ?: return null
    val fields = line.trim().split(Regex("\\s+"))
    if (fields.size < 5) return null
    val values = fields.drop(1).map { it.toLongOrNull() ?: return null }
    if (values.size < 4) return null
    val idle = values[3] + (values.getOrNull(4) ?: 0L)
    val total = values.take(8).sum()
    if (total <= 0) return null
    return CpuTimes(idle = idle, total = total)
}

/** CPU utilisation between two readings, or null when no time has passed or counters went back. */
internal fun cpuPercentBetween(previous: CpuTimes, current: CpuTimes): Float? {
    val totalDelta = current.total - previous.total
    val idleDelta = current.idle - previous.idle
    if (totalDelta <= 0L || idleDelta < 0L) return null
    return ((totalDelta - idleDelta).toFloat() / totalDelta * 100f).coerceIn(0f, 100f)
}

/** Used memory as a percentage of total, from `/proc/meminfo`'s MemTotal and MemAvailable. */
internal fun parseMemoryPercent(memInfo: String): Float? {
    fun kilobytes(key: String): Long? = memInfo.lineSequence()
        .firstOrNull { it.startsWith("$key:") }
        ?.substringAfter(':')
        ?.trim()
        ?.split(Regex("\\s+"))
        ?.firstOrNull()
        ?.toLongOrNull()

    val total = kilobytes("MemTotal") ?: return null
    val available = kilobytes("MemAvailable") ?: return null
    if (total <= 0L) return null
    return ((total - available).toFloat() / total * 100f).coerceIn(0f, 100f)
}

internal fun parseLoadAverage1m(text: String): Float? =
    text.trim().split(Regex("\\s+")).firstOrNull()?.toFloatOrNull()?.takeIf { it >= 0f }

/** hwmon reports millidegrees Celsius. A zero or absurd reading is a missing sensor, not a value. */
internal fun parseMilliCelsius(text: String): Float? {
    val value = (text.trim().toLongOrNull() ?: return null) / 1000f
    return value.takeIf { it > 0f && it < 150f }
}

internal fun parsePercent(text: String): Float? =
    text.trim().toFloatOrNull()?.takeIf { it >= 0f }?.coerceAtMost(100f)

internal fun parseVramBytes(text: String): Long? =
    text.trim().toLongOrNull()?.takeIf { it >= 0L }

internal fun parseFanRpm(text: String): Float? =
    text.trim().toLongOrNull()?.takeIf { it >= 0L }?.toFloat()

/** hwmon reports the average power in microwatts. */
internal fun parsePowerWatts(text: String): Float? =
    text.trim().toLongOrNull()?.takeIf { it >= 0L }?.let { it / 1_000_000f }
