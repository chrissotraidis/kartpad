package dev.kartpad.android

import android.app.GameManager
import android.app.GameState
import android.content.Context
import android.os.Build

fun main() {
    // 1. Pure phase decision logic across foreground, menu, editor, precompile, and background states.
    check(
        KartPadGameState.phaseFor(
            resumed = true,
            hasFocus = true,
            precompilingShaders = false,
            menuOpen = false,
            editingLayout = false,
        ) == KartPadGameState.Phase.ACTIVE_GAMEPLAY,
    )
    check(
        KartPadGameState.phaseFor(
            resumed = true,
            hasFocus = true,
            precompilingShaders = true,
            menuOpen = false,
            editingLayout = false,
        ) == KartPadGameState.Phase.LOADING,
    )
    check(
        KartPadGameState.phaseFor(
            resumed = true,
            hasFocus = true,
            precompilingShaders = false,
            menuOpen = true,
            editingLayout = false,
        ) == KartPadGameState.Phase.INTERRUPTIBLE,
    )
    check(
        KartPadGameState.phaseFor(
            resumed = true,
            hasFocus = true,
            precompilingShaders = false,
            menuOpen = false,
            editingLayout = true,
        ) == KartPadGameState.Phase.INTERRUPTIBLE,
    )
    check(
        KartPadGameState.phaseFor(
            resumed = false,
            hasFocus = true,
            precompilingShaders = false,
            menuOpen = false,
            editingLayout = false,
        ) == KartPadGameState.Phase.INTERRUPTIBLE,
    )
    check(
        KartPadGameState.phaseFor(
            resumed = true,
            hasFocus = false,
            precompilingShaders = false,
            menuOpen = false,
            editingLayout = false,
        ) == KartPadGameState.Phase.INTERRUPTIBLE,
    )

    // 2. API 33+ calls GameManager.setGameState and deduplicates identical phases.
    val manager = GameManager()
    val context = Context(manager)
    KartPadGameState.resetForTest()
    Build.VERSION.SDK_INT = 35
    check(KartPadGameState.reportState() == "unset")

    check(KartPadGameState.update(context, KartPadGameState.Phase.LOADING))
    check(manager.history.size == 1)
    check(manager.history.last().isLoading && manager.history.last().mode == GameState.MODE_GAMEPLAY_UNINTERRUPTIBLE)
    check(KartPadGameState.reportState() == "loading")

    // Repeated same phase is a no-op (no IPC spam).
    check(KartPadGameState.update(context, KartPadGameState.Phase.LOADING))
    check(manager.history.size == 1)

    // Transition to active gameplay signals uninterruptible non-loading gameplay (#554).
    check(KartPadGameState.update(context, KartPadGameState.Phase.ACTIVE_GAMEPLAY))
    check(manager.history.size == 2)
    check(!manager.history.last().isLoading && manager.history.last().mode == GameState.MODE_GAMEPLAY_UNINTERRUPTIBLE)
    check(KartPadGameState.reportState() == "gameplay_uninterruptible")

    // Transition to menu/background signals interruptible gameplay.
    check(KartPadGameState.update(context, KartPadGameState.Phase.INTERRUPTIBLE))
    check(manager.history.size == 3)
    check(!manager.history.last().isLoading && manager.history.last().mode == GameState.MODE_GAMEPLAY_INTERRUPTIBLE)
    check(KartPadGameState.reportState() == "gameplay_interruptible")

    // 3. Pre-API-33 devices safely skip GameManager without crashing.
    KartPadGameState.resetForTest()
    Build.VERSION.SDK_INT = 32
    check(!KartPadGameState.update(context, KartPadGameState.Phase.ACTIVE_GAMEPLAY))
    check(manager.history.size == 3)
    check(KartPadGameState.reportState() == "gameplay_uninterruptible (unavailable)")
}
