package dev.kartpad.android

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONObject

/**
 * One-tap phone speed check (#339, #576, #609, #566; docs/TODO.md slow-phone plan).
 *
 * Reads the already-recorded bounded runtime telemetry (`KartPadPerf`, `KartPadCPU`,
 * `[KartPadDiagnostic] kind=frame`, and `android-health.log`) without touching game data,
 * saves, or personal identifiers, and produces a plain-English verdict plus a one-line
 * clipboard summary for GitHub issues and Discord.
 */
internal object KartPadSpeedCheck {
    private const val MAX_TAIL_BYTES = 128 * 1024
    private const val TARGET_60_MS = 16.67
    private const val TARGET_30_MS = 33.33

    enum class Recommendation(val label: String) {
        BEST_QUALITY("Best Quality"),
        BALANCED("Balanced"),
        SMOOTHEST("Smoothest"),
        NEED_SAMPLE("Play a short race first"),
    }

    data class Snapshot(
        val fpsSamples: Int,
        val avgFps: Double?,
        val p95Ms: Double?,
        val cpuMsPerFrame: Double?,
        val occupancyPct: Double?,
        val minCpuMhz: Long?,
        val maxCpuMhz: Long?,
        val thermalStatus: Int?,
        val batteryC: Double?,
        val totalRamMib: Long?,
        val availRamMib: Long?,
        val speedPresetLabel: String,
        val engineLabel: String,
        val driverLabel: String,
        val resolutionScale: Float,
        val thirtyFpsRaces: Boolean,
        val simplerKarts: Boolean,
        val recommendation: Recommendation,
        val headline: String,
        val detail: String,
        val clipboardLine: String,
    )

    private val PERF_FPS_RE = Regex("""\bfps=([0-9]+(?:\.[0-9]+)?)""")
    private val PERF_P95_RE = Regex("""\bp95_ms=([0-9]+(?:\.[0-9]+)?)""")
    private val CPU_MS_RE = Regex("""\bmain_cpu_ms_per_present=([0-9]+(?:\.[0-9]+)?)""")
    private val CPU_OCC_RE = Regex("""\bmain_thread_occupancy_pct=([0-9]+(?:\.[0-9]+)?)""")

    fun evaluate(
        filesDir: File,
        deviceLabel: String,
        appVersion: String,
        speedPresetLabel: String,
        engineLabel: String,
        driverLabel: String,
        resolutionScale: Float,
        thirtyFpsRaces: Boolean,
        simplerKarts: Boolean,
        liveRaceFps: Float? = null,
    ): Snapshot {
        val logsDir = File(filesDir, "KartPad/Logs")
        val consoleTail = latestConsoleLog(logsDir)?.let(::readTailText).orEmpty()
        val healthTail = File(logsDir, "android-health.log").takeIf { it.isFile }?.let(::readTailText).orEmpty()
        return parse(
            consoleText = consoleTail,
            healthText = healthTail,
            deviceLabel = deviceLabel,
            appVersion = appVersion,
            speedPresetLabel = speedPresetLabel,
            engineLabel = engineLabel,
            driverLabel = driverLabel,
            resolutionScale = resolutionScale,
            thirtyFpsRaces = thirtyFpsRaces,
            simplerKarts = simplerKarts,
            liveRaceFps = liveRaceFps,
        )
    }

    internal fun parse(
        consoleText: String,
        healthText: String,
        deviceLabel: String,
        appVersion: String,
        speedPresetLabel: String,
        engineLabel: String,
        driverLabel: String,
        resolutionScale: Float,
        thirtyFpsRaces: Boolean,
        simplerKarts: Boolean,
        liveRaceFps: Float? = null,
    ): Snapshot {
        val perfFpsValues = mutableListOf<Double>()
        val perfP95Values = mutableListOf<Double>()
        val diagFpsValues = mutableListOf<Double>()
        val diagP95Values = mutableListOf<Double>()
        val cpuMsValues = mutableListOf<Double>()
        val occValues = mutableListOf<Double>()

        for (rawLine in consoleText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.contains("KartPadPerf")) {
                PERF_FPS_RE.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?.takeIf { it > 0.0 && it <= 240.0 }?.let { perfFpsValues += it }
                PERF_P95_RE.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?.takeIf { it > 0.0 && it <= 2000.0 }?.let { perfP95Values += it }
            } else if (line.contains("KartPadCPU")) {
                CPU_MS_RE.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?.takeIf { it > 0.0 && it <= 1000.0 }?.let { cpuMsValues += it }
                CPU_OCC_RE.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?.takeIf { it in 0.0..100.0 }?.let { occValues += it }
            } else if (line.contains("[KartPadDiagnostic]") && line.contains("\"kind\":\"frame\"")) {
                val jsonStart = line.indexOf('{')
                if (jsonStart >= 0) {
                    runCatching { JSONObject(line.substring(jsonStart)) }.getOrNull()?.let { obj ->
                        val fps = obj.optDouble("fps", Double.NaN)
                        if (fps.isFinite() && fps > 0.0 && fps <= 240.0) diagFpsValues += fps
                        val p95 = obj.optDouble("p95_ms", Double.NaN)
                        if (p95.isFinite() && p95 > 0.0 && p95 <= 2000.0) diagP95Values += p95
                    }
                }
            }
        }
        // Prefer KartPadPerf samples; only fall back to diagnostic JSON frame lines when absent
        // so each reporting window is not double-counted.
        val fpsValues = (if (perfFpsValues.isNotEmpty()) perfFpsValues else diagFpsValues).toMutableList()
        val p95Values = if (perfP95Values.isNotEmpty()) perfP95Values else diagP95Values

        if (liveRaceFps != null && liveRaceFps.isFinite() && liveRaceFps > 0f && liveRaceFps <= 240f) {
            fpsValues += liveRaceFps.toDouble()
        }

        // Focus on the most recent window (up to 12 telemetry samples).
        val recentFps = fpsValues.takeLast(12)
        val recentP95 = p95Values.takeLast(12)
        val recentCpu = cpuMsValues.takeLast(12)
        val recentOcc = occValues.takeLast(12)

        val avgFps = recentFps.takeIf { it.isNotEmpty() }?.average()
        val p95Ms = recentP95.takeIf { it.isNotEmpty() }?.average()
        val cpuMs = recentCpu.takeIf { it.isNotEmpty() }?.average()
        val occPct = recentOcc.takeIf { it.isNotEmpty() }?.average()

        var minMhz: Long? = null
        var maxMhz: Long? = null
        var thermalStatus: Int? = null
        var batteryC: Double? = null
        var totalRamMib: Long? = null
        var availRamMib: Long? = null

        val healthLines = healthText.lineSequence().map { it.trim() }.filter { it.startsWith("{") }.toList().takeLast(12)
        for (line in healthLines) {
            val obj = runCatching { JSONObject(line) }.getOrNull() ?: continue
            if (!obj.isNull("thermal_status")) thermalStatus = obj.optInt("thermal_status")
            if (!obj.isNull("battery_c")) batteryC = obj.optDouble("battery_c")
            if (!obj.isNull("device_ram_mib")) totalRamMib = obj.optLong("device_ram_mib")
            if (!obj.isNull("available_ram_mib")) availRamMib = obj.optLong("available_ram_mib")
            val clocks = obj.optJSONArray("cpu_mhz")
            if (clocks != null) {
                for (i in 0 until clocks.length()) {
                    if (clocks.isNull(i)) continue
                    val mhz = clocks.optLong(i, -1L)
                    if (mhz > 0L) {
                        minMhz = minMhz?.let { minOf(it, mhz) } ?: mhz
                        maxMhz = maxMhz?.let { maxOf(it, mhz) } ?: mhz
                    }
                }
            }
        }

        val effectiveFrameMs = cpuMs ?: avgFps?.takeIf { it > 0.0 }?.let { 1000.0 / it }
        val recommendation = recommend(
            cpuMsPerFrame = cpuMs,
            avgFps = avgFps,
            thirtyFpsRaces = thirtyFpsRaces,
            thermalStatus = thermalStatus,
        )

        val headline = when {
            effectiveFrameMs == null -> "No race timing recorded yet"
            cpuMs != null && thirtyFpsRaces -> {
                if (cpuMs <= TARGET_30_MS) {
                    String.format(
                        Locale.US,
                        "In 30 FPS Races mode, your phone needs about %.1f ms per presented frame (30 FPS budget is %.1f ms). Races are running smoothly at full game speed.",
                        cpuMs,
                        TARGET_30_MS,
                    )
                } else {
                    String.format(
                        Locale.US,
                        "In 30 FPS Races mode, your phone needs about %.1f ms per presented frame (30 FPS budget is %.1f ms). Lower render resolution or enable Simpler Computer Karts for smoother races.",
                        cpuMs,
                        TARGET_30_MS,
                    )
                }
            }
            cpuMs != null -> {
                val expectedFps = (1000.0 / cpuMs).coerceIn(1.0, 60.0).roundToInt()
                when (recommendation) {
                    Recommendation.BEST_QUALITY -> String.format(
                        Locale.US,
                        "Your phone needs about %.1f ms per frame (60 FPS needs %.1f ms). Plenty of headroom for 60 FPS.",
                        cpuMs,
                        TARGET_60_MS,
                    )
                    Recommendation.BALANCED -> String.format(
                        Locale.US,
                        "Your phone needs about %.1f ms per frame (60 FPS needs %.1f ms). Balanced keeps 60 FPS steadier.",
                        cpuMs,
                        TARGET_60_MS,
                    )
                    Recommendation.SMOOTHEST -> String.format(
                        Locale.US,
                        "Your phone needs about %.1f ms per frame (60 FPS needs %.1f ms). Expect about %d FPS at 60 FPS mode; Smoothest (30 FPS Races + Simpler Computer Karts) will keep races smooth.",
                        cpuMs,
                        TARGET_60_MS,
                        expectedFps,
                    )
                    Recommendation.NEED_SAMPLE -> "No race timing recorded yet"
                }
            }
            avgFps != null && thirtyFpsRaces -> if (avgFps >= 28.5) {
                String.format(
                    Locale.US,
                    "In 30 FPS Races mode, recent sessions averaged %.1f FPS. Races are holding smooth 30 FPS at full game speed.",
                    avgFps,
                )
            } else {
                String.format(
                    Locale.US,
                    "In 30 FPS Races mode, recent sessions averaged %.1f FPS. Lower render resolution or enable Simpler Computer Karts for steadier racing.",
                    avgFps,
                )
            }
            avgFps != null -> when (recommendation) {
                Recommendation.BEST_QUALITY -> String.format(
                    Locale.US,
                    "Recent sessions averaged %.1f FPS. This phone is holding full speed.",
                    avgFps,
                )
                Recommendation.BALANCED -> String.format(
                    Locale.US,
                    "Recent sessions averaged %.1f FPS. Balanced (Simpler Computer Karts) helps keep 60 FPS steady.",
                    avgFps,
                )
                Recommendation.SMOOTHEST -> String.format(
                    Locale.US,
                    "Recent sessions averaged %.1f FPS. Switch Speed to Smoothest (30 FPS Races + Simpler Computer Karts) for steady full-speed racing.",
                    avgFps,
                )
                Recommendation.NEED_SAMPLE -> "No race timing recorded yet"
            }
            else -> "No race timing recorded yet"
        }

        val detailLines = mutableListOf<String>()
        detailLines += headline
        detailLines += ""
        if (avgFps != null) {
            val fpsPart = String.format(Locale.US, "Recent FPS: %.1f", avgFps)
            val p95Part = p95Ms?.let { String.format(Locale.US, " · p95 %.1f ms", it) }.orEmpty()
            detailLines += "$fpsPart$p95Part (${recentFps.size} sample${if (recentFps.size == 1) "" else "s"})"
        } else {
            detailLines += "Start a race or let the title demo run for ~15 seconds, then check again to measure frame time."
        }
        if (cpuMs != null) {
            val occPart = occPct?.let { String.format(Locale.US, " (main thread %.0f%% busy)", it) }.orEmpty()
            detailLines += String.format(Locale.US, "Game CPU: %.1f ms/frame%s", cpuMs, occPart)
        }
        if (minMhz != null && maxMhz != null) {
            detailLines += "CPU clocks: $minMhz–$maxMhz MHz"
        }
        val thermalText = thermalLabel(thermalStatus)
        val tempPart = batteryC?.let { String.format(Locale.US, " (%.1f °C)", it) }.orEmpty()
        detailLines += "Thermal: $thermalText$tempPart"
        if (totalRamMib != null) {
            val availPart = availRamMib?.let { " ($it MiB free)" }.orEmpty()
            detailLines += "Memory: $totalRamMib MiB$availPart"
        }
        detailLines += String.format(
            Locale.US,
            "Current settings: %s · %s · %.2fx · %s",
            speedPresetLabel,
            engineLabel,
            resolutionScale,
            driverLabel,
        )
        detailLines += "Suggested Speed: ${recommendation.label}"
        if ((thermalStatus != null && thermalStatus >= 2) || (batteryC != null && batteryC >= 40.0)) {
            detailLines += "Thermal tip: Turn on Vulkan & Driver Options → Thermal Resolution Scaling for long sessions."
        }

        val clipParts = mutableListOf<String>()
        clipParts += "KartPad $appVersion"
        clipParts += sanitizeToken(deviceLabel)
        avgFps?.let { clipParts += String.format(Locale.US, "fps=%.1f", it) }
        cpuMs?.let { clipParts += String.format(Locale.US, "cpu=%.1fms", it) }
        p95Ms?.let { clipParts += String.format(Locale.US, "p95=%.1fms", it) }
        if (minMhz != null && maxMhz != null) clipParts += "clk=${minMhz}-${maxMhz}MHz"
        clipParts += "thermal=$thermalText"
        batteryC?.let { clipParts += String.format(Locale.US, "batt=%.1fC", it) }
        totalRamMib?.let { clipParts += "ram=${it}MiB" }
        clipParts += "speed=${sanitizeToken(speedPresetLabel)}"
        clipParts += String.format(Locale.US, "res=%.2fx", resolutionScale)
        clipParts += "engine=${sanitizeToken(engineLabel)}"
        clipParts += "driver=${sanitizeToken(driverLabel)}"
        clipParts += "suggest=${sanitizeToken(recommendation.label)}"

        return Snapshot(
            fpsSamples = recentFps.size,
            avgFps = avgFps,
            p95Ms = p95Ms,
            cpuMsPerFrame = cpuMs,
            occupancyPct = occPct,
            minCpuMhz = minMhz,
            maxCpuMhz = maxMhz,
            thermalStatus = thermalStatus,
            batteryC = batteryC,
            totalRamMib = totalRamMib,
            availRamMib = availRamMib,
            speedPresetLabel = speedPresetLabel,
            engineLabel = engineLabel,
            driverLabel = driverLabel,
            resolutionScale = resolutionScale,
            thirtyFpsRaces = thirtyFpsRaces,
            simplerKarts = simplerKarts,
            recommendation = recommendation,
            headline = headline,
            detail = detailLines.joinToString("\n"),
            clipboardLine = clipParts.joinToString(" | "),
        )
    }

    internal fun recommend(
        cpuMsPerFrame: Double?,
        avgFps: Double?,
        thirtyFpsRaces: Boolean,
        thermalStatus: Int?,
    ): Recommendation {
        if (cpuMsPerFrame == null && avgFps == null) return Recommendation.NEED_SAMPLE
        if (cpuMsPerFrame != null) {
            if (thirtyFpsRaces) {
                return Recommendation.SMOOTHEST
            }
            return when {
                cpuMsPerFrame > TARGET_60_MS -> Recommendation.SMOOTHEST
                cpuMsPerFrame > 13.5 || (thermalStatus != null && thermalStatus >= 2) -> Recommendation.BALANCED
                else -> Recommendation.BEST_QUALITY
            }
        }
        val fps = avgFps ?: return Recommendation.NEED_SAMPLE
        return when {
            thirtyFpsRaces -> Recommendation.SMOOTHEST
            fps < 50.0 -> Recommendation.SMOOTHEST
            fps < 57.0 || (thermalStatus != null && thermalStatus >= 2) -> Recommendation.BALANCED
            else -> Recommendation.BEST_QUALITY
        }
    }

    internal fun thermalLabel(status: Int?): String = when (status) {
        null -> "unknown"
        0 -> "none"
        1 -> "light"
        2 -> "moderate"
        3 -> "severe"
        4 -> "critical"
        5 -> "emergency"
        6 -> "shutdown"
        else -> "status-$status"
    }

    private fun sanitizeToken(raw: String): String =
        raw.replace('\n', ' ').replace('\r', ' ').replace('|', '/').trim().ifEmpty { "unknown" }

    private fun latestConsoleLog(logsDir: File): File? {
        if (!logsDir.isDirectory) return null
        return logsDir.listFiles()
            ?.filter { it.isDirectory }
            ?.map { File(it, "console.log") }
            ?.filter { it.isFile }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun readTailText(file: File): String = runCatching {
        val length = file.length()
        if (length <= 0L) return@runCatching ""
        val readLen = minOf(length, MAX_TAIL_BYTES.toLong()).toInt()
        val buffer = ByteArray(readLen)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(length - readLen)
            raf.readFully(buffer)
        }
        String(buffer, Charsets.UTF_8)
    }.getOrDefault("")
}
