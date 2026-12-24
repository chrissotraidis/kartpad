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

    @Volatile private var lastHeadroomMs: Long = -10_000L
    @Volatile private var lastHeadroomValue: Float = Float.NaN

    internal fun sampleThermalHeadroom(power: PowerManager?): Float? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || power == null) return null
        val elapsed = android.os.SystemClock.elapsedRealtime()
        if (elapsed - lastHeadroomMs >= 10_000L) {
            synchronized(this) {
                if (elapsed - lastHeadroomMs >= 10_000L) {
                    lastHeadroomMs = elapsed
                    val value = runCatching { power.getThermalHeadroom(0) }.getOrNull()
                    lastHeadroomValue = if (value != null && value.isFinite()) value else Float.NaN
                }
            }
        }
        return lastHeadroomValue.takeIf { it.isFinite() }
    }

    @Synchronized
    internal fun resetForTest() {
        lastHeadroomMs = -10_000L
        lastHeadroomValue = Float.NaN
        enabled = false
        step = 0
        coolSamples = 0
        lastHeadroom = -1f
    }
}

/**
 * Rate-limited heat warning notices so players understand thermal throttling when a phone gets
 * hot during a long race instead of misreading the slowdown as a game bug (#566, #576, #339).
 */
internal object KartPadThermalNotice {
    const val COOLDOWN_MS = 10L * 60L * 1000L
    // Matches PowerManager.THERMAL_STATUS_MODERATE without requiring API 29 at JVM test time.
    const val STATUS_MODERATE = 2

    @Volatile
    private var lastNoticeAtMs = Long.MIN_VALUE

    @Synchronized
    fun messageForThermalStatus(
        status: Int,
        scalingEnabled: Boolean,
        factorPct: Int,
        nowMs: Long,
    ): String? {
        if (status < STATUS_MODERATE) return null
        if (lastNoticeAtMs != Long.MIN_VALUE && nowMs - lastNoticeAtMs < COOLDOWN_MS) return null
        lastNoticeAtMs = nowMs
        return if (scalingEnabled && factorPct < 100) {
            "Phone is hot. Render scale lowered to $factorPct% to stay smooth."
        } else if (scalingEnabled) {
            "Phone is getting warm. Thermal Resolution Scaling will step down if needed."
        } else {
            "Phone is getting hot. Racing may slow down. Try Thermal Resolution Scaling in Speed & Graphics."
        }
    }

    @Synchronized
    fun messageForScaleStepDown(factorPct: Int, nowMs: Long): String? {
        if (factorPct >= 100) return null
        if (lastNoticeAtMs != Long.MIN_VALUE && nowMs - lastNoticeAtMs < COOLDOWN_MS) return null
        lastNoticeAtMs = nowMs
        return "Phone is hot. Render scale lowered to $factorPct% to stay smooth."
    }

    @Synchronized
    internal fun resetForTest() {
        lastNoticeAtMs = Long.MIN_VALUE
    }
}

internal class KartPadThermalMonitor(
    context: Context,
    private val onFactorChanged: () -> Unit,
    private val onThermalNotice: (String) -> Unit = {},
) {
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: android.os.HandlerThread? = null
    @Volatile private var workerHandler: Handler? = null
    @Volatile private var running = false
    @Volatile private var polling = false
    @Volatile private var pollGeneration = 0L
    private var activeTick: Runnable? = null
    private var statusListener: PowerManager.OnThermalStatusChangedListener? = null

    private fun scheduleTick(handler: Handler, generation: Long) {
        val runnable = object : Runnable {
            override fun run() {
                if (!running || !polling || pollGeneration != generation) return
                sample()
                if (!running || !polling || pollGeneration != generation) return
                handler.postDelayed(this, KartPadThermalScaler.POLL_INTERVAL_MS)
            }
        }
        activeTick = runnable
        handler.postDelayed(runnable, KartPadThermalScaler.POLL_INTERVAL_MS)
    }

    private fun sample() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (!KartPadThermalScaler.isEnabled()) return
        val manager = powerManager ?: return
        // Share the process-wide 10 s headroom sample with KartPadRuntimeHealth so we never
        // collide with Android's 10 s ThermalManagerService rate limit or block the UI thread.
        val headroom = KartPadThermalScaler.sampleThermalHeadroom(manager) ?: return
        val previousFactor = KartPadThermalScaler.currentFactor()
        if (KartPadThermalScaler.recordHeadroom(headroom)) {
            val nextFactor = KartPadThermalScaler.currentFactor()
            Log.i(
                "KartPadThermal",
                "thermal factor=$nextFactor headroom=$headroom",
            )
            val noticeMsg = if (nextFactor < previousFactor) {
                val pct = (nextFactor * 100f).roundToInt()
                KartPadThermalNotice.messageForScaleStepDown(pct, android.os.SystemClock.elapsedRealtime())
                    ?.also { Log.i("KartPadThermal", "notice_shown=scale_step factor_pct=$pct") }
            } else null
            mainHandler.post {
                if (!running) return@post
                onFactorChanged()
                if (noticeMsg != null) onThermalNotice(noticeMsg)
            }
        }
    }

    fun start() {
        if (!running) {
            running = true
            registerStatusListener()
        }
        refreshPolling()
    }

    fun refreshPolling() {
        val wantPoll = running && KartPadThermalScaler.isEnabled() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        if (wantPoll && !polling) {
            polling = true
            val generation = ++pollGeneration
            val thread = workerThread ?: android.os.HandlerThread("KartPadThermal").also {
                it.start()
                workerThread = it
                workerHandler = Handler(it.looper)
            }
            val handler = workerHandler ?: Handler(thread.looper).also { workerHandler = it }
            scheduleTick(handler, generation)
        } else if (!wantPoll && polling) {
            polling = false
            pollGeneration++
            activeTick?.let { workerHandler?.removeCallbacks(it) }
            activeTick = null
        }
    }

    fun stop() {
        running = false
        polling = false
        pollGeneration++
        activeTick?.let { workerHandler?.removeCallbacks(it) }
        activeTick = null
        workerHandler = null
        workerThread?.quitSafely()
        workerThread = null
        mainHandler.removeCallbacksAndMessages(null)
        unregisterStatusListener()
    }

    private fun registerStatusListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val manager = powerManager ?: return
        if (statusListener != null) return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            val scalingEnabled = KartPadThermalScaler.isEnabled()
            val factorPct = (KartPadThermalScaler.currentFactor() * 100f).roundToInt()
            val message = KartPadThermalNotice.messageForThermalStatus(
                status = status,
                scalingEnabled = scalingEnabled,
                factorPct = factorPct,
                nowMs = android.os.SystemClock.elapsedRealtime(),
            ) ?: return@OnThermalStatusChangedListener
            Log.i("KartPadThermal", "thermal_status=$status notice_shown=status scaling=$scalingEnabled")
            mainHandler.post {
                if (running) onThermalNotice(message)
            }
        }
        runCatching {
            manager.addThermalStatusListener(listener)
            statusListener = listener
        }
    }

    private fun unregisterStatusListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = statusListener ?: return
        statusListener = null
        runCatching { powerManager?.removeThermalStatusListener(listener) }
    }
}
