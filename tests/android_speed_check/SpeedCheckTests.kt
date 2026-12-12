package dev.kartpad.android

import android.view.Surface
import java.io.File

private fun assertEq(expected: Any?, actual: Any?, label: String) {
    check(expected == actual) { "$label: expected <$expected> but got <$actual>" }
}

private fun assertTrue(condition: Boolean, label: String) {
    check(condition) { label }
}

fun main() {
    // 1. KartPadSurfaceFrameRate: 60 Hz default, 120 Hz on Beta 120 FPS, API gating & dedup.
    KartPadSurfaceFrameRate.resetForTest()
    assertEq(60f, KartPadSurfaceFrameRate.targetHz(0), "default targetHz")
    assertEq(60f, KartPadSurfaceFrameRate.targetHz(60), "60 fps targetHz")
    assertEq(120f, KartPadSurfaceFrameRate.targetHz(120), "120 fps targetHz")

    val surface = Surface(valid = true)
    assertEq("unsupported_api", KartPadSurfaceFrameRate.apply(surface, 29, 60f), "API 29 unsupported")
    assertEq(0, surface.calls.size, "no calls on API 29")

    assertEq("60Hz", KartPadSurfaceFrameRate.apply(surface, 30, 60f), "API 30 applies 60Hz")
    assertEq(1, surface.calls.size, "one call on API 30")
    assertEq("60Hz", KartPadSurfaceFrameRate.apply(surface, 30, 60f), "dedup same rate")
    assertEq(1, surface.calls.size, "dedup skipped second call")

    assertEq("120Hz", KartPadSurfaceFrameRate.apply(surface, 35, 120f), "API 35 upgrades to 120Hz")
    assertEq(2, surface.calls.size, "second call on rate change")
    assertEq(Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS, surface.calls.last().third, "API 35 seamless strategy")

    assertEq("120Hz", KartPadSurfaceFrameRate.apply(surface, 35, 120f, force = true), "force re-applies")
    assertEq(3, surface.calls.size, "force invokes setFrameRate")

    val invalid = Surface(valid = false)
    assertEq("invalid_surface", KartPadSurfaceFrameRate.apply(invalid, 35, 60f), "invalid surface skipped")

    // 2. KartPadSpeedCheck: slow phone (Helio G99 / Mali-G52 style) recommends Smoothest.
    val slowConsole = """
        [KartPadPerf] frames=600 fps=28.40 effective=28.40 p50_ms=34.80 p95_ms=42.10 p99_ms=48.00 pipelines_queued=0 pipelines_created=210 window_samples=300 worst_ms=55.00 jitter_ms=3.10 resolution_scale=1.00
        [KartPadCPU] main_thread_occupancy_pct=96.4 interval_s=10.000 interval_presents=284 main_cpu_ms_per_present=33.900
    """.trimIndent()
    val slowHealth = """
        {"thermal_status":1,"battery_c":38.2,"device_ram_mib":4096,"available_ram_mib":950,"cpu_mhz":[1200,1800,2000,2000]}
    """.trimIndent()
    val slow = KartPadSpeedCheck.parse(
        consoleText = slowConsole,
        healthText = slowHealth,
        deviceLabel = "Xiaomi Redmi 14C",
        appVersion = "0.8.13 (279)",
        speedPresetLabel = "Best Quality",
        engineLabel = "Classic (Vulkan)",
        driverLabel = "Phone's driver",
        resolutionScale = 1.0f,
        thirtyFpsRaces = false,
        simplerKarts = false,
    )
    assertEq(KartPadSpeedCheck.Recommendation.SMOOTHEST, slow.recommendation, "slow phone recommends Smoothest")
    assertTrue(slow.headline.contains("33.9 ms"), "headline names cpu ms")
    assertTrue(slow.headline.contains("Smoothest"), "headline suggests Smoothest")
    assertTrue(slow.detail.contains("CPU clocks: 1200–2000 MHz"), "detail shows clock range")
    assertTrue(slow.detail.contains("Thermal: light (38.2 °C)"), "detail shows thermal + temp")
    assertTrue(slow.clipboardLine.contains("cpu=33.9ms") && slow.clipboardLine.contains("suggest=Smoothest"), "clipboard line formatted")

    // 3. Fast phone with plenty of headroom recommends Best Quality.
    val fastConsole = """
        [KartPadPerf] frames=1200 fps=59.95 effective=59.95 p50_ms=16.67 p95_ms=17.40 p99_ms=18.20 pipelines_queued=0 pipelines_created=240 window_samples=300 worst_ms=20.00 jitter_ms=0.40 resolution_scale=2.00
        [KartPadCPU] main_thread_occupancy_pct=52.0 interval_s=10.000 interval_presents=600 main_cpu_ms_per_present=8.600
    """.trimIndent()
    val fastHealth = """
        {"thermal_status":0,"battery_c":33.0,"device_ram_mib":12288,"available_ram_mib":5400,"cpu_mhz":[1600,2400,3100]}
    """.trimIndent()
    val fast = KartPadSpeedCheck.parse(
        consoleText = fastConsole,
        healthText = fastHealth,
        deviceLabel = "Samsung S24 Ultra",
        appVersion = "0.8.13 (279)",
        speedPresetLabel = "Best Quality",
        engineLabel = "Classic (Vulkan)",
        driverLabel = "Turnip T30",
        resolutionScale = 2.0f,
        thirtyFpsRaces = false,
        simplerKarts = false,
    )
    assertEq(KartPadSpeedCheck.Recommendation.BEST_QUALITY, fast.recommendation, "fast phone recommends Best Quality")

    // 4. Thermal throttling pushes borderline phone toward Balanced.
    val warm = KartPadSpeedCheck.parse(
        consoleText = fastConsole,
        healthText = """{"thermal_status":2,"battery_c":42.5,"device_ram_mib":8192,"available_ram_mib":2500,"cpu_mhz":[900,1500]}""",
        deviceLabel = "Samsung S25",
        appVersion = "0.8.13 (279)",
        speedPresetLabel = "Best Quality",
        engineLabel = "Classic (Vulkan)",
        driverLabel = "Phone's driver",
        resolutionScale = 1.0f,
        thirtyFpsRaces = false,
        simplerKarts = false,
    )
    assertEq(KartPadSpeedCheck.Recommendation.BALANCED, warm.recommendation, "moderate thermal recommends Balanced")

    // 5. Empty logs report honestly without inventing numbers.
    val empty = KartPadSpeedCheck.parse(
        consoleText = "",
        healthText = "",
        deviceLabel = "Pixel 9",
        appVersion = "0.8.13 (279)",
        speedPresetLabel = "Best Quality",
        engineLabel = "Classic (Vulkan)",
        driverLabel = "Phone's driver",
        resolutionScale = 1.0f,
        thirtyFpsRaces = false,
        simplerKarts = false,
    )
    assertEq(KartPadSpeedCheck.Recommendation.NEED_SAMPLE, empty.recommendation, "empty logs need sample")
    assertEq(0, empty.fpsSamples, "empty fpsSamples")
    assertTrue(empty.headline.contains("No race timing"), "honest empty headline")

    // 6. Filesystem evaluate() picks newest session console.log.
    val tempRoot = File(System.getProperty("java.io.tmpdir"), "kp-speed-check-${System.nanoTime()}")
    val oldDir = File(tempRoot, "KartPad/Logs/session-old").apply { mkdirs() }
    val newDir = File(tempRoot, "KartPad/Logs/session-new").apply { mkdirs() }
    val oldLog = File(oldDir, "console.log").apply {
        writeText("[KartPadPerf] fps=20.00 p95_ms=50.00\n")
        setLastModified(1_000_000L)
    }
    val newLog = File(newDir, "console.log").apply {
        writeText("[KartPadPerf] fps=59.50 p95_ms=17.00\n[KartPadCPU] main_cpu_ms_per_present=10.200 main_thread_occupancy_pct=60.0\n")
        setLastModified(2_000_000L)
    }
    check(oldLog.isFile && newLog.isFile)
    val evalResult = KartPadSpeedCheck.evaluate(
        filesDir = tempRoot,
        deviceLabel = "Test Phone",
        appVersion = "0.8.13 (279)",
        speedPresetLabel = "Best Quality",
        engineLabel = "Classic (Vulkan)",
        driverLabel = "Phone's driver",
        resolutionScale = 1.0f,
        thirtyFpsRaces = false,
        simplerKarts = false,
    )
    assertEq(KartPadSpeedCheck.Recommendation.BEST_QUALITY, evalResult.recommendation, "picks newest console.log")
    tempRoot.deleteRecursively()

    println("SpeedCheck and SurfaceFrameRate JVM tests passed.")
}
