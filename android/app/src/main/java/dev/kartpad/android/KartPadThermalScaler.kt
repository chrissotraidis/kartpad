package dev.kartpad.android

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlin.math.roundToInt

/**
 * Opt-in thermal resolution scaling for long Android play sessions (#566, #339).
 *
 * Adapted from DriftDroid's ThermalMonitor.kt and thermal_quality.cpp (github.com/dorPXP/driftdroid,
 * commit 63d48fa, GPL-3.0). Polls Android's PowerManager.getThermalHeadroom(0) (API 31+) every
 * 10 seconds and steps down the effective render resolution factor (1.0 -> 0.85 -> 0.70 -> 0.55)
 * before the SoC throttles into slow motion, without overwriting the player's saved resolution.
 */
internal object KartPadThermalScaler {
    const val POLL_INTERVAL_MS = 10_000L
    const val THROTTLE_THRESHOLD = 0.95f
    const val RECOVERY_CEILING = 0.85f
    const val COOL_SAMPLES_FOR_RECOVERY = 3
    val FACTORS = floatArrayOf(1.0f, 0.85f, 0.70f, 0.55f)

    @Volatile
    private var enabled = false

    @Volatile
    private var step = 0

    @Volatile
    private var coolSamples = 0

    @Volatile
    private var lastHeadroom = -1f

    @Synchronized
    fun setEnabled(value: Boolean): Boolean {
        if (enabled == value) return false
        enabled = value
        if (!value && step != 0) {
            step = 0
            coolSamples = 0
            return true
        }
        return false
    }

    fun isEnabled(): Boolean = enabled

    fun currentFactor(): Float = if (enabled) FACTORS[step] else 1.0f

    fun lastHeadroom(): Float = lastHeadroom

    /** Computes the live render scale passed to nativeApplyDisplaySettings without changing saved prefs. */
    fun effectiveScale(userScale: Float): Float {
        val base = if (userScale.isFinite()) userScale.coerceIn(0.5f, 4.0f) else 1.0f
        if (!enabled || step == 0) return base
        val scaled = base * FACTORS[step]
        // Round to two decimals to avoid unnecessary swapchain reallocations from float jitter.
        return ((scaled * 100f).roundToInt() / 100f).coerceIn(0.5f, 4.0f)
    }

    /**
     * Feeds a PowerManager.getThermalHeadroom(0) sample. Returns true when the active render scale
     * step changed so the caller should re-apply display settings.
     */
    @Synchronized
    fun recordHeadroom(headroom: Float): Boolean {
        if (!headroom.isFinite() || headroom <= 0f) return false
        lastHeadroom = headroom
        if (!enabled) return false
        if (headroom >= THROTTLE_THRESHOLD) {
            coolSamples = 0
            if (step + 1 < FACTORS.size) {
                step += 1
                return true
            }
            return false
        }
        if (headroom <= RECOVERY_CEILING && step > 0) {
            coolSamples += 1
            if (coolSamples >= COOL_SAMPLES_FOR_RECOVERY) {
                coolSamples = 0
                step -= 1
                return true
            }
            return false
        }
        // In the hold band (0.85..0.95): hold current step without oscillating.
        coolSamples = 0
        return false
    }

    fun menuDetail(savedEnabled: Boolean, apiLevel: Int = Build.VERSION.SDK_INT): String {
        if (apiLevel < Build.VERSION_CODES.S) {
            return "Needs Android 12 or newer (this device is API $apiLevel)."
        }
        if (!savedEnabled) {
            return "Lowers render scale automatically when the phone gets hot, keeping 60 FPS steadier."
        }
        val pct = (currentFactor() * 100f).roundToInt()
        val headroom = lastHeadroom
        return if (headroom > 0f) {
            val headroomText = String.format(java.util.Locale.US, "%.2f", headroom)
            if (pct < 100) "On · Cooling at $pct% scale (headroom $headroomText)"
            else "On · Full scale (headroom $headroomText)"
        } else {
            "On · Watching phone temperature (100% scale)"
        }
    }

    fun reportState(savedEnabled: Boolean): String {
        if (!savedEnabled) return "off"
        val pct = (currentFactor() * 100f).roundToInt()
        val headroom = lastHeadroom
        return if (headroom > 0f) {
            String.format(java.util.Locale.US, "on(factor=%d%%,headroom=%.2f)", pct, headroom)
        } else {
            "on(factor=$pct%)"
        }
    }

    @Synchronized
    internal fun resetForTest() {
        enabled = false
        step = 0
        coolSamples = 0
        lastHeadroom = -1f
    }
}

internal class KartPadThermalMonitor(
    context: Context,
    private val onFactorChanged: () -> Unit,
) {
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            sample()
            handler.postDelayed(this, KartPadThermalScaler.POLL_INTERVAL_MS)
        }
    }

    private fun sample() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (!KartPadThermalScaler.isEnabled()) return
        val manager = powerManager ?: return
        val headroom = runCatching { manager.getThermalHeadroom(0) }.getOrNull() ?: return
        if (KartPadThermalScaler.recordHeadroom(headroom)) {
            Log.i(
                "KartPadThermal",
                "thermal factor=${KartPadThermalScaler.currentFactor()} headroom=$headroom",
            )
            onFactorChanged()
        }
    }

    fun start() {
        if (running) return
        running = true
        handler.postDelayed(tick, KartPadThermalScaler.POLL_INTERVAL_MS)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tick)
    }
}
