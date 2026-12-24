package dev.kartpad.android

import java.io.File
import java.nio.file.Files
import kotlin.math.abs

private fun assertEq(expected: Any?, actual: Any?, label: String) {
    if (expected != actual) {
        error("$label: expected=$expected actual=$actual")
    }
}

private fun assertNear(expected: Float, actual: Float, label: String, eps: Float = 0.001f) {
    if (abs(expected - actual) > eps) {
        error("$label: expected=$expected actual=$actual")
    }
}

fun main() {
    // 1. KartPadDisplayRefresh: slowest same-resolution mode covering targetFps.
    val modes = listOf(
        KartPadDisplayRefresh.ModeInfo(1, 1080, 2340, 60f),
        KartPadDisplayRefresh.ModeInfo(2, 1080, 2340, 90f),
        KartPadDisplayRefresh.ModeInfo(3, 1080, 2340, 120f),
        KartPadDisplayRefresh.ModeInfo(4, 1440, 3120, 60f),
    )
    assertEq(60, KartPadDisplayRefresh.targetFps(0), "default targetFps")
    assertEq(120, KartPadDisplayRefresh.targetFps(120), "beta 120 targetFps")
    assertEq(1, KartPadDisplayRefresh.pickMode(1080, 2340, 60, modes)?.modeId, "picks 60Hz over 120Hz for 60 FPS")
    assertEq(3, KartPadDisplayRefresh.pickMode(1080, 2340, 120, modes)?.modeId, "picks 120Hz for 120 FPS")
    assertEq(4, KartPadDisplayRefresh.pickMode(1440, 3120, 120, modes)?.modeId, "falls back to fastest same-res on 60Hz panel")
    assertEq(null, KartPadDisplayRefresh.pickMode(720, 1280, 60, modes), "null when no same-res mode")

    // 1b. KartPadDisplayRefresh.apply(): opt-in 60Hz lock + opt-in sustained perf, while 120 FPS still requests 120Hz.
    val fakeDisplay = android.view.Display().apply {
        mode = android.view.Display.Mode(3, 1080, 2340, 120f)
        supportedModes = arrayOf(
            android.view.Display.Mode(1, 1080, 2340, 60f),
            android.view.Display.Mode(2, 1080, 2340, 90f),
            android.view.Display.Mode(3, 1080, 2340, 120f),
        )
    }
    val fakeWindow = android.view.Window()
    val fakeActivity = object : android.app.Activity() {
        override val window: android.view.Window = fakeWindow
        override val display: android.view.Display = fakeDisplay
    }
    KartPadDisplayRefresh.resetForTest()
    KartPadDisplayRefresh.apply(fakeActivity, matchDisplayRefresh = false, activeFrameInterpolationFps = 0, sustainedPerformance = false)
    assertEq(0, fakeWindow.attributes.preferredDisplayModeId, "default leaves preferredDisplayModeId unset")
    assertEq(null, fakeWindow.lastSustainedPerformance, "default never invokes Power HAL setSustainedPerformanceMode on a fresh window")
    assertEq("system sustained=off", KartPadDisplayRefresh.reportState(), "default summary")

    // Beta 120 FPS Races still requests 120Hz display mode even when Match Display Refresh Rate is off.
    KartPadDisplayRefresh.apply(fakeActivity, matchDisplayRefresh = false, activeFrameInterpolationFps = 120, sustainedPerformance = false)
    assertEq(3, fakeWindow.attributes.preferredDisplayModeId, "120 FPS Races picks 120Hz mode even with matchDisplayRefresh=false")
    assertEq(null, fakeWindow.lastSustainedPerformance, "120 FPS Races still leaves Power HAL untouched when sustainedPerformance=false")
    assertEq("120Hz(mode=3) sustained=off", KartPadDisplayRefresh.reportState(), "120 FPS summary")

    // Opt-in 60Hz lock and sustained performance apply when explicitly enabled, then revert cleanly.
    KartPadDisplayRefresh.apply(fakeActivity, matchDisplayRefresh = true, activeFrameInterpolationFps = 0, sustainedPerformance = true)
    assertEq(1, fakeWindow.attributes.preferredDisplayModeId, "opt-in matchDisplayRefresh locks 60Hz")
    assertEq(true, fakeWindow.lastSustainedPerformance, "opt-in sustainedPerformance enabled")
    assertEq("60Hz(mode=1) sustained=on", KartPadDisplayRefresh.reportState(), "opt-in summary")

    // Activity/Window recreation (e.g. foldable fold/unfold or relaunch in same process) re-applies state to the new Window.
    val fakeWindow2 = android.view.Window()
    val fakeActivity2 = object : android.app.Activity() {
        override val window: android.view.Window = fakeWindow2
        override val display: android.view.Display = fakeDisplay
    }
    KartPadDisplayRefresh.apply(fakeActivity2, matchDisplayRefresh = true, activeFrameInterpolationFps = 0, sustainedPerformance = true)
    assertEq(1, fakeWindow2.attributes.preferredDisplayModeId, "recreated window receives matchDisplayRefresh mode")
    assertEq(true, fakeWindow2.lastSustainedPerformance, "recreated window receives sustainedPerformance hint")

    KartPadDisplayRefresh.apply(fakeActivity2, matchDisplayRefresh = false, activeFrameInterpolationFps = 0, sustainedPerformance = false)
    assertEq(0, fakeWindow2.attributes.preferredDisplayModeId, "disabling matchDisplayRefresh restores system mode")
    assertEq(false, fakeWindow2.lastSustainedPerformance, "disabling sustainedPerformance clears hint")
    assertEq("system sustained=off", KartPadDisplayRefresh.reportState(), "restored summary")

    // Foldable fold/unfold without Activity recreation: same Window, new physical display reusing modeId=1 (#637).
    val coverDisplay = android.view.Display().apply {
        displayId = 0
        mode = android.view.Display.Mode(1, 1080, 1272, 165f)
        supportedModes = arrayOf(
            android.view.Display.Mode(1, 1080, 1272, 60f),
            android.view.Display.Mode(2, 1080, 1272, 165f),
        )
    }
    val innerDisplay = android.view.Display().apply {
        displayId = 1
        mode = android.view.Display.Mode(1, 1224, 2912, 165f)
        supportedModes = arrayOf(
            android.view.Display.Mode(1, 1224, 2912, 60f),
            android.view.Display.Mode(2, 1224, 2912, 120f),
        )
    }
    val foldableWindow = android.view.Window()
    var activeFoldableDisplay = coverDisplay
    val foldableActivity = object : android.app.Activity() {
        override val window: android.view.Window = foldableWindow
        override val display: android.view.Display get() = activeFoldableDisplay
    }
    KartPadDisplayRefresh.resetForTest()
    KartPadDisplayRefresh.apply(foldableActivity, matchDisplayRefresh = true, activeFrameInterpolationFps = 0, sustainedPerformance = false)
    assertEq(1, foldableWindow.attributes.preferredDisplayModeId, "cover screen locks modeId=1")
    assertNear(60f, foldableWindow.attributes.preferredRefreshRate, "cover screen refreshRate")
    // Simulate unfolding without Activity recreation: modeId=1 on inner display must still re-apply.
    foldableWindow.attributes.preferredRefreshRate = 999f
    activeFoldableDisplay = innerDisplay
    KartPadDisplayRefresh.apply(foldableActivity, matchDisplayRefresh = true, activeFrameInterpolationFps = 0, sustainedPerformance = false)
    assertEq(1, foldableWindow.attributes.preferredDisplayModeId, "inner screen re-applies modeId=1")
    assertNear(60f, foldableWindow.attributes.preferredRefreshRate, "inner screen overwrote stale refreshRate despite same modeId")

    // Sustained Performance unsupported failure stays reported across subsequent apply() calls.
    val unsupportedWindow = android.view.Window().apply { throwOnSustained = true }
    val unsupportedActivity = object : android.app.Activity() {
        override val window: android.view.Window = unsupportedWindow
        override val display: android.view.Display = fakeDisplay
    }
    KartPadDisplayRefresh.resetForTest()
    KartPadDisplayRefresh.apply(unsupportedActivity, matchDisplayRefresh = false, activeFrameInterpolationFps = 0, sustainedPerformance = true)
    assertEq("system sustained=unsupported", KartPadDisplayRefresh.reportState(), "first unsupported call")
    KartPadDisplayRefresh.apply(unsupportedActivity, matchDisplayRefresh = false, activeFrameInterpolationFps = 0, sustainedPerformance = true)
    assertEq("system sustained=unsupported", KartPadDisplayRefresh.reportState(), "subsequent call preserves unsupported state")

    // 2. KartPadThermalScaler: hysteresis, non-destructive scaling, and disable reset.
    KartPadThermalScaler.resetForTest()
    assertNear(2.0f, KartPadThermalScaler.effectiveScale(2.0f), "disabled preserves user scale")
    assertEq(false, KartPadThermalScaler.recordHeadroom(1.05f), "disabled ignores hot headroom")

    KartPadThermalScaler.setEnabled(true)
    assertEq(false, KartPadThermalScaler.recordHeadroom(Float.NaN), "NaN headroom ignored")
    assertEq(false, KartPadThermalScaler.recordHeadroom(0f), "zero headroom ignored")
    assertEq(false, KartPadThermalScaler.recordHeadroom(0.90f), "hold band stays at 1.0")
    assertNear(2.0f, KartPadThermalScaler.effectiveScale(2.0f), "still 2.0x in hold band")

    assertEq(true, KartPadThermalScaler.recordHeadroom(0.96f), "step 1 at >=0.95")
    assertNear(0.85f, KartPadThermalScaler.currentFactor(), "step 1 factor")
    assertNear(1.70f, KartPadThermalScaler.effectiveScale(2.0f), "effectiveScale 2.0 * 0.85")

    assertEq(true, KartPadThermalScaler.recordHeadroom(1.02f), "step 2")
    assertNear(0.70f, KartPadThermalScaler.currentFactor(), "step 2 factor")
    assertEq(true, KartPadThermalScaler.recordHeadroom(1.10f), "step 3")
    assertNear(0.55f, KartPadThermalScaler.currentFactor(), "step 3 factor")
    assertEq(false, KartPadThermalScaler.recordHeadroom(1.20f), "already at min step")
    assertNear(0.55f, KartPadThermalScaler.effectiveScale(1.0f), "1.0x scaled to 0.55x")
    assertNear(0.50f, KartPadThermalScaler.effectiveScale(0.75f), "clamps at 0.50 floor")

    // Recovery requires 3 consecutive cool samples <= 0.85.
    assertEq(false, KartPadThermalScaler.recordHeadroom(0.80f), "cool sample 1")
    assertEq(false, KartPadThermalScaler.recordHeadroom(0.82f), "cool sample 2")
    assertEq(false, KartPadThermalScaler.recordHeadroom(0.90f), "hold band resets cool counter")
    assertEq(false, KartPadThermalScaler.recordHeadroom(0.75f), "cool sample 1 after reset")
    assertEq(false, KartPadThermalScaler.recordHeadroom(0.75f), "cool sample 2 after reset")
    assertEq(true, KartPadThermalScaler.recordHeadroom(0.75f), "cool sample 3 steps back up")
    assertNear(0.70f, KartPadThermalScaler.currentFactor(), "recovered to step 2")

    // Disabling snaps back to 1.0 immediately.
    assertEq(true, KartPadThermalScaler.setEnabled(false), "disable triggers restore")
    assertNear(1.0f, KartPadThermalScaler.currentFactor(), "factor restored on disable")
    assertNear(2.0f, KartPadThermalScaler.effectiveScale(2.0f), "user scale restored on disable")
    assertEq("Needs Android 12 or newer (this device is API 30).", KartPadThermalScaler.menuDetail(false, 30), "API 30 message")

    // 3. KartPadVulkanOptions: Config.toml [video] booleans & shader cache cleanup.
    val root = Files.createTempDirectory("kartpad-vulkan-opts-").toFile()
    try {
        val filesDir = File(root, "files").apply { mkdirs() }
        val cacheDir = File(root, "cache").apply { mkdirs() }

        // Defaults when Config.toml does not exist yet.
        assertEq(true, KartPadVulkanOptions.skipUnreadyPipelines(filesDir), "default skip_unready_pipelines")
        assertEq(true, KartPadVulkanOptions.disableCopyFilter(filesDir), "default disable_copy_filter")

        // Write into a pre-existing Config.toml with multiple sections.
        val config = File(filesDir, "KartPad/Config.toml").apply { parentFile.mkdirs() }
        config.writeText(
            """
            [audio]
            skip_unready_pipelines = false
            volume = 0.8

            [video]
            widescreen = true
            skip_unready_pipelines = true

            [paths]
            retro_rewind_root = "RetroRewind/RetroRewind6"
            """.trimIndent() + "\n"
        )
        assertEq(true, KartPadVulkanOptions.setSkipUnreadyPipelines(filesDir, false), "write skip=false")
        assertEq(false, KartPadVulkanOptions.skipUnreadyPipelines(filesDir), "read skip=false")
        assertEq(true, KartPadVulkanOptions.setDisableCopyFilter(filesDir, false), "insert disable_copy_filter=false")
        assertEq(false, KartPadVulkanOptions.disableCopyFilter(filesDir), "read disable_copy_filter=false")
        val text = config.readText()
        assertEq(true, text.contains("retro_rewind_root = \"RetroRewind/RetroRewind6\""), "paths section preserved")
        assertEq(true, text.contains("volume = 0.8"), "audio section preserved")

        // Cache inspection and selective vs full clearing.
        val kpCache = File(cacheDir, "KartPad").apply { mkdirs() }
        File(kpCache, "dawn_cache.db").writeBytes(ByteArray(2048))
        File(kpCache, "dawn_cache.db-wal").writeBytes(ByteArray(1024))
        File(kpCache, "pipeline_cache.db").writeBytes(ByteArray(4096))
        val activeMarker = File(kpCache, "precompile_batches.active").apply { writeText("active") }
        val legacyMarker = File(filesDir, "KartPad/precompile_batches.active").apply { writeText("legacy") }

        val stats = KartPadVulkanOptions.inspectCaches(cacheDir)
        assertEq(3072L, stats.vulkanBytes, "vulkanBytes")
        assertEq(4096L, stats.shaderListBytes, "shaderListBytes")
        assertEq("3 KB", KartPadVulkanOptions.formatBytes(stats.vulkanBytes), "formatBytes KB")

        val clearedVulkan = KartPadVulkanOptions.clearVulkanDriverCache(cacheDir)
        assertEq(2, clearedVulkan, "cleared 2 dawn files")
        assertEq(true, File(kpCache, "pipeline_cache.db").isFile, "pipeline_cache.db preserved")
        assertEq(true, activeMarker.isFile, "cache marker preserved")
        assertEq(true, legacyMarker.isFile, "legacy marker preserved")

        val clearedAll = KartPadVulkanOptions.clearAllShaderCaches(cacheDir, filesDir)
        assertEq(3, clearedAll, "cleared pipeline_cache.db + cache marker + legacy marker")
        assertEq(false, activeMarker.exists(), "cache precompile marker removed")
        assertEq(false, legacyMarker.exists(), "legacy precompile marker removed")
        assertEq(0L, KartPadVulkanOptions.inspectCaches(cacheDir).totalBytes, "all caches cleared")
    } finally {
        root.deleteRecursively()
    }

    // 4. KartPadGpuDriverCatalog: Adreno 750 / 619 / 8xx smart curation.
    val adreno750 = KartPadPhoneAdvice.Gpu("Adreno (TM) 750", "OpenGL ES 3.2 V@0762.36 (GIT@abc)")
    val sources750 = KartPadGpuDriverCatalog.curateSources(adreno750)
    assertEq(KartPadGpuDriverCatalog.SOURCE_MR_PURPLE, sources750.first().source.id, "Adreno 750 recommends Mr. Purple first")
    assertEq(true, sources750.first().recommended, "Adreno 750 recommended flag")

    val assets750 = KartPadGpuDriverCatalog.curateAssets(
        adreno750,
        KartPadGpuDriverCatalog.SOURCE_MR_PURPLE,
        listOf(
            KartPadGpuDriverCatalog.ReleaseAsset("Turnip-T29.zip", "T29", "2026-09-01", "https://example/t29.zip"),
            KartPadGpuDriverCatalog.ReleaseAsset("Turnip-T30.adpkg.zip", "T30", "2026-10-01", "https://example/t30.zip"),
        ),
    )
    assertEq("Turnip-T30.adpkg.zip", assets750.first().asset.name, "T30 sorted to top for Adreno 750")
    assertEq(true, assets750.first().badge?.contains("S24 Ultra") == true, "T30 S24 Ultra badge")

    val warnV32 = KartPadGpuDriverCatalog.curateAssets(
        adreno750,
        KartPadGpuDriverCatalog.SOURCE_WHITEBELYASH,
        listOf(
            KartPadGpuDriverCatalog.ReleaseAsset("turnip_v32.zip", "Mainline v32", "2026-10-02", "https://example/v32.zip"),
            KartPadGpuDriverCatalog.ReleaseAsset("turnip_v31.zip", "Mainline v31", "2026-09-15", "https://example/v31.zip"),
        ),
    )
    assertEq("turnip_v31.zip", warnV32.first().asset.name, "v32 deprioritized behind v31 on Adreno 750")
    assertEq(true, warnV32.last().warning?.contains("froze") == true, "v32 freeze warning")

    val adreno619 = KartPadPhoneAdvice.Gpu("Adreno (TM) 619", "OpenGL ES 3.2 V@0762.0")
    val sources619 = KartPadGpuDriverCatalog.curateSources(adreno619)
    assertEq(KartPadGpuDriverCatalog.SOURCE_K11MCH1, sources619.first().source.id, "Adreno 619 recommends K11MCH1 first")

    // Adreno 720 (Honor 400 / Snapdragon 7 Gen 3) promotes Mr. Purple first and K11MCH1 second with a710/a720 guidance.
    val adreno720 = KartPadPhoneAdvice.Gpu("Adreno (TM) 720", "OpenGL ES 3.2 V@0786.10")
    val sources720 = KartPadGpuDriverCatalog.curateSources(adreno720)
    assertEq(KartPadGpuDriverCatalog.SOURCE_MR_PURPLE, sources720[0].source.id, "Adreno 720 recommends Mr. Purple first")
    assertEq(KartPadGpuDriverCatalog.SOURCE_K11MCH1, sources720[1].source.id, "Adreno 720 recommends K11MCH1 second")
    assertEq(true, sources720[1].recommended && sources720[1].badge?.contains("a710/a720") == true, "Adreno 720 K11MCH1 badge")
    val assets720 = KartPadGpuDriverCatalog.curateAssets(
        adreno720,
        KartPadGpuDriverCatalog.SOURCE_K11MCH1,
        listOf(
            KartPadGpuDriverCatalog.ReleaseAsset("qualcomm-v805.zip", "Qualcomm v805", "2026-10-01", "https://example/q.zip"),
            KartPadGpuDriverCatalog.ReleaseAsset("turnip_v25_a720.adpkg.zip", "Turnip v25 a720", "2026-10-05", "https://example/t720.zip"),
        ),
    )
    assertEq("turnip_v25_a720.adpkg.zip", assets720.first().asset.name, "a720 Turnip sorted first for Adreno 720")
    assertEq(true, assets720.first().badge?.contains("Adreno 720") == true, "Adreno 720 asset badge")

    val header = KartPadGpuDriverCatalog.headerSummary(adreno750, "Turnip T30", null)
    assertEq(true, header.contains("Adreno 750") && header.contains("Active: Turnip T30"), "header summary")

    // 5. KartPadThermalNotice: heat warning threshold, scaling-aware copy, and 10-minute cooldown.
    KartPadThermalNotice.resetForTest()
    assertEq(null, KartPadThermalNotice.messageForThermalStatus(1, false, 100, 1_000L), "light thermal status stays quiet")
    val warnOff = KartPadThermalNotice.messageForThermalStatus(2, false, 100, 2_000L)
    assertEq(true, warnOff?.contains("Thermal Resolution Scaling") == true, "moderate status suggests Thermal Resolution Scaling when off")
    assertEq(null, KartPadThermalNotice.messageForThermalStatus(3, false, 100, 5_000L), "cooldown suppresses repeated heat warnings")
    assertEq(null, KartPadThermalNotice.messageForScaleStepDown(85, 6_000L), "cooldown also suppresses scale-down notice")
    val afterCooldown = KartPadThermalNotice.messageForScaleStepDown(85, 2_000L + KartPadThermalNotice.COOLDOWN_MS)
    assertEq(true, afterCooldown?.contains("85%") == true, "scale-down notice fires after cooldown")
    KartPadThermalNotice.resetForTest()
    val warnOnScaled = KartPadThermalNotice.messageForThermalStatus(3, true, 70, 10_000L)
    assertEq(true, warnOnScaled?.contains("70%") == true, "severe status reports active lowered scale")

    println("VulkanDriverOptionsTests OK")
}
