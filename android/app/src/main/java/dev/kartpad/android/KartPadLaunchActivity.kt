package dev.kartpad.android

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import androidx.core.content.ContextCompat
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.ImageButton
import android.graphics.drawable.RippleDrawable
import java.io.File
import java.util.concurrent.Executors

/** Production owner for choosing the immutable runtime profile before SDL starts. */
open class KartPadChooserActivity : Activity() {
    protected open fun pausedProfile(): String? = null
    private fun requestedProfileFile() = java.io.File(filesDir, "KartPad/RequestedRuntimeProfile")
    private lateinit var status: TextView
    private lateinit var original: ModeButton
    private lateinit var retro: ModeButton
    private lateinit var progress: ProgressBar
    private val validator = Executors.newSingleThreadExecutor()
    private var validationGeneration = 0
    private var retroInstalled = false
    private var gameDataReady = false
    private var pendingProfile: String? = null
    private var exportSession: String? = null
    private var exportDiagnosticsPending = false
    private lateinit var preferredLaunch: KartPadPreferredLaunch
    private var darkMode = true
    private lateinit var preferenceButton: Button
    private var updateLink: Button? = null
    private var updateAfterSettings: KartPadUpdateCheck.Update? = null
    private var updateReceiver: BroadcastReceiver? = null
    private var activeUpdateDialog: AlertDialog? = null
    @Volatile private var updateCancelled = false
    @Volatile private var updateInstalling = false
    @Volatile private var activeUpdateSessionId = -1
    private val primaryTextColor get() = if (darkMode) Color.rgb(247, 247, 247) else Color.rgb(12, 17, 26)
    private val secondaryForeground get() = if (darkMode) Color.rgb(170, 170, 170) else Color.rgb(94, 94, 94)
    private val racingRed get() = if (darkMode) Color.rgb(255, 51, 66) else Color.rgb(204, 9, 31)

    private fun rebuildContent() {
        setContentView(buildContent())
        original.setOnClickListener { selectMode("base") }
        retro.setOnClickListener { selectMode("retro_rewind") }
    }

    private fun updatePreferenceLabel() {
        val value = KartPadPreferredGame.read(filesDir)
        val index = KartPadPreferredGame.values.indexOf(value).coerceAtLeast(0)
        preferenceButton.text = KartPadPreferredGame.labels[index] + "  ⌄"
        preferenceButton.contentDescription = "On launch: " + KartPadPreferredGame.labels[index]
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        darkMode = getSharedPreferences("kartpad_launcher", MODE_PRIVATE).getBoolean("dark_mode", true)
        setTheme(if (darkMode) android.R.style.Theme_Material_NoActionBar_Fullscreen else android.R.style.Theme_Material_Light_NoActionBar_Fullscreen)
        super.onCreate(savedInstanceState)
        KartPadPhoneAdviceDialog.warmUp()
        exportSession = savedInstanceState?.getString("diagnostic_session")
        exportDiagnosticsPending = savedInstanceState?.getBoolean("diagnostic_export_pending", false) == true
        preferredLaunch = KartPadPreferredLaunch(
            savedInstanceState?.getBoolean(STATE_PREFERRED_CONSUMED) == true ||
                intent.getBooleanExtra(EXTRA_SKIP_PREFERRED_GAME, false) || pausedProfile() != null,
        )
        KartPadExitDiagnostics.mark(this, pausedProfile() ?: "chooser")
        KartPadGamePack.removeImportedPack(this)
        // A fatal game error, or the one-time GPU driver notice, is shown here; don't start the
        // game straight over it.
        if (savedInstanceState == null && (showLastFatal() || KartPadGpuDriverSettings.showRunsNowNotice(this))) {
            preferredLaunch.consumed = true
        }
        rebuildContent()
        if (pausedProfile() == null) checkForUpdate()
    }

    /**
     * The game runtime has no dialog of its own on Android, so a fatal error
     * (for example incomplete game data) only closed the game. The runtime
     * leaves its message in Logs/last_fatal.txt; show it once and remove it.
     */
    private fun showLastFatal(): Boolean {
        val file = File(filesDir, "KartPad/Logs/last_fatal.txt")
        if (!file.isFile) return false
        val message = runCatching { file.readText().take(1500).trim() }.getOrDefault("")
        file.delete()
        if (message.isEmpty()) return false
        AlertDialog.Builder(this)
            .setTitle("The game stopped")
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
        return true
    }

    override fun onResume() {
        super.onResume()
        // Back from Android's "Install unknown apps" page: continue the update if it was allowed.
        updateAfterSettings?.let { update ->
            updateAfterSettings = null
            if (packageManager.canRequestPackageInstalls()) downloadUpdate(update)
        }
        pausedProfile()?.let { current ->
            progress.visibility = View.GONE
            original.isEnabled = true
            retro.isEnabled = true
            refreshModeCards()
            hideStatus("Current game paused")
            return
        }
        if (pendingProfile == null) {
            pendingProfile = runCatching { requestedProfileFile().readText() }.getOrNull()
                ?.takeIf { it == "base" || it == "retro_rewind" }
        }
        validateRetroRewind()
    }

    override fun onPause() {
        // Do not launch over another app or a setup/help screen after validation.
        preferredLaunch.consumed = true
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("diagnostic_session", exportSession)
        outState.putBoolean("diagnostic_export_pending", exportDiagnosticsPending)
        outState.putBoolean(STATE_PREFERRED_CONSUMED, preferredLaunch.consumed)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        validationGeneration += 1
        validator.shutdownNow()
        updateCancelled = true
        updateReceiver?.let { runCatching { unregisterReceiver(it) } }
        updateReceiver = null
        runCatching { activeUpdateDialog?.dismiss() }
        activeUpdateDialog = null
        super.onDestroy()
    }

    private fun validateRetroRewind() {
        val generation = ++validationGeneration
        val forceNotInstalled = BuildConfig.DEBUG &&
            intent.getBooleanExtra(EXTRA_DEBUG_RETRO_NOT_INSTALLED, false)
        val forceGameDataValid = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(EXTRA_DEBUG_GAME_DATA_VALID, false)
        retroInstalled = false
        showStatus("Checking game data and Retro Rewind ${RetroRewindRelease.VERSION}…")
        progress.visibility = View.VISIBLE
        original.isEnabled = false
        retro.isEnabled = false
        validator.execute {
            val removalError = KartPadGameDataStorage.applyScheduledRemoval(filesDir)
            val gameDataError = when {
                forceGameDataValid -> null
                removalError != null -> removalError
                else -> KartPadGameDataStorage.validationError(filesDir) ?: runCatching {
                    KartPadGameDataStorage.ensureRuntimePath(filesDir)
                }.exceptionOrNull()?.let {
                    "Validated game data could not be configured for the runtime."
                }
            }
            val gameDataValid = gameDataError == null
            val gameDataNotImported = !gameDataValid && removalError == null &&
                KartPadGameDataStorage.notImported(filesDir)
            val valid = !forceNotInstalled && runCatching {
                RetroRewindInstallStorage.recover(filesDir)
                RetroRewindInstallValidator.validate(
                    RetroRewindInstallStorage.installedRoot(filesDir)
                        .resolve(RetroRewindRelease.ROOT),
                    RetroRewindInstallValidator.productionContract(),
                ).isValid.also { installed ->
                    if (installed) {
                        KartPadRuntimePathConfig.ensureRetroRewindRoot(filesDir)
                    }
                }
            }.getOrDefault(false)
            runOnUiThread {
                if (generation != validationGeneration || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                retroInstalled = valid
                progress.visibility = View.GONE
                gameDataReady = gameDataValid
                original.isEnabled = true
                retro.isEnabled = true
                refreshModeCards()
                if (gameDataNotImported) {
                    showStatus("Import your game data to start playing.")
                } else if (gameDataError != null) {
                    showStatus(gameDataError)
                } else if (valid) {
                    hideStatus("Original and Retro Rewind ${RetroRewindRelease.VERSION} are ready")
                } else {
                    hideStatus("Original is ready; Retro Rewind is optional")
                }
                Log.i(LOG_TAG, "A3 mode chooser retro-installed=$valid")
                val automaticProfile = preferredLaunch.choose(
                    KartPadPreferredGame.read(filesDir), gameDataReady, retroInstalled, pendingProfile,
                    externalProfile = intent.getStringExtra(KartPadActivity.EXTRA_RUNTIME_PROFILE),
                )
                pendingProfile?.takeIf { gameDataReady }?.let { profile ->
                    pendingProfile = null
                    continueSelectedMode(profile)
                } ?: automaticProfile?.let { launch(it) }
            }
        }
    }

    private fun selectMode(profile: String) {
        preferredLaunch.consumed = true
        pausedProfile()?.let { current ->
            if (profile == current) {
                finish()
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Switch on Next Launch")
                    .setMessage("Fully close KartPad from Recents and reopen it to switch games. Saved progress and controls are kept; unsaved race progress is not carried over. Resume does not apply pending changes.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Use on Next Launch") { _, _ ->
                        val file = android.util.AtomicFile(requestedProfileFile())
                        requestedProfileFile().parentFile?.mkdirs()
                        runCatching {
                            val output = file.startWrite()
                            try { output.write(profile.toByteArray()); file.finishWrite(output) }
                            catch (error: Throwable) { file.failWrite(output); throw error }
                        }.onFailure { showStatus("The next-launch choice could not be saved.") }
                    }.show()
            }
            return
        }
        if (KartPadGamePack.required && !KartPadGamePack.isInstalled(this)) {
            pendingProfile = profile
            askForGamePack()
            return
        }
        if (!gameDataReady) {
            pendingProfile = profile
            startActivityForResult(
                Intent(this, KartPadGameDataActivity::class.java),
                REQUEST_GAME_DATA,
            )
            return
        }
        continueSelectedMode(profile)
    }

    private fun continueSelectedMode(profile: String) {
        if (profile == "retro_rewind" && !retroInstalled) {
            startActivity(Intent(this, RetroRewindInstallActivity::class.java))
        } else {
            launch(profile)
        }
    }

    private fun launch(profile: String) {
        if (KartPadGamePack.required && !KartPadGamePack.isInstalled(this)) {
            pendingProfile = profile
            askForGamePack()
            return
        }
        requestedProfileFile().delete()
        Log.i(LOG_TAG, "A3 mode chooser selected=$profile")
        startActivity(
            Intent(this, KartPadActivity::class.java)
                .putExtra(KartPadActivity.EXTRA_RUNTIME_PROFILE, profile),
        )
        // The translated runtime is process-global and is not restartable in
        // place. Do not leave the chooser behind the SDL activity where Back
        // could imply that another profile can be selected in this process.
        finish()
    }

    private fun askForGamePack() {
        val update = KartPadGamePack.hasOlderPack(this)
        AlertDialog.Builder(this)
            .setTitle(if (update) "This KartPad needs a new game pack" else "Add your game pack")
            .setMessage(
                (if (update) "This update changed how KartPad loads the game, so your current game pack no longer fits. "
                else "KartPad does not include the game. ") +
                    "On a Windows, Mac or Linux computer, " +
                    "use PadMint to build a game pack from your own Mario Kart Wii disc, " +
                    "copy the file to this device, then choose it here. " +
                    "KartPad asks again only when an update needs a new game pack.",
            )
            .setNegativeButton("Get PadMint") { _, _ ->
                openWeb(KartPadGamePack.PADMINT_URL)
            }
            .setNeutralButton("Cancel") { _, _ -> pendingProfile = null }
            .setPositiveButton("Choose file") { _, _ ->
                runCatching {
                    startActivityForResult(
                        Intent(Intent.ACTION_OPEN_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("*/*"),
                        REQUEST_GAME_PACK,
                    )
                }.onFailure {
                    pendingProfile = null
                    showStatus("No file picker is available on this device.")
                }
            }
            .show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun label(text: String, size: Float, secondary: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(if (secondary) secondaryForeground else primaryTextColor)
        includeFontPadding = false
    }

    private fun layout(bottom: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { bottomMargin = bottom }

    private fun link(title: String, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        setTextColor(racingRed)
        setBackgroundColor(Color.TRANSPARENT)
        minHeight = dp(48)
        setOnClickListener { action() }
    }

    private fun openGuide(path: String) {
        openWeb("https://github.com/chrissotraidis/kartpad/blob/main/docs/$path")
    }

    private fun openWeb(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        }.onFailure {
            AlertDialog.Builder(this).setTitle("Could Not Open Link")
                .setMessage("Open this link in a browser: $url")
                .setPositiveButton("OK", null).show()
        }
    }

    private fun checkForUpdate() {
        val context = applicationContext
        Thread {
            KartPadUpdateCheck.refresh(context)
            if (KartPadUpdateCheck.known(context) == null) KartPadUpdateInstaller.clear(context)
            runOnUiThread {
                if (!isFinishing && !isDestroyed && KartPadUpdateCheck.known(context) != null) {
                    updateLink?.visibility = View.VISIBLE
                }
            }
        }.apply { isDaemon = true; name = "KartPadUpdateCheck" }.start()
    }

    private fun showUpdate() {
        val update = KartPadUpdateCheck.known(this) ?: return
        val paused = if (pausedProfile() != null) {
            "\n\nThe game paused in the background will close, so save first."
        } else ""
        val dialog = AlertDialog.Builder(this)
            .setTitle("KartPad ${update.version} is out")
            .setMessage("You have ${BuildConfig.VERSION_NAME}. KartPad can download the update and install it over this one. Your saves and game data stay.$paused")
            .setNeutralButton("Release Notes") { _, _ -> openWeb(update.pageUrl) }
            .setNegativeButton("Not Now", null)
        if (update.apkUrl != null) dialog.setPositiveButton("Update Now") { _, _ -> startUpdate(update) }
        dialog.show()
    }

    /** Android asks once before an app may install its own updates (#377). */
    private fun startUpdate(update: KartPadUpdateCheck.Update) {
        if (packageManager.canRequestPackageInstalls()) {
            downloadUpdate(update)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Allow KartPad to Install Updates")
            .setMessage("Android asks once before an app can install its own updates. On the next screen, turn on Allow from this source, then come back to KartPad.")
            .setPositiveButton("Continue") { _, _ ->
                updateAfterSettings = update
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }.onFailure {
                    updateAfterSettings = null
                    showUpdateFailed(update, "Android's settings couldn't be opened.")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun downloadUpdate(update: KartPadUpdateCheck.Update) {
        val label = TextView(this).apply {
            text = "Connecting to GitHub…"
            setPadding(0, 0, 0, dp(12))
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(label)
            addView(bar)
        }
        updateCancelled = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("Updating to KartPad ${update.version}")
            .setView(content)
            .setNegativeButton("Cancel") { _, _ -> updateCancelled = true }
            .setCancelable(false)
            .show()
        activeUpdateDialog = dialog
        listenForInstall(update, dialog)
        val context = applicationContext
        Thread {
            val result = runCatching {
                val apk = KartPadUpdateInstaller.download(context, update, { done, total ->
                    runOnUiThread {
                        if (total > 0) {
                            bar.isIndeterminate = false
                            bar.progress = (done * 1000 / total).toInt()
                            label.text = "Downloading: ${done / 1_048_576} of ${total / 1_048_576} MB"
                        } else {
                            label.text = "Downloading: ${done / 1_048_576} MB"
                        }
                    }
                }) { updateCancelled }
                runOnUiThread {
                    label.text = "Download checked. Android will ask you to confirm the update. KartPad closes when it's done; open it again."
                    bar.isIndeterminate = true
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = false
                }
                activeUpdateSessionId = -1
                updateInstalling = true
                KartPadUpdateInstaller.install(context, apk) { sessionId ->
                    activeUpdateSessionId = sessionId
                }
            }
            result.onFailure { error ->
                updateInstalling = false
                activeUpdateSessionId = -1
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (activeUpdateDialog === dialog) activeUpdateDialog = null
                    runCatching { if (dialog.isShowing) dialog.dismiss() }
                    if (error !is KartPadUpdateInstaller.Cancelled) showUpdateFailed(update, error.message)
                }
            }
        }.apply { isDaemon = true; name = "KartPadUpdateDownload" }.start()
    }

    /** Android's installer reports here: ask the player to confirm, then it replaces KartPad. */
    private fun listenForInstall(update: KartPadUpdateCheck.Update, dialog: AlertDialog) {
        updateReceiver?.let { runCatching { unregisterReceiver(it) } }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (isFinishing || isDestroyed || !updateInstalling) return
                val expectedSessionId = activeUpdateSessionId
                if (expectedSessionId == -1 ||
                    intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != expectedSessionId
                ) {
                    return
                }
                val dismissUpdateDialog = {
                    if (activeUpdateDialog === dialog) activeUpdateDialog = null
                    runCatching { if (dialog.isShowing) dialog.dismiss() }
                }
                when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        } else {
                            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                        }
                        // Only Android's own system confirmation screen, never KartPad or a third-party app.
                        if (isTrustedInstallerConfirmIntent(confirm)) {
                            runCatching { startActivity(confirm!!) }.onFailure {
                                updateInstalling = false
                                activeUpdateSessionId = -1
                                dismissUpdateDialog()
                                showUpdateFailed(update, "Could not open Android's update confirmation screen.")
                            }
                        } else {
                            updateInstalling = false
                            activeUpdateSessionId = -1
                            dismissUpdateDialog()
                            showUpdateFailed(update, "Could not verify Android's update confirmation screen.")
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {
                        updateInstalling = false
                        activeUpdateSessionId = -1
                        dismissUpdateDialog()
                    }
                    else -> {
                        updateInstalling = false
                        activeUpdateSessionId = -1
                        dismissUpdateDialog()
                        showUpdateFailed(update, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                    }
                }
            }
        }
        updateReceiver = receiver
        val filter = IntentFilter(KartPadUpdateInstaller.ACTION_STATUS)
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun isTrustedInstallerConfirmIntent(confirm: Intent?): Boolean {
        if (confirm == null) return false
        if (confirm.component?.packageName == packageName) return false
        val resolved = confirm.resolveActivity(packageManager) ?: return false
        if (resolved.packageName == packageName) return false
        val appInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(
                    resolved.packageName,
                    PackageManager.ApplicationInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(resolved.packageName, 0)
            }
        }.getOrNull() ?: return false
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        return (appInfo.flags and systemFlags) != 0
    }

    private fun showUpdateFailed(update: KartPadUpdateCheck.Update, reason: String?) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("The Update Didn't Finish")
            .setMessage((reason?.takeIf { it.isNotBlank() } ?: "Something went wrong.") +
                "\n\nYou can also download the APK in your browser and install it over KartPad.")
            .setNegativeButton("Close", null)
        update.apkUrl?.let { url -> dialog.setPositiveButton("Download in Browser") { _, _ -> openWeb(url) } }
        dialog.show()
    }

    private fun refreshModeCards() {
        val current = pausedProfile()
        for ((button, profile) in listOf(original to "base", retro to "retro_rewind")) {
            val isRetro = profile == "retro_rewind"
            val ready = gameDataReady && (!isRetro || retroInstalled)
            val badge = when {
                current == profile -> "CURRENT GAME · PAUSED"
                current != null -> "NEXT LAUNCH"
                ready -> "READY TO PLAY"
                isRetro && !gameDataReady -> "BASE GAME REQUIRED"
                else -> "SETUP NEEDED"
            }
            val action = when {
                current == profile -> "Resume Game"
                current != null -> "Use on Next Launch"
                ready -> "Play Game"
                isRetro -> "Set Up Game"
                else -> "Import Game"
            }
            val note = if (isRetro) {
                if (retroInstalled) "Installed pack · ${RetroRewindRelease.VERSION}"
                else "Official pack · ${RetroRewindRelease.VERSION} · downloaded in the app"
            } else if (gameDataReady) "Game data imported"
            else "PAL (Europe) · ISO / WBFS / RVZ · RMCP01 rev 0"
            button.update(badge, action, note, current == profile || (current == null && !isRetro))
        }
    }

    private fun buildContent(): View {
        val config = resources.configuration
        val largeText = config.fontScale >= 1.3f
        val compact = config.screenHeightDp < 500 && !largeText
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        val stackedHeader = largeText || config.screenWidthDp < 640
        val header = LinearLayout(this).apply {
            orientation = if (stackedHeader) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@KartPadChooserActivity).apply {
                setImageResource(R.drawable.kartpad_racing_mark)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
            addView(label("KartPad", 30f).apply { setTypeface(typeface, Typeface.BOLD) })
        }
        header.addView(brand, LinearLayout.LayoutParams(if (stackedHeader) -1 else 0, -2, if (stackedHeader) 0f else 1f))
        val discord = link("Discord") { openWeb("https://discord.gg/xwHfUD2bxW") }.apply {
            contentDescription = "Open KartPad Discord"
            setTextColor(primaryTextColor)
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_kartpad_discord, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(if (darkMode) Color.rgb(188, 190, 255) else Color.rgb(81, 89, 171))
            compoundDrawablePadding = dp(6)
        }
        header.addView(discord)
        if (!stackedHeader) {
            header.addView(View(this).apply { setBackgroundColor(secondaryForeground); alpha = 0.35f },
                LinearLayout.LayoutParams(dp(1), dp(18)).apply { marginEnd = dp(12) })
        }
        val theme = ImageButton(this).apply {
            setImageResource(if (darkMode) R.drawable.ic_kartpad_moon else R.drawable.ic_kartpad_sun)
            imageTintList = ColorStateList.valueOf(primaryTextColor)
            contentDescription = if (darkMode) "Switch to light mode" else "Switch to dark mode"
            tooltipText = contentDescription
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(40, 128, 128, 128)),
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (darkMode) Color.rgb(37, 37, 37) else Color.rgb(233, 231, 225))
                }, null)
            setOnClickListener {
                getSharedPreferences("kartpad_launcher", MODE_PRIVATE).edit().putBoolean("dark_mode", !darkMode).apply()
                // Apply the theme to dialogs without triggering preferred-game autostart.
                preferredLaunch.consumed = true
                recreate()
            }
        }
        header.addView(theme, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(16) })
        updateLink = link("Update available") { showUpdate() }.apply {
            visibility = if (KartPadUpdateCheck.known(this@KartPadChooserActivity) != null) View.VISIBLE else View.GONE
        }
        header.addView(updateLink)
        header.addView(link("Help") { showSetupHelp() })
        column.addView(header, layout(dp(if (compact) 16 else 28)))
        original = ModeButton(this, "Mario Kart Wii", compact, false, darkMode).apply {
            id = R.id.kartpad_mode_original
            setIcon(R.drawable.ic_kartpad_checkered_flag)
        }
        retro = ModeButton(this, "Retro Rewind", compact, true, darkMode).apply {
            id = R.id.kartpad_mode_retro_rewind
            setIcon(R.drawable.ic_kartpad_gobackward)
        }
        refreshModeCards()
        fun divider() = View(this).apply { setBackgroundColor(if (darkMode) Color.rgb(55, 55, 57) else Color.rgb(216, 214, 210)) }
        column.addView(original, layout(dp(10)))
        column.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)).apply { bottomMargin = dp(10) })
        column.addView(retro, layout(dp(10)))
        column.addView(divider(), LinearLayout.LayoutParams(-1, dp(1)).apply { bottomMargin = dp(10) })
        progress = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        column.addView(progress, LinearLayout.LayoutParams(dp(24), dp(24)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        status = label("Checking game data…", 13f, true).apply {
            id = R.id.kartpad_mode_status
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        column.addView(status, layout())
        preferenceButton = link("Ask every time") { showPreferredGame() }.apply { setTextColor(primaryTextColor) }
        updatePreferenceLabel()
        val launchChoice = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label("On launch:", 13f, true), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(preferenceButton)
            if (KartPadNativeRuntime.isAvailable()) {
                addView(label("Graphics:", 13f, true), LinearLayout.LayoutParams(-2, -2).apply {
                    marginStart = dp(16)
                    marginEnd = dp(8)
                })
                addView(link(KartPadNativeRuntime.label(filesDir) + "  ⌄") { showGraphicsEngine() }.apply {
                    setTextColor(primaryTextColor)
                    contentDescription = "Graphics: " + KartPadNativeRuntime.label(filesDir)
                })
            }
        }
        val footer = LinearLayout(this).apply {
            orientation = if (largeText || config.screenWidthDp < 650) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(launchChoice)
            addView(label("Return here anytime from the in-game menu.", 13f, true).apply { gravity = Gravity.END },
                LinearLayout.LayoutParams(if (orientation == LinearLayout.HORIZONTAL) 0 else -1, -2,
                    if (orientation == LinearLayout.HORIZONTAL) 1f else 0f).apply { marginStart = dp(16) })
        }
        column.addView(footer, layout())
        val contentWidth = dp(minOf(1040, maxOf(0, config.screenWidthDp - 48)))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column, FrameLayout.LayoutParams(contentWidth, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        return FrameLayout(this).apply {
            setBackgroundColor(if (darkMode) Color.rgb(17, 17, 17) else Color.rgb(251, 249, 242))
            addView(ImageView(this@KartPadChooserActivity).apply {
                setImageResource(R.drawable.kartpad_checker)
                imageTintList = ColorStateList.valueOf(if (darkMode) Color.WHITE else Color.BLACK)
                alpha = if (darkMode) 1f else 0.65f
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(70), -1, Gravity.END))
            setPadding(dp(24), 0, dp(24), 0)
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
        }
    }

    private fun showPreferredGame() {
        preferredLaunch.consumed = true
        AlertDialog.Builder(this)
            .setTitle("Preferred Game on Next Launch")
            .setSingleChoiceItems(KartPadPreferredGame.labels,
                KartPadPreferredGame.values.indexOf(KartPadPreferredGame.read(filesDir))) { dialog, which ->
                runCatching { KartPadPreferredGame.write(filesDir, KartPadPreferredGame.values[which]) }
                    .onSuccess {
                        dialog.dismiss()
                        updatePreferenceLabel()
                        showStatus("Saved for next launch. Game data will be checked before starting.")
                    }
                    .onFailure {
                        dialog.dismiss()
                        showStatus("The preferred game could not be saved. Please try again.")
                    }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showGraphicsEngine() {
        val current = KartPadNativeRuntime.engines.indexOf(KartPadNativeRuntime.engine(filesDir))
        AlertDialog.Builder(this)
            .setTitle("Graphics Engine")
            .setSingleChoiceItems(KartPadNativeRuntime.labels, current) { dialog, which ->
                dialog.dismiss()
                runCatching { KartPadNativeRuntime.setEngine(filesDir, KartPadNativeRuntime.engines[which]) }
                    .onSuccess {
                        rebuildContent()
                        val engine = if (which == 0) "Classic graphics" else "WiiCompiled 0.9 graphics (beta)"
                        showStatus(if (pausedProfile() != null)
                            "$engine on next launch. Fully close KartPad from Recents and reopen it; Resume keeps the current graphics."
                            else if (which == 0) "$engine from the next game start."
                            else if (KartPadNativeRuntime.isLikelyAdreno())
                                "$engine from the next game start. This phone has a Qualcomm Adreno GPU, and the beta doesn't have KartPad's Adreno fixes yet; switch back to Classic if characters or track textures are missing."
                            else "$engine from the next game start. If anything looks wrong, switch back to Classic here.")
                    }
                    .onFailure { showStatus("The graphics setting could not be saved. Please try again.") }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSetupHelp() {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        fun section(title: String, body: String) {
            column.addView(label(title, 22f).apply { isAccessibilityHeading = true }, layout(dp(12)))
            column.addView(label(body, 16f, true), layout(dp(24)))
        }
        section("1. Import Mario Kart Wii",
            "Use your own PAL (Europe) Mario Kart Wii (RMCP01). Easiest: in Dolphin on a computer, right-click the game, " +
                "choose Properties, Filesystem, then right-click the disc and choose Extract Entire Disc. Copy that folder " +
                "(or a zip of it) to this phone and tap Import Game. A disc image also works if you have your own Wii's common key.")
        section("2. Add Retro Rewind, if you want it",
            "Import Mario Kart Wii first, then choose Retro Rewind. KartPad can download and install the official ${RetroRewindRelease.VERSION} pack. You do not need to import a second disc.")
        section("Stuck on a step?",
            "The GitHub guides cover supported files, free space, installation and common problems. When reporting a problem, include your device, the exact steps and reviewed device logs when possible.")
        column.addView(link("Setup Guide on GitHub") { openGuide("INSTALL_ANDROID.md") }, layout())
        column.addView(link("Troubleshooting on GitHub") { openGuide("SUPPORT.md") }, layout())
        column.addView(link("Report a Problem…") {
            startActivity(Intent(this, KartPadProblemReportActivity::class.java))
        }, layout())
        column.addView(label("KartPad ${BuildConfig.VERSION_NAME} · Build ${BuildConfig.VERSION_CODE}", 13f, true), layout(dp(12)))
        // Only before a game starts in this process: a loaded pack stays in use
        // until KartPad restarts, and the new one is used from the next launch.
        if (KartPadGamePack.required && !KartPadGamePack.bundled && KartPadGamePack.isInstalled(this) &&
            pausedProfile() == null) {
            column.addView(Button(this).apply {
                text = "Replace Game Pack…"
                isAllCaps = false
                setTextColor(secondaryForeground)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    AlertDialog.Builder(this@KartPadChooserActivity)
                        .setTitle("Replace Game Pack")
                        .setMessage(
                            "Choose a game pack PadMint made for this version of KartPad. " +
                                "It replaces the current one; your saves and game data stay as they are.",
                        )
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Choose file") { _, _ ->
                            pendingProfile = null
                            runCatching {
                                startActivityForResult(
                                    Intent(Intent.ACTION_OPEN_DOCUMENT)
                                        .addCategory(Intent.CATEGORY_OPENABLE)
                                        .setType("*/*"),
                                    REQUEST_GAME_PACK,
                                )
                            }.onFailure {
                                showStatus("No file picker is available on this device.")
                            }
                        }
                        .show()
                }
            }, layout(0))
        }
        column.addView(Button(this).apply {
            text = "Export Private Diagnostics…"
            isAllCaps = false
            setTextColor(secondaryForeground)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                AlertDialog.Builder(this@KartPadChooserActivity)
                    .setTitle("Export Private Diagnostics")
                    .setMessage("Save recent runtime logs and any retained app crash/hang traces to a location you choose. Traces may contain local paths, network information or other personal details. No game images, saves, profiles, or signing material are copied. Keep this file private and review it before sharing.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save Locally…") { _, _ ->
                        val sessions = runCatching { KartPadDiagnosticExport.sessions(this@KartPadChooserActivity) }.getOrDefault(emptyList())
                        if (sessions.isEmpty()) {
                            // Early startup failures still have OS exit history, even without console.log.
                            exportSession = null
                            exportDiagnosticsPending = true
                            runCatching {
                                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                    addCategory(Intent.CATEGORY_OPENABLE)
                                    type = "application/zip"
                                    putExtra(Intent.EXTRA_TITLE, "KartPad-private-diagnostics.zip")
                                }, REQUEST_DIAGNOSTICS)
                            }.onFailure {
                                exportDiagnosticsPending = false
                                showStatus("No file picker is available to save diagnostics on this device.")
                            }
                        }
                        else AlertDialog.Builder(this@KartPadChooserActivity).setTitle("Choose the game session")
                            .setItems(sessions.map { "${it.profileLabel}\nLast written: ${java.util.Date(it.modified)}" }.toTypedArray()) { _, index ->
                                exportSession = sessions[index].id
                                exportDiagnosticsPending = true
                                runCatching {
                                    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                        addCategory(Intent.CATEGORY_OPENABLE)
                                        type = "application/zip"
                                        putExtra(Intent.EXTRA_TITLE, "KartPad-private-diagnostics.zip")
                                    }, REQUEST_DIAGNOSTICS)
                                }.onFailure {
                                    exportDiagnosticsPending = false
                                    showStatus("No file picker is available to save diagnostics on this device.")
                                }
                            }.setNegativeButton("Back", null).show()
                    }.show()
            }
        }, layout(0))

        if (pausedProfile() == null && KartPadSaveStorage.hasPendingGhost(filesDir)) {
            column.addView(Button(this).apply {
                text = "Cancel Pending Ghost Import…"
                setOnClickListener {
                    AlertDialog.Builder(this@KartPadChooserActivity)
                        .setTitle("Cancel Pending Ghost Import?")
                        .setMessage("Remove the pending request so you can start the game again. Current saves and retained backups stay as they are; this does not undo an import that already completed.")
                        .setNegativeButton("Keep Import", null)
                        .setPositiveButton("Cancel Import") { _, _ ->
                            if (pausedProfile() == null) runCatching {
                                KartPadSaveStorage.cancelPendingGhost(filesDir)
                            }.onSuccess { visibility = View.GONE }
                                .onFailure { showStatus("The pending ghost import could not be cancelled.") }
                        }.show()
                }
            }, layout(0))
        }

        if (pausedProfile() == null && KartPadRatingStorage.hasPending(filesDir)) {
            column.addView(Button(this).apply {
                text = "Cancel Staged Rating Restore…"
                setOnClickListener {
                    AlertDialog.Builder(this@KartPadChooserActivity)
                        .setTitle("Cancel Staged Rating Restore?")
                        .setMessage("Remove the pending request so you can start the game again. Current ratings and retained backups will stay as they are; this does not undo a restore that already completed.")
                        .setNegativeButton("Keep Restore", null)
                        .setPositiveButton("Cancel Restore") { _, _ ->
                            if (pausedProfile() == null) runCatching {
                                KartPadRatingStorage.cancelPending(filesDir)
                            }.onSuccess { visibility = View.GONE }
                                .onFailure { showStatus("The staged rating restore could not be cancelled.") }
                        }.show()
                }
            }, layout(0))
        }

        if (pausedProfile() == null && KartPadFriendStorage.hasPending(filesDir)) {
            column.addView(Button(this).apply {
                text = "Cancel Staged Friend List Restore…"
                setOnClickListener {
                    AlertDialog.Builder(this@KartPadChooserActivity)
                        .setTitle("Cancel Staged Friend List Restore?")
                        .setMessage("Remove the pending RRFriend.pul request so you can start the game again. Your current friend list and backups stay unchanged.")
                        .setNegativeButton("Keep Restore", null)
                        .setPositiveButton("Cancel Restore") { _, _ ->
                            if (pausedProfile() == null) runCatching {
                                KartPadFriendStorage.cancelPending(filesDir)
                            }.onSuccess { visibility = View.GONE }
                                .onFailure { showStatus("The staged friend-list restore could not be cancelled.") }
                        }.show()
                }
            }, layout(0))
        }

        if (pausedProfile() == null) column.addView(Button(this).apply {
            fun refresh() {
                text = "Renderer Validation: " + if (KartPadRendererDiagnostics.enabled(context)) "On" else "Off"
            }
            refresh()
            isAllCaps = false
            setTextColor(secondaryForeground)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                val enable = !KartPadRendererDiagnostics.enabled(context)
                AlertDialog.Builder(this@KartPadChooserActivity)
                    .setTitle("Renderer Validation")
                    .setMessage("Checks the actual game renderer and enables buffer bounds protection. This may slow the game down; it is a diagnostic mode, not a graphics fix. Applies when you next open a game. After reproducing once, close KartPad, reopen this chooser and export private diagnostics. Turn it off here for normal play.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton(if (enable) "Enable" else "Turn Off") { _, _ ->
                        if (!KartPadRendererDiagnostics.setEnabled(context, enable)) {
                            showStatus("The diagnostic setting could not be saved. Please try again.")
                        }
                        refresh()
                    }.show()
            }
        }, layout(0))


        val openChooserGpuDriver: (() -> Unit)? =
            if (KartPadNativeRuntime.isLikelyAdreno() || KartPadGpuDriverSettings.selectedName(this) != null) {
                {
                    KartPadGpuDriverSettings.show(this@KartPadChooserActivity) {
                        val chosen = KartPadGpuDriverSettings.selectedName(this@KartPadChooserActivity)
                        showStatus(
                            if (chosen != null) "GPU driver saved ($chosen). It takes effect when you open a game."
                            else "GPU driver reset to phone's driver. It takes effect when you open a game.",
                        )
                    }
                }
            } else null
        if (openChooserGpuDriver != null) {
            column.addView(Button(this).apply {
                text = "GPU Driver (Fix Invisible Characters)…"
                isAllCaps = false
                setTextColor(secondaryForeground)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { openChooserGpuDriver() }
            }, layout(0))
        }

        column.addView(Button(this).apply {
            text = "Character Graphics Test…"
            isAllCaps = false
            setTextColor(secondaryForeground)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener {
                KartPadCharacterGraphicsTestDialog.show(this@KartPadChooserActivity, openChooserGpuDriver)
            }
        }, layout(0))

        val scroll = ScrollView(this).apply { addView(column) }
        AlertDialog.Builder(this).setTitle("Getting Started").setView(scroll)
            .setPositiveButton("Done", null).show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == KartPadGpuDriverSettings.REQUEST_PICK_ZIP) {
            if (resultCode == RESULT_OK) {
                KartPadGpuDriverSettings.onZipPicked(this, data?.data) {
                    val chosen = KartPadGpuDriverSettings.selectedName(this)
                    showStatus(
                        if (chosen != null) "GPU driver saved ($chosen). It takes effect when you open a game."
                        else "GPU driver reset to phone's driver. It takes effect when you open a game.",
                    )
                }
            }
            return
        }
        if (requestCode == REQUEST_GAME_PACK) {
            val source = data?.data
            if (resultCode != RESULT_OK || source == null) {
                pendingProfile = null
                return
            }
            showStatus("Adding your game pack…")
            KartPadGamePack.importInBackground(this, source) { error ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (error != null) {
                        pendingProfile = null
                        // A dialog, because the status line is reused by the game-data check.
                        AlertDialog.Builder(this)
                            .setTitle("Game pack not added")
                            .setMessage(error)
                            .setPositiveButton("OK", null)
                            .show()
                    } else {
                        showStatus("Game pack added.")
                        pendingProfile?.let { profile -> pendingProfile = null; selectMode(profile) }
                    }
                }
            }
            return
        }
        if (requestCode != REQUEST_DIAGNOSTICS || resultCode != RESULT_OK) return
        val destination = data?.data ?: return
        if (!exportDiagnosticsPending && exportSession == null) {
            showStatus("Choose the game session again before exporting.")
            return
        }
        val session = exportSession
        exportDiagnosticsPending = false
        showStatus("Exporting private diagnostics…")
        validator.execute {
            val succeeded = runCatching {
                KartPadDiagnosticExport.write(applicationContext, destination, session)
            }.isSuccess
            runOnUiThread {
                if (!isFinishing && !isDestroyed) showStatus(
                    if (succeeded) "Private diagnostics saved. Nothing was uploaded."
                    else "Diagnostics export failed. The destination may contain an incomplete archive.",
                )
            }
        }
    }

    private fun showStatus(message: String) {
        status.text = message
        status.visibility = View.VISIBLE
    }

    private fun hideStatus(accessibilityMessage: String) {
        status.text = accessibilityMessage
        status.visibility = View.GONE
        status.announceForAccessibility(accessibilityMessage)
    }

    companion object {
        const val EXTRA_SKIP_PREFERRED_GAME = "dev.kartpad.android.SKIP_PREFERRED_GAME"
        private const val STATE_PREFERRED_CONSUMED = "preferred_launch_consumed"
        private const val LOG_TAG = "KartPadLauncher"
        private const val EXTRA_DEBUG_RETRO_NOT_INSTALLED =
            "dev.kartpad.android.TEST_MODE_CHOOSER_RETRO_NOT_INSTALLED"
        private const val EXTRA_DEBUG_GAME_DATA_VALID =
            "dev.kartpad.android.TEST_MODE_CHOOSER_GAME_DATA_VALID"
        private const val REQUEST_GAME_DATA = 4_303
        private const val REQUEST_DIAGNOSTICS = 4_304
        private const val REQUEST_GAME_PACK = 4_305
    }

    /** One focusable row retains the same selection callback and controller behavior. */
    private class ModeButton(
        context: android.content.Context, private val gameTitle: String,
        compact: Boolean, private val isRetro: Boolean, private val dark: Boolean,
    ) : LinearLayout(context) {
        private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
        private val accent = if (isRetro) Color.rgb(255, 174, 20) else Color.rgb(26, 133, 255)
        private val primaryTextColor = if (dark) Color.rgb(247, 247, 247) else Color.rgb(12, 17, 26)
        private val red = if (dark) Color.rgb(255, 51, 66) else Color.rgb(204, 9, 31)
        private val icon = ImageView(context)
        private fun text(size: Float, color: Int) = TextView(context).apply {
            textSize = size
            setTextColor(color)
            includeFontPadding = false
        }
        private val badge = text(13f, if (dark) Color.rgb(170, 170, 170) else Color.rgb(94, 94, 94))
        private val action = text(16f, primaryTextColor).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        init {
            val stacked = resources.configuration.fontScale >= 1.3f || resources.configuration.screenWidthDp < 600
            orientation = if (stacked) VERTICAL else HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
            setPadding(dp(18), dp(16), dp(18), dp(16))
            val identity = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(icon, LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(18) })
                addView(LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(text(if (compact) 22f else 28f, primaryTextColor).apply {
                        text = gameTitle
                        setTypeface(typeface, Typeface.BOLD)
                    })
                    addView(badge, LayoutParams(-1, -2).apply { topMargin = dp(4) })
                }, LayoutParams(-1, -2))
            }
            addView(identity, LayoutParams(if (stacked) -1 else 0, -2, if (stacked) 0f else 1f))
            addView(action, LayoutParams(if (stacked) -1 else dp(215), -2).apply {
                if (stacked) topMargin = dp(12) else marginStart = dp(16)
            })
        }
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            alpha = if (enabled) 1f else 0.5f
        }
        fun setIcon(resource: Int) {
            icon.setImageResource(resource)
            icon.imageTintList = ColorStateList.valueOf(accent)
            icon.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fun update(status: String, actionTitle: String, metadata: String, primary: Boolean) {
            badge.text = when (status) {
                "CURRENT GAME · PAUSED" -> "Paused"
                "NEXT LAUNCH" -> "Next launch"
                "READY TO PLAY" -> "Ready to play"
                "BASE GAME REQUIRED" -> "Import Mario Kart Wii first"
                else -> "Setup needed"
            }
            action.text = "$actionTitle  →"
            action.setTextColor(Color.WHITE)
            action.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(if (isRetro) Color.rgb(20, 92, 204) else Color.rgb(228, 6, 27))
            }
            val current = status == "CURRENT GAME · PAUSED"
            val shape = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (current) { if (dark) Color.rgb(47, 24, 27) else Color.rgb(249, 232, 229) } else Color.TRANSPARENT)
            }
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(60, 255, 51, 66)), shape, null)
            contentDescription = "$actionTitle, $gameTitle. $status. $metadata"
        }
    }
}
