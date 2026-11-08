package com.nikosm.voiceassistant.linux

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The Live HUD's host panel (2026-11-08), against fabricated kernel files rather than the machine
 * running the test: a JVM test must not depend on the host's sensors or its current load.
 */
class LinuxSystemTelemetryTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `proc stat parses the aggregate line and ignores per-cpu lines`() {
        val times = parseProcStatCpu("cpu  100 0 100 800 0 0 0 0 0 0\ncpu0 1 2 3 4\n")!!
        assertEquals(800L, times.idle)
        assertEquals(1000L, times.total)
        assertNull(parseProcStatCpu("not proc stat"))
    }

    @Test
    fun `cpu percentage diffs two readings`() {
        val previous = CpuTimes(idle = 800, total = 1000)
        val current = CpuTimes(idle = 900, total = 1200)
        assertEquals(50f, cpuPercentBetween(previous, current)!!, 0.001f)
        assertNull("no time passed means no percentage", cpuPercentBetween(current, current))
    }

    @Test
    fun `memory percentage uses memavailable`() {
        val text = "MemTotal:       1000 kB\nMemFree: 100 kB\nMemAvailable:    250 kB\n"
        assertEquals(75f, parseMemoryPercent(text)!!, 0.001f)
        assertNull(parseMemoryPercent("MemTotal: 1000 kB"))
    }

    @Test
    fun `load average, millidegrees and gpu busy parse tolerantly`() {
        assertEquals(1.22f, parseLoadAverage1m("1.22 1.18 0.79 2/1672 551401")!!, 0f)
        assertEquals(38.375f, parseMilliCelsius("38375")!!, 0f)
        assertEquals(11f, parsePercent("11\n")!!, 0f)
        assertEquals(12_868_124_672L, parseVramBytes("12868124672\n"))
        assertEquals(797f, parseFanRpm("797")!!, 0f)
        assertEquals("microwatts become watts", 9f, parsePowerWatts("9000000")!!, 0f)
        assertNull("a zero sensor reading is absent, not 0 °C", parseMilliCelsius("0"))
        assertNull("an absurd temperature is not a temperature", parseMilliCelsius("999999"))
        assertNull(parseLoadAverage1m("not a load"))
        assertNull(parsePercent("-4"))
        assertNull(parseVramBytes("-1"))
        assertNull(parseFanRpm("spinning"))
        assertNull(parsePowerWatts("-5"))
    }

    @Test
    fun `a sample composes the files it finds and the first cpu reading is null`() = runTest {
        val proc = Files.createDirectories(temp.root.toPath().resolve("proc"))
        Files.writeString(proc.resolve("loadavg"), "1.50 1.00 0.50 1/10 1\n")
        Files.writeString(proc.resolve("meminfo"), "MemTotal: 1000 kB\nMemAvailable: 250 kB\n")
        Files.writeString(proc.resolve("stat"), "cpu  100 0 100 800 0 0 0 0 0 0\n")

        val sys = Files.createDirectories(temp.root.toPath().resolve("sys"))
        writeHwmon(sys, "hwmon3", "zenpower", "61000")
        writeHwmon(sys, "hwmon4", "nct6687", "34000")
        writeHwmon(sys, "hwmon5", "amdgpu", "48000")
        Files.writeString(sys.resolve("class/hwmon/hwmon5/fan1_input"), "797\n")
        Files.writeString(sys.resolve("class/hwmon/hwmon5/power1_average"), "9000000\n")
        val gpu = Files.createDirectories(sys.resolve("class/drm/card1/device"))
        Files.writeString(gpu.resolve("gpu_busy_percent"), "17\n")
        Files.writeString(gpu.resolve("mem_info_vram_used"), "805306368\n")
        Files.writeString(gpu.resolve("mem_info_vram_total"), "12884901888\n")

        val telemetry = LinuxSystemTelemetry(proc, sys)

        val first = telemetry.sample()
        assertNull("the first CPU sample has no previous counter to diff", first.cpuPercent)
        assertEquals(1.5f, first.loadAverage1m!!, 0f)
        assertEquals(75f, first.memoryPercent!!, 0.001f)
        assertEquals(61f, first.cpuTempC!!, 0f)
        assertEquals(34f, first.systemTempC!!, 0f)
        assertEquals(17f, first.gpuPercent!!, 0f)
        assertEquals(48f, first.gpuTempC!!, 0f)
        assertEquals(805_306_368L, first.vramUsedBytes)
        assertEquals(12_884_901_888L, first.vramTotalBytes)
        assertEquals(797f, first.gpuFanRpm!!, 0f)
        assertEquals(9f, first.gpuPowerW!!, 0f)

        Files.writeString(proc.resolve("stat"), "cpu  200 0 200 1600 0 0 0 0 0 0\n")
        val second = telemetry.sample()
        assertEquals("200 of 1000 new jiffies were busy", 20f, second.cpuPercent!!, 0.001f)
    }

    private fun writeHwmon(sys: Path, directory: String, name: String, temp: String) {
        val hwmon = Files.createDirectories(sys.resolve("class/hwmon/$directory"))
        Files.writeString(hwmon.resolve("name"), "$name\n")
        Files.writeString(hwmon.resolve("temp1_input"), "$temp\n")
    }
}
