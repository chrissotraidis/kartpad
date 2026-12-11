package dev.kartpad.android

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import org.libsdl.app.SDLSurface

/**
 * Pure frame-rate target & deduplication helper for Android's Surface.setFrameRate
 * (#554, #566, #339, DriftDroid parity P6).
 *
 * Asking SurfaceFlinger explicitly for 60 Hz (or 120 Hz when Beta 120 FPS Races is on)
 * stops LTPO / adaptive-refresh-rate screens from dropping pace when touch goes idle
 * (for example while auto-accelerate holds A or while waiting in a Retro WFC lobby).
 */
internal object KartPadSurfaceFrameRate {
    const val DEFAULT_HZ = 60f
    const val HIGH_REFRESH_HZ = 120f

    @Volatile
    private var lastAppliedHz: Float? = null

    @Volatile
    private var lastOutcome: String = "unapplied"

    fun targetHz(activeFrameInterpolationFps: Int): Float =
        if (activeFrameInterpolationFps >= 120) HIGH_REFRESH_HZ else DEFAULT_HZ

    fun shouldApply(targetHz: Float, force: Boolean): Boolean =
        force || lastAppliedHz != targetHz

    fun recordOutcome(targetHz: Float?, outcome: String) {
        lastAppliedHz = targetHz
        lastOutcome = outcome
    }

    fun resetForTest() {
        lastAppliedHz = null
        lastOutcome = "unapplied"
    }

    fun reportState(): String = lastOutcome

    fun apply(surface: Surface?, apiLevel: Int, targetHz: Float, force: Boolean = false): String {
        if (apiLevel < Build.VERSION_CODES.R) {
            recordOutcome(null, "unsupported_api")
            return lastOutcome
        }
        if (surface == null || !surface.isValid()) {
            recordOutcome(null, "invalid_surface")
            return lastOutcome
        }
        if (!shouldApply(targetHz, force)) {
            return lastOutcome
        }
        return runCatching {
            if (apiLevel >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                    targetHz,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                )
            } else {
                @Suppress("DEPRECATION")
                surface.setFrameRate(
                    targetHz,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                )
            }
            val label = "${targetHz.toInt()}Hz"
            recordOutcome(targetHz, label)
            Log.i("KartPadSurface", "setFrameRate=$label api=$apiLevel")
            label
        }.getOrElse { error ->
            recordOutcome(null, "failed")
            Log.w("KartPadSurface", "setFrameRate=${targetHz.toInt()}Hz failed: ${error.message}")
            "failed"
        }
    }
}

/** Holds Aurora's native surface lock across SDL's Java/native mutations. */
internal class KartPadSurface(context: Context) : SDLSurface(context) {
    private external fun nativeBeginSurfaceMutation()
    private external fun nativeEndSurfaceMutation(ready: Boolean)

    fun refreshFrameRate(force: Boolean = false) {
        val targetHz = KartPadSurfaceFrameRate.targetHz(
            KartPadTouchSettings.activeFrameInterpolationFps(context),
        )
        KartPadSurfaceFrameRate.apply(holder?.surface, Build.VERSION.SDK_INT, targetHz, force = force)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        nativeBeginSurfaceMutation()
        try {
            super.surfaceCreated(holder)
            KartPadSurfaceFrameRate.apply(
                holder.surface,
                Build.VERSION.SDK_INT,
                KartPadSurfaceFrameRate.targetHz(KartPadTouchSettings.activeFrameInterpolationFps(context)),
                force = true,
            )
        } finally {
            nativeEndSurfaceMutation(true)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        nativeBeginSurfaceMutation()
        try {
            super.surfaceChanged(holder, format, width, height)
            KartPadSurfaceFrameRate.apply(
                holder.surface,
                Build.VERSION.SDK_INT,
                KartPadSurfaceFrameRate.targetHz(KartPadTouchSettings.activeFrameInterpolationFps(context)),
                force = false,
            )
        } finally {
            nativeEndSurfaceMutation(true)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        nativeBeginSurfaceMutation()
        try {
            KartPadSurfaceFrameRate.recordOutcome(null, "destroyed")
            super.surfaceDestroyed(holder)
        } finally {
            nativeEndSurfaceMutation(false)
        }
    }
}
