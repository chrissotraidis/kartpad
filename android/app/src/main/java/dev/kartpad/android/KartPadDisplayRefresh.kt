package dev.kartpad.android

import android.app.Activity
import android.os.Build
import android.util.Log

/**
 * Matches the Android window's display mode to the game's actual output frame rate (60 Hz
 * normally, or 120 Hz when Beta 120 FPS Races is active) and requests Android's sustained
 * performance mode for long play sessions (#566, #554, #339).
 *
 * Adapted from DriftDroid's MainActivity.kt (github.com/dorPXP/driftdroid, commit 63d48fa,
 * GPL-3.0). Pairing preferredDisplayModeId with Surface.setFrameRate keeps 120 Hz phones from
 * running the display pipeline twice as fast for 60 FPS races, reducing heat and throttling.
 */
internal object KartPadDisplayRefresh {
    private const val TAG = "KartPadDisplayRefresh"
    private const val REFRESH_RATE_EPSILON = 0.5f

    data class ModeInfo(
        val modeId: Int,
        val width: Int,
        val height: Int,
        val refreshRate: Float,
    )

    @Volatile
    private var lastWindowIdentity: Int? = null

    @Volatile
    private var lastDisplayKey: String? = null

    @Volatile
    private var lastModeId: Int? = null

    @Volatile
    private var lastModeHz: Int = 0

    @Volatile
    private var lastTargetFps: Int = 0

    @Volatile
    private var lastSustained: Boolean? = null

    @Volatile
    private var lastSustainedUnsupported: Boolean = false

    @Volatile
    private var lastSummary: String = "unapplied"

    /**
     * Picks the slowest same-resolution display mode that still covers [targetFps]. Falls back to
     * the fastest same-resolution mode when no mode reaches [targetFps] (e.g. 120 FPS on 60 Hz).
     */
    fun pickMode(
        currentWidth: Int,
        currentHeight: Int,
        targetFps: Int,
        modes: List<ModeInfo>,
    ): ModeInfo? {
        val sameSize = modes.filter { it.width == currentWidth && it.height == currentHeight && it.refreshRate > 0f }
        if (sameSize.isEmpty()) return null
        val threshold = targetFps.toFloat() - REFRESH_RATE_EPSILON
        return sameSize.filter { it.refreshRate >= threshold }.minByOrNull { it.refreshRate }
            ?: sameSize.maxByOrNull { it.refreshRate }
    }

    fun targetFps(activeFrameInterpolationFps: Int): Int =
        if (activeFrameInterpolationFps >= 120) 120 else 60

    fun reportState(): String = lastSummary

    internal fun resetForTest() {
        lastWindowIdentity = null
        lastDisplayKey = null
        lastModeId = null
        lastModeHz = 0
        lastTargetFps = 0
        lastSustained = null
        lastSustainedUnsupported = false
        lastSummary = "unapplied"
    }

    fun apply(
        activity: Activity,
        matchDisplayRefresh: Boolean,
        activeFrameInterpolationFps: Int,
        sustainedPerformance: Boolean,
    ) {
        val window = activity.window ?: return
        val windowIdentity = System.identityHashCode(window)
        if (lastWindowIdentity != windowIdentity) {
            lastWindowIdentity = windowIdentity
            lastDisplayKey = null
            lastModeId = null
            lastModeHz = 0
            lastTargetFps = 0
            lastSustained = null
            lastSustainedUnsupported = false
        }

        if (lastSustained != sustainedPerformance) {
            val shouldInvokePowerHal = sustainedPerformance || lastSustained == true
            lastSustained = sustainedPerformance
            lastSustainedUnsupported = false
            if (shouldInvokePowerHal) {
                runCatching {
                    window.setSustainedPerformanceMode(sustainedPerformance)
                }.onFailure { error ->
                    lastSustainedUnsupported = true
                    Log.w(TAG, "setSustainedPerformanceMode($sustainedPerformance) failed: ${error.message}")
                }
            }
        }
        val sustainedState = when {
            lastSustainedUnsupported -> "unsupported"
            sustainedPerformance -> "on"
            else -> "off"
        }

        val requestMode = matchDisplayRefresh || activeFrameInterpolationFps >= 120
        val modePart = if (!requestMode) {
            if (lastModeId != 0) {
                runCatching {
                    val attrs = window.attributes
                    if (attrs.preferredDisplayModeId != 0 || attrs.preferredRefreshRate != 0f) {
                        attrs.preferredDisplayModeId = 0
                        attrs.preferredRefreshRate = 0f
                        window.attributes = attrs
                    }
                    lastModeId = 0
                    lastModeHz = 0
                    lastTargetFps = 0
                    lastDisplayKey = null
                }
            }
            "system"
        } else {
            val target = targetFps(activeFrameInterpolationFps)
            var currentDisplayKey: String? = null
            var reusedCachedMode = false
            val chosen = runCatching {
                @Suppress("DEPRECATION")
                val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    activity.display
                } else {
                    activity.windowManager.defaultDisplay
                }
                val current = display?.mode ?: return@runCatching null
                // Foldable cover/inner panels can reuse numeric modeId=1 on different displays
                // without recreating the Activity; include displayId + physical dimensions (#637).
                currentDisplayKey = "${display.displayId}:${current.physicalWidth}x${current.physicalHeight}"
                val cachedModeId = lastModeId
                if (cachedModeId != null && cachedModeId != 0 &&
                    lastDisplayKey == currentDisplayKey && lastTargetFps == target
                ) {
                    reusedCachedMode = true
                    return@runCatching null
                }
                val supported = display.supportedModes.map {
                    ModeInfo(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate)
                }
                pickMode(current.physicalWidth, current.physicalHeight, target, supported)
            }.getOrNull()

            if (reusedCachedMode) {
                "${lastModeHz}Hz(mode=${lastModeId})"
            } else if (chosen != null) {
                if (lastModeId != chosen.modeId || lastDisplayKey != currentDisplayKey || lastTargetFps != target) {
                    runCatching {
                        val attrs = window.attributes
                        attrs.preferredDisplayModeId = chosen.modeId
                        attrs.preferredRefreshRate = chosen.refreshRate
                        window.attributes = attrs
                        lastModeId = chosen.modeId
                        lastModeHz = chosen.refreshRate.toInt()
                        lastTargetFps = target
                        lastDisplayKey = currentDisplayKey
                        Log.i(TAG, "preferredDisplayModeId=${chosen.modeId} hz=${chosen.refreshRate} target=${target} display=$currentDisplayKey")
                    }.onFailure { error ->
                        Log.w(TAG, "preferredDisplayModeId failed: ${error.message}")
                    }
                }
                "${chosen.refreshRate.toInt()}Hz(mode=${chosen.modeId})"
            } else {
                "unavailable"
            }
        }
        lastSummary = "$modePart sustained=$sustainedState"
    }
}
