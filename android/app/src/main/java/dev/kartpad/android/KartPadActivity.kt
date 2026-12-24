package dev.kartpad.android

import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.net.Uri
import android.system.Os
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.libsdl.app.KartPadJoystickHandler
import org.libsdl.app.SDLActivity
import org.libsdl.app.SDLSurface

class KartPadActivity : SDLActivity() {
    private lateinit var kartPadOverlay: KartPadOverlayView
    private lateinit var menuButton: Button
    private lateinit var editorBar: LinearLayout
    private lateinit var editorLabel: TextView
    private lateinit var editorSize: SeekBar
    private lateinit var editorVisibility: Button
    private lateinit var editorBack: Button
    private lateinit var resetTouchLayoutButton: Button
    private var updatingEditorControls = false
    private var touchSettingsDialog: AlertDialog? = null
    private var resetTouchLayoutDialog: AlertDialog? = null
    private var kartPadMenu: PopupWindow? = null
    private var activeProgressDialog: AlertDialog? = null
    private var activityResumed = false
    private var activityHasFocus = false
    private var thermalMonitor: KartPadThermalMonitor? = null
    private var shaderPrecompilePlan: KartPadShaderPrecompile.LaunchPlan? = null
    private var shaderPrecompileController: KartPadShaderPrecompileController? = null
    private var shaderPrecompileOverlay: View? = null
    private var shaderPrecompileProgress: android.widget.ProgressBar? = null
    private var shaderPrecompileStatus: TextView? = null
    private val shaderPrecompilePoll = object : Runnable {
        override fun run() {
            val controller = shaderPrecompileController ?: return
            if (isFinishing || isDestroyed) return
            val raw = runCatching { nativeGetShaderPrecompileProgress() }.getOrNull()
            val snapshot = if (raw != null && raw.size >= 5) {
                KartPadShaderPrecompileController.ProgressSnapshot(
                    prewarmActive = raw[0] != 0,
                    prewarmRemaining = raw[1].coerceAtLeast(0),
                    prewarmTotal = raw[2].coerceAtLeast(0),
                    queuedPipelines = raw[3].coerceAtLeast(0),
                    createdPipelines = raw[4].coerceAtLeast(0),
                )
            } else {
                KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 0, 0, 0)
            }
            val result = controller.step(android.os.SystemClock.elapsedRealtime(), snapshot)
            applyShaderPrecompileStep(result)
            if (result.phase != KartPadShaderPrecompileController.Phase.DONE) {
                window.decorView.postDelayed(this, KartPadShaderPrecompile.POLL_INTERVAL_MS)
            }
        }
    }
    private val activityHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var cachedControllerMapping: IntArray? = null
    private val slowRaceOffer = KartPadSlowRaceOffer()
    private val slowRaceCheck = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || KartPadTouchSettings.thirtyFpsRaces(this@KartPadActivity) ||
                KartPadSlowRaceOffer.offered(this@KartPadActivity)) return
            val slowRaceFps = slowRaceOffer.sample(nativeRaceFramesPerSecond())
            if (slowRaceFps != null) offerThirtyFpsRaces(slowRaceFps)
            else window.decorView.postDelayed(this, KartPadSlowRaceOffer.POLL_MS)
        }
    }
    private var routedControllerButtons = 0
    // #402: with a controller connected and "hide touch controls" on, the ⋯ button
    // fades out too; any touch or mouse click brings it back for a few seconds.
    private var menuHiddenForController = false
    private val rehideMenu = Runnable { if (menuHiddenForController) setMenuShown(false) }
    private val loggedRoutedControllers = mutableSetOf<Int>()
    private var menuSafeInsetTop = 0
    private var menuSafeInsetEnd = 0
    private var menuSafeInsetBottom = 0
    private var menuSafeInsetsInitialized = false
    private var runtimeProfile = "base"
    private var ghostLicense = -1
    private var ghostSlot = -1
    private var ghostDownloaded = false
    private var retroGhostSelection: String? = null
    private var retroGhostStartupError: String? = null
    private var saveDocumentProfile: String? = null
    private var saveRestoreStartupError: String? = null
    private lateinit var inputManager: InputManager
    private lateinit var motionSteering: KartPadMotionSteering
    private var inputListenerRegistered = false
    private var debugLifecycleClearArmed = false
    private var debugActivityRecreateRequested = false
    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshControllerHandoff()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshControllerHandoff()
        override fun onInputDeviceChanged(deviceId: Int) = refreshControllerHandoff()
    }

    override fun createSDLSurface(context: Context): SDLSurface = KartPadSurface(context)

    // Classic or WiiCompiled graphics; see KartPadNativeRuntime.
    override fun getLibraries(): Array<String> = arrayOf("SDL3", KartPadNativeRuntime.libraryFor(this))

    override fun loadLibraries() {
        saveRestoreStartupError?.let { throw IllegalStateException(it) }
        super.loadLibraries()
        // SDL catches library/startup failures and does not start the guest.
        // Resume never runs this hook, so pending edits apply only at cold launch.
        if (BuildConfig.GAME_RUNTIME && !identityStartupChecked) {
            // The installer may have loaded libmain before updating Config.toml.
            // Reload once before guest startup; resume retains its live settings.
            nativeReloadRuntimeConfig()
            KartPadIdentityStorage.applyConsoleRecovery(filesDir)?.let { error ->
                throw IllegalStateException(error)
            }
            KartPadIdentityStorage.applyPending(filesDir)?.let { error ->
                throw IllegalStateException(error)
            }
            if (KartPadSaveStorage.hasPendingRetroGhost(filesDir)) {
                // Failure retains the request and the existing ghost collection.
                // Continue to the menu so the player can cancel or retry it.
                runCatching { nativeRetroGhostPending(retroGhostRoot(), true) }
                    .onFailure { retroGhostStartupError = it.message ?: "The pending import remains staged." }
            }
            identityStartupChecked = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Mark before recovery, resource install and SDL/native library loading.
        KartPadExitDiagnostics.mark(this, requestedRuntimeProfile())
        Os.setenv("KARTPAD_DIAGNOSTIC_BUILD", "${BuildConfig.VERSION_NAME}/${BuildConfig.VERSION_CODE}", true)
        saveDocumentProfile = savedInstanceState?.getString("save_document_profile")
            ?.takeIf { it in KartPadSaveStorage.profiles }
        ghostLicense = savedInstanceState?.getInt("ghost_license", -1) ?: -1
        ghostSlot = savedInstanceState?.getInt("ghost_slot", -1) ?: -1
        ghostDownloaded = savedInstanceState?.getBoolean("ghost_downloaded", false) ?: false
        retroGhostSelection = savedInstanceState?.getString("retro_ghost_selection")
        Os.setenv("KARTPAD_ANDROID_FILES_DIR", filesDir.absolutePath, true)
        Os.setenv("KARTPAD_ANDROID_CACHE_DIR", cacheDir.absolutePath, true)
        if (KartPadGamePack.required) {
            Os.setenv("KARTPAD_GAME_PACK", KartPadGamePack.file(this).absolutePath, true)
        }
        KartPadRendererDiagnostics.configure(this)
        if (BuildConfig.VERSION_NAME.contains("diagnostics")) Os.setenv("KARTPAD_FUNCTION_TIMING", "1", true)
        KartPadCharacterGraphicsTest.configure(this)
        if (BuildConfig.GAME_RUNTIME) {
            RetroRewindInstallStorage.recoverForLaunch(filesDir, requestedRuntimeProfile())
            if (!identityStartupChecked) {
                KartPadVulkanOptions.applyPendingCacheClear(cacheDir, filesDir)
                saveRestoreStartupError = KartPadProfileTransfer.applyPending(filesDir) { code ->
                    KartPadCountrySetting.setSavedCountry(this, code)
                }
                saveRestoreStartupError = saveRestoreStartupError ?: KartPadSaveStorage.applyPending(filesDir)
                saveRestoreStartupError = saveRestoreStartupError ?: KartPadMiiStorage.applyPending(filesDir)
            }
            KartPadRuntimeResources.install(this)
            Thread({
                runCatching { KartPadTextureReplacements.recoverInterruptedImport(filesDir) }
            }, "KartPadTexRecover").apply {
                isDaemon = true
                start()
            }
            configureRuntimeProfile()
            KartPadRetroRewindMods.syncForLaunch(filesDir, runtimeProfile)
            val launchEngine = KartPadNativeRuntime.resolveEngineForLaunch(filesDir)
            shaderPrecompilePlan = if (!identityStartupChecked) {
                KartPadShaderPrecompile.prepareForLaunch(this, runtimeProfile)
            } else {
                null
            }
            if (!identityStartupChecked) {
                KartPadPrivateServerSettings.configureLaunch(this)
                KartPadCountrySetting.configureLaunch(this)
                KartPadGpuDriverSettings.configureLaunch(this)
            }
            configureDebugLocalWfcRoute()
            configureDebugRkgInput()
            configureDebugStateTrace()
            // Sync 120 FPS Races and unmuted sound levels into Config.toml before SDL loads
            // native libraries so C++ static initializers and Aurora startup see the saved
            // values on cold launch (#632, #628).
            val startup120Fps =
                if (launchEngine == KartPadNativeRuntime.WIICOMPILED &&
                    !KartPadExitDiagnostics.previousRunCrashed(this) &&
                    KartPadTouchSettings.frameInterpolationFps(this) == 120
                ) {
                    120
                } else {
                    0
                }
            KartPadVulkanOptions.setFrameInterpolationFps(filesDir, startup120Fps)
            val (startupMusic, startupSounds) = KartPadSoundSettings.effective(this)
            runCatching { KartPadSoundSettings.persist(filesDir, startupMusic, startupSounds) }
        }
        KartPadJoystickHandler.install()
        super.onCreate(savedInstanceState)
        KartPadPhoneAdviceDialog.warmUp()
        KartPadExitDiagnostics.mark(this, runtimeProfile)
        if (mBrokenLibraries) return
        if (KartPadNativeRuntime.fellBackToClassic) {
            android.widget.Toast.makeText(this,
                "The WiiCompiled graphics beta closed twice while starting, so KartPad is using Classic graphics. " +
                    "You can try the beta again in Speed & Graphics → Graphics Engine.", android.widget.Toast.LENGTH_LONG).show()
        }
        if (KartPadGpuDriverSettings.fellBackToSystem) {
            android.widget.Toast.makeText(this,
                "The GPU driver you chose stopped the game, so KartPad is using the phone's driver. " +
                    "You can choose a driver again in Speed & Graphics → GPU Driver.", android.widget.Toast.LENGTH_LONG).show()
        }
        // 120 FPS Races is experimental: if the game crashed last time with it on, turn it off.
        if (KartPadTouchSettings.activeFrameInterpolationFps(this) != 0 && KartPadExitDiagnostics.previousRunCrashed(this)) {
            KartPadTouchSettings.setFrameInterpolationFps(this, 0)
            KartPadVulkanOptions.setFrameInterpolationFps(filesDir, 0)
            android.widget.Toast.makeText(this,
                "KartPad closed unexpectedly with 120 FPS Races on, so it's off now. " +
                    "You can turn it on again in Speed & Graphics.", android.widget.Toast.LENGTH_LONG).show()
        }
        // A minute of play means this start worked; see KartPadNativeRuntime.
        activityHandler.postDelayed(
            {
                if (!isFinishing && !isDestroyed) {
                    KartPadNativeRuntime.markStarted(filesDir)
                    KartPadGpuDriverSettings.markStarted(this)
                }
            }, KartPadNativeRuntime.HEALTHY_RUN_MS)
        // On the driver behind missing characters, point to Turnip once, after the game is up.
        activityHandler.postDelayed(
            {
                if (!isFinishing && !isDestroyed && activityResumed) {
                    KartPadPhoneAdviceDialog.showOnceIfDriverNeeded(this) { showGpuDriverSettings() }
                }
            }, PHONE_ADVICE_DELAY_MS)
        // The runtime decides within seconds whether the chosen GPU driver loaded; say so if it didn't.
        activityHandler.postDelayed(
            {
                if (!isFinishing && !isDestroyed) {
                    val appContext = applicationContext
                    Thread({
                        val problem = runCatching { KartPadGpuDriverSettings.loadProblem(appContext) }.getOrNull()
                        if (problem != null) {
                            activityHandler.post {
                                if (!isFinishing && !isDestroyed && activityResumed) {
                                    android.widget.Toast.makeText(this,
                                        "The GPU driver you chose didn't load, so this game uses the phone's driver. " +
                                            "Speed & Graphics → GPU Driver shows why.", android.widget.Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }, "KartPadDriverProblemCheck").apply { isDaemon = true }.start()
                }
            }, 8_000)
        nativeEnableActivityRecreation()
        KartPadThermalScaler.setEnabled(KartPadTouchSettings.thermalAutoScale(this))
        thermalMonitor = KartPadThermalMonitor(
            context = this,
            onFactorChanged = { applyDisplaySettings() },
            onThermalNotice = { note ->
                if (!isFinishing && activityResumed) {
                    android.widget.Toast.makeText(this, note, android.widget.Toast.LENGTH_LONG).show()
                }
            },
        )
        applyDisplayRefreshMode()
        inputManager = getSystemService(InputManager::class.java)
        runDebugRetroRewindExtractionFixture()
        runDebugRetroRewindWorkerFixture()
        kartPadOverlay = KartPadOverlayView(this)
        val debugMotionSensorMode = if (BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME) {
            intent.getStringExtra(DEBUG_EXTRA_MOTION_SENSOR)?.also {
                check(it == "standard" || it == "inverted") {
                    "unsupported motion sensor fixture mode $it"
                }
                KartPadTouchSettings.setMotionEnabled(this, true)
                KartPadTouchSettings.setMotionInverted(this, it == "inverted")
                KartPadTouchSettings.setMotionSensitivity(this, 1f)
            }
        } else {
            null
        }
        motionSteering = KartPadMotionSteering(this, onShakeTrick = {
            kartPadOverlay.triggerShakeTrick()
        }) { value ->
            val applySample = {
                if (kartPadOverlay.hasWindowFocus()) kartPadOverlay.setMotionSteering(value)
                if (debugMotionSensorMode != null) {
                    Log.i(
                        TAG,
                        "A4 motion sensor sample mode=$debugMotionSensorMode steering=$value",
                    )
                }
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                applySample()
            } else {
                kartPadOverlay.post(applySample)
            }
        }
        val debugTouchOverlay = BuildConfig.DEBUG &&
            intent.getBooleanExtra(DEBUG_EXTRA_TOUCH_OVERLAY, false)
        val debugMultiPointer = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_MULTI_POINTER, false)
        val debugHitMap = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_HIT_MAP, false)
        val debugAccessibilityActions = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_ACCESSIBILITY_ACTIONS, false)
        val debugControllerSetup = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_CONTROLLER_SETUP, false)
        val debugMenu = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_MENU, false)
        val debugModalClear = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_MODAL_CLEAR, false)
        val debugLifecycleClear = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_LIFECYCLE_CLEAR, false)
        val debugActivityRecreate = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_ACTIVITY_RECREATE, false)
        val debugActivityRecreateRestored = debugActivityRecreate &&
            savedInstanceState?.getBoolean(DEBUG_STATE_ACTIVITY_RECREATE) == true
        val debugPersistence = if (BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME) {
            intent.getStringExtra(DEBUG_EXTRA_TOUCH_PERSISTENCE)
        } else {
            null
        }
        val debugTouchSettings = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_TOUCH_SETTINGS, false)
        val debugTouchSettingsFlow = if (BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME) {
            intent.getStringExtra(DEBUG_EXTRA_TOUCH_SETTINGS_FLOW)
        } else {
            null
        }
        val debugTouchEditor = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_TOUCH_EDITOR, false)
        val debugGasLock = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_GAS_LOCK, false)
        kartPadOverlay.visibility = if (
            BuildConfig.GAME_RUNTIME || debugTouchOverlay || debugModalClear ||
                debugLifecycleClear || debugActivityRecreate || debugPersistence != null || debugTouchSettings ||
                debugTouchEditor || debugGasLock || debugHitMap || debugAccessibilityActions ||
                debugMotionSensorMode != null || debugTouchSettingsFlow != null
        ) {
            android.view.View.VISIBLE
        } else {
            android.view.View.GONE
        }
        mLayout.addView(
            kartPadOverlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        if (BuildConfig.GAME_RUNTIME) {
            addMenuButton()
            addLayoutEditorBar()
            KartPadDeviceRumble.attach(applicationContext)
            applyControllerMapping()
            applyDisplaySettings()
            val (startupMusic, startupSounds) = KartPadSoundSettings.effective(this)
            nativeApplySoundLevels(startupMusic, startupSounds)
            kartPadOverlay.postDelayed({ applyDisplaySettings() }, 1_000L)
        } else if (debugControllerSetup) {
            addMenuButton()
            menuButton.postDelayed({ showControllerPlayers() }, 1_000L)
        } else if (debugMenu) {
            addMenuButton()
            menuButton.postDelayed({ showKartPadMenu() }, 1_000L)
        } else if (debugModalClear) {
            addMenuButton()
            kartPadOverlay.post {
                runCatching {
                    val held = kartPadOverlay.runDebugHoldAForModalFixture()
                    showKartPadMenu()
                    check(kartPadOverlay.debugTouchStateIsNeutral()) {
                        "touch state remained active after menu presentation"
                    }
                    Log.i(TAG, "A4 modal clear fixture passed $held neutral=0x0 owners=0")
                }.onFailure { Log.e(TAG, "A4 modal clear fixture failed", it) }
            }
        } else if (debugTouchSettings) {
            kartPadOverlay.postDelayed({ showTouchControlSettings() }, 1_000L)
        } else if (debugTouchSettingsFlow != null) {
            kartPadOverlay.postDelayed(
                { showTouchControlSettings(debugSettingsFlow = debugTouchSettingsFlow) },
                1_000L,
            )
        } else if (debugTouchEditor) {
            addMenuButton()
            addLayoutEditorBar()
            kartPadOverlay.postDelayed({ showTouchControlSettings(debugEditorFlow = true) }, 1_000L)
        } else if (debugGasLock) {
            kartPadOverlay.post {
                kartPadOverlay.runDebugGasLockFixture(
                    onSuccess = { Log.i(TAG, "A4 gas lock fixture passed $it") },
                    onFailure = { Log.e(TAG, "A4 gas lock fixture failed", it) },
                )
            }
        }
        if (debugTouchOverlay && debugMultiPointer) {
            kartPadOverlay.post {
                runCatching { kartPadOverlay.runDebugMultiPointerFixture() }
                    .onSuccess { Log.i(TAG, "A4 multi-pointer fixture passed $it") }
                    .onFailure { Log.e(TAG, "A4 multi-pointer fixture failed", it) }
            }
        }
        if (debugTouchOverlay && debugHitMap) {
            kartPadOverlay.post {
                runCatching { kartPadOverlay.runDebugHitMapFixture() }
                    .onSuccess { Log.i(TAG, "A4 hit-map fixture passed $it") }
                    .onFailure { Log.e(TAG, "A4 hit-map fixture failed", it) }
            }
        }
        if (debugTouchOverlay && debugAccessibilityActions) {
            kartPadOverlay.post {
                kartPadOverlay.runDebugAccessibilityActionsFixture(
                    onSuccess = { Log.i(TAG, "A4 accessibility actions passed $it") },
                    onFailure = { Log.e(TAG, "A4 accessibility actions failed", it) },
                )
            }
        }
        if (debugLifecycleClear) {
            kartPadOverlay.post {
                runCatching {
                    val held = kartPadOverlay.runDebugHoldAForModalFixture()
                    debugLifecycleClearArmed = true
                    Log.i(TAG, "A4 lifecycle clear fixture armed $held")
                }.onFailure { Log.e(TAG, "A4 lifecycle clear fixture failed", it) }
            }
        }
        if (debugActivityRecreate) {
            kartPadOverlay.post {
                if (debugActivityRecreateRestored) {
                    runCatching {
                        check(kartPadOverlay.debugTouchStateIsNeutral()) {
                            "recreated touch overlay did not start neutral"
                        }
                        val persisted = kartPadOverlay.runDebugPersistenceFixture()
                        "new=neutral $persisted"
                    }.onSuccess {
                        KartPadTouchSettings.resetTouchControls(this)
                        Log.i(TAG, "A4 activity recreation fixture passed $it")
                    }.onFailure {
                        KartPadTouchSettings.resetTouchControls(this)
                        Log.e(TAG, "A4 activity recreation fixture failed", it)
                    }
                } else {
                    runCatching {
                        KartPadTouchSettings.resetTouchControls(this)
                        KartPadTouchSettings.setOrigin(
                            this,
                            "A",
                            android.graphics.PointF(0.55f, 0.55f),
                        )
                        KartPadTouchSettings.setControlSize(this, "A", 1.25f)
                        KartPadTouchSettings.setHidden(this, "B", true)
                        val held = kartPadOverlay.runDebugHoldAForModalFixture()
                        debugActivityRecreateRequested = true
                        Log.i(TAG, "A4 activity recreation fixture armed $held")
                        recreate()
                    }.onFailure {
                        KartPadTouchSettings.resetTouchControls(this)
                        Log.e(TAG, "A4 activity recreation fixture failed", it)
                    }
                }
            }
        }
        when (debugPersistence) {
            "seed" -> {
                KartPadTouchSettings.resetTouchControls(this)
                KartPadTouchSettings.setOrigin(this, "A", android.graphics.PointF(0.55f, 0.55f))
                KartPadTouchSettings.setControlSize(this, "A", 1.25f)
                KartPadTouchSettings.setHidden(this, "B", true)
                Log.i(TAG, "A4 touch persistence fixture seeded a=0.55,0.55 size=1.25 b=hidden")
            }
            "verify" -> kartPadOverlay.post {
                runCatching { kartPadOverlay.runDebugPersistenceFixture() }
                    .onSuccess {
                        Log.i(TAG, "A4 touch persistence fixture passed $it")
                        KartPadTouchSettings.resetTouchControls(this)
                    }
                    .onFailure { Log.e(TAG, "A4 touch persistence fixture failed", it) }
            }
        }
        mLayout.bringChildToFront(kartPadOverlay)
        if (::menuButton.isInitialized) mLayout.bringChildToFront(menuButton)
        if (::editorBar.isInitialized) mLayout.bringChildToFront(editorBar)
        if (BuildConfig.GAME_RUNTIME) {
            shaderPrecompilePlan?.takeIf { it.enabled }?.let(::startShaderPrecompileOverlay)
        }
        Log.i(TAG, "A0 SDLActivity shell created")
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val device = event.device
        val external = device != null && !device.isVirtual &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && device.isExternal
        val routed = KartPadControllerKeys.routes(
                event.keyCode, event.source, event.deviceId, device != null,
                device?.sources ?: 0, external,
            )
        KartPadControllerLog.record(
            event, KartPadControllerKeys.sdlReadsDevice(event.deviceId, device != null, device?.sources ?: 0), routed,
        )
        if (device != null && KartPadControllerKeys.dropsKey(event.keyCode, device.sources, device.keyboardType)) {
            return true
        }
        if (!routed) {
            return super.dispatchKeyEvent(event)
        }
        val mapping = cachedControllerMapping ?: KartPadControllerMapping.load(this).also { cachedControllerMapping = it }
        val mask = KartPadControllerKeys.classicMask(event.keyCode, mapping)
        routedControllerButtons = when (event.action) {
            KeyEvent.ACTION_DOWN -> routedControllerButtons or mask
            KeyEvent.ACTION_UP -> routedControllerButtons and mask.inv()
            else -> routedControllerButtons
        }
        if (::kartPadOverlay.isInitialized) kartPadOverlay.setControllerKeyButtons(routedControllerButtons)
        if (loggedRoutedControllers.add(event.deviceId)) {
            Log.i(TAG, "Routing controller keys SDL does not read: device=${device?.name ?: "virtual"} " +
                "sources=0x${Integer.toHexString(device?.sources ?: event.source)}")
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        if (mBrokenLibraries) return
        if (::inputManager.isInitialized && !inputListenerRegistered) {
            inputManager.registerInputDeviceListener(inputDeviceListener, null)
            inputListenerRegistered = true
        }
        refreshControllerHandoff()
        KartPadDeviceRumble.setPaused(false)
        if (::motionSteering.isInitialized) motionSteering.start()
        if (BuildConfig.GAME_RUNTIME) KartPadRuntimeHealth.start(this, runtimeProfile)
        if (BuildConfig.GAME_RUNTIME) {
            window.decorView.removeCallbacks(slowRaceCheck)
            window.decorView.postDelayed(slowRaceCheck, KartPadSlowRaceOffer.POLL_MS)
        }
        if (BuildConfig.GAME_RUNTIME && shaderPrecompileController?.phase != KartPadShaderPrecompileController.Phase.DONE &&
            shaderPrecompileOverlay?.visibility == View.VISIBLE) {
            window.decorView.removeCallbacks(shaderPrecompilePoll)
            window.decorView.postDelayed(shaderPrecompilePoll, KartPadShaderPrecompile.POLL_INTERVAL_MS)
        }
        activityResumed = true
        requestGameAudioFocus()
        KartPadThermalScaler.setEnabled(KartPadTouchSettings.thermalAutoScale(this))
        thermalMonitor?.start()
        if (BuildConfig.GAME_RUNTIME && ::kartPadOverlay.isInitialized) {
            applyDisplaySettings()
        } else {
            applyDisplayRefreshMode()
        }
        syncGameState()
        hideGameSystemBars()
    }

    override fun onPause() {
        activityResumed = false
        abandonGameAudioFocus()
        thermalMonitor?.stop()
        syncGameState()
        routedControllerButtons = 0
        KartPadDeviceRumble.setPaused(true)
        KartPadRuntimeHealth.stop()
        window.decorView.removeCallbacks(slowRaceCheck)
        window.decorView.removeCallbacks(shaderPrecompilePoll)
        if (::menuButton.isInitialized) menuButton.removeCallbacks(rehideMenu)
        kartPadMenu?.dismiss()
        if (::editorBar.isInitialized && editorBar.visibility == View.VISIBLE) {
            finishLayoutEditing(returnToSettings = false)
        }
        if (::inputManager.isInitialized && inputListenerRegistered) {
            inputManager.unregisterInputDeviceListener(inputDeviceListener)
            inputListenerRegistered = false
        }
        if (::kartPadOverlay.isInitialized) {
            kartPadOverlay.clearTouchInput()
            verifyDebugLifecycleClear("pause")
            if (debugActivityRecreateRequested) {
                check(kartPadOverlay.debugTouchStateIsNeutral()) {
                    "touch state remained active while recreating activity"
                }
                Log.i(TAG, "A4 activity recreation fixture outgoing old=neutral")
            }
        }
        if (::motionSteering.isInitialized) motionSteering.stop()
        super.onPause()
    }

    override fun onDestroy() {
        activityHandler.removeCallbacksAndMessages(null)
        window?.decorView?.removeCallbacks(slowRaceCheck)
        window?.decorView?.removeCallbacks(shaderPrecompilePoll)
        if (::menuButton.isInitialized) menuButton.removeCallbacks(rehideMenu)
        touchSettingsDialog?.dismiss()
        touchSettingsDialog = null
        resetTouchLayoutDialog?.dismiss()
        resetTouchLayoutDialog = null
        kartPadMenu?.dismiss()
        kartPadMenu = null
        runCatching { activeProgressDialog?.dismiss() }
        activeProgressDialog = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("save_document_profile", saveDocumentProfile)
        outState.putInt("ghost_license", ghostLicense)
        outState.putInt("ghost_slot", ghostSlot)
        outState.putBoolean("ghost_downloaded", ghostDownloaded)
        outState.putString("retro_ghost_selection", retroGhostSelection)
        if (debugActivityRecreateRequested) {
            outState.putBoolean(DEBUG_STATE_ACTIVITY_RECREATE, true)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus && ::kartPadOverlay.isInitialized) {
            kartPadOverlay.clearTouchInput()
            verifyDebugLifecycleClear("focus-loss")
        }
        super.onWindowFocusChanged(hasFocus)
        if (::motionSteering.isInitialized) {
            if (hasFocus) motionSteering.start() else motionSteering.stop()
        }
        activityHasFocus = hasFocus
        syncGameState()
        if (hasFocus) hideGameSystemBars()
    }

    override fun sendCommand(command: Int, data: Any?): Boolean {
        // SDL queues a windowed-style command during startup and native window
        // creation. It can run after onResume/onWindowFocusChanged and restore
        // the system bars (#202). Keep SDL's own immersive-mode state in sync
        // with this game Activity, including its automatic re-hide after a swipe.
        return super.sendCommand(command, if (command == COMMAND_CHANGE_WINDOW_STYLE) 1 else data)
    }

    @Suppress("DEPRECATION")
    private fun hideGameSystemBars() {
        // SDL creates the game window non-fullscreen on Android, which sets
        // FLAG_FORCE_NOT_FULLSCREEN. Hiding the bars alone can leave their area
        // reserved on devices without enforced edge-to-edge (Android 14 and
        // earlier), showing a black band where the status bar was.
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN)
        // Fill Screen also draws into display cutouts. Some handhelds (the AYN
        // Thor, #202) report one along a long edge, which otherwise stays a
        // black band; other aspect modes keep phones' camera cutouts clear.
        val cutoutMode = when {
            KartPadTouchSettings.aspectMode(this) != 2 ->
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            Build.VERSION.SDK_INT >= 30 ->
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else -> android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (window.attributes.layoutInDisplayCutoutMode != cutoutMode) {
            window.attributes = window.attributes.also { it.layoutInDisplayCutoutMode = cutoutMode }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let { controller ->
                controller.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        kartPadMenu?.dismiss()
        if (::kartPadOverlay.isInitialized) kartPadOverlay.clearTouchInput()
        super.onConfigurationChanged(newConfig)
        applyDisplayRefreshMode()
        if (::menuButton.isInitialized) menuButton.requestApplyInsets()
    }

    private fun verifyDebugLifecycleClear(reason: String) {
        if (!debugLifecycleClearArmed) return
        check(kartPadOverlay.debugTouchStateIsNeutral()) {
            "touch state remained active after $reason"
        }
        debugLifecycleClearArmed = false
        Log.i(TAG, "A4 lifecycle clear fixture passed reason=$reason neutral=0x0 owners=0")
    }

    private fun refreshControllerHandoff() {
        if (!BuildConfig.GAME_RUNTIME || !::kartPadOverlay.isInitialized ||
            !::inputManager.isInitialized
        ) return
        val controllerCount = inputManager.inputDeviceIds.count { deviceId ->
            inputManager.getInputDevice(deviceId)?.let(::isGameController) == true
        }
        if (controllerCount > 0) kartPadOverlay.clearTouchInput()
        kartPadOverlay.setControllerConnected(controllerCount > 0)
        kartPadOverlay.setHiddenForController(
            controllerCount > 0 && KartPadTouchSettings.hideOnController(this),
        )
        menuHiddenForController = controllerCount > 0 && KartPadTouchSettings.hideOnController(this)
        if (::menuButton.isInitialized) {
            menuButton.removeCallbacks(rehideMenu)
            setMenuShown(!menuHiddenForController)
        }
        Log.i(TAG, "A4 controller handoff count=$controllerCount")
    }

    private fun setMenuShown(shown: Boolean) {
        menuButton.animate().cancel()
        menuButton.animate().alpha(if (shown) 1f else 0f).setDuration(200L).start()
        menuButton.isEnabled = shown
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (menuHiddenForController && event.actionMasked == MotionEvent.ACTION_DOWN &&
            ::menuButton.isInitialized
        ) {
            setMenuShown(true)
            menuButton.removeCallbacks(rehideMenu)
            menuButton.postDelayed(rehideMenu, 5_000L)
        }
        return super.dispatchTouchEvent(event)
    }

    private fun addMenuButton() {
        menuButton = Button(this).apply {
            text = "⋯"
            textSize = 24f
            setTextColor(Color.WHITE)
            contentDescription = "Menu"
            gravity = Gravity.CENTER
            minWidth = 0
            minHeight = 0
            setPadding(0, 0, 0, dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(190, 20, 20, 20))
                setStroke(dp(1), Color.argb(100, 255, 255, 255))
            }
            setOnClickListener { showKartPadMenu() }
        }
        val params = RelativeLayout.LayoutParams(dp(44), dp(44)).apply {
            addRule(RelativeLayout.ALIGN_PARENT_END)
            addRule(RelativeLayout.ALIGN_PARENT_TOP)
            setMargins(0, dp(8), dp(12), 0)
        }
        mLayout.addView(menuButton, params)
        menuButton.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reportMenuButtonFrame() }
        if (::kartPadOverlay.isInitialized) {
            kartPadOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reportMenuButtonFrame() }
        }
        menuButton.setOnApplyWindowInsetsListener { _, insets ->
            applyMenuSafeInsets(insets)
            insets
        }
        menuButton.requestApplyInsets()
    }

    /** Start on the touch overlay keeps clear of the ⋯ button wherever the insets put it. */
    private fun reportMenuButtonFrame() {
        if (!::menuButton.isInitialized || !::kartPadOverlay.isInitialized) return
        val button = IntArray(2)
        val overlay = IntArray(2)
        menuButton.getLocationInWindow(button)
        kartPadOverlay.getLocationInWindow(overlay)
        val left = (button[0] - overlay[0]).toFloat()
        val top = (button[1] - overlay[1]).toFloat()
        kartPadOverlay.setMenuButtonFrame(left, top, left + menuButton.width, top + menuButton.height)
    }

    @Suppress("DEPRECATION")
    private fun applyMenuSafeInsets(insets: WindowInsets) {
        val priorTop = menuSafeInsetTop
        val priorEnd = menuSafeInsetEnd
        val priorBottom = menuSafeInsetBottom
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val safe = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            menuSafeInsetTop = safe.top
            menuSafeInsetEnd = safe.right
            menuSafeInsetBottom = safe.bottom
        } else {
            menuSafeInsetTop = maxOf(
                insets.stableInsetTop,
                insets.systemWindowInsetTop,
                insets.displayCutout?.safeInsetTop ?: 0,
            )
            menuSafeInsetEnd = maxOf(
                insets.stableInsetRight,
                insets.systemWindowInsetRight,
                insets.displayCutout?.safeInsetRight ?: 0,
            )
            menuSafeInsetBottom = maxOf(
                insets.stableInsetBottom,
                insets.systemWindowInsetBottom,
                insets.displayCutout?.safeInsetBottom ?: 0,
            )
        }
        (menuButton.layoutParams as? RelativeLayout.LayoutParams)?.let { params ->
            params.topMargin = menuSafeInsetTop + dp(8)
            params.marginEnd = menuSafeInsetEnd + dp(12)
            menuButton.layoutParams = params
        }
        if (
            menuSafeInsetsInitialized &&
            (priorTop != menuSafeInsetTop || priorEnd != menuSafeInsetEnd ||
                priorBottom != menuSafeInsetBottom)
        ) {
            kartPadMenu?.dismiss()
            if (::kartPadOverlay.isInitialized) {
                kartPadOverlay.clearTouchInput()
                if (BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME) {
                    check(kartPadOverlay.debugTouchStateIsNeutral())
                    Log.i(TAG, "A4 menu inset transition passed neutral=0x0 owners=0")
                }
            }
        }
        menuSafeInsetsInitialized = true
    }

    private fun showKartPadMenu() {
        kartPadOverlay.clearTouchInput()
        showKartPadMenuPage(
            "KartPad",
            listOf(
                MenuRow("Return to KartPad Menu", R.drawable.ic_kartpad_gobackward) {
                    closeKartPadMenu {
                        startActivity(Intent(this, KartPadPausedMenuActivity::class.java)
                            .putExtra(EXTRA_RUNTIME_PROFILE, runtimeProfile))
                    }
                },
                MenuRow("Multiplayer…", R.drawable.ic_kartpad_multiplayer) {
                    closeKartPadMenu(::showMultiplayer)
                },
                MenuRow("Controls", R.drawable.ic_kartpad_gamecontroller, submenu = true) {
                    showControlsMenu()
                },
                MenuRow("Speed & Graphics", R.drawable.ic_kartpad_speedometer, submenu = true) {
                    showGraphicsMenu()
                },
                MenuRow("Display", R.drawable.ic_kartpad_display, submenu = true) {
                    showDisplayMenu()
                },
                MenuRow("Sound…", R.drawable.ic_kartpad_speaker) {
                    closeKartPadMenu(::showSoundSettings)
                },
                MenuRow("Game Data & Saves", R.drawable.ic_kartpad_folder, submenu = true) {
                    showGameDataMenu()
                },
                MenuRow("Report a Problem…", R.drawable.ic_kartpad_report) {
                    closeKartPadMenu(::showReportProblem)
                },
            ) + if (BuildConfig.VERSION_NAME.contains("diagnostics")) listOf(
                MenuRow("Test Native Crash…", R.drawable.ic_kartpad_report) {
                    closeKartPadMenu {
                        AlertDialog.Builder(this).setTitle("Test Native Crash?")
                            .setMessage("This intentionally closes KartPad to test crash reporting. Finish your race first. Reopen KartPad afterward and export the test session. Unsaved progress may be lost.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Crash Test") { _, _ -> nativeTestDiagnosticCrash() }.show()
                    }
                }
            ) else emptyList(),
        )
    }

    private fun showControlsMenu() = showKartPadMenuPage(
        "Controls",
        listOf(
            MenuRow("Controller Button Mapping…", R.drawable.ic_kartpad_gamecontroller) {
                closeKartPadMenu(::showControllerMapping)
            },
            MenuRow("Touch Control Settings…", R.drawable.ic_kartpad_hand) {
                closeKartPadMenu(::showTouchControlSettings)
            },
            MenuRow("Controller Player Setup…", R.drawable.ic_kartpad_gamecontroller) {
                closeKartPadMenu(::showControllerPlayers)
            },
            MenuRow("Shake to Trick…", R.drawable.ic_kartpad_gyroscope) {
                closeKartPadMenu(::showShakeTricks)
            },
            MenuRow("Motion Steering…", R.drawable.ic_kartpad_gyroscope) {
                closeKartPadMenu(::showMotionSteering)
            },
            MenuRow("Experimental Wii Remote + Nunchuk…", R.drawable.ic_kartpad_antenna) {
                closeKartPadMenu {
                    showParityBoundary(
                        "Experimental Wii Remote + Nunchuk",
                        "Direct Wii Remote pairing is not available in this Android build. Android-supported Bluetooth and USB gamepads still work through the controller layer.",
                    )
                }
            },
        ),
        showBack = true,
    )

    // Display holds the same settings as on iPhone, iPad and Mac.
    private fun showDisplayMenu(): Unit = showKartPadMenuPage(
        "Display", listOf(
            MenuRow("Show FPS Counter", R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.showFps(this)) {
                setShowFps(!KartPadTouchSettings.showFps(this))
                showDisplayMenu()
            },
            MenuRow("FPS Counter Size", R.drawable.ic_kartpad_speedometer, submenu = true,
                detail = FPS_SIZE_LABELS[KartPadTouchSettings.fpsSize(this).coerceIn(FPS_SIZE_LABELS.indices)]) {
                closeKartPadMenu(::showFpsSizeSettings)
            },
            MenuRow("Aspect Ratio", R.drawable.ic_kartpad_display, submenu = true,
                detail = ASPECT_LABELS[KartPadTouchSettings.aspectMode(this).coerceIn(ASPECT_LABELS.indices)]) {
                closeKartPadMenu(::showAspectRatioSettings)
            },
            MenuRow("Render Resolution", R.drawable.ic_kartpad_display, submenu = true,
                detail = RESOLUTION_LABELS[resolutionIndex()]) {
                closeKartPadMenu(::showResolutionSettings)
            },
            MenuRow("Disable Bloom", R.drawable.ic_kartpad_display,
                switchOn = nativeIsBloomDisabled(),
                detail = "Removes bright-area glow. Applies at the next scene.") {
                if (nativeSetBloomDisabled(!nativeIsBloomDisabled())) {
                    showDisplayMenu()
                } else {
                    closeKartPadMenu {
                        AlertDialog.Builder(this).setTitle("Could Not Save Setting")
                            .setMessage("The bloom setting could not be saved. Please try again.")
                            .setPositiveButton("OK", null).show()
                    }
                }
            },
            MenuRow("App Icon", R.drawable.ic_kartpad_display, submenu = true,
                detail = KartPadAppIcon.titles[KartPadAppIcon.current(this)]) {
                closeKartPadMenu(::showAppIconSettings)
            },
        ), showBack = true,
    )

    // The Speed choice and its two switches match iPhone and iPad; the rows after them are Android-only.
    private fun showGraphicsMenu(): Unit = showKartPadMenuPage(
        "Speed & Graphics", listOfNotNull(
            MenuRow("Speed", R.drawable.ic_kartpad_speedometer, submenu = true,
                detail = KartPadTouchSettings.speedPreset(this)?.label ?: KartPadSpeedPreset.CUSTOM_LABEL) {
                closeKartPadMenu(::showSpeedPresetSettings)
            },
            MenuRow("Recommended for This Phone", R.drawable.ic_kartpad_display,
                detail = KartPadPhoneAdviceDialog.menuDetail(this)) {
                closeKartPadMenu { KartPadPhoneAdviceDialog.show(this) { showGpuDriverSettings() } }
            },
            MenuRow("Check This Phone's Speed", R.drawable.ic_kartpad_speedometer,
                detail = "Measure frame time, clocks and thermal state, with one-tap copy for reports") {
                closeKartPadMenu(::showSpeedCheckDialog)
            },
            MenuRow("30 FPS Races", R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.thirtyFpsRaces(this),
                detail = "Races at normal speed, drawn at 30 FPS. For devices that slow down. From the next race.") {
                val on = !KartPadTouchSettings.thirtyFpsRaces(this)
                KartPadTouchSettings.setThirtyFpsRaces(this, on)
                // In-between frames assume 60 FPS races, so the two switches exclude each other.
                if (on) KartPadTouchSettings.setFrameInterpolationFps(this, 0)
                applyDisplaySettings()
                showGraphicsMenu()
            },
            MenuRow("Simpler Computer Karts", R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.simplerComputerKarts(this),
                detail = "Computer karts use split-screen models. Saves CPU. From the next race.") {
                KartPadTouchSettings.setSimplerComputerKarts(this, !KartPadTouchSettings.simplerComputerKarts(this))
                applyDisplaySettings()
                showGraphicsMenu()
            },
            if (KartPadNativeRuntime.isAvailable()) MenuRow("Graphics Engine", R.drawable.ic_kartpad_display,
                submenu = true, detail = KartPadNativeRuntime.label(filesDir)) {
                closeKartPadMenu(::showGraphicsEngineSettings)
            } else null,
            if (KartPadNativeRuntime.runningBeta()) MenuRow("120 FPS Races (Experimental)", R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.frameInterpolationFps(this) == 120,
                detail = "Adds in-between frames in races, for fast phones with 120 Hz screens. Uses more power; may show glitches.") {
                val on = KartPadTouchSettings.frameInterpolationFps(this) != 120
                KartPadTouchSettings.setFrameInterpolationFps(this, if (on) 120 else 0)
                if (on) KartPadTouchSettings.setThirtyFpsRaces(this, false)
                applyDisplaySettings()
                showGraphicsMenu()
            } else null,
            if (KartPadNativeRuntime.isLikelyAdreno() || KartPadGpuDriverSettings.selectedName(this) != null) {
                MenuRow("GPU Driver", R.drawable.ic_kartpad_display, submenu = true,
                    detail = KartPadGpuDriverSettings.menuDetail(this)) {
                    closeKartPadMenu(::showGpuDriverSettings)
                }
            } else null,
            MenuRow("Vulkan & Driver Options", R.drawable.ic_kartpad_display, submenu = true,
                detail = vulkanOptionsMenuDetail()) {
                closeKartPadMenu(::showVulkanOptionsMenu)
            },
            MenuRow("HD Textures…", R.drawable.ic_kartpad_display,
                detail = KartPadTextureReplacements.menuDetail(filesDir)) {
                closeKartPadMenu(::showTextureReplacements)
            },
            MenuRow("Precompile Shaders at Launch", R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.precompileShadersAtLaunch(this),
                detail = KartPadShaderPrecompile.menuDetail(this)) {
                val on = !KartPadTouchSettings.precompileShadersAtLaunch(this)
                KartPadTouchSettings.setPrecompileShadersAtLaunch(this, on)
                showGraphicsMenu()
            },
            MenuRow("Graphics Diagnostics…", R.drawable.ic_kartpad_display,
                // Where the GPU Driver row is shown, it is the fix to try before these tests (#104).
                detail = if (KartPadNativeRuntime.isLikelyAdreno() || KartPadGpuDriverSettings.selectedName(this) != null)
                    "Character tests for Snapdragon phones. Try GPU Driver first."
                else "Character fixes for Snapdragon phones") {
                closeKartPadMenu {
                    KartPadCharacterGraphicsTestDialog.show(
                        this,
                        if (KartPadNativeRuntime.isLikelyAdreno() || KartPadGpuDriverSettings.selectedName(this) != null)
                            ::showGpuDriverSettings
                        else null,
                    )
                }
            },
        ), showBack = true,
    )

    private fun resolutionIndex(): Int = RESOLUTION_SCALES.indices.firstOrNull {
        kotlin.math.abs(RESOLUTION_SCALES[it] - KartPadTouchSettings.resolutionScale(this)) < 0.01f
    } ?: RESOLUTION_SCALES.indexOfFirst { it == 1f }

    private fun showGameDataMenu() = showKartPadMenuPage(
        "Game Data & Saves", listOf(
            MenuRow("Player Identity…", R.drawable.ic_kartpad_mii) { closeKartPadMenu(::showPlayerIdentity) },
            MenuRow("Time Trial Ghosts (.rkg)…", R.drawable.ic_kartpad_folder) { closeKartPadMenu(::showGhostManager) },
            MenuRow("Manage Saves…", R.drawable.ic_kartpad_folder) { closeKartPadMenu(::showSaveManager) },
            MenuRow("Transfer Full Profile…", R.drawable.ic_kartpad_folder,
                detail = if (KartPadProfileTransfer.hasPending(filesDir)) "Pending import on restart" else "Saves, Miis, ratings and console identity") {
                closeKartPadMenu(::showProfileTransfer)
            },
            MenuRow("Manage Retro Rewind…", R.drawable.ic_kartpad_gobackward) { closeKartPadMenu { startActivity(Intent(this, RetroRewindInstallActivity::class.java)) } },
            MenuRow("Retro Rewind Music…", R.drawable.ic_kartpad_speaker) { closeKartPadMenu(::showRetroMusic) },
            MenuRow("Retro Rewind Mods…", R.drawable.ic_kartpad_folder,
                detail = KartPadRetroRewindMods.menuDetail(filesDir)) { closeKartPadMenu(::showRetroMods) },
            MenuRow("Import from Extracted Folder…", R.drawable.ic_kartpad_folder) { closeKartPadMenu { openGameDataManager(KartPadGameDataActivity.ACTION_IMPORT_FOLDER) } },
            MenuRow("Import or Reimport Wii Disc Image…", R.drawable.ic_kartpad_refresh) { closeKartPadMenu { openGameDataManager(KartPadGameDataActivity.ACTION_IMPORT) } },
            MenuRow("Remove Stored Game Data…", R.drawable.ic_kartpad_trash) { closeKartPadMenu { openGameDataManager(KartPadGameDataActivity.ACTION_REMOVE) } },
        ), showBack = true,
    )

    private fun showKartPadMenuPage(
        title: String,
        rows: List<MenuRow>,
        showBack: Boolean = false,
        onBack: () -> Unit = ::showKartPadMenu,
    ) {
        kartPadMenu?.dismiss()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.argb(246, 238, 238, 240))
                setStroke(dp(1), Color.argb(80, 255, 255, 255))
            }
            clipToOutline = true
        }
        val heading = TextView(this).apply {
            text = if (showBack) "‹  $title" else title
            contentDescription = title
            textSize = 14f
            setTextColor(Color.rgb(92, 92, 98))
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), 0, dp(18), 0)
            isClickable = showBack
            isFocusable = showBack
            if (showBack) setOnClickListener { onBack() }
        }
        card.addView(heading, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(38),
        ))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rowHeights = rows.map(::kartPadMenuRowHeight)
        rows.forEachIndexed { index, row ->
            if (index > 0) list.addView(View(this).apply {
                setBackgroundColor(Color.argb(44, 60, 60, 67))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                marginStart = dp(52)
            })
            list.addView(kartPadMenuRow(row), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                rowHeights[index],
            ))
        }
        card.addView(ScrollView(this).apply {
            isFillViewport = false
            addView(list)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))
        // Keep the whole iOS-sized menu card inside the short landscape viewport.
        // It intentionally covers its trigger while open, like an anchored system menu.
        val popupTop = menuSafeInsetTop + dp(8)
        val popupEnd = menuSafeInsetEnd + dp(12)
        val availableHeight = (
            resources.displayMetrics.heightPixels - popupTop - menuSafeInsetBottom - dp(16)
        ).coerceAtLeast(dp(88))
        val desiredHeight = dp(38) + rowHeights.sum() + (rows.size - 1).coerceAtLeast(0)
        kartPadMenu = PopupWindow(card, dp(320), minOf(availableHeight, desiredHeight), true).apply {
            isOutsideTouchable = true
            elevation = dp(12).toFloat()
            setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })
            setOnDismissListener {
                if (kartPadMenu === this) {
                    kartPadMenu = null
                    syncGameState()
                }
            }
            showAtLocation(mLayout, Gravity.TOP or Gravity.END, popupEnd, popupTop)
        }
        syncGameState()
    }

    private fun kartPadMenuRow(row: MenuRow): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(13), 0, dp(10), 0)
        contentDescription = when (row.switchOn) {
            null -> listOfNotNull(row.title, row.detail).joinToString(", ")
            else -> "${row.title}, ${if (row.switchOn) "on" else "off"}"
        }
        isClickable = true
        isFocusable = true
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                GradientDrawable().apply { setColor(Color.argb(42, 60, 60, 67)) },
            )
            addState(intArrayOf(), GradientDrawable().apply { setColor(Color.TRANSPARENT) })
        }
        addView(ImageView(this@KartPadActivity).apply {
            setImageResource(row.icon)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.rgb(38, 38, 40))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) })
        val texts = LinearLayout(this@KartPadActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(TextView(this@KartPadActivity).apply {
                text = row.title
                textSize = 16f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.rgb(22, 22, 24))
            })
            row.detail?.let { detail ->
                addView(TextView(this@KartPadActivity).apply {
                    text = detail
                    textSize = 13f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Color.rgb(98, 98, 104))
                })
            }
        }
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        when {
            row.switchOn != null -> addView(Switch(this@KartPadActivity).apply {
                // Shows the state only; the whole row is the control.
                isChecked = row.switchOn
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(8) })
            row.submenu -> addView(TextView(this@KartPadActivity).apply {
                text = "›"
                textSize = 28f
                setTextColor(Color.rgb(55, 55, 58))
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), ViewGroup.LayoutParams.MATCH_PARENT))
        }
        setOnClickListener { row.action() }
    }

    private fun kartPadMenuRowHeight(row: MenuRow): Int {
        val trailingWidth = when {
            row.switchOn != null -> 60
            row.submenu -> 24
            else -> 0
        }
        val availableTextWidth = dp(320 - 13 - 10 - 22 - 12 - trailingWidth).toFloat()
        fun lines(text: String, size: Float) = ceil(Paint().apply { textSize = sp(size) }.measureText(text) /
            availableTextWidth).toInt().coerceIn(1, 2)
        val titleHeight = sp(21f) * lines(row.title, 16f)
        val detailHeight = row.detail?.let { sp(17f) * lines(it, 13f) } ?: 0f
        return maxOf(dp(44), dp(12) + (titleHeight + detailHeight).roundToInt())
    }

    private fun closeKartPadMenu(action: () -> Unit) {
        kartPadMenu?.dismiss()
        action()
    }

    private fun setShowFps(show: Boolean) {
        KartPadTouchSettings.setShowFps(this, show)
        applyDisplaySettings()
    }

    private fun showFpsSizeSettings() {
        val labels = FPS_SIZE_LABELS
        AlertDialog.Builder(this)
            .setTitle("FPS Counter Size")
            .setSingleChoiceItems(labels, KartPadTouchSettings.fpsSize(this)) { dialog, which ->
                KartPadTouchSettings.setFpsSize(this, which)
                applyDisplaySettings()
                dialog.dismiss()
            }
            .setNegativeButton("Back") { _, _ -> showDisplayMenu() }
            .show()
    }

    /** Music and game-sound levels (#411). Off by default: everything plays at full volume. */
    private fun showSoundSettings() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(4))
        }
        val custom = Switch(this).apply {
            text = "Adjust music and game sounds"
            setTextColor(Color.WHITE)
            isChecked = KartPadSoundSettings.enabled(this@KartPadActivity)
            contentDescription = "Adjust music and game sounds separately"
        }
        val hint = settingsLabel(
            "When this is off, everything plays at full volume. Turn it on to lower or mute the music, the game sounds, or both.",
        ).apply { textSize = 14f }
        val musicLabel = settingsLabel("")
        val music = SeekBar(this).apply {
            max = 100
            progress = KartPadSoundSettings.musicPercent(this@KartPadActivity)
            contentDescription = "Music volume"
        }
        val soundsLabel = settingsLabel("")
        val sounds = SeekBar(this).apply {
            max = 100
            progress = KartPadSoundSettings.soundsPercent(this@KartPadActivity)
            contentDescription = "Game sounds volume: effects, voices and menus"
        }
        fun refresh() {
            musicLabel.text = if (music.progress == 0) "Music: off" else "Music: ${music.progress}%"
            soundsLabel.text = if (sounds.progress == 0) "Game sounds: off" else "Game sounds: ${sounds.progress}%"
            for (view in listOf(musicLabel, music, soundsLabel, sounds)) {
                view.isEnabled = custom.isChecked
                view.alpha = if (custom.isChecked) 1f else 0.4f
            }
        }
        fun changed() {
            KartPadSoundSettings.set(this, custom.isChecked, music.progress, sounds.progress)
            applySoundLevels(persist = false)
            refresh()
        }
        custom.setOnCheckedChangeListener { _, _ -> changed() }
        music.setOnSeekBarChangeListener(simpleSeekListener { changed() })
        sounds.setOnSeekBarChangeListener(simpleSeekListener { changed() })
        refresh()
        content.addView(custom)
        content.addView(hint)
        content.addView(musicLabel)
        content.addView(music)
        content.addView(soundsLabel)
        content.addView(sounds)
        AlertDialog.Builder(this)
            .setTitle("Sound")
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("Done", null)
            // Saved once, when the dialog closes; the runtime applies the saved levels at every start.
            .setOnDismissListener { applySoundLevels(persist = true) }
            .show()
    }

    private fun applySoundLevels(persist: Boolean) {
        val (music, sounds) = KartPadSoundSettings.effective(this)
        nativeApplySoundLevels(music, sounds)
        if (persist) {
            runCatching { KartPadSoundSettings.persist(filesDir, music, sounds) }
                .onFailure { Log.w("KartPadSound", "Sound levels were not saved", it) }
        }
    }

    private fun confirmSwitchGameVersion() {
        AlertDialog.Builder(this)
            .setTitle("Switch Game Version")
            .setMessage(
                "KartPad must restart the game runtime before switching between Original Mario Kart Wii and Retro Rewind.",
            )
            .setPositiveButton("Restart to Selector") { _, _ -> restartToGameSelector() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun restartToGameSelector() {
        KartPadNativeRuntime.markStarted(filesDir)
        KartPadGpuDriverSettings.markStarted(this)
        kartPadOverlay.clearTouchInput()
        val chooser = Intent(this, KartPadChooserActivity::class.java).apply {
            putExtra(KartPadChooserActivity.EXTRA_SKIP_PREFERRED_GAME, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        startActivity(chooser)
        menuButton.postDelayed({ kotlin.system.exitProcess(0) }, SELECTOR_RESTART_DELAY_MS)
    }

    private fun openGameDataManager(action: String) {
        startActivityForResult(
            Intent(this, KartPadGameDataActivity::class.java)
                .putExtra(KartPadGameDataActivity.EXTRA_ACTION, action),
            REQUEST_MANAGE_GAME_DATA,
        )
    }

    private fun vulkanOptionsMenuDetail(): String {
        val parts = mutableListOf<String>()
        if (KartPadVulkanOptions.skipUnreadyPipelines(filesDir)) parts += "Async shaders"
        if (KartPadTouchSettings.matchDisplayRefresh(this)) {
            val hz = KartPadDisplayRefresh.targetFps(KartPadTouchSettings.activeFrameInterpolationFps(this))
            parts += "${hz} Hz lock"
        }
        if (KartPadTouchSettings.sustainedPerformance(this)) parts += "Sustained perf"
        if (KartPadTouchSettings.thermalAutoScale(this)) parts += "Auto-cool"
        return if (parts.isEmpty()) "Vulkan pipelines, display refresh, thermal scaling and shader cache"
        else parts.joinToString(" · ")
    }

    /** Android-only Vulkan, display pacing, thermal scaling and shader cache options. */
    private fun showVulkanOptionsMenu(): Unit = showKartPadMenuPage(
        "Vulkan & Driver Options", listOfNotNull(
            MenuRow("Skip Unready Shaders", R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadVulkanOptions.skipUnreadyPipelines(filesDir),
                detail = "Avoids Vulkan shader stutter by compiling new objects in the background. Turn off if objects pop in.") {
                val next = !KartPadVulkanOptions.skipUnreadyPipelines(filesDir)
                KartPadVulkanOptions.setSkipUnreadyPipelines(filesDir, next)
                if (BuildConfig.GAME_RUNTIME) nativeApplySkipUnreadyPipelines(next)
                showVulkanOptionsMenu()
            },
            MenuRow("Disable Wii Copy Filter", R.drawable.ic_kartpad_display,
                switchOn = KartPadVulkanOptions.disableCopyFilter(filesDir),
                detail = "Sharper picture without the Wii's vertical blur filter. Turn off for softer original output.") {
                val next = !KartPadVulkanOptions.disableCopyFilter(filesDir)
                KartPadVulkanOptions.setDisableCopyFilter(filesDir, next)
                if (BuildConfig.GAME_RUNTIME) nativeApplyDisableCopyFilter(next)
                showVulkanOptionsMenu()
            },
            MenuRow("Match Display Refresh Rate", R.drawable.ic_kartpad_display,
                switchOn = KartPadTouchSettings.matchDisplayRefresh(this),
                detail = "Locks 120 Hz+ screens to 60 Hz to cut heat and battery use. Off by default to avoid 60 Hz vsync drops; 120 FPS Races still requests 120 Hz.") {
                KartPadTouchSettings.setMatchDisplayRefresh(this, !KartPadTouchSettings.matchDisplayRefresh(this))
                applyDisplayRefreshMode()
                showVulkanOptionsMenu()
            },
            MenuRow("Sustained Performance", R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.sustainedPerformance(this),
                detail = "Caps peak CPU/GPU clocks to avoid heat throttling over long sessions. Off by default for full speed.") {
                KartPadTouchSettings.setSustainedPerformance(this, !KartPadTouchSettings.sustainedPerformance(this))
                applyDisplayRefreshMode()
                showVulkanOptionsMenu()
            },
            MenuRow("Thermal Resolution Scaling", R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.thermalAutoScale(this),
                detail = KartPadThermalScaler.menuDetail(KartPadTouchSettings.thermalAutoScale(this))) {
                val next = !KartPadTouchSettings.thermalAutoScale(this)
                KartPadTouchSettings.setThermalAutoScale(this, next)
                val factorChanged = KartPadThermalScaler.setEnabled(next)
                thermalMonitor?.refreshPolling()
                if (factorChanged) applyDisplaySettings()
                showVulkanOptionsMenu()
            },
            MenuRow("Vulkan Shader Cache…", R.drawable.ic_kartpad_trash,
                detail = KartPadVulkanOptions.cacheMenuDetail(cacheDir)) {
                closeKartPadMenu(::showClearShaderCacheDialog)
            },
            if (KartPadNativeRuntime.isLikelyAdreno() || KartPadGpuDriverSettings.selectedName(this) != null) {
                MenuRow("GPU Driver…", R.drawable.ic_kartpad_display,
                    detail = KartPadGpuDriverSettings.menuDetail(this)) {
                    closeKartPadMenu(::showGpuDriverSettings)
                }
            } else null,
            MenuRow("Character Graphics Test…", R.drawable.ic_kartpad_display,
                detail = KartPadCharacterGraphicsTest.mode(this).label) {
                closeKartPadMenu {
                    KartPadCharacterGraphicsTestDialog.show(
                        this,
                        if (KartPadNativeRuntime.isLikelyAdreno() || KartPadGpuDriverSettings.selectedName(this) != null)
                            ::showGpuDriverSettings
                        else null,
                    )
                }
            },
        ), showBack = true, onBack = ::showGraphicsMenu,
    )

    private fun showClearShaderCacheDialog() {
        val stats = KartPadVulkanOptions.inspectCaches(cacheDir)
        val message = "Vulkan driver cache: ${KartPadVulkanOptions.formatBytes(stats.vulkanBytes)}\n" +
            "Recorded shader list: ${KartPadVulkanOptions.formatBytes(stats.shaderListBytes)}\n\n" +
            "Clearing only the Vulkan driver cache forces clean shader recompilation for your current driver while keeping your list of discovered shaders."
        AlertDialog.Builder(this)
            .setTitle("Clear Vulkan Shader Cache")
            .setMessage(message)
            .setPositiveButton("Clear Vulkan Cache") { _, _ ->
                KartPadVulkanOptions.scheduleVulkanDriverCacheClear(cacheDir)
                android.widget.Toast.makeText(
                    this,
                    "Vulkan driver cache will clear on next restart so pipelines rebuild cleanly.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
            .setNeutralButton("Clear All Caches") { _, _ ->
                KartPadVulkanOptions.scheduleAllShaderCachesClear(cacheDir)
                android.widget.Toast.makeText(
                    this,
                    "All shader caches will clear on next restart so pipelines rebuild cleanly.",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyDisplayRefreshMode() {
        KartPadDisplayRefresh.apply(
            activity = this,
            matchDisplayRefresh = KartPadTouchSettings.matchDisplayRefresh(this),
            activeFrameInterpolationFps = KartPadTouchSettings.activeFrameInterpolationFps(this),
            sustainedPerformance = KartPadTouchSettings.sustainedPerformance(this),
        )
    }

    private fun applyDisplaySettings() {
        val effectiveScale = KartPadThermalScaler.effectiveScale(KartPadTouchSettings.resolutionScale(this))
        nativeApplyDisplaySettings(
            KartPadTouchSettings.showFps(this),
            KartPadTouchSettings.fpsSize(this),
            KartPadTouchSettings.aspectMode(this),
            effectiveScale,
        )
        val activeFrameInterpolationFps = KartPadTouchSettings.activeFrameInterpolationFps(this)
        if (BuildConfig.GAME_RUNTIME) {
            KartPadVulkanOptions.setFrameInterpolationFps(filesDir, activeFrameInterpolationFps)
            nativeApplyThirtyFpsRaces(KartPadTouchSettings.thirtyFpsRaces(this))
            nativeApplySimplerComputerKarts(KartPadTouchSettings.simplerComputerKarts(this))
            nativeApplyFrameInterpolation(activeFrameInterpolationFps)
            nativeApplySkipUnreadyPipelines(KartPadVulkanOptions.skipUnreadyPipelines(filesDir))
            nativeApplyDisableCopyFilter(KartPadVulkanOptions.disableCopyFilter(filesDir))
        }
        applyDisplayRefreshMode()
        (mSurface as? KartPadSurface)?.refreshFrameRate(force = true)
    }

    private var audioFocusRequest: android.media.AudioFocusRequest? = null

    private fun requestGameAudioFocus() {
        if (!BuildConfig.GAME_RUNTIME) return
        val manager = getSystemService(android.media.AudioManager::class.java) ?: return
        runCatching {
            val request = audioFocusRequest ?: android.media.AudioFocusRequest.Builder(
                android.media.AudioManager.AUDIOFOCUS_GAIN,
            )
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_GAME)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setOnAudioFocusChangeListener {}
                .build()
                .also { audioFocusRequest = it }
            manager.requestAudioFocus(request)
        }
    }

    private fun abandonGameAudioFocus() {
        val request = audioFocusRequest ?: return
        val manager = getSystemService(android.media.AudioManager::class.java) ?: return
        runCatching { manager.abandonAudioFocusRequest(request) }
    }

    /** One-tap speed summary from live/recent telemetry (#339, #576, #609, #566). */
    private fun showSpeedCheckDialog() {
        val liveFps = if (BuildConfig.GAME_RUNTIME) runCatching { nativeRaceFramesPerSecond() }.getOrNull()?.takeIf { it > 0f } else null
        val speedPresetLabel = KartPadTouchSettings.speedPreset(this)?.label ?: KartPadSpeedPreset.CUSTOM_LABEL
        val engineLabel = KartPadNativeRuntime.activeLabel(filesDir)
        val driverLabel = KartPadGpuDriverSettings.menuDetail(this)
        val resolutionScale = KartPadTouchSettings.resolutionScale(this)
        val thirtyFpsRaces = KartPadTouchSettings.thirtyFpsRaces(this)
        val simplerKarts = KartPadTouchSettings.simplerComputerKarts(this)
        val progress = AlertDialog.Builder(this)
            .setTitle("Phone Speed Check")
            .setMessage("Reading recent frame timings…")
            .setCancelable(false)
            .show()
        activeProgressDialog = progress
        Thread({
            val snapshot = KartPadSpeedCheck.evaluate(
                filesDir = filesDir,
                deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}",
                appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                speedPresetLabel = speedPresetLabel,
                engineLabel = engineLabel,
                driverLabel = driverLabel,
                resolutionScale = resolutionScale,
                thirtyFpsRaces = thirtyFpsRaces,
                simplerKarts = simplerKarts,
                liveRaceFps = liveFps,
            )
            runOnUiThread {
                if (activeProgressDialog === progress) activeProgressDialog = null
                if (isFinishing || isDestroyed) return@runOnUiThread
                runCatching { progress.dismiss() }
                val builder = AlertDialog.Builder(this)
                    .setTitle("Phone Speed Check")
                    .setMessage(snapshot.detail)
                    .setPositiveButton("Copy Result") { _, _ ->
                        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(
                            android.content.ClipData.newPlainText("KartPad Speed Check", snapshot.clipboardLine),
                        )
                        android.widget.Toast.makeText(this, "Speed check result copied.", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Done", null)
                if (snapshot.recommendation == KartPadSpeedCheck.Recommendation.SMOOTHEST &&
                    KartPadTouchSettings.speedPreset(this) != KartPadSpeedPreset.SMOOTHEST) {
                    builder.setNeutralButton("Use Smoothest") { _, _ ->
                        KartPadTouchSettings.setSpeedPreset(this, KartPadSpeedPreset.SMOOTHEST)
                        applyDisplaySettings()
                        android.widget.Toast.makeText(this, "Speed set to Smoothest.", android.widget.Toast.LENGTH_SHORT).show()
                    }
                } else if (snapshot.recommendation == KartPadSpeedCheck.Recommendation.BALANCED &&
                    KartPadTouchSettings.speedPreset(this) == KartPadSpeedPreset.BEST_QUALITY) {
                    builder.setNeutralButton("Use Balanced") { _, _ ->
                        KartPadTouchSettings.setSpeedPreset(this, KartPadSpeedPreset.BALANCED)
                        applyDisplaySettings()
                        android.widget.Toast.makeText(this, "Speed set to Balanced.", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                builder.show()
            }
        }, "KartPadSpeedCheck").apply { isDaemon = true; start() }
    }

    /** Shown once, after a race that ran mostly below 50 FPS; see KartPadSlowRaceOffer. */
    private fun offerThirtyFpsRaces(averageFps: Float) {
        KartPadSlowRaceOffer.markOffered(this)
        AlertDialog.Builder(this)
            .setTitle("Races Are Running Slow")
            .setMessage("That race averaged about ${averageFps.toInt()} FPS, so it played in slow motion. " +
                "Speed: Smoothest keeps races at full speed by drawing half as many frames (30 FPS Races) " +
                "and saves more processor time with Simpler Computer Karts. Switch to Smoothest? " +
                "You can change it in Speed & Graphics.")
            .setPositiveButton("Use Smoothest") { _, _ ->
                KartPadTouchSettings.setSpeedPreset(this, KartPadSpeedPreset.SMOOTHEST)
                applyDisplaySettings()
            }
            .setNegativeButton("Not Now", null)
            .show()
    }

    private fun showSpeedPresetSettings() {
        val presets = KartPadSpeedPreset.entries
        val labels = presets.map { "${it.label}\n${it.description}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Speed")
            // No item is checked while the switches are Custom.
            .setSingleChoiceItems(labels, presets.indexOf(KartPadTouchSettings.speedPreset(this))) { dialog, which ->
                KartPadTouchSettings.setSpeedPreset(this, presets[which])
                applyDisplaySettings()
                dialog.dismiss()
                showGraphicsMenu()
            }
            .setNegativeButton("Back") { _, _ -> showGraphicsMenu() }
            .show()
    }

    private fun showAspectRatioSettings() {
        val labels = ASPECT_LABELS
        AlertDialog.Builder(this)
            .setTitle("Aspect Ratio")
            .setSingleChoiceItems(labels, KartPadTouchSettings.aspectMode(this)) { dialog, which ->
                KartPadTouchSettings.setAspectMode(this, which)
                applyDisplaySettings()
                hideGameSystemBars()
                dialog.dismiss()
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun showGraphicsEngineSettings() {
        val current = KartPadNativeRuntime.engines.indexOf(KartPadNativeRuntime.engine(filesDir))
        AlertDialog.Builder(this)
            .setTitle("Graphics Engine")
            .setSingleChoiceItems(KartPadNativeRuntime.labels, current) { dialog, which ->
                dialog.dismiss()
                if (which == current) return@setSingleChoiceItems
                runCatching { KartPadNativeRuntime.setEngine(filesDir, KartPadNativeRuntime.engines[which]) }
                    .onFailure {
                        AlertDialog.Builder(this).setTitle("Graphics Engine")
                            .setMessage("The setting could not be saved. Please try again.")
                            .setPositiveButton("OK", null).show()
                        return@setSingleChoiceItems
                    }
                AlertDialog.Builder(this)
                    .setTitle("Restart to Switch")
                    .setMessage("The game starts again with the ${KartPadNativeRuntime.labels[which]} engine. " +
                        "Saves and settings are unchanged. You can switch back here or on the KartPad start screen." +
                        (if (which == 1 && KartPadNativeRuntime.isLikelyAdreno())
                            "\n\nThis phone has a Qualcomm Adreno GPU. The beta doesn't have KartPad's Adreno fixes yet, " +
                                "so characters or track textures may be missing. Switch back to Classic if they are." else ""))
                    .setPositiveButton("Restart to Selector") { _, _ -> restartToGameSelector() }
                    .setNegativeButton("Later", null)
                    .show()
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun showGpuDriverSettings() = KartPadGpuDriverSettings.show(this, ::onGpuDriverChanged)

    private fun onGpuDriverChanged() {
        AlertDialog.Builder(this)
            .setTitle("Restart to Switch")
            .setMessage("The game starts again with the driver you chose. Saves and settings are unchanged. " +
                "If an installed driver doesn't start the game, KartPad goes back to the phone's driver by itself.")
            .setPositiveButton("Restart to Selector") { _, _ -> restartToGameSelector() }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun showAppIconSettings() {
        val current = KartPadAppIcon.current(this)
        AlertDialog.Builder(this)
            .setTitle("App Icon")
            .setSingleChoiceItems(KartPadAppIcon.titles, current) { dialog, which ->
                dialog.dismiss()
                if (which == current) return@setSingleChoiceItems
                // Android closes the app when its launcher entry changes, so ask first.
                AlertDialog.Builder(this)
                    .setTitle("Change the App Icon?")
                    .setMessage("KartPad closes to apply the new icon, so finish your race first. Your saves and settings stay.")
                    .setPositiveButton("Change Icon") { _, _ -> KartPadAppIcon.select(this, which) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun showResolutionSettings() {
        val labels = RESOLUTION_LABELS
        val scales = RESOLUTION_SCALES
        val selected = scales.indexOfFirst {
            kotlin.math.abs(it - KartPadTouchSettings.resolutionScale(this)) < 0.01f
        }.let { if (it >= 0) it else scales.indexOfFirst { scale -> scale == 1f } }
        AlertDialog.Builder(this)
            .setTitle("Render Resolution")
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                KartPadTouchSettings.setResolutionScale(this, scales[which])
                applyDisplaySettings()
                dialog.dismiss()
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun showMultiplayer() {
        val retro = runtimeProfile == "retro_rewind"
        val choices = mutableListOf("Local Split-Screen…", "Controller Setup…")
        if (retro) choices += "Retro WFC Friend Rooms…"
        choices += "Country…"
        choices += "Experimental Server Settings…"
        AlertDialog.Builder(this)
            .setTitle("Multiplayer")
            .setItems(choices.toTypedArray()) { dialog, index ->
                dialog.dismiss()
                menuButton.post {
                    when (choices[index]) {
                        "Controller Setup…" -> showControllerPlayers()
                        "Country…" -> KartPadCountrySetting.show(this) {
                            AlertDialog.Builder(this)
                                .setTitle("Country Saved")
                                .setMessage("Your flag and globe position change after KartPad restarts. Saves, ghosts and friends stay.")
                                .setNegativeButton("Later", null)
                                .setPositiveButton("Restart to Selector") { _, _ -> restartToGameSelector() }
                                .show()
                        }
                        "Experimental Server Settings…" -> KartPadPrivateServerSettings.show(this)
                        "Local Split-Screen…" -> showParityBoundary("Local Split-Screen",
                            "Pair Android-supported controllers, assign Player 1–4 in Controller Setup, then choose Multiplayer in the game. Press the mapped A button on each pad at Register Controllers. Touch shares Player 1. PlayStation defaults: Cross = A, Circle = B, Square = X, Triangle = Y; Customize Face Buttons changes these positions.")
                        else -> showParityBoundary("Retro WFC Friend Rooms",
                            "Use Nintendo WFC → Friends in Retro Rewind. Everyone needs matching content and a compatible service. After login, exchange friend codes and join through the friend roster. This is not a native room-code or host/join service. Online race acceptance remains separate.")
                    }
                }
            }
            .setNegativeButton("Back", null)
            .show()
    }

    private fun nativeControllers(): List<NativeController> =
        nativeControllerDevices().mapNotNull { row ->
            val parts = row.split('\t', limit = 3)
            if (parts.size != 3) return@mapNotNull null
            val instance = parts[0].toLongOrNull() ?: return@mapNotNull null
            val player = parts[1].toIntOrNull() ?: return@mapNotNull null
            NativeController(instance, player, parts[2].ifBlank { "Controller" })
        }

    private fun showControllerPlayers() {
        kartPadOverlay.clearTouchInput()
        val controllers = nativeControllers()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        content.addView(settingsLabel(if (controllers.isEmpty()) {
            "No SDL game controller is connected. Connect an Android-supported Bluetooth or USB controller, then reopen this screen."
        } else {
            "Assign each connected controller to one player. Assignments follow the controller when it reconnects. Moving a controller clears its old player; choosing an occupied player safely replaces that assignment."
        }))
        lateinit var dialog: AlertDialog
        for (player in 0 until 4) {
            val assigned = controllers.firstOrNull { it.player == player }
            content.addView(Button(this).apply {
                text = "Player ${player + 1} — ${assigned?.name ?: playerEmptyLabel(player)}"
                contentDescription =
                    "Player ${player + 1}, ${assigned?.name ?: playerEmptyLabel(player)}"
                setOnClickListener {
                    dialog.dismiss()
                    showControllerPlayerChoices(player)
                }
            })
        }
        content.addView(Button(this).apply {
            text = "Done"
            contentDescription = "Close controller player setup"
            setOnClickListener { dialog.dismiss() }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle("Controller Player Setup")
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun showControllerPlayerChoices(player: Int) {
        val controllers = nativeControllers()
        val labels = ArrayList<String>().apply {
            add(playerEmptyLabel(player))
            controllers.forEach { controller ->
                add(if (controller.player in 0 until 4) {
                    "${controller.name} — currently Player ${controller.player + 1}"
                } else {
                    "${controller.name} — unassigned"
                })
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Player ${player + 1}")
            .setSingleChoiceItems(
                labels.toTypedArray(),
                controllers.indexOfFirst { it.player == player } + 1,
            ) { dialog, which ->
                val success = if (which == 0) {
                    nativeClearControllerPlayer(player)
                } else {
                    nativeAssignControllerPlayer(controllers[which - 1].instance, player)
                }
                dialog.dismiss()
                if (!success) {
                    AlertDialog.Builder(this)
                        .setTitle("Controller Changed")
                        .setMessage(
                            "That controller disconnected before the assignment completed. Reconnect it and try again.",
                        )
                        .setPositiveButton("OK") { _, _ -> showControllerPlayers() }
                        .show()
                } else {
                    kartPadOverlay.clearTouchInput()
                    refreshControllerHandoff()
                    menuButton.post { showControllerPlayers() }
                }
            }
            .setNegativeButton("Back") { _, _ -> showControllerPlayers() }
            .show()
    }

    private fun playerEmptyLabel(player: Int): String = if (player == 0) {
        "Automatic"
    } else {
        "No controller"
    }

    private fun showControllerMapping() {
        val controllers = inputManager.inputDeviceIds.toList().mapNotNull { id ->
            inputManager.getInputDevice(id)?.takeIf(::isGameController)?.name
        }
        val mapping = KartPadControllerMapping.load(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        content.addView(settingsLabel(if (controllers.isEmpty()) {
            "No extended controller is connected. You can review or reset the saved mapping; connect a controller to test it."
        } else {
            "Connected: ${controllers.joinToString()}. Buttons, D-pad directions, triggers, and L3/R3 stick clicks can be remapped. Stick movement and Start stay direct."
        }))
        lateinit var dialog: AlertDialog
        content.addView(Switch(this).apply {
            text = "Controller auto-accelerate (hold A for one second to lock; press A to release)"
            isChecked = KartPadTouchSettings.controllerAutoAccelerate(this@KartPadActivity)
            contentDescription = "Controller auto-accelerate: hold A for one second to lock; press A again to release"
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setControllerAutoAccelerate(this@KartPadActivity, checked)
                nativeApplyControllerAutoAccelerate(checked)
            }
        })
        val rumble = Switch(this).apply {
            text = "Rumble (vibrates this device when the controller has no motor)"
            isChecked = KartPadTouchSettings.controllerRumble(this@KartPadActivity)
            contentDescription = "Rumble: uses the controller's motor, or vibrates this device when the controller has none"
        }
        val rumbleStrengthLabel = settingsLabel("")
        val rumbleStrength = SeekBar(this).apply {
            max = 200
            progress = KartPadTouchSettings.controllerRumbleStrength(this@KartPadActivity)
            contentDescription = "Rumble strength, from zero to two hundred percent"
        }
        fun refreshRumble() {
            rumbleStrengthLabel.text = if (rumbleStrength.progress == 0) {
                "Rumble strength: off"
            } else {
                "Rumble strength: ${rumbleStrength.progress}%"
            }
            for (view in listOf(rumbleStrengthLabel, rumbleStrength)) {
                view.isEnabled = rumble.isChecked
                view.alpha = if (rumble.isChecked) 1f else 0.4f
            }
        }
        rumble.setOnCheckedChangeListener { _, checked ->
            KartPadTouchSettings.setControllerRumble(this@KartPadActivity, checked)
            applyControllerRumble()
            refreshRumble()
        }
        rumbleStrength.setOnSeekBarChangeListener(simpleSeekListener {
            KartPadTouchSettings.setControllerRumbleStrength(this, rumbleStrength.progress)
            applyControllerRumble()
            refreshRumble()
        })
        refreshRumble()
        content.addView(rumble)
        content.addView(rumbleStrengthLabel)
        content.addView(rumbleStrength)
        content.addView(settingsLabel("100% is standard strength. Higher settings boost supported motors; some devices only support on/off vibration."))
        KartPadControllerMapping.gameButtonNames.forEachIndexed { game, gameName ->
            content.addView(Button(this).apply {
                val physical = KartPadControllerMapping.physicalButtonNames[mapping[game]]
                text = "$gameName — $physical"
                contentDescription = "Game $gameName mapped to physical $physical"
                setOnClickListener {
                    dialog.dismiss()
                    showControllerMappingChoices(game)
                }
            })
        }
        content.addView(Button(this).apply {
            text = "Use L3 for Tricks"
            contentDescription = "Map left stick click to D-pad Up for tricks and wheelies"
            setOnClickListener {
                KartPadControllerMapping.assign(this@KartPadActivity, 6, 12)
                applyControllerMapping()
                dialog.dismiss()
                menuButton.post { showControllerMapping() }
            }
        })
        content.addView(Button(this).apply {
            text = "Use L1 for Items"
            setOnClickListener {
                KartPadControllerMapping.assign(this@KartPadActivity, 10, 4)
                applyControllerMapping()
                dialog.dismiss()
                menuButton.post { showControllerMapping() }
            }
        })
        content.addView(Button(this).apply {
            text = "Reset to Default"
            contentDescription = "Reset controller mapping to default"
            setOnClickListener {
                KartPadControllerMapping.reset(this@KartPadActivity)
                applyControllerMapping()
                dialog.dismiss()
                menuButton.post { showControllerMapping() }
            }
        })
        content.addView(Button(this).apply {
            text = "Done"
            contentDescription = "Close controller button mapping"
            setOnClickListener { dialog.dismiss() }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle("Controller Button Mapping")
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun showControllerMappingChoices(game: Int) {
        val gameName = KartPadControllerMapping.gameButtonNames[game]
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        content.addView(settingsLabel(
            "Choose the physical controller button. Assignments swap by default. Enable the option below to keep both actions.",
        ))
        val keepOtherAssignments = android.widget.CheckBox(this).apply {
            text = "Keep other actions on this button"
            contentDescription = "Allow one physical button to perform multiple game actions"
        }
        content.addView(keepOtherAssignments)
        lateinit var dialog: AlertDialog
        KartPadControllerMapping.physicalButtonNames.forEachIndexed { physical, name ->
            content.addView(Button(this).apply {
                text = name
                contentDescription = "Map game $gameName to physical $name"
                setOnClickListener {
                    KartPadControllerMapping.assign(this@KartPadActivity, game, physical, keepOtherAssignments.isChecked)
                    applyControllerMapping()
                    dialog.dismiss()
                    menuButton.post { showControllerMapping() }
                }
            })
        }
        content.addView(Button(this).apply {
            text = "Cancel"
            setOnClickListener {
                dialog.dismiss()
                menuButton.post { showControllerMapping() }
            }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle(gameName)
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun applyControllerMapping() {
        val mapping = KartPadControllerMapping.load(this)
        cachedControllerMapping = mapping
        nativeApplyControllerMapping(mapping)
        nativeApplyControllerAutoAccelerate(KartPadTouchSettings.controllerAutoAccelerate(this))
        applyControllerRumble()
    }

    private fun applyControllerRumble() {
        val enabled = KartPadTouchSettings.controllerRumble(this)
        val strength = KartPadTouchSettings.controllerRumbleStrength(this)
        KartPadDeviceRumble.configure(enabled, strength)
        nativeApplyControllerRumble(enabled, strength)
    }

    private fun showShakeTricks() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
            addView(settingsLabel(if (motionSteering.shakeSensorAvailable) {
                "Shake the device to press D-pad Up: tricks in the air and wheelies on bikes. " +
                    "Works without tilt steering. With a controller connected, shaking does " +
                    "nothing unless Shake with a Controller is on. A higher sensitivity needs a lighter shake."
            } else {
                "Shake input is unavailable on this device. You can still use D-pad Up."
            }))
            addView(Switch(this@KartPadActivity).apply {
                text = "Shake to Trick"
                isChecked = motionSteering.shakeTricksEnabled
                isEnabled = motionSteering.shakeSensorAvailable
                setOnCheckedChangeListener { _, checked ->
                    kartPadOverlay.clearTouchInput()
                    motionSteering.setShakeTricksEnabled(checked)
                    // The dialog owns focus; sampling resumes when gameplay regains it.
                    motionSteering.stop()
                }
            })
            addView(Switch(this@KartPadActivity).apply {
                text = "Shake with a Controller"
                isChecked = KartPadTouchSettings.shakeWithController(this@KartPadActivity)
                isEnabled = motionSteering.shakeSensorAvailable
                setOnCheckedChangeListener { _, checked ->
                    KartPadTouchSettings.setShakeWithController(this@KartPadActivity, checked)
                }
            })
            // Same four steps as iPhone/iPad; a higher sensitivity needs a lighter shake.
            addView(Button(this@KartPadActivity).apply {
                fun label() = "Sensitivity: ${KartPadShakeDetector.NAMES[motionSteering.shakeSensitivity]}"
                text = label()
                isEnabled = motionSteering.shakeSensorAvailable
                setOnClickListener {
                    motionSteering.setShakeSensitivity(
                        (motionSteering.shakeSensitivity + 1) % KartPadShakeDetector.LEVELS.size,
                    )
                    text = label()
                }
            })
        }
        AlertDialog.Builder(this).setTitle("Shake to Trick").setView(content)
            .setPositiveButton("Continue Playing", null).show()
    }

    private fun showMotionSteering() {
        val available = motionSteering.sensorAvailable
        val state = when {
            !available -> "Unavailable on this device"
            motionSteering.enabled -> "On"
            else -> "Off"
        }
        val actions = if (!available) {
            arrayOf("Continue Playing")
        } else if (motionSteering.enabled) {
            arrayOf(
                "Turn Off",
                "Recenter Now",
                if (motionSteering.inverted) "Use Standard Direction" else "Invert Direction",
                "Cycle Sensitivity",
                "Continue Playing",
            )
        } else {
            arrayOf(
                "Turn On & Recenter",
                if (motionSteering.inverted) "Use Standard Direction" else "Invert Direction",
                "Cycle Sensitivity",
                "Continue Playing",
            )
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        content.addView(settingsLabel(if (available) {
            "Tilt the device like a steering wheel. Current state: $state. " +
                "Sensitivity: ${motionSteering.sensitivity}x. Physical controllers take priority."
        } else {
            "Motion data is unavailable on this device or emulator. Touch and " +
                "physical-controller steering remain available."
        }))
        val dialog = AlertDialog.Builder(this)
            .setTitle("Motion Steering")
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        actions.forEach { action ->
            content.addView(Button(this).apply {
                text = action
                contentDescription = action
                setOnClickListener {
                    dialog.dismiss()
                    when (action) {
                    "Turn Off" -> motionSteering.setEnabled(false)
                    "Recenter Now" -> motionSteering.recenter()
                    "Invert Direction" -> motionSteering.setInverted(true)
                    "Use Standard Direction" -> motionSteering.setInverted(false)
                    "Cycle Sensitivity" -> motionSteering.setSensitivity(
                        when (motionSteering.sensitivity) {
                            0.5f -> 1f
                            1f -> 2f
                            else -> 0.5f
                        },
                    )
                    "Turn On & Recenter" -> {
                        motionSteering.setEnabled(true)
                        motionSteering.recenter()
                    }
                    }
                    if (action != "Continue Playing") {
                        menuButton.post { showMotionSteering() }
                    }
                }
            })
        }
        dialog.show()
    }

    private fun showPlayerIdentity() {
        val choices = arrayOf("Rename or Delete Licenses…", "Edit Mii Name…", "Mii Appearance…", "Restore Previous Console Identity…", "About Player Identity")
        AlertDialog.Builder(this).setTitle(if (KartPadIdentityStorage.hasPending(filesDir))
                "Player Identity · Change Scheduled" else "Player Identity")
            .setItems(choices) { dialog, which ->
                dialog.dismiss()
                menuButton.post {
                    when (which) {
                        0 -> showIdentityRecords(false)
                        1 -> showIdentityRecords(true)
                        2 -> showMiiManager()
                        3 -> AlertDialog.Builder(this).setTitle("Restore Previous Console Identity")
                            .setMessage("For error 22005 after an update: restore the console serial saved by your previous KartPad installation. Saves and profiles are not edited. Recovery backups are retained. Fully close and reopen the app afterward.")
                            .setPositiveButton("Restore Previous Identity") { _, _ ->
                                runCatching { KartPadIdentityStorage.stageConsoleRecovery(filesDir) }
                                    .onSuccess { identityScheduled() }
                                    .onFailure { showParityBoundary("Recovery Not Scheduled", it.message ?: "Identity could not be verified.") }
                            }.setNegativeButton("Cancel", null).show()
                        else -> showParityBoundary("Player Identity",
                            "A Mii is your identity and appearance; a license holds progress for one game profile. Create a license with New inside the game, then choose your Mii. Renaming a Mii updates its linked licenses without changing friend codes or progress. Fully close KartPad from Recents and reopen to apply edits; returning to the menu and resuming does not apply them.")
                    }
                }
            }.setNegativeButton("Back", null).show()
    }

    private fun showIdentityRecords(miis: Boolean) {
        val records = runCatching { KartPadIdentityStorage.records(filesDir, miis) }.getOrElse {
            showParityBoundary("Identity Could Not Be Read", "The save or Mii database failed validation. Nothing was changed.")
            return
        }
        if (records.isEmpty()) {
            showParityBoundary("No Existing ${if (miis) "Miis" else "Licenses"}",
                "Start the game once. Create a license using New inside the game, then choose your Mii.")
            return
        }
        AlertDialog.Builder(this).setTitle(if (miis) "Edit Mii Name" else "Rename or Delete Licenses")
            .setItems(records.map { "${KartPadIdentityStorage.titles[it.profile]} • Slot ${it.slot + 1} — ${it.name}${if (it.missingLinkedMii) " (Mii missing)" else ""}" }.toTypedArray()) { dialog, index ->
                dialog.dismiss()
                val record = records[index]
                menuButton.post {
                    if (miis) editIdentityName(record)
                    else AlertDialog.Builder(this).setTitle("${KartPadIdentityStorage.titles[record.profile]} • Slot ${record.slot + 1}")
                        .setMessage(if (record.missingLinkedMii)
                            "This license's Mii is missing. The game can show Player even when the saved name is correct. Choose a Mii to repair the link; your progress and friend code are kept."
                            else "Rename the name shown in the game. Progress and friend code are kept. Changes apply after fully closing and reopening KartPad.")
                        .setPositiveButton(if (record.missingLinkedMii) "Choose Mii…" else "Rename License…") { _, _ -> menuButton.post {
                            if (record.missingLinkedMii) chooseLicenseMii(record) else editIdentityName(record)
                        } }
                        .setNeutralButton("Delete License…") { _, _ -> menuButton.post {
                            AlertDialog.Builder(this).setTitle("Delete This License?")
                                .setMessage("Delete ${record.name} from ${KartPadIdentityStorage.titles[record.profile]}, slot ${record.slot + 1}? Other licenses remain intact. A private backup is retained when this applies on next launch.")
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Delete License") { _, _ -> stageIdentity(record, true, "") }.show()
                        } }.setNegativeButton("Cancel", null).show()
                }
            }.setNegativeButton("Back", null).show()
    }

    private fun chooseLicenseMii(record: KartPadIdentityStorage.Record) {
        val miis = runCatching { KartPadIdentityStorage.records(filesDir, true) }.getOrElse {
            showParityBoundary("Miis Could Not Be Read", "No changes were made. Try importing a Mii appearance first.")
            return
        }
        if (miis.isEmpty()) {
            showParityBoundary("No Miis Available", "Import a Mii in Player Identity → Mii Appearance, then return here to link it to this license.")
            return
        }
        AlertDialog.Builder(this).setTitle("Choose Mii for This License")
            .setItems(miis.map { it.name }.toTypedArray()) { dialog, index ->
                dialog.dismiss()
                val mii = miis[index]
                menuButton.post {
                    AlertDialog.Builder(this).setTitle("Use ${mii.name}?")
                        .setMessage("${KartPadIdentityStorage.titles[record.profile]}, slot ${record.slot + 1}, will use this Mii's name and appearance. Progress and friend code stay intact. Fully close KartPad from Recents and reopen to apply.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Save for Next Launch") { _, _ ->
                            runCatching { KartPadIdentityStorage.stageLicenseMii(filesDir, record, mii) }
                                .onSuccess { menuButton.post { identityScheduled() } }
                                .onFailure { error -> menuButton.post { showParityBoundary("Mii Link Not Scheduled", error.message ?: "No changes were made.") } }
                        }.show()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun editIdentityName(record: KartPadIdentityStorage.Record) {
        if (record.missingLinkedMii) { chooseLicenseMii(record); return }
        val field = EditText(this).apply {
            isSingleLine = true
            setText(record.name)
            setSelection(text.length)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (record.profile == "mii") "Edit Mii Name" else "Rename Existing License")
            .setMessage("Use 1–10 characters. Fully close KartPad from Recents and reopen to apply. Resume does not apply pending edits.")
            .setView(field).setNegativeButton("Cancel", null)
            .setPositiveButton("Save for Next Launch", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = field.text.toString().trim()
                runCatching { KartPadIdentityStorage.stage(filesDir, record, false, name) }
                    .onFailure { field.error = it.message ?: "The name could not be staged." }
                    .onSuccess { dialog.dismiss(); menuButton.post { identityScheduled() } }
            }
        }
        dialog.show()
    }

    private fun stageIdentity(record: KartPadIdentityStorage.Record, delete: Boolean, name: String) {
        val failure = runCatching { KartPadIdentityStorage.stage(filesDir, record, delete, name) }.exceptionOrNull()
        menuButton.post {
            if (failure == null) identityScheduled()
            else showParityBoundary("Identity Change Not Scheduled", failure.message ?: "No changes were made.")
        }
    }

    private fun identityScheduled() = showParityBoundary("Identity Change Scheduled",
        "Fully close KartPad from Recents and reopen to apply. Returning to the KartPad menu and resuming keeps the current identity. Private recovery backups will be retained.")

    private fun showMiiManager() {
        kartPadOverlay.clearTouchInput()
        val database = runCatching { KartPadMiiStorage.readWorking(filesDir) }
            .getOrElse { error ->
                showParityBoundary(
                    "Manage Miis (Experimental)",
                    safeMiiError(error, "The Mii database could not be read."),
                )
                return
            }
        val records = runCatching { parseMiiRecords(nativeListMiis(database)) }
            .getOrElse { error ->
                showParityBoundary(
                    "Miis Could Not Be Read",
                    safeMiiError(error, "The Mii database failed validation."),
                )
                return
            }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        lateinit var dialog: AlertDialog
        val pending = if (KartPadMiiStorage.hasPending(filesDir)) {
            " Changes are staged for the next game restart."
        } else {
            ""
        }
        content.addView(settingsLabel(
            "${records.size} Mii${if (records.size == 1) "" else "s"} available.$pending",
        ))
        content.addView(Button(this).apply {
            text = "Import Mii…"
            contentDescription = "Import a standard Mii file"
            setOnClickListener {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/octet-stream"
                    },
                    REQUEST_IMPORT_MII,
                )
            }
        })
        content.addView(Button(this).apply {
            text = "Remove a Mii…"
            contentDescription = "Remove a Mii"
            isEnabled = records.isNotEmpty()
            setOnClickListener { showMiiRemoval(records) }
        })
        content.addView(Button(this).apply {
            text = "Create a Mii…"
            contentDescription = "Learn how to create a Mii"
            setOnClickListener {
                AlertDialog.Builder(this@KartPadActivity)
                    .setTitle("Create a Mii")
                    .setMessage(
                        "KartPad does not include the Wii Menu or Mii Channel, so it cannot create a new Mii. Create or export a standard 74-byte .mii file with a compatible tool, then import it here.",
                    )
                    .setNegativeButton("Back", null)
                    .show()
            }
        })
        content.addView(Button(this).apply {
            text = "Done"
            contentDescription = "Close Mii manager"
            setOnClickListener { dialog.dismiss() }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle("Manage Miis (Experimental)")
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun showGhostManager() {
        retroGhostStartupError?.let {
            retroGhostStartupError = null
            showParityBoundary("Retro Ghost Import Retained", "$it Cancel the pending import here and choose its destination again.")
        }
        val actions = mutableListOf("Original Mario Kart Wii…", "Retro Rewind…")
        if (KartPadSaveStorage.hasPendingRetroGhost(filesDir)) actions.add("Cancel Pending Retro Ghost Import")
        AlertDialog.Builder(this).setTitle("Time Trial Ghosts")
            .setItems(actions.toTypedArray()) { _, index ->
                when (index) {
                    0 -> showOriginalGhostManager()
                    1 -> showRetroGhostManager()
                    else -> runCatching { nativeRetroGhostPending(retroGhostRoot(), false) }
                        .onFailure { showParityBoundary("Cancel Failed", it.message ?: "The pending import was retained.") }
                }
            }.setNegativeButton("Done", null).show()
    }

    private fun retroGhostRoot() = File(filesDir, "KartPad").absolutePath

    private fun showRetroGhostManager() {
        val catalog = runCatching { org.json.JSONObject(nativeRetroGhostCatalog(retroGhostRoot())) }
            .getOrElse { showParityBoundary("Retro Ghosts Unavailable", it.message ?: "Install the supported Retro Rewind version first."); return }
        val tracks = catalog.getJSONArray("tracks")
        val ordered = (0 until tracks.length()).map { tracks.getJSONObject(it) }.sortedBy { it.getString("label") }
        AlertDialog.Builder(this).setTitle("Choose Retro Track")
            .setItems(ordered.map { it.getString("label") }.toTypedArray()) { _, index ->
                val track = ordered[index]
                val variants = track.getJSONArray("variants")
                fun selectVariant(variant: Int) {
                    AlertDialog.Builder(this).setTitle("Choose Time Trial Mode")
                        .setItems(arrayOf("150cc", "200cc", "150cc Feather", "200cc Feather")) { _, mode ->
                            val selection = org.json.JSONObject().put("identity", catalog.getString("identity"))
                                .put("track", track.getInt("id")).put("variant", variants.getJSONObject(variant).getInt("index"))
                                .put("mode", mode).put("label", variants.getJSONObject(variant).getString("label"))
                            showRetroGhostActions(selection)
                        }.setNegativeButton("Cancel", null).show()
                }
                if (variants.length() == 1) selectVariant(0)
                else AlertDialog.Builder(this).setTitle("Choose Track Variant")
                    .setItems((0 until variants.length()).map { variants.getJSONObject(it).getString("label") }.toTypedArray()) { _, variant -> selectVariant(variant) }
                    .setNegativeButton("Cancel", null).show()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showRetroGhostActions(selection: org.json.JSONObject) {
        AlertDialog.Builder(this).setTitle(selection.getString("label"))
            .setItems(arrayOf("Export a Ghost…", "Import Comparison Ghost…")) { _, action ->
                if (action == 0) {
                    val records = runCatching { nativeRetroGhostFiles(retroGhostRoot(), selection.getInt("track"), selection.getInt("variant"), selection.getInt("mode"), selection.getString("identity")) }
                        .getOrElse { showParityBoundary("Ghost Export Failed", it.message ?: "The collection could not be read."); return@setItems }
                    if (records.isEmpty()) { showParityBoundary("No Saved Ghosts", "No valid comparison or personal ghost files are saved for this Retro track, variant and mode."); return@setItems }
                    AlertDialog.Builder(this).setTitle("Choose Ghost")
                        .setItems(records) { _, index ->
                            retroGhostSelection = selection.put("filename", records[index]).toString()
                            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream"
                                putExtra(Intent.EXTRA_TITLE, "KartPad-Retro-${records[index]}")
                            }, REQUEST_EXPORT_RETRO_GHOST)
                        }.setNegativeButton("Cancel", null).show()
                } else AlertDialog.Builder(this).setTitle("Import Retro Comparison Ghost")
                    .setMessage("Destination: ${selection.getString("label")} • ${arrayOf("150cc", "200cc", "150cc Feather", "200cc Feather")[selection.getInt("mode")]}. Use a ghost recorded for this Retro Rewind version, track, variant and mode. Importing does not convert ghosts between games or modes. A new comparison file is added after restart. Existing ghosts, records and both saves stay unchanged.")
                    .setPositiveButton("Choose .rkg") { _, _ ->
                        retroGhostSelection = selection.toString()
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                        }, REQUEST_IMPORT_RETRO_GHOST)
                    }.setNegativeButton("Cancel", null).show()
            }.setNegativeButton("Done", null).show()
    }

    private fun showOriginalGhostManager() {
        val records = runCatching { KartPadIdentityStorage.records(filesDir, false).filter { it.profile == "original" } }.getOrDefault(emptyList())
        if (records.isEmpty()) { showParityBoundary("No Original Licenses", "Create a license in Original Mario Kart Wii first."); return }
        AlertDialog.Builder(this).setTitle("Original Time Trial Ghosts")
            .setItems(records.map { "License ${it.slot + 1}: ${it.name}" }.toTypedArray()) { _, index ->
                ghostLicense = records[index].slot
                showGhostActions()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showGhostActions() {
        AlertDialog.Builder(this).setTitle("Original Ghosts — License ${ghostLicense + 1}")
            .setItems(arrayOf("Export a Ghost…", "Import Comparison Ghost…")) { _, action ->
                if (action == 0) {
                    val save = runCatching { KartPadSaveStorage.readActive(filesDir) }.getOrNull()
                    if (save == null) { showParityBoundary("Ghost Export Failed", "No valid Original save is available."); return@setItems }
                    val choices = mutableListOf<Pair<Int, Boolean>>()
                    var unreadable = 0
                    var firstError: String? = null
                    for (downloaded in listOf(false, true)) for (slot in 0 until 32) {
                        val offset = 8 + ghostLicense * 0x8cc0 + if (downloaded) 8 else 4
                        val bitfield = java.nio.ByteBuffer.wrap(save, offset, 4).int
                        if ((bitfield and (1 shl slot)) == 0) continue
                        val exported = runCatching { nativeGhostTransfer(save, null, ghostLicense, slot, downloaded) }
                        if (exported.getOrNull() != null) choices.add(slot to downloaded)
                        else {
                            unreadable += 1
                            if (firstError == null) firstError = exported.exceptionOrNull()?.message
                        }
                    }
                    if (choices.isEmpty()) {
                        if (unreadable > 0) showParityBoundary("Ghost Export Unavailable",
                            "This license lists $unreadable saved ghosts, but they could not be exported. " +
                                (firstError ?: "The ghost data could not be read.") + " Your save has not been changed.")
                        else showParityBoundary("No Saved Ghosts", "This Original license has no saved personal-best or downloaded ghosts. Choose the license used for your time trial. Retro Rewind ghosts are not supported here, including Wii courses played in Retro.")
                        return@setItems
                    }
                    AlertDialog.Builder(this).setTitle("Choose Ghost")
                        .setItems(choices.map { "${GHOST_COURSES[it.first]} — ${if (it.second) "Downloaded" else "Personal Best"}" }.toTypedArray()) { _, choice ->
                            ghostSlot = choices[choice].first; ghostDownloaded = choices[choice].second
                            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream"
                                putExtra(Intent.EXTRA_TITLE, "KartPad-${GHOST_COURSES[ghostSlot]}.rkg")
                            }, REQUEST_EXPORT_GHOST)
                        }.setNegativeButton("Cancel", null).show()
                } else {
                    AlertDialog.Builder(this).setTitle("Import Original Comparison Ghost")
                        .setMessage("The course is read from the .rkg file. This replaces its downloaded comparison ghost after restart, with a save backup. Personal-best records stay unchanged. Retro Rewind ghosts are not supported here, including Wii courses played in Retro.")
                        .setPositiveButton("Choose .rkg") { _, _ ->
                            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                            }, REQUEST_IMPORT_GHOST)
                        }.setNegativeButton("Cancel", null).show()
                }
            }.setNegativeButton("Done", null).show()
    }

    private fun showRetroMusic() {
        val count = runCatching { RetroRewindMusic.count(filesDir) }.getOrDefault(0)
        val summary = if (count == 0) "No custom music yet." else "$count custom ${if (count == 1) "track" else "tracks"}."
        val dialog = AlertDialog.Builder(this).setTitle("Retro Rewind Music")
            .setMessage("$summary\n\nAdd .brstm files, or a .zip from a Retro Rewind soundtrack pack. " +
                "A file named like one of Retro Rewind's own replaces that track, for example 104_N.brstm " +
                "and 104_F.brstm for its final lap. Restart KartPad to hear changes. Your music stays " +
                "when Retro Rewind updates.")
            .setPositiveButton("Add Music…") { _, _ ->
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }, REQUEST_IMPORT_MUSIC)
            }
            .setNegativeButton("Done", null)
        if (count > 0) dialog.setNeutralButton("Remove All…") { _, _ ->
            AlertDialog.Builder(this).setTitle("Remove Custom Music?")
                .setMessage("Retro Rewind goes back to its own music after a restart.")
                .setPositiveButton("Remove") { _, _ ->
                    val progress = AlertDialog.Builder(this)
                        .setTitle("Removing Custom Music")
                        .setMessage("Clearing custom .brstm tracks…")
                        .setCancelable(false)
                        .show()
                    activeProgressDialog = progress
                    Thread({
                        val result = runCatching { RetroRewindMusic.removeAll(filesDir) }
                        runOnUiThread {
                            if (activeProgressDialog === progress) activeProgressDialog = null
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            runCatching { progress.dismiss() }
                            result
                                .onSuccess { showParityBoundary("Custom Music Removed", "Restart KartPad to hear Retro Rewind's own music.") }
                                .onFailure { showParityBoundary("Music Not Removed", it.message ?: "The music could not be removed.") }
                        }
                    }, "KartPadMusicRemove").apply { isDaemon = true; start() }
                }.setNegativeButton("Cancel", null).show()
        }
        dialog.show()
    }

    private fun showTextureReplacements() {
        val enabled = KartPadTextureReplacements.isEnabled(filesDir)
        val info = runCatching { KartPadTextureReplacements.summary(filesDir) }
            .getOrElse { KartPadTextureReplacements.Summary(0, 0, 0L) }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        val statusView = settingsLabel(
            if (info.textures == 0) "No HD texture replacements installed yet."
            else "${info.textures} replacement ${if (info.textures == 1) "texture" else "textures"}" +
                (if (info.sidecarMips > 0) " (+${info.sidecarMips} mipmaps)" else "") +
                " (${KartPadTextureReplacements.formatBytes(info.bytes)}).",
        )
        content.addView(statusView)
        content.addView(settingsLabel(
            "Import Dolphin/WiiCompiled .png or .dds texture packs (files named tex1_...). " +
                "Changes take effect after restarting KartPad. Game data and saves are not changed.",
        ))
        var toggled = false
        val toggle = Switch(this).apply {
            text = "Use HD texture replacements"
            isChecked = enabled
            setOnCheckedChangeListener { button, checked ->
                runCatching { KartPadTextureReplacements.setEnabled(filesDir, checked) }
                    .onSuccess { toggled = true }
                    .onFailure {
                        button.isChecked = !checked
                        showParityBoundary("Could Not Save Setting", it.message ?: "The HD texture setting could not be saved.")
                    }
            }
        }
        content.addView(toggle)
        lateinit var dialog: AlertDialog
        content.addView(Button(this).apply {
            text = "Add Folder…"
            setOnClickListener {
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    REQUEST_IMPORT_TEXTURES_TREE,
                )
            }
        })
        content.addView(Button(this).apply {
            text = "Add ZIP or Texture Files…"
            setOnClickListener {
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    REQUEST_IMPORT_TEXTURES_FILES,
                )
            }
        })
        if (info.totalFiles > 0) {
            content.addView(Button(this).apply {
                text = "Remove All…"
                setOnClickListener {
                    dialog.dismiss()
                    AlertDialog.Builder(this@KartPadActivity)
                        .setTitle("Remove HD Texture Replacements?")
                        .setMessage("All installed HD texture files will be removed and HD textures will be turned off. Game data, saves, and Retro Rewind are not affected.")
                        .setPositiveButton("Remove") { _, _ ->
                            val progress = AlertDialog.Builder(this@KartPadActivity)
                                .setTitle("Removing HD Textures")
                                .setMessage("Please wait while HD texture files are removed…")
                                .setCancelable(false)
                                .show()
                            activeProgressDialog = progress
                            Thread {
                                val result = runCatching { KartPadTextureReplacements.removeAll(filesDir) }
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    if (activeProgressDialog === progress) activeProgressDialog = null
                                    runCatching { if (progress.isShowing) progress.dismiss() }
                                    result.onSuccess {
                                        AlertDialog.Builder(this@KartPadActivity)
                                            .setTitle("HD Textures Removed")
                                            .setMessage("Restart KartPad to return to standard textures.")
                                            .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                                            .setNegativeButton("Later", null)
                                            .show()
                                    }.onFailure {
                                        showParityBoundary("HD Textures Not Removed", it.message ?: "The texture files could not be removed.")
                                    }
                                }
                            }.start()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            })
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("HD Textures")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Done") { _, _ ->
                if (toggled) {
                    AlertDialog.Builder(this)
                        .setTitle("Restart to Apply HD Textures")
                        .setMessage("HD texture replacement changes apply the next time KartPad starts.")
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                        .setNegativeButton("Later", null)
                        .show()
                }
            }
            .show()
    }

    private fun importTextureFolder(tree: Uri) {
        val status = TextView(this).apply {
            text = "Scanning selected texture folder…"
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        val progress = AlertDialog.Builder(this)
            .setTitle("Importing HD Textures…")
            .setView(status)
            .setCancelable(false)
            .show()
        Thread {
            val result = runCatching {
                KartPadTextureReplacements.importTree(contentResolver, tree, filesDir) { message ->
                    runOnUiThread { status.text = message }
                }
            }
            runOnUiThread {
                runCatching { progress.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { showTextureImportSuccess(it.addedTextures, it.addedMips, it.skipped, null) }
                    .onFailure { showTextureImportFailure(it) }
            }
        }.start()
    }

    private fun importTextureFiles(uris: List<Uri>) {
        val status = TextView(this).apply {
            text = "Checking ${uris.size} ${if (uris.size == 1) "file" else "files"}…"
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        val progress = AlertDialog.Builder(this)
            .setTitle("Importing HD Textures…")
            .setView(status)
            .setCancelable(false)
            .show()
        Thread {
            var addedTextures = 0
            var addedMips = 0
            var skipped = 0
            var failure: Throwable? = null
            for (uri in uris) {
                val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment.orEmpty()
                runCatching {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        KartPadTextureReplacements.importFileStream(filesDir, name, stream) { message ->
                            runOnUiThread { status.text = message }
                        }
                    } ?: error("$name could not be opened.")
                }.onSuccess {
                    addedTextures += it.addedTextures
                    addedMips += it.addedMips
                    skipped += it.skipped
                }.onFailure {
                    if (failure == null) failure = it
                }
            }
            runOnUiThread {
                runCatching { progress.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (addedTextures == 0 && addedMips == 0) {
                    showTextureImportFailure(failure ?: IllegalArgumentException("No valid HD texture replacements were found."))
                } else {
                    showTextureImportSuccess(addedTextures, addedMips, skipped, failure?.let { safeStorageError(it, "Some files could not be imported.") })
                }
            }
        }.start()
    }

    private fun showTextureImportSuccess(addedTextures: Int, addedMips: Int, skipped: Int, partialFailure: String?) {
        val enabled = KartPadTextureReplacements.isEnabled(filesDir)
        val mipNote = if (addedMips > 0) " and $addedMips mipmaps" else ""
        val skippedNote = if (skipped > 0) " Skipped $skipped other ${if (skipped == 1) "file" else "files"}." else ""
        val partialNote = partialFailure?.let { " Not added: $it" } ?: ""
        val toggleNote = if (enabled) {
            " Restart KartPad to load the new textures."
        } else {
            " Turn on \"Use HD texture replacements\" (or tap Enable & Restart below) to use them."
        }
        val message = "Added $addedTextures replacement ${if (addedTextures == 1) "texture" else "textures"}$mipNote.$skippedNote$partialNote$toggleNote"
        val builder = AlertDialog.Builder(this)
            .setTitle("HD Textures Imported")
            .setMessage(message)
            .setNegativeButton("Later", null)
        if (enabled) {
            builder.setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
        } else {
            builder.setPositiveButton("Enable & Restart") { _, _ ->
                runCatching { KartPadTextureReplacements.setEnabled(filesDir, true) }
                    .onSuccess { restartToGameSelector() }
                    .onFailure { showParityBoundary("Could Not Enable HD Textures", it.message ?: "The HD texture setting could not be saved.") }
            }
        }
        builder.show()
    }

    private fun showTextureImportFailure(error: Throwable) {
        showParityBoundary(
            "No HD Textures Added",
            safeStorageError(error, "The selected texture files could not be imported."),
        )
    }

    private fun safeStorageError(error: Throwable, fallback: String): String {
        var cause: Throwable = error
        while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
        return when {
            cause is android.system.ErrnoException && cause.errno == android.system.OsConstants.ENOSPC ->
                "Not enough free storage to finish importing. Free some space and try again. Existing files and saves are unchanged."
            cause is IllegalArgumentException && !cause.message.isNullOrBlank() -> cause.message!!
            !error.message.isNullOrBlank() -> error.message!!
            else -> fallback
        }
    }

    private fun importRetroMusic(uris: List<android.net.Uri>) {
        val progress = AlertDialog.Builder(this).setTitle("Adding Music…")
            .setMessage("Copying ${uris.size} ${if (uris.size == 1) "file" else "files"}.").setCancelable(false).show()
        Thread {
            var added = 0
            var skipped = 0
            var failure: String? = null
            for (uri in uris) {
                val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment.orEmpty()
                runCatching {
                    contentResolver.openInputStream(uri)?.use { RetroRewindMusic.importFile(filesDir, name, it) }
                        ?: error("$name could not be opened.")
                }.onSuccess { added += it.added; skipped += it.skipped }
                    .onFailure { if (failure == null) failure = it.message }
            }
            runOnUiThread {
                runCatching { progress.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                val skippedNote = if (skipped == 0) "" else
                    " Skipped $skipped ${if (skipped == 1) "file" else "files"} that aren't .brstm music with a simple name."
                if (added == 0) {
                    showParityBoundary("No Music Added", (failure ?: "None of the files were .brstm music.") + skippedNote)
                } else {
                    AlertDialog.Builder(this).setTitle("Music Added")
                        .setMessage("Added $added ${if (added == 1) "track" else "tracks"}.$skippedNote" +
                            (failure?.let { " Not added: $it" } ?: "") + " Restart KartPad to hear the new music.")
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                        .setNegativeButton("Later", null).show()
                }
            }
        }.start()
    }

    private fun showRetroMods() {
        val state = KartPadRetroRewindMods.loadState(filesDir)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        content.addView(settingsLabel(
            if (state.mods.isEmpty()) "No Retro Rewind asset mods installed yet."
            else "${state.enabledCount} of ${state.mods.size} installed ${if (state.mods.size == 1) "mod" else "mods"} active.",
        ))
        content.addView(settingsLabel(
            "Supports Retro Rewind asset overrides (characters, karts, HUD/menus, tracks, textures, sounds, and music). " +
                "Code mods (.pul, .dol, .rel, .gct, or Riivolution <memory> patches) cannot run on Android and are refused. " +
                "Changes apply after restarting Retro Rewind. Existing music and saves are unchanged.",
        ))
        var changed = false
        val masterSwitch = Switch(this).apply {
            text = "Enable Retro Rewind mods"
            isChecked = state.enabled
            setOnCheckedChangeListener { button, checked ->
                runCatching { KartPadRetroRewindMods.setMasterEnabled(filesDir, checked) }
                    .onSuccess { changed = true }
                    .onFailure {
                        button.isChecked = !checked
                        showParityBoundary("Could Not Save Setting", it.message ?: "The mod setting could not be saved.")
                    }
            }
        }
        content.addView(masterSwitch)
        lateinit var dialog: AlertDialog
        for (mod in state.mods) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val toggle = Switch(this).apply {
                text = "${mod.name} (${mod.files} ${if (mod.files == 1) "file" else "files"}, ${KartPadRetroRewindMods.formatBytes(mod.bytes)})"
                isChecked = mod.enabled
                setOnCheckedChangeListener { button, checked ->
                    runCatching { KartPadRetroRewindMods.setModEnabled(filesDir, mod.id, checked) }
                        .onSuccess { changed = true }
                        .onFailure {
                            button.isChecked = !checked
                            showParityBoundary("Could Not Update Mod", it.message ?: "The mod could not be updated.")
                        }
                }
            }
            row.addView(toggle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this).apply {
                text = "Remove"
                setOnClickListener {
                    dialog.dismiss()
                    AlertDialog.Builder(this@KartPadActivity)
                        .setTitle("Remove ${mod.name}?")
                        .setMessage("This mod will be removed. Retro Rewind music and saves are not affected.")
                        .setPositiveButton("Remove") { _, _ ->
                            val progress = AlertDialog.Builder(this@KartPadActivity)
                                .setTitle("Removing Mod")
                                .setMessage("Please wait while ${mod.name} is removed…")
                                .setCancelable(false)
                                .show()
                            activeProgressDialog = progress
                            Thread {
                                val result = runCatching { KartPadRetroRewindMods.removeMod(filesDir, mod.id) }
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    if (activeProgressDialog === progress) activeProgressDialog = null
                                    runCatching { if (progress.isShowing) progress.dismiss() }
                                    result.onSuccess { showRetroMods() }
                                        .onFailure { showParityBoundary("Mod Not Removed", it.message ?: "The mod could not be removed.") }
                                }
                            }.start()
                        }
                        .setNegativeButton("Cancel") { _, _ -> showRetroMods() }
                        .show()
                }
            })
            content.addView(row)
        }
        content.addView(Button(this).apply {
            text = "Add Mod Folder…"
            setOnClickListener {
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    REQUEST_IMPORT_RETRO_MOD_TREE,
                )
            }
        })
        content.addView(Button(this).apply {
            text = "Add Mod ZIP or Asset Files…"
            setOnClickListener {
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    REQUEST_IMPORT_RETRO_MOD_FILES,
                )
            }
        })
        if (state.mods.isNotEmpty()) {
            content.addView(Button(this).apply {
                text = "Remove All Mods…"
                setOnClickListener {
                    dialog.dismiss()
                    AlertDialog.Builder(this@KartPadActivity)
                        .setTitle("Remove All Retro Rewind Mods?")
                        .setMessage("All imported mod files will be removed. Retro Rewind music, game data, and saves are not affected.")
                        .setPositiveButton("Remove") { _, _ ->
                            val progress = AlertDialog.Builder(this@KartPadActivity)
                                .setTitle("Removing Retro Rewind Mods")
                                .setMessage("Please wait while mod files are removed…")
                                .setCancelable(false)
                                .show()
                            activeProgressDialog = progress
                            Thread {
                                val result = runCatching { KartPadRetroRewindMods.removeAll(filesDir) }
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    if (activeProgressDialog === progress) activeProgressDialog = null
                                    runCatching { if (progress.isShowing) progress.dismiss() }
                                    result.onSuccess {
                                        AlertDialog.Builder(this@KartPadActivity)
                                            .setTitle("Retro Rewind Mods Removed")
                                            .setMessage("Restart KartPad to return to standard Retro Rewind assets.")
                                            .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                                            .setNegativeButton("Later", null)
                                            .show()
                                    }.onFailure {
                                        showParityBoundary("Mods Not Removed", it.message ?: "The mods could not be removed.")
                                    }
                                }
                            }.start()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            })
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Retro Rewind Mods")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Done") { _, _ ->
                if (changed) {
                    AlertDialog.Builder(this)
                        .setTitle("Restart to Apply Mods")
                        .setMessage("Retro Rewind mod changes take effect the next time Retro Rewind starts.")
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                        .setNegativeButton("Later", null)
                        .show()
                }
            }
            .show()
    }

    private fun importRetroModFolder(tree: Uri) {
        val status = TextView(this).apply {
            text = "Scanning selected mod folder…"
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        val progress = AlertDialog.Builder(this)
            .setTitle("Adding Retro Rewind Mod…")
            .setView(status)
            .setCancelable(false)
            .show()
        Thread {
            val result = runCatching {
                KartPadRetroRewindMods.importTree(contentResolver, tree, filesDir) { message ->
                    runOnUiThread { status.text = message }
                }
            }
            runOnUiThread {
                runCatching { progress.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { imported ->
                    val skippedNote = if (imported.skipped > 0) {
                        " Skipped ${imported.skipped} non-asset ${if (imported.skipped == 1) "file" else "files"}."
                    } else ""
                    AlertDialog.Builder(this)
                        .setTitle("Mod Added")
                        .setMessage("Added ${imported.mod.name} (${imported.mod.files} asset ${if (imported.mod.files == 1) "file" else "files"}).$skippedNote Restart Retro Rewind to load it.")
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                        .setNegativeButton("Later", null)
                        .show()
                }.onFailure { error ->
                    showParityBoundary("Mod Not Added", safeRetroModError(error))
                }
            }
        }.start()
    }

    private fun importRetroModFiles(uris: List<Uri>) {
        val status = TextView(this).apply {
            text = "Checking ${uris.size} ${if (uris.size == 1) "file" else "files"}…"
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        val progress = AlertDialog.Builder(this)
            .setTitle("Adding Retro Rewind Mod…")
            .setView(status)
            .setCancelable(false)
            .show()
        Thread {
            var addedMods = 0
            var addedFiles = 0
            var skipped = 0
            var failure: Throwable? = null
            for (uri in uris) {
                val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment.orEmpty()
                runCatching {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        KartPadRetroRewindMods.importFileStream(filesDir, name, stream) { message ->
                            runOnUiThread { status.text = message }
                        }
                    } ?: error("$name could not be opened.")
                }.onSuccess { imported ->
                    addedMods += 1
                    addedFiles += imported.mod.files
                    skipped += imported.skipped
                }.onFailure {
                    if (failure == null) failure = it
                }
            }
            runOnUiThread {
                runCatching { progress.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (addedMods == 0) {
                    showParityBoundary("Mod Not Added", safeRetroModError(failure ?: IllegalArgumentException("No supported Retro Rewind asset overrides were found.")))
                } else {
                    val skippedNote = if (skipped > 0) " Skipped $skipped non-asset ${if (skipped == 1) "file" else "files"}." else ""
                    val partialNote = failure?.let { " Not added: ${safeRetroModError(it)}" } ?: ""
                    AlertDialog.Builder(this)
                        .setTitle("Mod Added")
                        .setMessage("Added $addedMods ${if (addedMods == 1) "mod" else "mods"} ($addedFiles asset ${if (addedFiles == 1) "file" else "files"}).$skippedNote$partialNote Restart Retro Rewind to load changes.")
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                        .setNegativeButton("Later", null)
                        .show()
                }
            }
        }.start()
    }

    private fun safeRetroModError(error: Throwable): String {
        var cause: Throwable = error
        while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
        return when {
            cause is android.system.ErrnoException && cause.errno == android.system.OsConstants.ENOSPC ->
                "Not enough free storage to finish importing the mod. Free some space and try again. Existing mods, music, and saves are unchanged."
            cause is IllegalArgumentException && !cause.message.isNullOrBlank() -> cause.message!!
            !error.message.isNullOrBlank() -> error.message!!
            else -> "The selected mod could not be imported."
        }
    }

    private fun showSaveManager() {
        kartPadOverlay.clearTouchInput()
        AlertDialog.Builder(this)
            .setTitle("Choose Save Profile")
            .setItems(KartPadSaveStorage.profiles.map { KartPadSaveStorage.title(it) }.toTypedArray()) { _, index ->
                showSaveManager(KartPadSaveStorage.profiles[index])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSaveManager(profile: String) {
        val title = KartPadSaveStorage.title(profile)
        val validSave = runCatching { KartPadSaveStorage.readActive(filesDir, profile) }.isSuccess
        val pending = KartPadSaveStorage.hasPending(filesDir, profile)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        lateinit var dialog: AlertDialog
        content.addView(settingsLabel(when {
            KartPadRatingStorage.hasPending(filesDir) -> "A rating restore is staged. Restart before making another save, rating or friend-list change."
            KartPadFriendStorage.hasPending(filesDir) -> "A Retro Rewind friend-list restore is staged. Restart before making another save, rating or friend-list change."
            pending -> "A validated $title restore is staged for the next game restart."
            validSave -> "A validated $title save is available for backup."
            else -> "No valid $title save is available for export. You can restore a compatible backup here."
        }))
        content.addView(settingsLabel("Raw save actions only affect $title. Choose Separate Save only if that option is enabled in Retro Rewind. Saves do not include Miis or console identity."))
        if (profile == "original" && KartPadSaveStorage.hasPendingGhost(filesDir)) content.addView(Button(this).apply {
            text = "Cancel Pending Ghost Import"
            setOnClickListener {
                runCatching { KartPadSaveStorage.cancelPendingGhost(filesDir) }
                    .onSuccess { dialog.dismiss(); showSaveManager(profile) }
                    .onFailure { showParityBoundary("Cancel Failed", "The pending ghost could not be cancelled.") }
            }
        })
        if (profile == "original") content.addView(Button(this).apply {
            text = "Time Trial Ghosts (.rkg)…"
            isEnabled = validSave && !pending
            setOnClickListener { dialog.dismiss(); showGhostManager() }
        })
        content.addView(Button(this).apply {
            text = "Export Save Backup…"
            contentDescription = "Export $title save backup"
            isEnabled = validSave
            setOnClickListener {
                saveDocumentProfile = profile
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/octet-stream"
                        putExtra(Intent.EXTRA_TITLE, "KartPad-$profile-rksys.dat")
                    },
                    REQUEST_EXPORT_SAVE,
                )
            }
        })
        content.addView(Button(this).apply {
            text = "Restore Save Backup…"
            contentDescription = "Restore $title save backup"
            isEnabled = !pending &&
                !KartPadSaveStorage.hasPendingProfileTransfer(filesDir) &&
                !KartPadRatingStorage.hasPending(filesDir) &&
                (profile != "original" || !KartPadFriendStorage.hasPending(filesDir))
            setOnClickListener {
                AlertDialog.Builder(this@KartPadActivity)
                    .setTitle("Restore $title?")
                    .setMessage("Select a compatible raw rksys.dat backup for $title. After validation, it will replace this profile's save on restart, with a backup of existing progress. Other profiles remain unchanged.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose Backup…") { _, _ ->
                        saveDocumentProfile = profile
                        dialog.dismiss()
                        startActivityForResult(
                            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/octet-stream"
                            },
                            REQUEST_IMPORT_SAVE,
                        )
                    }
                    .show()
            }
        })
        if (profile != "original") content.addView(Button(this).apply {
            text = "Restore Retro Ratings…"
            isEnabled = (validSave || KartPadSaveStorage.hasPending(filesDir, profile)) &&
                !KartPadSaveStorage.hasPendingProfileTransfer(filesDir) &&
                !KartPadSaveStorage.hasPendingGhost(filesDir) &&
                !KartPadSaveStorage.hasPendingRetroGhost(filesDir) &&
                !KartPadSaveStorage.hasPending(filesDir, "original") &&
                !KartPadIdentityStorage.hasPending(filesDir)
            setOnClickListener {
                AlertDialog.Builder(this@KartPadActivity)
                    .setTitle("Restore Ratings for $title?")
                    .setMessage("Choose RRRating.pul from your PC / Wheel Wizard backup (Wii/shared2/Pulsar/RRRating/RRRating.pul or legacy RetroRewind6/RRRating.pul). You can stage rksys.dat, RRRating.pul, and RRFriend.pul together before one restart. Matched ratings will be applied in 6.14 format on restart with a backup; unrelated ratings stay unchanged. Verify offline before racing online.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose Ratings…") { _, _ ->
                        saveDocumentProfile = profile
                        dialog.dismiss()
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "application/octet-stream"
                        }, REQUEST_IMPORT_RATINGS)
                    }.show()
            }
        })
        if (profile != "original") content.addView(Button(this).apply {
            text = "Restore Retro Friends…"
            isEnabled = !KartPadSaveStorage.hasPendingProfileTransfer(filesDir) &&
                !KartPadSaveStorage.hasPendingGhost(filesDir) &&
                !KartPadSaveStorage.hasPendingRetroGhost(filesDir) &&
                !KartPadSaveStorage.hasPending(filesDir, "original") &&
                !KartPadIdentityStorage.hasPending(filesDir)
            setOnClickListener {
                AlertDialog.Builder(this@KartPadActivity)
                    .setTitle("Restore Retro Rewind Friend List?")
                    .setMessage("Choose RRFriend.pul (59,520 bytes) from your PC / Wheel Wizard backup (Wii/shared2/Pulsar/RRFriend/RRFriend.pul). It will replace the expanded Retro Rewind friend list on restart after backing up any existing file.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose RRFriend.pul…") { _, _ ->
                        saveDocumentProfile = profile
                        dialog.dismiss()
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "application/octet-stream"
                        }, REQUEST_IMPORT_FRIENDS)
                    }.show()
            }
        })
        content.addView(Button(this).apply {
            text = "Done"
            setOnClickListener { dialog.dismiss() }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle("Manage Saves • $title")
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun showMiiRemoval(records: List<MiiRecord>) {
        if (records.isEmpty()) return
        val labels = records.map { record ->
            if (record.creator == "Unknown") record.name
            else "${record.name} — creator ${record.creator}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Remove a Mii")
            .setItems(labels) { _, which -> confirmMiiRemoval(records[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmMiiRemoval(record: MiiRecord) {
        val unlinked = runCatching {
            val mii = KartPadIdentityStorage.records(filesDir, true).first { it.slot == record.slot }
            KartPadIdentityStorage.records(filesDir, false).none { it.createId == mii.createId }
        }.getOrDefault(false)
        if (!unlinked) {
            showParityBoundary("Mii Is Linked to a License",
                "Use Player Identity → Rename or Delete Licenses first. Removing a linked appearance could leave its license unusable.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Remove ${record.name}?")
            .setMessage(
                "Only this unused appearance is removed. Fully close KartPad from Recents and reopen to apply. KartPad retains a backup and always keeps at least one Mii.",
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ ->
                runCatching {
                    val working = KartPadMiiStorage.readWorking(filesDir)
                    KartPadMiiStorage.writePending(
                        filesDir, nativeRemoveMii(working, record.slot),
                    )
                }.onSuccess {
                    showMiiChangeReady("${record.name} will be removed.")
                }.onFailure { error ->
                    showParityBoundary(
                        "Mii Could Not Be Removed",
                        safeMiiError(error, "The Mii removal could not be staged."),
                    )
                }
            }
            .show()
    }

    private fun showProfileTransfer() {
        val hasPending = KartPadProfileTransfer.hasPending(filesDir)
        val actions = mutableListOf(
            "Export Full Profile (.zip)…",
            "Import Full Profile (.zip)…",
        )
        if (hasPending) actions += "Cancel Pending Profile Import"
        AlertDialog.Builder(this)
            .setTitle("Transfer Full Profile")
            .setItems(actions.toTypedArray()) { _, which ->
                when (which) {
                    0 -> AlertDialog.Builder(this)
                        .setTitle("Export Full Profile")
                        .setMessage("Exports your console identity (serial), Mii database, Original and Retro Rewind saves, Retro ratings, and country into one private .zip so you can move to another KartPad device without the different-serial or country-changed screens. Never share this file publicly.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Export…") { _, _ ->
                            val stamp = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
                            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/zip"
                                putExtra(Intent.EXTRA_TITLE, "KartPad-profile-$stamp.zip")
                            }, REQUEST_EXPORT_PROFILE)
                        }.show()
                    1 -> AlertDialog.Builder(this)
                        .setTitle("Import Full Profile")
                        .setMessage("Choose a KartPad profile .zip exported from another KartPad device (Android, iPhone, or iPad). Existing saves, Miis, ratings, and console identity will be backed up automatically and replaced on the next full restart.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Choose .zip…") { _, _ ->
                            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                            }, REQUEST_IMPORT_PROFILE)
                        }.show()
                    else -> runCatching { KartPadProfileTransfer.cancelPending(filesDir) }
                        .onSuccess {
                            showParityBoundary("Profile Import Cancelled", "The staged profile import was removed. Existing saves and console identity stay unchanged.")
                        }
                        .onFailure { error ->
                            showParityBoundary("Cancel Failed", error.message ?: "The staged profile import could not be cancelled.")
                        }
                }
            }
            .setNegativeButton("Done", null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_EXPORT_PROFILE || requestCode == REQUEST_IMPORT_PROFILE) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            val exporting = requestCode == REQUEST_EXPORT_PROFILE
            val progress = AlertDialog.Builder(this)
                .setTitle(if (exporting) "Exporting Profile…" else "Validating Profile…")
                .setMessage(if (exporting) "Packaging saves, Miis and console identity…" else "Checking checksums and staging profile backup…")
                .setCancelable(false)
                .show()
            Thread {
                val result = runCatching {
                    if (exporting) {
                        val country = KartPadCountrySetting.savedCode(this) ?: KartPadCountrySetting.current(this)
                        contentResolver.openOutputStream(uri)?.use { out ->
                            KartPadProfileTransfer.exportToStream(filesDir, out, countryCode = country)
                        } ?: error("The destination file could not be opened.")
                    } else {
                        val conflicting = KartPadSaveStorage.hasPending(filesDir) ||
                            KartPadIdentityStorage.hasPending(filesDir) ||
                            KartPadMiiStorage.hasPending(filesDir)
                        contentResolver.openInputStream(uri)?.use { input ->
                            KartPadProfileTransfer.stageImportFromStream(filesDir, input, hasConflictingPending = conflicting)
                        } ?: error("The selected profile backup could not be opened.")
                    }
                }
                runOnUiThread {
                    runCatching { progress.dismiss() }
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    result.onSuccess { summary ->
                        if (summary is KartPadProfileTransfer.ExportSummary) {
                            val included = summary.components.mapNotNull { KartPadProfileTransfer.COMPONENT_LABELS[it] }.joinToString("\n• ", prefix = "• ")
                            showParityBoundary(
                                "Profile Exported",
                                "Saved your KartPad profile backup (${summary.components.size} items):\n$included\n\nKeep this file private.",
                            )
                        } else if (summary is KartPadProfileTransfer.StagedSummary) {
                            val included = summary.components.mapNotNull { KartPadProfileTransfer.COMPONENT_LABELS[it] }.joinToString("\n• ", prefix = "• ")
                            AlertDialog.Builder(this)
                                .setTitle("Profile Ready to Apply")
                                .setMessage("Validated and staged:\n$included\n\nFully close and reopen KartPad now to apply. Your current saves and console identity will be backed up automatically.")
                                .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                                .setNegativeButton("Later", null)
                                .show()
                        }
                    }.onFailure { error ->
                        showParityBoundary(
                            if (exporting) "Profile Export Failed" else "Profile Import Failed",
                            error.message ?: "No files were changed.",
                        )
                    }
                }
            }.start()
            return
        }
        if (requestCode == REQUEST_IMPORT_RETRO_GHOST || requestCode == REQUEST_EXPORT_RETRO_GHOST) {
            val selected = retroGhostSelection
            retroGhostSelection = null
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            val importing = requestCode == REQUEST_IMPORT_RETRO_GHOST
            val root = retroGhostRoot()
            runSafTransferAsync(
                title = if (importing) "Importing Retro Ghost…" else "Exporting Retro Ghost…",
                message = if (importing) "Reading and validating .rkg ghost…" else "Saving .rkg ghost…",
                work = {
                    val selection = org.json.JSONObject(selected ?: error("Choose the Retro destination again. No files were changed."))
                    if (importing) require(!KartPadSaveStorage.hasPending(filesDir) && !KartPadIdentityStorage.hasPending(filesDir) && !KartPadMiiStorage.hasPending(filesDir)) { "Apply or cancel the pending data change first." }
                    val ghost = if (importing) contentResolver.openInputStream(uri)?.use { it.readBytesBounded(0x2800) }
                        ?: error("The ghost could not be opened.") else null
                    val bytes = nativeRetroGhostTransfer(root, selection.getInt("track"), selection.getInt("variant"), selection.getInt("mode"), selection.getString("identity"), selection.optString("filename").takeIf { !importing }, ghost)
                        ?: error("The ghost transfer could not be completed.")
                    if (!importing) contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                        ?: error("The destination could not be opened.")
                },
                onSuccess = {
                    if (importing) AlertDialog.Builder(this)
                        .setTitle("Retro Ghost Import Scheduled").setMessage("Restart to add this comparison ghost. Existing ghost files, leaderboard records and both Retro saves are unchanged.")
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }.setNegativeButton("Later", null).show()
                    else showParityBoundary("Ghost Exported", "The .rkg file was saved to your chosen location.")
                },
                onFailure = { showParityBoundary("Retro Ghost Transfer Failed", it.message ?: "No existing ghosts or saves were changed.") },
            )
            return
        }
        if (requestCode == KartPadGpuDriverSettings.REQUEST_PICK_ZIP) {
            if (resultCode == RESULT_OK) KartPadGpuDriverSettings.onZipPicked(this, data?.data, ::onGpuDriverChanged)
            return
        }
        if (requestCode == REQUEST_IMPORT_MUSIC) {
            if (resultCode != RESULT_OK || data == null) return
            val clip = data.clipData
            val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data)
            if (uris.isNotEmpty()) importRetroMusic(uris)
            return
        }
        if (requestCode == REQUEST_IMPORT_TEXTURES_TREE) {
            if (resultCode != RESULT_OK) return
            val tree = data?.data ?: return
            importTextureFolder(tree)
            return
        }
        if (requestCode == REQUEST_IMPORT_TEXTURES_FILES) {
            if (resultCode != RESULT_OK || data == null) return
            val clip = data.clipData
            val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data)
            if (uris.isNotEmpty()) importTextureFiles(uris)
            return
        }
        if (requestCode == REQUEST_IMPORT_RETRO_MOD_TREE) {
            if (resultCode != RESULT_OK) return
            val tree = data?.data ?: return
            importRetroModFolder(tree)
            return
        }
        if (requestCode == REQUEST_IMPORT_RETRO_MOD_FILES) {
            if (resultCode != RESULT_OK || data == null) return
            val clip = data.clipData
            val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data)
            if (uris.isNotEmpty()) importRetroModFiles(uris)
            return
        }
        if (requestCode == REQUEST_MANAGE_GAME_DATA && resultCode == RESULT_OK) {
            AlertDialog.Builder(this)
                .setTitle("Game Data Changed")
                .setMessage("Restart KartPad to apply the game-data change and choose Original Mario Kart Wii or Retro Rewind.")
                .setPositiveButton("Restart to Selector") { _, _ -> restartToGameSelector() }
                .setNegativeButton("Later", null)
                .show()
            return
        }
        if (requestCode == REQUEST_IMPORT_GHOST || requestCode == REQUEST_EXPORT_GHOST) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            val license = ghostLicense
            val slot = ghostSlot
            val downloaded = ghostDownloaded
            ghostLicense = -1; ghostSlot = -1
            if (license !in 0..3) { showParityBoundary("Choose License Again", "The ghost selection could not be recovered. No save was changed."); return }
            val importing = requestCode == REQUEST_IMPORT_GHOST
            runSafTransferAsync(
                title = if (importing) "Importing Ghost…" else "Exporting Ghost…",
                message = if (importing) "Reading and validating .rkg ghost…" else "Saving .rkg ghost…",
                work = {
                    val save = KartPadSaveStorage.readActive(filesDir)
                    if (importing) {
                        val ghost = contentResolver.openInputStream(uri)?.use { it.readBytesBounded(0x2800) }
                            ?: error("The ghost could not be opened.")
                        val updated = nativeGhostTransfer(save, ghost, license, 0, false)
                            ?: error("The ghost failed format, course, input or checksum validation.")
                        val course = (java.nio.ByteBuffer.wrap(ghost).getInt(4) ushr 2) and 63
                        val targetSlot = GHOST_COURSE_IDS.indexOf(course)
                        KartPadSaveStorage.writePendingGhost(filesDir, save, updated, license, targetSlot)
                    } else {
                        val ghost = nativeGhostTransfer(save, null, license, slot, downloaded)
                            ?: error("The selected ghost is unavailable or invalid.")
                        contentResolver.openOutputStream(uri, "wt")?.use { it.write(ghost) }
                            ?: error("The destination could not be opened.")
                    }
                },
                onSuccess = {
                    if (importing) AlertDialog.Builder(this)
                        .setTitle("Ghost Import Scheduled").setMessage("Restart now to apply the comparison ghost with a save backup. Your personal-best records are unchanged.")
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }.setNegativeButton("Later", null).show()
                    else showParityBoundary("Ghost Exported", "The .rkg file was saved to your chosen location.")
                },
                onFailure = { showParityBoundary("Ghost Transfer Failed", it.message ?: "The transfer failed.") },
            )
            return
        }
        val saveProfile = if (requestCode == REQUEST_EXPORT_SAVE || requestCode == REQUEST_IMPORT_SAVE || requestCode == REQUEST_IMPORT_RATINGS || requestCode == REQUEST_IMPORT_FRIENDS) {
            val selected = saveDocumentProfile
            saveDocumentProfile = null
            if (resultCode != RESULT_OK) return
            if (selected !in KartPadSaveStorage.profiles) {
                showParityBoundary("Choose Save Profile Again", "The save selection could not be recovered. Open Manage Saves and choose the intended profile again. No save was restored.")
                return
            }
            selected
        } else null
        if (requestCode == REQUEST_IMPORT_RATINGS && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val targetProfile = requireNotNull(saveProfile)
            runSafTransferAsync(
                title = "Importing Ratings…",
                message = "Reading and validating RRRating.pul…",
                work = {
                    val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                        val buffer = ByteArray(KartPadRatingCompanion.FILE_BYTES + 1)
                        var count = 0
                        while (count < buffer.size) {
                            val read = stream.read(buffer, count, buffer.size - count)
                            if (read < 0) break
                            check(read > 0) { "The rating file could not be read." }
                            count += read
                        }
                        require(count <= KartPadRatingCompanion.FILE_BYTES) { "Unsupported rating file length." }
                        buffer.copyOf(count)
                    } ?: error("The rating file could not be opened.")
                    KartPadRatingStorage.stage(filesDir, targetProfile, bytes)
                },
                onSuccess = {
                    AlertDialog.Builder(this)
                        .setTitle("Rating Restore Scheduled")
                        .setMessage("Matched ratings for ${KartPadSaveStorage.title(targetProfile)} will be restored before gameplay starts, with a backup. Verify offline before going online. Miis are unchanged.")
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                        .setNegativeButton("Later", null).show()
                },
                onFailure = { error ->
                    showParityBoundary("Rating Restore Failed", if (error is IllegalArgumentException)
                        error.message ?: "The rating file could not be validated."
                        else "The rating restore could not be staged.")
                },
            )
            return
        }
        if (requestCode == REQUEST_IMPORT_FRIENDS && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            runSafTransferAsync(
                title = "Importing Friend List…",
                message = "Reading and validating RRFriend.pul…",
                work = {
                    val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                        val buffer = ByteArray(KartPadRatingCompanion.FRIEND_LIST_BYTES + 1)
                        var count = 0
                        while (count < buffer.size) {
                            val read = stream.read(buffer, count, buffer.size - count)
                            if (read < 0) break
                            check(read > 0) { "The friend-list file could not be read." }
                            count += read
                        }
                        require(count == KartPadRatingCompanion.FRIEND_LIST_BYTES) {
                            "A Retro Rewind friend list (RRFriend.pul) must be exactly ${KartPadRatingCompanion.FRIEND_LIST_BYTES} bytes."
                        }
                        buffer.copyOf(count)
                    } ?: error("The friend-list file could not be opened.")
                    KartPadFriendStorage.stage(filesDir, bytes)
                },
                onSuccess = {
                    AlertDialog.Builder(this)
                        .setTitle("Friend List Restore Scheduled")
                        .setMessage("RRFriend.pul will replace the expanded Retro Rewind friend list on restart after backing up any existing file.")
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                        .setNegativeButton("Later", null).show()
                },
                onFailure = { error ->
                    showParityBoundary("Friend List Restore Failed", if (error is IllegalArgumentException)
                        error.message ?: "The friend-list file could not be validated."
                        else "The friend-list restore could not be staged.")
                },
            )
            return
        }
        if (requestCode == REQUEST_EXPORT_SAVE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val targetProfile = requireNotNull(saveProfile)
            runSafTransferAsync(
                title = "Exporting Save…",
                message = "Saving rksys.dat backup…",
                work = {
                    val save = KartPadSaveStorage.readActive(filesDir, targetProfile)
                    contentResolver.openOutputStream(uri, "wt")
                        ?.use { it.write(save) } ?: error("The selected destination could not be opened.")
                },
                onSuccess = {
                    showParityBoundary("Save Backup Exported", "The validated ${KartPadSaveStorage.title(targetProfile)} save backup was exported.")
                },
                onFailure = {
                    showParityBoundary("Save Export Failed", "The save backup could not be exported.")
                },
            )
            return
        }
        if (requestCode == REQUEST_IMPORT_SAVE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val targetProfile = requireNotNull(saveProfile)
            runSafTransferAsync(
                title = "Importing Save…",
                message = "Reading and validating rksys.dat…",
                work = {
                    val input = contentResolver.openInputStream(uri)
                        ?: error("The selected save could not be opened.")
                    val save = input.use { stream ->
                        val buffer = ByteArray(KartPadSaveStorage.SAVE_BYTES + 1)
                        var count = 0
                        while (count < buffer.size) {
                            val read = stream.read(buffer, count, buffer.size - count)
                            if (read < 0) break
                            check(read > 0) { "The selected save could not be read." }
                            count += read
                        }
                        require(count == KartPadSaveStorage.SAVE_BYTES) {
                            "A Mario Kart Wii save must be exactly ${KartPadSaveStorage.SAVE_BYTES} bytes."
                        }
                        buffer.copyOf(count)
                    }
                    KartPadSaveStorage.writePending(filesDir, save, targetProfile)
                },
                onSuccess = {
                    val isRetro = targetProfile == "retro_rewind" || targetProfile == "retro_rewind_separate"
                    val baseMsg = "The validated ${KartPadSaveStorage.title(targetProfile)} save will replace only that profile after restarting. KartPad will retain a backup of its current save automatically."
                    val retroWarning = if (isRetro) {
                        "\n\nAfter restarting, check your VR and friends offline first. Any previous local RRFriend.pul will be backed up and cleared so your imported save's friends appear. If your VR shows 5000, import your PC RRRating.pul before racing online so 5000 VR is not reported to Retro WFC."
                    } else ""
                    AlertDialog.Builder(this)
                        .setTitle("Save Restore Scheduled")
                        .setMessage(baseMsg + retroWarning)
                        .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
                        .setNegativeButton("Later", null)
                        .show()
                },
                onFailure = { error ->
                    showParityBoundary(
                        "Save Restore Failed",
                        if (error is IllegalArgumentException && !error.message.isNullOrBlank()) {
                            error.message!!
                        } else {
                            "The selected save could not be validated."
                        },
                    )
                },
            )
            return
        }
        if (requestCode != REQUEST_IMPORT_MII || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        runSafTransferAsync(
            title = "Importing Mii…",
            message = "Reading and validating Mii file…",
            work = {
                val mii = readMiiDocument(uri)
                val working = KartPadMiiStorage.readWorking(filesDir)
                KartPadMiiStorage.writePending(
                    filesDir, nativeImportMii(working, mii),
                )
            },
            onSuccess = {
                showMiiChangeReady("The selected Mii will be imported.")
            },
            onFailure = { error ->
                showParityBoundary(
                    "Mii Import Failed",
                    safeMiiError(error, "The selected Mii could not be imported."),
                )
            },
        )
    }

    private fun runSafTransferAsync(
        title: String,
        message: String,
        work: () -> Unit,
        onSuccess: () -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        runCatching { activeProgressDialog?.dismiss() }
        val progress = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .show()
        activeProgressDialog = progress
        Thread({
            val result = runCatching(work)
            runOnUiThread {
                runCatching { progress.dismiss() }
                if (activeProgressDialog === progress) activeProgressDialog = null
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { onSuccess() }.onFailure(onFailure)
            }
        }, "KartPadSafTransfer").apply {
            isDaemon = true
            start()
        }
    }

    private fun readMiiDocument(uri: Uri): ByteArray {
        val input = contentResolver.openInputStream(uri)
            ?: error("The selected Mii file could not be opened.")
        input.use { stream ->
            val buffer = ByteArray(MII_FILE_BYTES + 1)
            var count = 0
            while (count < buffer.size) {
                val read = stream.read(buffer, count, buffer.size - count)
                if (read < 0) break
                check(read > 0) { "The selected Mii file could not be read." }
                count += read
            }
            require(count == MII_FILE_BYTES) {
                "A Mii file must contain exactly $MII_FILE_BYTES bytes."
            }
            return buffer.copyOf(MII_FILE_BYTES)
        }
    }

    private fun showMiiChangeReady(message: String) {
        AlertDialog.Builder(this)
            .setTitle("Mii Change Scheduled")
            .setMessage("$message The current database will be backed up automatically.")
            .setPositiveButton("Restart Now") { _, _ -> restartToGameSelector() }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun parseMiiRecords(values: Array<String>): List<MiiRecord> {
        require(values.size % 3 == 0) { "The native Mii list is malformed." }
        return values.asList().chunked(3).map { valuesForRecord ->
            MiiRecord(
                slot = valuesForRecord[0].toInt(),
                name = valuesForRecord[1],
                creator = valuesForRecord[2],
            )
        }
    }

    private fun safeMiiError(error: Throwable, fallback: String): String =
        if (error is IllegalArgumentException && !error.message.isNullOrBlank()) {
            error.message!!
        } else {
            fallback
        }

    private fun showReportProblem() {
        val aspect = when (KartPadTouchSettings.aspectMode(this)) {
            0 -> "Original 4:3"
            1 -> "16:9 (Experimental)"
            2 -> "Fill Screen (Experimental)"
            else -> "Unknown"
        }
        val speedPreset = KartPadTouchSettings.speedPreset(this)?.label ?: KartPadSpeedPreset.CUSTOM_LABEL
        val activeEngine = KartPadNativeRuntime.activeLabel(filesDir)
        val configuredEngine = KartPadNativeRuntime.label(filesDir)
        val engineSummary = if (configuredEngine == activeEngine) activeEngine else "$activeEngine (next restart: $configuredEngine)"
        val performance = buildString {
            appendLine("Graphics engine: $engineSummary")
            appendLine("GPU driver: ${KartPadGpuDriverSettings.reportState(this@KartPadActivity)}")
            appendLine("Speed preset: $speedPreset (30 FPS Races=${KartPadTouchSettings.thirtyFpsRaces(this@KartPadActivity)}, Simpler Karts=${KartPadTouchSettings.simplerComputerKarts(this@KartPadActivity)}, 120 FPS=${KartPadTouchSettings.activeFrameInterpolationFps(this@KartPadActivity)})")
            appendLine("Configured render resolution: ${KartPadTouchSettings.resolutionScale(this@KartPadActivity)}x")
            appendLine("Configured aspect: $aspect")
            appendLine("Vulkan & display: skip_unready=${KartPadVulkanOptions.skipUnreadyPipelines(filesDir)}, refresh=${KartPadDisplayRefresh.reportState()}, surface_hz=${KartPadSurfaceFrameRate.reportState()}, sustained=${KartPadTouchSettings.sustainedPerformance(this@KartPadActivity)}, thermal_scale=${KartPadThermalScaler.reportState(KartPadTouchSettings.thermalAutoScale(this@KartPadActivity))}")
            appendLine("Active character graphics test: ${KartPadCharacterGraphicsTest.active.label}")
            append("Active renderer validation: ${if (KartPadRendererDiagnostics.active) "On" else "Off"}")
        }
        val context = KartPadReportContext.snapshot(this, runtimeProfile, KartPadRendererDiagnostics.active)
        val provenance = context.optJSONObject("build_provenance")
        val technical = buildString {
            appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Runtime profile: $runtimeProfile")
            appendLine("Retro Rewind release: ${RetroRewindRelease.VERSION}")
            appendLine(performance)
            appendLine("Installed Retro version: ${context.opt("retro_installed_version")}")
            appendLine("Retro version state: ${context.opt("retro_version_state")}")
            appendLine("KartPad source revision: ${provenance?.optString("source_revision") ?: "unknown"}")
            appendLine("Source dirty: ${provenance?.opt("source_dirty") ?: "unknown"}")
            appendLine(KartPadControllerLog.summary())
            append("Source revision does not identify upstream dependencies or prove binary identity.")
        }
        startActivity(Intent(this, KartPadProblemReportActivity::class.java).apply {
            putExtra(KartPadProblemReportActivity.TECHNICAL_CONTEXT, technical)
            putExtra(KartPadProblemReportActivity.PERFORMANCE, performance)
            putExtra(KartPadProblemReportActivity.PROFILE, runtimeProfile)
        })
    }

    private fun showParityBoundary(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("Back", null)
            .show()
    }

    @Suppress("SetTextI18n")
    private fun showTouchControlSettings(
        debugEditorFlow: Boolean = false,
        debugSettingsFlow: String? = null,
    ) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18), dp(4), dp(18), dp(4))
        }
        val opacityLabel = settingsLabel("")
        val opacity = SeekBar(this).apply {
            max = 75
            progress = (KartPadTouchSettings.opacity(this@KartPadActivity) * 100f)
                .roundToInt() - 25
            contentDescription = "Control opacity"
        }
        fun refreshOpacityLabel() {
            opacityLabel.text = "Opacity: ${opacity.progress + 25}%"
        }
        refreshOpacityLabel()
        opacity.setOnSeekBarChangeListener(simpleSeekListener {
            KartPadTouchSettings.setOpacity(this, (opacity.progress + 25) / 100f)
            kartPadOverlay.reloadPresentationSettings()
            refreshOpacityLabel()
        })

        val sizeLabel = settingsLabel("")
        val size = SeekBar(this).apply {
            max = 65
            progress = (KartPadTouchSettings.size(this@KartPadActivity) * 100f)
                .roundToInt() - 70
            contentDescription = "All control sizes"
        }
        fun refreshSizeLabel() {
            sizeLabel.text = "All sizes: ${size.progress + 70}%"
        }
        refreshSizeLabel()
        size.setOnSeekBarChangeListener(simpleSeekListener {
            KartPadTouchSettings.setSize(this, (size.progress + 70) / 100f)
            kartPadOverlay.reloadPresentationSettings()
            refreshSizeLabel()
        })

        val hide = Switch(this).apply {
            text = "Hide on controller"
            setTextColor(Color.WHITE)
            isChecked = KartPadTouchSettings.hideOnController(this@KartPadActivity)
            contentDescription = "Hide touch controls when controller connected"
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setHideOnController(this@KartPadActivity, checked)
                refreshControllerHandoff()
            }
        }
        val autoAccelerate = Switch(this).apply {
            text = "Touch auto-accelerate"
            setTextColor(Color.WHITE)
            isChecked = KartPadTouchSettings.autoAccelerate(this@KartPadActivity)
            contentDescription = "Touch auto-accelerate: hold touch A for one second to lock; off uses normal hold controls"
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setAutoAccelerate(this@KartPadActivity, checked)
                kartPadOverlay.reloadPresentationSettings()
            }
        }
        val itemHold = Switch(this).apply {
            text = "Touch item hold"
            setTextColor(Color.WHITE)
            isChecked = KartPadTouchSettings.itemHold(this@KartPadActivity)
            contentDescription = "Touch item hold: hold touch L for 0.67 seconds to keep holding the item; press L again to let go"
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setItemHold(this@KartPadActivity, checked)
                kartPadOverlay.reloadPresentationSettings()
            }
        }
        val modernCStick = Switch(this).apply {
            text = "Modern C-stick L/R"
            setTextColor(Color.WHITE)
            isChecked = KartPadTouchSettings.modernCStickHorizontal(this@KartPadActivity)
            contentDescription = "Reverse C-stick horizontal direction"
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setModernCStickHorizontal(
                    this@KartPadActivity, checked,
                )
                kartPadOverlay.reloadPresentationSettings()
            }
        }
        val moveControls = Button(this).apply {
            text = "Move controls"
            contentDescription = "Edit touch control layout"
        }
        resetTouchLayoutButton = Button(this).apply {
            text = "Reset This Device Layout"
            contentDescription = "Reset touch control layout"
            setOnClickListener {
                val confirm = AlertDialog.Builder(this@KartPadActivity)
                    .setTitle("Reset Touch Control Layout?")
                    .setMessage(
                        "All control positions and sizes return to their defaults.",
                    )
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Reset") { _, _ ->
                        opacity.progress = 57
                        size.progress = 30
                        kartPadOverlay.resetLayoutSettings()
                        refreshControllerHandoff()
                    }
                    .create()
                confirm.setOnDismissListener { resetTouchLayoutDialog = null }
                confirm.show()
                resetTouchLayoutDialog = confirm
            }
        }
        val leftColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(12), 0)
            addView(opacityLabel)
            addView(opacity)
            addView(sizeLabel)
            addView(size)
        }
        val rightColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), 0, 0)
            addView(hide)
            addView(autoAccelerate)
            addView(itemHold)
            addView(modernCStick)
            addView(moveControls)
            addView(resetTouchLayoutButton)
        }
        content.addView(leftColumn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ))
        content.addView(rightColumn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ))
        val scroll = ScrollView(this).apply { addView(content) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Touch Control Settings")
            .setView(scroll)
            .setNegativeButton("Done", null)
            .setOnDismissListener {
                touchSettingsDialog = null
                kartPadOverlay.clearTouchInput()
            }
            .create()
        moveControls.setOnClickListener {
            dialog.dismiss()
            beginLayoutEditing()
        }
        dialog.show()
        touchSettingsDialog = dialog
        if (debugSettingsFlow != null) {
            content.post {
                runCatching {
                    when (debugSettingsFlow) {
                        "seed" -> {
                            fun setProgress(control: SeekBar, value: Float) {
                                val arguments = Bundle().apply {
                                    putFloat(
                                        AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,
                                        value,
                                    )
                                }
                                check(control.performAccessibilityAction(
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                                    arguments,
                                )) { "${control.contentDescription} rejected accessibility progress" }
                            }
                            setProgress(opacity, 39f)
                            setProgress(size, 50f)
                            hide.performClick()
                            modernCStick.performClick()
                            check(!hide.isChecked && modernCStick.isChecked) {
                                "touch settings switches did not toggle"
                            }
                            val savedRender = KartPadTouchSettings.resolutionScale(this)
                            val savedOpacity = KartPadTouchSettings.opacity(this)
                            val savedSize = KartPadTouchSettings.size(this)
                            val savedHide = KartPadTouchSettings.hideOnController(this)
                            val savedModern = KartPadTouchSettings.modernCStickHorizontal(this)
                            check(savedRender == 1f && kotlin.math.abs(savedOpacity - 0.64f) < 0.001f &&
                                kotlin.math.abs(savedSize - 1.20f) < 0.001f && !savedHide && savedModern
                            ) {
                                "touch settings seeded render=$savedRender opacity=$savedOpacity " +
                                    "size=$savedSize hide=$savedHide modern=$savedModern"
                            }
                            check(nativeDebugDisplaySettings() ==
                                "fps=true size=0 aspect=0 scale=1.0"
                            ) { "touch settings changed the display resolution" }
                            Log.i(
                                TAG,
                                "A4 touch settings flow seeded render=1x opacity=64 size=120 " +
                                    "hide=false modern=true",
                            )
                        }
                        "verify" -> {
                            check(KartPadTouchSettings.resolutionScale(this) == 1f &&
                                opacity.progress == 39 && size.progress == 50 &&
                                opacityLabel.text == "Opacity: 64%" &&
                                sizeLabel.text == "All sizes: 120%" &&
                                !hide.isChecked && modernCStick.isChecked
                            ) { "touch settings widgets did not reload persisted values" }
                            KartPadTouchSettings.resetTouchControls(this)
                            KartPadTouchSettings.setHideOnController(this, true)
                            KartPadTouchSettings.setModernCStickHorizontal(this, false)
                            Log.i(
                                TAG,
                                "A4 touch settings flow passed render=1x opacity=64 size=120 " +
                                    "hide=false modern=true",
                            )
                        }
                        else -> error("unknown touch settings flow $debugSettingsFlow")
                    }
                }.onFailure { Log.e(TAG, "A4 touch settings flow failed", it) }
            }
        } else if (debugEditorFlow) {
            moveControls.post {
                runCatching {
                    check(moveControls.performClick()) { "Move Controls did not accept click" }
                    val selected = kartPadOverlay.runDebugSelectAForEditorFixture()
                    check(editorLabel.text == "A size" && editorSize.isEnabled &&
                        editorVisibility.isEnabled && editorVisibility.text == "Hide"
                    ) { "editor did not expose selected A controls" }
                    check(editorBack.isShown && editorVisibility.isShown &&
                        editorBack.left >= 0 && editorVisibility.right <= editorBar.width
                    ) { "editor actions were clipped outside ${editorBar.width}px" }
                    check(editorVisibility.performClick()) { "Hide did not accept click" }
                    check(KartPadTouchSettings.isHidden(this, "A") &&
                        editorVisibility.text == "Show"
                    ) { "selected A did not enter hidden state" }
                    check(editorVisibility.performClick()) { "Show did not accept click" }
                    check(!KartPadTouchSettings.isHidden(this, "A") &&
                        editorVisibility.text == "Hide"
                    ) { "selected A did not return to shown state" }
                    val dragged = kartPadOverlay.runDebugDragSelectedAForEditorFixture()
                    kartPadOverlay.setSelectedControlSize(1.25f)
                    check(editorSize.progress == 65) { "selected A size did not refresh" }
                    check(editorBack.performClick()) { "Back did not accept click" }
                    check(editorBar.visibility == View.GONE && menuButton.visibility == View.VISIBLE &&
                        touchSettingsDialog?.isShowing == true
                    ) { "Back did not return to Touch Control Settings" }
                    check(resetTouchLayoutButton.performClick()) {
                        "Reset This Device Layout did not accept click"
                    }
                    val resetDialog = checkNotNull(resetTouchLayoutDialog) {
                        "reset confirmation did not open"
                    }
                    check(resetDialog.isShowing) { "reset confirmation is not showing" }
                    check(resetDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()) {
                        "reset confirmation did not accept click"
                    }
                    resetTouchLayoutButton.post {
                        runCatching {
                            val resetOrigin = KartPadTouchSettings.origin(this, "A")
                            val resetSize = KartPadTouchSettings.controlSize(this, "A")
                            val resetHidden = KartPadTouchSettings.isHidden(this, "A")
                            check(resetOrigin == null &&
                                kotlin.math.abs(resetSize - 1f) < 0.001f && !resetHidden
                            ) {
                                "confirmed reset left origin=$resetOrigin size=$resetSize " +
                                    "hidden=$resetHidden"
                            }
                            Log.i(
                                TAG,
                                "A4 touch editor fixture passed $selected $dragged hide=shown " +
                                    "size=1.25 back=settings reset=defaults",
                            )
                        }.onFailure { Log.e(TAG, "A4 touch editor fixture failed", it) }
                    }
                }.onFailure { Log.e(TAG, "A4 touch editor fixture failed", it) }
            }
        }
    }

    private fun addLayoutEditorBar() {
        editorLabel = settingsLabel("Tap or drag a control")
        editorSize = SeekBar(this).apply {
            max = 115
            progress = 40
            isEnabled = false
            contentDescription = "Selected control size"
            setOnSeekBarChangeListener(simpleSeekListener {
                if (!updatingEditorControls) {
                    kartPadOverlay.setSelectedControlSize((progress + 60) / 100f)
                }
            })
        }
        editorVisibility = Button(this).apply {
            text = "Hide"
            isEnabled = false
            contentDescription = "Hide selected control"
            setOnClickListener { kartPadOverlay.toggleSelectedControlVisibility() }
        }
        editorBack = Button(this).apply {
            text = "Back"
            contentDescription = "Back to Touch Control Settings"
            setOnClickListener { finishLayoutEditing(returnToSettings = true) }
        }
        editorBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(245, 14, 14, 14))
                setStroke(dp(2), Color.rgb(255, 199, 51))
            }
            visibility = View.GONE
            addView(editorBack, LinearLayout.LayoutParams(dp(88), dp(52)))
            addView(editorLabel, LinearLayout.LayoutParams(0, dp(52), 0.8f))
            addView(editorSize, LinearLayout.LayoutParams(0, dp(52), 1.2f))
            addView(editorVisibility, LinearLayout.LayoutParams(dp(88), dp(52)))
        }
        val params = RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            setMargins(0, 0, 0, dp(12))
        }
        mLayout.addView(editorBar, params)
        kartPadOverlay.onEditSelectionChanged = { identifier, scale, hidden ->
            updatingEditorControls = true
            val selected = identifier != null
            editorLabel.text = identifier?.let { "$it size" } ?: "Tap or drag a control"
            editorSize.isEnabled = selected
            editorSize.progress = (scale * 100f).roundToInt() - 60
            editorVisibility.isEnabled = selected
            editorVisibility.text = if (hidden) "Show" else "Hide"
            editorVisibility.contentDescription = if (hidden) {
                "Show selected control"
            } else {
                "Hide selected control"
            }
            updatingEditorControls = false
        }
    }

    private fun beginLayoutEditing() {
        menuButton.visibility = View.GONE
        editorBar.visibility = View.VISIBLE
        mLayout.bringChildToFront(kartPadOverlay)
        mLayout.bringChildToFront(editorBar)
        kartPadOverlay.beginLayoutEditing()
    }

    private fun finishLayoutEditing(returnToSettings: Boolean) {
        kartPadOverlay.endLayoutEditing()
        editorBar.visibility = View.GONE
        menuButton.visibility = View.VISIBLE
        mLayout.bringChildToFront(menuButton)
        refreshControllerHandoff()
        if (returnToSettings) showTouchControlSettings()
    }

    private fun settingsLabel(value: String) = TextView(this).apply {
        text = value
        textSize = 16f
        setTextColor(Color.WHITE)
        setPadding(0, dp(10), 0, 0)
    }

    private fun simpleSeekListener(onChanged: () -> Unit) =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChanged()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun sp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        value,
        resources.displayMetrics,
    )

    private fun isGameController(device: InputDevice): Boolean {
        val sources = device.sources
        return sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
    }

    private fun requestedRuntimeProfile(): String {
        val debugRequested = if (BuildConfig.DEBUG) {
            intent.getStringExtra(DEBUG_EXTRA_RUNTIME_PROFILE)
        } else {
            null
        }
        return debugRequested ?: intent.getStringExtra(EXTRA_RUNTIME_PROFILE) ?: "base"
    }

    private fun configureRuntimeProfile() {
        val requested = requestedRuntimeProfile()
        runtimeProfile = requested

        when (requested) {
            "base" -> {
                Os.setenv("KARTPAD_RUNTIME_PROFILE", requested, true)
                Log.i(TAG, "A3 runtime profile requested=base")
            }
            "retro_rewind" -> {
                val installed = RetroRewindInstallValidator.validate(
                    RetroRewindInstallStorage.installedRoot(filesDir)
                        .resolve(RetroRewindRelease.ROOT),
                    RetroRewindInstallValidator.productionContract(),
                )
                check(installed.isValid) {
                    "Retro Rewind launch requires a validated installed pack"
                }
                Os.setenv("KARTPAD_RUNTIME_PROFILE", requested, true)
                Log.i(TAG, "A3 runtime profile requested=retro_rewind installed=valid")
            }
            else -> error("Unsupported runtime profile")
        }
    }

    private fun configureDebugLocalWfcRoute() {
        Os.unsetenv("KARTPAD_WFC_TEST_HOST")
        Os.unsetenv("KARTPAD_WFC_TEST_HTTP_PORT")
        if (!BuildConfig.DEBUG ||
            !intent.getBooleanExtra(DEBUG_EXTRA_LOCAL_WFC_ROUTE, false)
        ) {
            return
        }

        check(runtimeProfile == "retro_rewind") {
            "Local WFC routing requires the Retro Rewind profile"
        }
        check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish") {
            "Local WFC routing is restricted to an Android emulator"
        }
        Os.setenv("KARTPAD_WFC_TEST_HOST", "10.0.2.2", true)
        Os.setenv("KARTPAD_WFC_TEST_HTTP_PORT", "29980", true)
        Log.i(
            TAG,
            "A5 local WFC route host=10.0.2.2 http_port=29980 profile=retro_rewind",
        )
    }

    private fun configureDebugRkgInput() {
        if (!BuildConfig.DEBUG) return

        val fixture = File(filesDir, DEBUG_RKG_RELATIVE_PATH)
        val header = ByteArray(RKG_MAGIC.size)
        val valid = fixture.isFile &&
            fixture.length() in MIN_RKG_BYTES..MAX_RKG_BYTES &&
            runCatching {
                fixture.inputStream().use { input ->
                    input.read(header) == header.size && header.contentEquals(RKG_MAGIC)
                }
            }.getOrDefault(false)

        if (valid) {
            val keyboardSteer = File(filesDir, DEBUG_RKG_KEYBOARD_STEER_RELATIVE_PATH).isFile
            Os.setenv("KARTPAD_RKG_INPUT_V2", fixture.absolutePath, true)
            Os.setenv("KARTPAD_RKG_AUTOSTART_V2", "1", true)
            Os.setenv("KARTPAD_RKG_FORCE_METADATA_V2", "1", true)
            Os.setenv("KARTPAD_PRECISE_MENU_PULSE_V2", "1", true)
            if (keyboardSteer) {
                Os.setenv("KARTPAD_RKG_KEYBOARD_STEER_V2", "1", true)
                Os.setenv("KARTPAD_FULL_SYNTHETIC_STICK_V2", "1", true)
            } else {
                Os.unsetenv("KARTPAD_RKG_KEYBOARD_STEER_V2")
                Os.unsetenv("KARTPAD_FULL_SYNTHETIC_STICK_V2")
            }
            // Cup harness (#131): finish every race after N frames so a whole Grand Prix,
            // including the trophy ceremony, runs unattended on an emulator.
            // File contents: a frame count, optionally followed by "first" to finish in 1st.
            val finishSpec = File(filesDir, DEBUG_RKG_FORCE_FINISH_RELATIVE_PATH)
                .takeIf { it.isFile }?.readText()?.trim()?.split(Regex("\\s+")).orEmpty()
            val finishFrames = finishSpec.firstOrNull()?.toIntOrNull()
            if (finishFrames != null && finishFrames > 0) {
                Os.setenv("KARTPAD_RKG_FORCE_FINISH_V2", "1", true)
                Os.setenv("KARTPAD_RKG_FORCE_FINISH_FRAME_V2", finishFrames.toString(), true)
                Os.setenv("KARTPAD_RKG_FORCE_FINISH_EACH_RACE_V2", "1", true)
                Os.setenv("KARTPAD_RKG_FORCE_FINISH_FIRST_V2", if ("first" in finishSpec) "1" else "0", true)
                Os.unsetenv("KARTPAD_RKG_FORCE_METADATA_V2")
            } else {
                Os.unsetenv("KARTPAD_RKG_FORCE_FINISH_V2")
                Os.unsetenv("KARTPAD_RKG_FORCE_FINISH_FRAME_V2")
                Os.unsetenv("KARTPAD_RKG_FORCE_FINISH_EACH_RACE_V2")
                Os.unsetenv("KARTPAD_RKG_FORCE_FINISH_FIRST_V2")
            }
            Log.i(TAG, "Debug app-private RKG input enabled; keyboard steer=$keyboardSteer")
        } else {
            Os.unsetenv("KARTPAD_RKG_INPUT_V2")
            Os.unsetenv("KARTPAD_RKG_AUTOSTART_V2")
            Os.unsetenv("KARTPAD_RKG_FORCE_METADATA_V2")
            Os.unsetenv("KARTPAD_PRECISE_MENU_PULSE_V2")
            Os.unsetenv("KARTPAD_RKG_KEYBOARD_STEER_V2")
            Os.unsetenv("KARTPAD_FULL_SYNTHETIC_STICK_V2")
        }
    }

    private fun configureDebugStateTrace() {
        if (!BuildConfig.DEBUG) return

        // Private hardware benchmark only; never enabled by release builds or UI settings.
        if (File(filesDir, "KartPad/Diagnostics/FullRaceCpu.enable").isFile) {
            Os.setenv("KARTPAD_FULL_RACE_CPU", "1", true)
        } else {
            Os.unsetenv("KARTPAD_FULL_RACE_CPU")
        }

        val marker = File(filesDir, DEBUG_STATE_TRACE_MARKER_RELATIVE_PATH)
        if (marker.isFile) {
            val output = File(filesDir, DEBUG_STATE_TRACE_RELATIVE_PATH)
            output.parentFile?.mkdirs()
            Os.setenv("KARTPAD_STATE_TRACE", output.absolutePath, true)
            Log.i(TAG, "Debug app-private state trace enabled")
        } else {
            Os.unsetenv("KARTPAD_STATE_TRACE")
        }
    }

    private fun runDebugRetroRewindExtractionFixture() {
        if (!BuildConfig.DEBUG || BuildConfig.GAME_RUNTIME ||
            !intent.getBooleanExtra(DEBUG_EXTRA_RETRO_REWIND_EXTRACTION, false)
        ) {
            return
        }
        val temporary = File(cacheDir, "RetroRewindExtractionFixture-${System.nanoTime()}")
        try {
            val staging = File(temporary, "stage")
            check(staging.mkdirs())
            val archive = File(temporary, "fixture.zip")
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("${RetroRewindRelease.ROOT}/"))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("${RetroRewindRelease.ROOT}/version.txt"))
                zip.write("${RetroRewindRelease.PACK_VERSION}\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            val result = RetroRewindArchiveExtractor.extract(
                archive.toPath(),
                staging.toPath(),
                { false },
                { _, _ -> },
            )
            val extracted = File(staging, "${RetroRewindRelease.ROOT}/version.txt")
                .readText(Charsets.UTF_8)
            check(result.isComplete() && result.selectedEntries == 2L &&
                result.selectedBytes == extracted.toByteArray(Charsets.UTF_8).size.toLong() &&
                result.extractedBytes == result.selectedBytes &&
                extracted == "${RetroRewindRelease.PACK_VERSION}\n")
            Log.i(TAG, "A3 JNI archive extraction passed entries=2 bytes=${result.extractedBytes}")
        } catch (error: Exception) {
            Log.e(TAG, "A3 JNI archive extraction failed", error)
        } finally {
            temporary.deleteRecursively()
        }
    }

    private fun runDebugRetroRewindWorkerFixture() {
        if (!BuildConfig.DEBUG || BuildConfig.GAME_RUNTIME) {
            return
        }
        when {
            intent.getBooleanExtra(DEBUG_EXTRA_RETRO_REWIND_WORKER, false) -> {
                runDebugRetroRewindResumeFixture()
                RetroRewindInstallWork.enqueueDebugFixture(this)
                RetroRewindInstallWork.enqueueDebugFixture(this)
                Log.i(TAG, "A3 durable worker fixture enqueued twice with KEEP")
            }
        }
    }

    private fun runDebugRetroRewindResumeFixture() {
        val content = "resume-fixture-content".toByteArray(Charsets.UTF_8)
        val resumeOffset = 7
        val partial = Files.createTempFile(cacheDir.toPath(), "resume-fixture-", ".part")
        try {
            Files.write(partial, content.copyOf(resumeOffset))
            val result = RetroRewindArchiveDownload.transferResuming(
                ByteArrayInputStream(content, resumeOffset, content.size - resumeOffset),
                partial,
                content.size.toLong(),
                DEBUG_RESUME_FIXTURE_SHA256,
                resumeOffset.toLong(),
                { false },
                { _, _ -> },
            )
            check(result == RetroRewindArchiveDownload.Error.NONE)
            check(Files.readAllBytes(partial).contentEquals(content))
            Log.i(
                TAG,
                "A3 resumable transfer passed prefix=$resumeOffset total=${content.size}",
            )
        } catch (error: Exception) {
            Log.e(TAG, "A3 resumable transfer failed", error)
        } finally {
            Files.deleteIfExists(partial)
        }
    }

    private fun startShaderPrecompileOverlay(plan: KartPadShaderPrecompile.LaunchPlan) {
        val controller = KartPadShaderPrecompileController(plan, android.os.SystemClock.elapsedRealtime())
        shaderPrecompileController = controller
        val scrim = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(228, 12, 12, 16))
            setPadding(dp(28), dp(24), dp(28), dp(24))
            isClickable = true
            isFocusable = true
        }
        val title = TextView(this).apply {
            text = if (plan.runtimeProfile == "retro_rewind") {
                "Precompiling Shaders (Retro Rewind)"
            } else {
                "Precompiling Shaders"
            }
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = if (plan.budget.lowMemoryCapped) {
                "Building cached shaders before gameplay. Capped at ${plan.budget.maxShaders} on phones under 6 GB RAM."
            } else {
                "Building cached shaders before gameplay to reduce character-select and course stutters."
            }
            textSize = 13f
            setTextColor(Color.rgb(200, 200, 210))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(16))
        }
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = maxOf(plan.expectedTotal, 1)
            progress = 0
            isIndeterminate = false
        }
        val status = TextView(this).apply {
            text = "Preparing shader cache…"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(16))
        }
        val skip = Button(this).apply {
            text = "Skip"
            setOnClickListener {
                val result = controller.skip()
                applyShaderPrecompileStep(result)
            }
        }
        scrim.addView(title)
        scrim.addView(subtitle)
        scrim.addView(bar, LinearLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.WRAP_CONTENT))
        scrim.addView(status)
        scrim.addView(skip)
        mLayout.addView(
            scrim,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        mLayout.bringChildToFront(scrim)
        shaderPrecompileOverlay = scrim
        shaderPrecompileProgress = bar
        shaderPrecompileStatus = status
        syncGameState()
        window.decorView.postDelayed(shaderPrecompilePoll, KartPadShaderPrecompile.POLL_INTERVAL_MS)
    }

    private fun applyShaderPrecompileStep(step: KartPadShaderPrecompileController.StepResult) {
        when (val action = step.action) {
            is KartPadShaderPrecompileController.Action.TriggerScene ->
                runCatching { nativeTriggerShaderPrecompileScene(action.sceneId) }
            KartPadShaderPrecompileController.Action.ClearScene ->
                runCatching { nativeTriggerShaderPrecompileScene(0L) }
            KartPadShaderPrecompileController.Action.None -> Unit
        }
        shaderPrecompileProgress?.let { bar ->
            bar.max = maxOf(step.total, 1)
            bar.progress = step.completed.coerceIn(0, bar.max)
        }
        shaderPrecompileStatus?.text = when (step.phase) {
            KartPadShaderPrecompileController.Phase.WAITING_FOR_RUNTIME -> "Starting graphics engine…"
            KartPadShaderPrecompileController.Phase.BOOT_PREWARM ->
                "${step.completed} of ${step.total} shaders compiled"
            KartPadShaderPrecompileController.Phase.BATCH_REPLAY ->
                "${step.completed} of ${step.total} shaders compiled (pass ${step.activeBatchIndex + 1}/${step.totalBatches})"
            KartPadShaderPrecompileController.Phase.DONE -> "Shaders ready"
        }
        if (step.phase == KartPadShaderPrecompileController.Phase.DONE) {
            window.decorView.removeCallbacks(shaderPrecompilePoll)
            shaderPrecompileOverlay?.let { overlay ->
                overlay.visibility = View.GONE
                mLayout.removeView(overlay)
            }
            shaderPrecompileOverlay = null
            shaderPrecompileProgress = null
            shaderPrecompileStatus = null
            syncGameState()
        }
    }

    private fun syncGameState() {
        if (!BuildConfig.GAME_RUNTIME) return
        val precompiling = shaderPrecompileOverlay?.visibility == View.VISIBLE &&
            shaderPrecompileController?.phase != KartPadShaderPrecompileController.Phase.DONE
        val menuOpen = kartPadMenu != null
        val editingLayout = ::editorBar.isInitialized && editorBar.visibility == View.VISIBLE
        val phase = KartPadGameState.phaseFor(
            resumed = activityResumed,
            hasFocus = activityHasFocus,
            precompilingShaders = precompiling,
            menuOpen = menuOpen,
            editingLayout = editingLayout,
        )
        KartPadGameState.update(this, phase)
        if (phase.uninterruptible) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private external fun nativeApplyDisplaySettings(
        showFps: Boolean, fpsSize: Int, aspectMode: Int, resolutionScale: Float,
    )

    private external fun nativeApplySoundLevels(music: Float, sounds: Float)
    private external fun nativeIsBloomDisabled(): Boolean
    private external fun nativeApplyFrameInterpolation(fps: Int)
    private external fun nativeApplySkipUnreadyPipelines(enabled: Boolean)
    private external fun nativeApplyDisableCopyFilter(disabled: Boolean)
    private external fun nativeSetBloomDisabled(disabled: Boolean): Boolean
    private external fun nativeApplyThirtyFpsRaces(enabled: Boolean)
    private external fun nativeApplySimplerComputerKarts(enabled: Boolean)
    private external fun nativeRaceFramesPerSecond(): Float
    private external fun nativeGetShaderPrecompileProgress(): IntArray?
    private external fun nativeTriggerShaderPrecompileScene(scene: Long)

    private external fun nativeTestDiagnosticCrash()
    private external fun nativeEnableActivityRecreation()

    private external fun nativeDebugDisplaySettings(): String

    private external fun nativeGhostTransfer(save: ByteArray, ghost: ByteArray?, license: Int, slot: Int, downloaded: Boolean): ByteArray?
    private external fun nativeRetroGhostCatalog(root: String): String
    private external fun nativeReloadRuntimeConfig()
    private external fun nativeRetroGhostFiles(root: String, track: Int, variant: Int, mode: Int, identity: String): Array<String>
    private external fun nativeRetroGhostTransfer(root: String, track: Int, variant: Int, mode: Int, identity: String, filename: String?, ghost: ByteArray?): ByteArray?
    private external fun nativeRetroGhostPending(root: String, apply: Boolean)
    private external fun nativeApplyControllerMapping(mapping: IntArray)
    private external fun nativeApplyControllerAutoAccelerate(enabled: Boolean)
    private external fun nativeApplyControllerRumble(enabled: Boolean, strengthPercent: Int)
    private external fun nativeControllerDevices(): Array<String>
    private external fun nativeAssignControllerPlayer(instance: Long, player: Int): Boolean
    private external fun nativeClearControllerPlayer(player: Int): Boolean

    private external fun nativeListMiis(database: ByteArray): Array<String>
    private external fun nativeImportMii(database: ByteArray, mii: ByteArray): ByteArray
    private external fun nativeRemoveMii(database: ByteArray, slot: Int): ByteArray

    companion object {
        private var identityStartupChecked = false
        private const val SELECTOR_RESTART_DELAY_MS = 250L
        private const val PHONE_ADVICE_DELAY_MS = 8_000L
        private const val REQUEST_IMPORT_MII = 4_301
        private const val REQUEST_MANAGE_GAME_DATA = 4_302
        private const val REQUEST_EXPORT_GHOST = 4_320
        private const val REQUEST_IMPORT_GHOST = 4_321
        private const val REQUEST_IMPORT_MUSIC = 4_322
        private const val REQUEST_IMPORT_TEXTURES_TREE = 4_323
        private const val REQUEST_IMPORT_TEXTURES_FILES = 4_324
        private const val REQUEST_IMPORT_RETRO_MOD_TREE = 4_325
        private const val REQUEST_IMPORT_RETRO_MOD_FILES = 4_326
        private const val REQUEST_EXPORT_RETRO_GHOST = 4_327
        private const val REQUEST_IMPORT_RETRO_GHOST = 4_328
        private const val REQUEST_EXPORT_PROFILE = 4_329
        private const val REQUEST_IMPORT_PROFILE = 4_330
        private const val REQUEST_IMPORT_FRIENDS = 4_331
        private val FPS_SIZE_LABELS = arrayOf("Small", "Medium", "Large")
        private val ASPECT_LABELS = arrayOf("Original 4:3", "16:9 (Experimental)", "Fill Screen (Experimental)")
        private val RESOLUTION_LABELS =
            arrayOf("0.5× (Lowest detail)", "0.75× (Lower detail)", "1× (Native)", "1.5×", "2×", "3×", "4×")
        private val RESOLUTION_SCALES = floatArrayOf(0.5f, 0.75f, 1f, 1.5f, 2f, 3f, 4f)
        private val GHOST_COURSE_IDS = intArrayOf(8,1,2,4,0,5,6,7,9,15,3,11,10,14,12,13,31,25,24,30,27,26,29,28,16,17,18,19,20,21,22,23)
        private val GHOST_COURSES = arrayOf("Luigi Circuit", "Moo Moo Meadows", "Mushroom Gorge", "Toad's Factory", "Mario Circuit", "Coconut Mall", "DK Summit", "Wario's Gold Mine", "Daisy Circuit", "Koopa Cape", "Grumble Volcano", "Maple Treeway", "Moonview Highway", "Dry Dry Ruins", "Bowser's Castle", "Rainbow Road", "GBA Shy Guy Beach", "SNES Ghost Valley 2", "SNES Mario Circuit 3", "GBA Bowser Castle 3", "N64 Sherbet Land", "N64 Mario Raceway", "N64 DK's Jungle Parkway", "N64 Bowser's Castle", "GCN Peach Beach", "GCN Mario Circuit", "GCN Waluigi Stadium", "GCN DK Mountain", "DS Yoshi Falls", "DS Desert Hills", "DS Peach Gardens", "DS Delfino Square")
        private const val REQUEST_EXPORT_SAVE = 4_303
        private const val REQUEST_IMPORT_SAVE = 4_304
        private const val REQUEST_IMPORT_RATINGS = 4_305
        private const val MII_FILE_BYTES = 74
        const val EXTRA_RUNTIME_PROFILE = "dev.kartpad.android.RUNTIME_PROFILE"
        private const val TAG = "KartPadFixture"
        private const val DEBUG_RKG_RELATIVE_PATH = "KartPad/Diagnostics/TestInput.rkg"
        private const val DEBUG_RKG_KEYBOARD_STEER_RELATIVE_PATH =
            "KartPad/Diagnostics/TestInput.keyboard-steer"
        private const val DEBUG_RKG_FORCE_FINISH_RELATIVE_PATH =
            "KartPad/Diagnostics/TestInput.finish-frames"
        private const val DEBUG_STATE_TRACE_MARKER_RELATIVE_PATH =
            "KartPad/Diagnostics/StateTrace.enable"
        private const val DEBUG_STATE_TRACE_RELATIVE_PATH =
            "KartPad/Diagnostics/StateTrace.csv"
        private const val DEBUG_EXTRA_RETRO_REWIND_EXTRACTION =
            "dev.kartpad.android.TEST_RETRO_REWIND_EXTRACTION"
        private const val DEBUG_EXTRA_RETRO_REWIND_WORKER =
            "dev.kartpad.android.TEST_RETRO_REWIND_WORKER"
        private const val DEBUG_EXTRA_RUNTIME_PROFILE =
            "dev.kartpad.android.TEST_RUNTIME_PROFILE"
        private const val DEBUG_EXTRA_LOCAL_WFC_ROUTE =
            "dev.kartpad.android.TEST_LOCAL_WFC_ROUTE"
        private const val DEBUG_EXTRA_TOUCH_OVERLAY =
            "dev.kartpad.android.TEST_TOUCH_OVERLAY"
        private const val DEBUG_EXTRA_MULTI_POINTER =
            "dev.kartpad.android.TEST_TOUCH_MULTI_POINTER"
        private const val DEBUG_EXTRA_HIT_MAP =
            "dev.kartpad.android.TEST_TOUCH_HIT_MAP"
        private const val DEBUG_EXTRA_ACCESSIBILITY_ACTIONS =
            "dev.kartpad.android.TEST_TOUCH_ACCESSIBILITY_ACTIONS"
        private const val DEBUG_EXTRA_MOTION_SENSOR =
            "dev.kartpad.android.TEST_MOTION_SENSOR"
        private const val DEBUG_EXTRA_CONTROLLER_SETUP =
            "dev.kartpad.android.TEST_CONTROLLER_SETUP"
        private const val DEBUG_EXTRA_MENU = "dev.kartpad.android.TEST_MENU"
        private const val DEBUG_EXTRA_MODAL_CLEAR =
            "dev.kartpad.android.TEST_TOUCH_MODAL_CLEAR"
        private const val DEBUG_EXTRA_LIFECYCLE_CLEAR =
            "dev.kartpad.android.TEST_TOUCH_LIFECYCLE_CLEAR"
        private const val DEBUG_EXTRA_ACTIVITY_RECREATE =
            "dev.kartpad.android.TEST_TOUCH_ACTIVITY_RECREATE"
        private const val DEBUG_STATE_ACTIVITY_RECREATE =
            "dev.kartpad.android.STATE_TOUCH_ACTIVITY_RECREATE"
        private const val DEBUG_EXTRA_TOUCH_PERSISTENCE =
            "dev.kartpad.android.TEST_TOUCH_PERSISTENCE"
        private const val DEBUG_EXTRA_TOUCH_SETTINGS =
            "dev.kartpad.android.TEST_TOUCH_SETTINGS"
        private const val DEBUG_EXTRA_TOUCH_SETTINGS_FLOW =
            "dev.kartpad.android.TEST_TOUCH_SETTINGS_FLOW"
        private const val DEBUG_EXTRA_TOUCH_EDITOR =
            "dev.kartpad.android.TEST_TOUCH_EDITOR_FLOW"
        private const val DEBUG_EXTRA_GAS_LOCK =
            "dev.kartpad.android.TEST_TOUCH_GAS_LOCK"
        private const val DEBUG_RESUME_FIXTURE_SHA256 =
            "cb9d5fc3b83611af65032f73119285de4e97d4b2b9f7b2e9567443635358483a"
        private const val MIN_RKG_BYTES = 0x90L
        private const val MAX_RKG_BYTES = 1024L * 1024L
        private val RKG_MAGIC = byteArrayOf('R'.code.toByte(), 'K'.code.toByte(), 'G'.code.toByte(), 'D'.code.toByte())
    }

    private data class MiiRecord(val slot: Int, val name: String, val creator: String)
    private data class NativeController(val instance: Long, val player: Int, val name: String)
    /**
     * One row of the ⋯ menu. [switchOn] makes it an on/off setting: the row shows a switch and
     * tapping it flips the setting in place. [detail] is a second line: the current choice for a
     * submenu, or what a switch does.
     */
    private data class MenuRow(
        val title: String,
        val icon: Int,
        val switchOn: Boolean? = null,
        val submenu: Boolean = false,
        val detail: String? = null,
        val action: () -> Unit,
    )
}
