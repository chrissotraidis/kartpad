package dev.kartpad.android

import android.content.Context
import android.graphics.PointF

internal object KartPadTouchSettings {
    const val DEFAULT_OPACITY = 0.82f
    const val DEFAULT_SIZE = 1.0f
    const val MIN_OPACITY = 0.25f
    const val MAX_OPACITY = 1.0f
    const val MIN_SIZE = 0.70f
    const val MAX_SIZE = 1.35f
    const val MIN_CONTROL_SIZE = 0.60f
    const val MAX_CONTROL_SIZE = 1.75f

    private const val PREFERENCES = "kartpad_touch_controls"
    private const val OPACITY = "control_opacity"
    private const val SIZE = "control_size"
    private const val HIDE_ON_CONTROLLER = "hide_on_controller"
    private const val AUTO_ACCELERATE = "auto_accelerate"
    private const val CONTROLLER_AUTO_ACCELERATE = "controller_auto_accelerate"
    private const val CONTROLLER_RUMBLE = "controller_rumble"
    private const val CONTROLLER_RUMBLE_STRENGTH = "controller_rumble_strength"
    private const val ITEM_HOLD = "item_hold"
    private const val MODERN_C_STICK = "modern_c_stick_horizontal"
    private const val SHOW_FPS = "show_fps"
    private const val THIRTY_FPS_RACES = "thirty_fps_races"
    private const val SIMPLER_COMPUTER_KARTS = "simpler_computer_karts"
    private const val FRAME_INTERPOLATION_FPS = "frame_interpolation_fps"
    private const val PRECOMPILE_SHADERS_AT_LAUNCH = "precompile_shaders_at_launch"
    private const val MATCH_DISPLAY_REFRESH = "match_display_refresh"
    private const val SUSTAINED_PERFORMANCE = "sustained_performance"
    private const val THERMAL_AUTO_SCALE = "thermal_auto_scale"
    private const val FPS_SIZE = "fps_size"
    private const val ASPECT_MODE = "aspect_mode"
    private const val RESOLUTION_SCALE = "resolution_scale"
    private const val SHAKE_TRICKS = "shake_tricks_enabled"
    private const val SHAKE_WITH_CONTROLLER = "shake_tricks_with_controller"
    private const val SHAKE_SENSITIVITY = "shake_tricks_sensitivity"
    private const val MOTION_ENABLED = "motion_steering_enabled"
    private const val MOTION_INVERTED = "motion_steering_inverted"
    private const val MOTION_SENSITIVITY = "motion_steering_sensitivity"
    private const val HIDDEN_CONTROLS = "hidden_controls"
    private const val ORIGIN_X_PREFIX = "origin_x_"
    private const val ORIGIN_Y_PREFIX = "origin_y_"
    private const val CONTROL_SIZE_PREFIX = "control_size_"

    fun opacity(context: Context): Float = preferences(context)
        .getFloat(OPACITY, DEFAULT_OPACITY)
        .coerceIn(MIN_OPACITY, MAX_OPACITY)

    fun setOpacity(context: Context, value: Float) {
        preferences(context).edit().putFloat(
            OPACITY, value.coerceIn(MIN_OPACITY, MAX_OPACITY),
        ).apply()
    }

    fun size(context: Context): Float = preferences(context)
        .getFloat(SIZE, DEFAULT_SIZE)
        .coerceIn(MIN_SIZE, MAX_SIZE)

    fun setSize(context: Context, value: Float) {
        preferences(context).edit().putFloat(
            SIZE, value.coerceIn(MIN_SIZE, MAX_SIZE),
        ).apply()
    }

    fun hideOnController(context: Context): Boolean = preferences(context)
        .getBoolean(HIDE_ON_CONTROLLER, true)

    fun setHideOnController(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(HIDE_ON_CONTROLLER, value).apply()
    }

    fun autoAccelerate(context: Context): Boolean = preferences(context)
        .getBoolean(AUTO_ACCELERATE, true)

    fun setAutoAccelerate(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(AUTO_ACCELERATE, value).apply()
    }

    fun controllerAutoAccelerate(context: Context): Boolean = preferences(context)
        .getBoolean(CONTROLLER_AUTO_ACCELERATE, false)

    fun setControllerAutoAccelerate(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(CONTROLLER_AUTO_ACCELERATE, value).apply()
    }

    fun controllerRumble(context: Context): Boolean = preferences(context)
        .getBoolean(CONTROLLER_RUMBLE, true)

    fun setControllerRumble(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(CONTROLLER_RUMBLE, value).apply()
    }

    fun controllerRumbleStrength(context: Context): Int = preferences(context)
        .getInt(CONTROLLER_RUMBLE_STRENGTH, 100).coerceIn(0, 200)

    fun setControllerRumbleStrength(context: Context, value: Int) {
        preferences(context).edit().putInt(CONTROLLER_RUMBLE_STRENGTH, value.coerceIn(0, 200)).apply()
    }

    // Touch L latch for trailing items (#473); off by default.
    fun itemHold(context: Context): Boolean = preferences(context)
        .getBoolean(ITEM_HOLD, false)

    fun setItemHold(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(ITEM_HOLD, value).apply()
    }

    fun modernCStickHorizontal(context: Context): Boolean = preferences(context)
        .getBoolean(MODERN_C_STICK, false)

    fun setModernCStickHorizontal(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(MODERN_C_STICK, value).apply()
    }

    fun showFps(context: Context): Boolean = preferences(context)
        .getBoolean(SHOW_FPS, true)

    fun setShowFps(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(SHOW_FPS, value).apply()
    }

    /** Races in the game's own 30 FPS mode, for phones that can't hold 60 (#510, #339). Off by default. */
    fun thirtyFpsRaces(context: Context): Boolean = preferences(context)
        .getBoolean(THIRTY_FPS_RACES, false)

    fun setThirtyFpsRaces(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(THIRTY_FPS_RACES, value).apply()
    }

    /** Computer karts use the game's split-screen models in single-screen races. Off by default. */
    fun simplerComputerKarts(context: Context): Boolean = preferences(context)
        .getBoolean(SIMPLER_COMPUTER_KARTS, false)

    fun setSimplerComputerKarts(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(SIMPLER_COMPUTER_KARTS, value).apply()
    }

    /** The Speed preset the two speed switches match, or null for Custom. */
    fun speedPreset(context: Context): KartPadSpeedPreset? =
        KartPadSpeedPreset.matching(thirtyFpsRaces(context), simplerComputerKarts(context))

    fun setSpeedPreset(context: Context, preset: KartPadSpeedPreset) {
        setThirtyFpsRaces(context, preset.thirtyFpsRaces)
        setSimplerComputerKarts(context, preset.simplerComputerKarts)
        // In-between frames assume 60 FPS races, so 30 FPS Races turns 120 FPS Races off.
        if (preset.thirtyFpsRaces) setFrameInterpolationFps(context, 0)
    }

    /** Races drawn at 120 FPS by interpolating between the game's 60 FPS frames. 0 is off. */
    fun frameInterpolationFps(context: Context): Int = preferences(context)
        .getInt(FRAME_INTERPOLATION_FPS, 0).takeIf { it == 120 } ?: 0

    fun setFrameInterpolationFps(context: Context, value: Int) {
        preferences(context).edit().putInt(FRAME_INTERPOLATION_FPS, if (value == 120) 120 else 0).apply()
    }

    /**
     * What the running game uses. The in-between frames only run on the Beta engine: on Classic
     * they made races stutter (47–57 FPS on a Pixel 9 Pro XL), so the saved choice waits for Beta.
     */
    fun activeFrameInterpolationFps(context: Context): Int =
        if (KartPadNativeRuntime.runningBeta()) frameInterpolationFps(context) else 0

    /** Opt-in shader precompilation screen at launch (#614). Off by default. */
    fun precompileShadersAtLaunch(context: Context): Boolean = preferences(context)
        .getBoolean(PRECOMPILE_SHADERS_AT_LAUNCH, false)

    fun setPrecompileShadersAtLaunch(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(PRECOMPILE_SHADERS_AT_LAUNCH, value).apply()
    }

    /** Match window display mode (preferredDisplayModeId) to 60 Hz or 120 Hz (#566, #554, #637). Off by default. */
    fun matchDisplayRefresh(context: Context): Boolean = preferences(context)
        .getBoolean(MATCH_DISPLAY_REFRESH, false)

    fun setMatchDisplayRefresh(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(MATCH_DISPLAY_REFRESH, value).apply()
    }

    /**
     * Request Android's sustained performance mode for steady clocks over long sessions (#566).
     * Off by default because Android's Power HAL caps peak CPU/GPU frequencies immediately,
     * causing slowdowns on handhelds and foldables (#637, #638).
     */
    fun sustainedPerformance(context: Context): Boolean = preferences(context)
        .getBoolean(SUSTAINED_PERFORMANCE, false)

    fun setSustainedPerformance(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(SUSTAINED_PERFORMANCE, value).apply()
    }

    /** Opt-in thermal resolution scaling via PowerManager.getThermalHeadroom (API 31+, #566). Off by default. */
    fun thermalAutoScale(context: Context): Boolean = preferences(context)
        .getBoolean(THERMAL_AUTO_SCALE, false)

    fun setThermalAutoScale(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(THERMAL_AUTO_SCALE, value).apply()
    }

    fun fpsSize(context: Context): Int = preferences(context)
        .getInt(FPS_SIZE, 0).coerceIn(0, 2)

    fun setFpsSize(context: Context, value: Int) {
        preferences(context).edit().putInt(FPS_SIZE, value.coerceIn(0, 2)).apply()
    }

    fun aspectMode(context: Context): Int = preferences(context)
        .getInt(ASPECT_MODE, 0).coerceIn(0, 2)

    fun setAspectMode(context: Context, value: Int) {
        preferences(context).edit().putInt(ASPECT_MODE, value.coerceIn(0, 2)).apply()
    }

    fun resolutionScale(context: Context): Float = preferences(context)
        .getFloat(RESOLUTION_SCALE, 1f).let { if (it.isFinite()) it.coerceIn(0.5f, 4f) else 1f }

    fun setResolutionScale(context: Context, value: Float) {
        preferences(context).edit().putFloat(
            RESOLUTION_SCALE, if (value.isFinite()) value.coerceIn(0.5f, 4f) else 1f,
        ).apply()
    }

    fun shakeTricksEnabled(context: Context): Boolean = preferences(context)
        .getBoolean(SHAKE_TRICKS, false)

    fun setShakeTricksEnabled(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(SHAKE_TRICKS, value).apply()
    }

    /** Shake still presses D-pad Up while a controller is connected (clip-on controllers). */
    fun shakeWithController(context: Context): Boolean = preferences(context)
        .getBoolean(SHAKE_WITH_CONTROLLER, false)

    fun setShakeWithController(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(SHAKE_WITH_CONTROLLER, value).apply()
    }

    /** Index into KartPadShakeDetector.LEVELS; Standard by default. */
    fun shakeSensitivity(context: Context): Int = preferences(context)
        .getInt(SHAKE_SENSITIVITY, KartPadShakeDetector.DEFAULT_LEVEL)
        .coerceIn(0, KartPadShakeDetector.LEVELS.size - 1)

    fun setShakeSensitivity(context: Context, value: Int) {
        preferences(context).edit()
            .putInt(SHAKE_SENSITIVITY, value.coerceIn(0, KartPadShakeDetector.LEVELS.size - 1)).apply()
    }

    fun motionEnabled(context: Context): Boolean = preferences(context)
        .getBoolean(MOTION_ENABLED, false)

    fun setMotionEnabled(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(MOTION_ENABLED, value).apply()
    }

    fun motionInverted(context: Context): Boolean = preferences(context)
        .getBoolean(MOTION_INVERTED, false)

    fun setMotionInverted(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(MOTION_INVERTED, value).apply()
    }

    fun motionSensitivity(context: Context): Float = preferences(context)
        .getFloat(MOTION_SENSITIVITY, 1f).coerceIn(0.5f, 2f)

    fun setMotionSensitivity(context: Context, value: Float) {
        preferences(context).edit().putFloat(
            MOTION_SENSITIVITY, value.coerceIn(0.5f, 2f),
        ).apply()
    }

    fun origin(context: Context, identifier: String): PointF? {
        val saved = preferences(context)
        val xKey = ORIGIN_X_PREFIX + identifier
        val yKey = ORIGIN_Y_PREFIX + identifier
        if (!saved.contains(xKey) || !saved.contains(yKey)) return null
        return PointF(
            saved.getFloat(xKey, 0.5f).coerceIn(0f, 1f),
            saved.getFloat(yKey, 0.5f).coerceIn(0f, 1f),
        )
    }

    fun setOrigin(context: Context, identifier: String, origin: PointF) {
        preferences(context).edit()
            .putFloat(ORIGIN_X_PREFIX + identifier, origin.x.coerceIn(0f, 1f))
            .putFloat(ORIGIN_Y_PREFIX + identifier, origin.y.coerceIn(0f, 1f))
            .apply()
    }

    fun controlSize(context: Context, identifier: String): Float = preferences(context)
        .getFloat(CONTROL_SIZE_PREFIX + identifier, defaultControlSize(context, identifier))
        .coerceIn(MIN_CONTROL_SIZE, MAX_CONTROL_SIZE)

    // Tablet defaults retain Apple parity. Phone defaults capture the owner's
    // 2026-09-07 Pixel layout; stored edits still win and are never migrated.
    private fun defaultControlSize(context: Context, identifier: String): Float {
        if (context.resources.configuration.smallestScreenWidthDp >= 600) {
            when (identifier) {
                "A" -> return 1.2150695f
                "B" -> return 1.2253858f
                "X" -> return 1.2577279f
                "Y" -> return 1.3797839f
                "Z" -> return 1.2058642f
            }
        }
        return when (identifier) {
            "X" -> 1.20f
            "Y" -> 1.24f
            "L" -> 0.97919405f
            "R" -> 0.60f
            "Dpad" -> 0.78272003f
            else -> 1f
        }
    }

    fun setControlSize(context: Context, identifier: String, value: Float) {
        preferences(context).edit().putFloat(
            CONTROL_SIZE_PREFIX + identifier,
            value.coerceIn(MIN_CONTROL_SIZE, MAX_CONTROL_SIZE),
        ).apply()
    }

    fun hiddenControls(context: Context): Set<String> = preferences(context)
        .getStringSet(HIDDEN_CONTROLS, setOf("Dpad"))
        ?.toSet() ?: setOf("Dpad")

    fun isHidden(context: Context, identifier: String): Boolean = preferences(context)
        .getStringSet(HIDDEN_CONTROLS, setOf("Dpad"))
        ?.contains(identifier) == true

    fun setHidden(context: Context, identifier: String, hidden: Boolean) {
        val saved = preferences(context)
        val values = saved.getStringSet(HIDDEN_CONTROLS, setOf("Dpad"))
            ?.toMutableSet() ?: mutableSetOf()
        if (hidden) values += identifier else values -= identifier
        saved.edit().putStringSet(HIDDEN_CONTROLS, values).apply()
    }

    fun resetTouchControls(context: Context) {
        val saved = preferences(context)
        saved.edit().apply {
            saved.all.keys.filter { key ->
                key == OPACITY || key == SIZE || key == HIDDEN_CONTROLS ||
                    key.startsWith(ORIGIN_X_PREFIX) || key.startsWith(ORIGIN_Y_PREFIX) ||
                    key.startsWith(CONTROL_SIZE_PREFIX)
            }.forEach(::remove)
        }.apply()
    }

    private fun preferences(context: Context) = context.getSharedPreferences(
        PREFERENCES, Context.MODE_PRIVATE,
    )
}
