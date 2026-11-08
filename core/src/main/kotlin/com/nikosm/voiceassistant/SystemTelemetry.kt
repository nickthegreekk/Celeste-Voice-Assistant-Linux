package com.nikosm.voiceassistant

/**
 * One reading of the machine the application runs on, for the Live HUD's stats panel.
 *
 * **Null means "this machine does not expose it", never zero.** A missing GPU, a sensor the kernel
 * does not publish, or the first CPU sample (there is no previous counter to diff) are all null,
 * and the panel omits the row rather than drawing a confident 0 %.
 *
 * A remote model server is deliberately not represented here: Ollama's API exposes no host CPU or
 * GPU temperature, so this seam can only be honest about the machine it runs on.
 */
data class HostTelemetry(
    val cpuPercent: Float? = null,
    val loadAverage1m: Float? = null,
    val cpuTempC: Float? = null,
    val memoryPercent: Float? = null,
    val gpuPercent: Float? = null,
    val gpuTempC: Float? = null,
    val systemTempC: Float? = null,
    /** The GPU's dedicated memory, as the kernel reports it. Bytes, not rounded by the driver. */
    val vramUsedBytes: Long? = null,
    val vramTotalBytes: Long? = null,
    val gpuFanRpm: Float? = null,
    val gpuPowerW: Float? = null,
) {
    /** True when at least one reading exists; a panel with nothing to say stays hidden. */
    val hasValues: Boolean
        get() = cpuPercent != null || loadAverage1m != null || cpuTempC != null ||
            memoryPercent != null || gpuPercent != null || gpuTempC != null || systemTempC != null ||
            vramUsedBytes != null || vramTotalBytes != null || gpuFanRpm != null || gpuPowerW != null
}

/**
 * The host's own health, read rather than guessed.
 *
 * A seam because only `:platform` may touch `/proc`, `/sys` or a helper process (AGENTS.md §4),
 * and because a test must be able to run without either. The Live HUD polls this only while it is
 * visible and unminimised, so an idle HUD costs nothing.
 */
interface SystemTelemetry {
    suspend fun sample(): HostTelemetry

    companion object {
        /** The test/no-platform implementation: nothing to report, never a fabricated zero. */
        val NONE: SystemTelemetry = object : SystemTelemetry {
            override suspend fun sample(): HostTelemetry = HostTelemetry()
        }
    }
}
