package dev.kartpad.android

import android.app.GameManager
import android.app.GameState
import android.content.Context
import android.os.Build
import android.util.Log

/**
 * Signals active gameplay state to Android 13+ (API 33+) power/game managers (#554).
 *
 * Some OEM governors (notably Xiaomi HyperOS on Poco phones) drop CPU clocks when no finger
 * touches the screen for a few seconds, causing races with touch auto-accelerate, controller
 * play, or idle online lobbies to fall from 60 FPS to ~10 FPS until any key is tapped.
 * Declaring MODE_GAMEPLAY_UNINTERRUPTIBLE during active play tells the platform power HAL
 * that gameplay is in progress even without continuous touch events.
 */
internal object KartPadGameState {
    private const val TAG = "KartPadGameState"

    enum class Phase(val label: String, val isLoading: Boolean, val uninterruptible: Boolean) {
        LOADING("loading", isLoading = true, uninterruptible = true),
        ACTIVE_GAMEPLAY("gameplay_uninterruptible", isLoading = false, uninterruptible = true),
        INTERRUPTIBLE("gameplay_interruptible", isLoading = false, uninterruptible = false),
    }

    @Volatile
    private var lastPhase: Phase? = null

    @Volatile
    private var lastApplied = false

    /** Pure decision function for which GameState phase corresponds to the current Activity state. */
    internal fun phaseFor(
        resumed: Boolean,
        hasFocus: Boolean,
        precompilingShaders: Boolean,
        menuOpen: Boolean,
        editingLayout: Boolean,
    ): Phase = when {
        !resumed || !hasFocus -> Phase.INTERRUPTIBLE
        precompilingShaders -> Phase.LOADING
        menuOpen || editingLayout -> Phase.INTERRUPTIBLE
        else -> Phase.ACTIVE_GAMEPLAY
    }

    /** Report-friendly state string for diagnostic context snapshots. */
    fun reportState(): String {
        val phase = lastPhase ?: return "unset"
        return if (lastApplied) phase.label else "${phase.label} (unavailable)"
    }

    /** Resets cached state (for unit tests). */
    internal fun resetForTest() {
        lastPhase = null
        lastApplied = false
    }

    /** Applies the game state via Android's GameManager on API 33+, deduplicating repeated values. */
    fun update(context: Context, phase: Phase): Boolean {
        if (lastPhase == phase) return lastApplied
        lastPhase = phase
        if (Build.VERSION.SDK_INT < 33) {
            lastApplied = false
            return false
        }
        val applied = runCatching {
            val manager = context.getSystemService(GameManager::class.java) ?: return@runCatching false
            val mode = if (phase.uninterruptible) {
                GameState.MODE_GAMEPLAY_UNINTERRUPTIBLE
            } else {
                GameState.MODE_GAMEPLAY_INTERRUPTIBLE
            }
            manager.setGameState(GameState(phase.isLoading, mode))
            true
        }.getOrElse { error ->
            Log.w(TAG, "setGameState(${phase.label}) failed: ${error.message}")
            false
        }
        lastApplied = applied
        Log.i(TAG, "state=${phase.label} loading=${phase.isLoading} applied=$applied api=${Build.VERSION.SDK_INT}")
        return applied
    }
}
