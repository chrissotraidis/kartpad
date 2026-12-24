package dev.kartpad.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.system.Os
import android.widget.Toast
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Custom Vulkan drivers for Snapdragon phones (Turnip, or a newer Qualcomm driver), in the
 * AdrenoTools package format other Android emulators use: a .zip with meta.json and the driver .so.
 * Many Adreno rendering faults are driver bugs that only a different driver fixes.
 *
 * Adapted from DriftDroid's GpuDriverSettings.kt (github.com/dorPXP/driftdroid, GPL-3.0). KartPad
 * adds a start-failure fallback and refreshes the hook libraries when the app is updated.
 *
 * Packages are unpacked under files/KartPad/gpu_drivers/<name>/. The choice is passed to the
 * runtime through the environment at launch (runtime/src/android/gpu_driver.cpp), which loads it
 * before graphics start for either graphics engine. If a driver fails to load, the runtime uses
 * the phone's driver; if the game closes twice while starting with one, the next start goes back
 * to the phone's driver.
 */
internal object KartPadGpuDriverSettings {
    const val REQUEST_PICK_ZIP = 0x4b50
    private const val FAILED_STARTS_BEFORE_SYSTEM = 2
    private const val RUNS_NOW_NOTICE = "runs_now_notice_shown"
    private val hookLibraries =
        listOf("libmain_hook.so", "libhook_impl.so", "libfile_redirect_hook.so", "libgsl_alloc_hook.so")
    private val environment =
        listOf("KARTPAD_GPU_DRIVER_DIR", "KARTPAD_GPU_DRIVER_LIB", "KARTPAD_GPU_HOOK_DIR", "KARTPAD_GPU_TMP_DIR",
            "KARTPAD_GPU_DRIVER_STARTS", "KARTPAD_GPU_DRIVER_STATUS")

    private val sources = KartPadGpuDriverCatalog.defaultSources
    private data class Download(val label: String, val url: String)

    /** True when this start went back to the phone's driver because the chosen one kept failing. */
    @Volatile
    var fellBackToSystem = false
        private set

    private data class Driver(val dir: File, val name: String, val library: String, val details: String)

    private fun preferences(context: Context) = context.getSharedPreferences("kartpad_gpu_driver", Context.MODE_PRIVATE)
    private fun driversDir(context: Context) = File(File(context.filesDir, "KartPad"), "gpu_drivers")
    private fun hooksDir(context: Context) = File(driversDir(context), "hooks")
    private fun startsFile(context: Context) = File(driversDir(context), "starts")
    private fun statusFile(context: Context) = File(driversDir(context), "last-status")
    private fun selectedFile(context: Context) = File(driversDir(context), "selected-driver")
    private fun runsNowNoticeFile(context: Context) = File(driversDir(context), "runs-now-notice-shown")

    private const val SELECTED_NONE_SENTINEL = "__system__"

    // Cross-process-safe read: :launcher and the game process do not share SharedPreferences caches.
    private fun readSelectedFolder(context: Context): String? {
        val file = selectedFile(context)
        if (file.isFile) {
            val value = runCatching { file.readText().trim() }.getOrNull().orEmpty()
            return value.takeIf { it.isNotEmpty() && it != SELECTED_NONE_SENTINEL }
        }
        val legacy = preferences(context).getString("driver", null)
        if (legacy != null) {
            runCatching { writeSelectedFolder(context, legacy) }
        }
        return legacy
    }

    private fun writeSelectedFolder(context: Context, folderName: String?) {
        val file = selectedFile(context)
        file.parentFile?.mkdirs()
        KartPadAtomicFile.write(file, (folderName ?: SELECTED_NONE_SENTINEL).toByteArray(Charsets.UTF_8))
        val edit = preferences(context).edit()
        if (folderName == null) edit.remove("driver") else edit.putString("driver", folderName)
        edit.commit()
    }

    private fun isRunsNowNoticeShown(context: Context): Boolean {
        if (runsNowNoticeFile(context).isFile) return true
        val legacy = preferences(context).getBoolean(RUNS_NOW_NOTICE, false)
        if (legacy) {
            runCatching { markRunsNowNoticeShown(context) }
        }
        return legacy
    }

    private fun markRunsNowNoticeShown(context: Context) {
        val file = runsNowNoticeFile(context)
        file.parentFile?.mkdirs()
        runCatching { KartPadAtomicFile.write(file, "1".toByteArray(Charsets.UTF_8)) }
        preferences(context).edit().putBoolean(RUNS_NOW_NOTICE, true).commit()
    }

    private fun installed(context: Context): List<Driver> =
        driversDir(context)
            .listFiles { file -> file.isDirectory && File(file, "meta.json").isFile }
            .orEmpty()
            .mapNotNull(::readDriver)
            .sortedBy { it.name.lowercase() }

    private fun readDriver(dir: File): Driver? =
        runCatching {
            val metaFile = File(dir, "meta.json")
            val metaBytes = metaFile.inputStream().use { it.readBytesBounded(MAX_META_BYTES) }
            if (metaBytes.size > MAX_META_BYTES) return null
            val meta = JSONObject(metaBytes.toString(Charsets.UTF_8))
            val library = meta.getString("libraryName")
            if (library.isBlank() || library == "." || library == ".." ||
                '/' in library || '\\' in library || '\u0000' in library
            ) return null
            val libFile = File(dir, library)
            if (!libFile.isFile || libFile.canonicalFile.parentFile != dir.canonicalFile) return null
            val details = listOf(meta.optString("driverVersion"), meta.optString("description"))
                .filter { it.isNotBlank() }
                .joinToString(" - ")
            Driver(dir, meta.optString("name").ifBlank { dir.name }, library, details)
        }.getOrNull()

    private fun selected(context: Context): Driver? =
        readSelectedFolder(context)
            ?.let { folder -> installed(context).firstOrNull { it.dir.name == folder } }

    /** For problem reports: the chosen driver's name, or null for the phone's own driver. */
    fun selectedName(context: Context): String? = selected(context)?.let { "${it.name} (${it.library})" }

    /**
     * Why the chosen driver didn't load on the latest start, or null when it loaded (or none was
     * chosen). The runtime writes the status (runtime/src/android/gpu_driver.cpp); without this the
     * menu kept naming a driver that had silently fallen back to the phone's.
     */
    fun loadProblem(context: Context): String? {
        if (selected(context) == null) return null
        val lines = runCatching { statusFile(context).readLines() }.getOrNull() ?: return null
        if (lines.firstOrNull() == "loaded") return null
        val reason = lines.getOrNull(1).orEmpty()
        val detail = lines.getOrNull(2).orEmpty()
        return listOf(reason, detail).filter { it.isNotBlank() }.joinToString(": ").ifBlank { "unknown" }
    }

    /** The GPU Driver row in Speed & Graphics. */
    fun menuDetail(context: Context): String {
        // Missing characters on Qualcomm's 512.762+ drivers have only been fixed by a custom driver (#104).
        val name = selected(context)?.name
            ?: return "Phone's driver. Invisible characters or faces only? Install Turnip here."
        return if (loadProblem(context) != null) "Phone's driver ($name didn't load)" else name
    }

    /** For problem reports: what actually ran, not just what was chosen. */
    fun reportState(context: Context): String {
        val name = selectedName(context) ?: return "system"
        return loadProblem(context)?.let { "$name not loaded, used system: $it" } ?: name
    }

    /**
     * The runtime needs the hook libraries as real files; they ship inside the APK, which Android
     * leaves packed. Copy them out, again whenever the app is updated.
     */
    private fun refreshHookLibraries(context: Context) {
        val hooks = hooksDir(context)
        val stamp = File(hooks, "app-version")
        val version = "${BuildConfig.VERSION_CODE}:${File(context.applicationInfo.sourceDir).lastModified()}"
        if (stamp.isFile && stamp.readText() == version && hookLibraries.all { File(hooks, it).isFile }) return
        hooks.mkdirs()
        ZipFile(context.applicationInfo.sourceDir).use { apk ->
            for (name in hookLibraries) {
                val entry = apk.getEntry("lib/arm64-v8a/$name") ?: error("$name is missing from the app")
                val part = File(hooks, "$name.part")
                apk.getInputStream(entry).use { input -> part.outputStream().use { input.copyTo(it) } }
                if (!part.renameTo(File(hooks, name))) error("Could not store $name")
            }
        }
        stamp.writeText(version)
    }

    /** Before the native runtime starts: pass the chosen driver, or nothing for the phone's own. */
    fun configureLaunch(context: Context) {
        environment.forEach { Os.unsetenv(it) }
        val driver = selected(context) ?: return
        val starts = startsFile(context)
        val failed = runCatching { starts.readText().trim().toInt() }.getOrDefault(0)
        if (failed >= FAILED_STARTS_BEFORE_SYSTEM) {
            runCatching { writeSelectedFolder(context, null) }
            starts.delete()
            fellBackToSystem = true
            return
        }
        runCatching {
            refreshHookLibraries(context)
            val tmp = File(context.codeCacheDir, "gpu_driver").apply { mkdirs() }
            Os.setenv("KARTPAD_GPU_DRIVER_DIR", driver.dir.absolutePath + "/", true)
            Os.setenv("KARTPAD_GPU_DRIVER_LIB", driver.library, true)
            Os.setenv("KARTPAD_GPU_HOOK_DIR", hooksDir(context).absolutePath + "/", true)
            Os.setenv("KARTPAD_GPU_TMP_DIR", tmp.absolutePath + "/", true)
            // The runtime marks this file failed if graphics can't start with the driver.
            Os.setenv("KARTPAD_GPU_DRIVER_STARTS", starts.absolutePath, true)
            // Written by the runtime when it loads the driver or falls back to the phone's.
            statusFile(context).delete()
            Os.setenv("KARTPAD_GPU_DRIVER_STATUS", statusFile(context).absolutePath, true)
            // Counted now, cleared by markStarted once the game has run for a minute.
            starts.writeText((failed + 1).toString())
        }.onFailure { environment.forEach { name -> Os.unsetenv(name) } }
    }

    /** The game ran for a while: this start with the chosen driver did not fail. */
    fun markStarted(context: Context) {
        startsFile(context).delete()
    }

    /**
     * Until 0.8.9 a chosen driver never loaded (the phone's always ran), so after updating it ran
     * for the first time with no warning, and on some phones that meant a broken picture or a
     * renderer error right away. Tell the player once, with a one-tap way back. Returns true when
     * the notice is shown, so the launcher doesn't start a game underneath it.
     */
    fun showRunsNowNotice(activity: Activity): Boolean {
        if (isRunsNowNoticeShown(activity)) return false
        val driver = selected(activity)
        markRunsNowNoticeShown(activity)
        if (driver == null) return false
        AlertDialog.Builder(activity)
            .setTitle("Your GPU driver now runs")
            .setMessage("You chose ${driver.name} as your GPU driver. Before KartPad 0.8.9, a bug meant chosen " +
                "drivers never loaded and the game always used the phone's driver. Now ${driver.name} really runs.\n\n" +
                "If characters, tracks or the whole picture look wrong, or the game stops with a renderer error, " +
                "use the phone's driver. You can change this anytime in ⋯ → Speed & Graphics → GPU Driver.")
            .setPositiveButton("Use Phone's Driver") { _, _ ->
                runDriverActionAsync(
                    activity = activity,
                    title = "GPU Driver",
                    message = "Switching to Phone's Driver…",
                    work = { select(activity, null) },
                ) { ok ->
                    if (!ok) {
                        Toast.makeText(activity, "The driver choice could not be saved.", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Keep ${driver.name}", null)
            // A choice is required: dismissing it shouldn't silently keep a driver never seen working.
            .setCancelable(false)
            .show()
        return true
    }

    private fun select(context: Context, driver: Driver?): Boolean =
        runCatching {
            if (driver != null) refreshHookLibraries(context)
            startsFile(context).delete()
            statusFile(context).delete()
            writeSelectedFolder(context, driver?.dir?.name)
            // Chosen now, so the player knows it runs.
            markRunsNowNoticeShown(context)
            // Dawn's saved Vulkan pipeline data belongs to the previous driver. Drivers should
            // reject another driver's data, but old Adreno drivers are the ones this is for.
            // Defer deletion when running inside the live game process so we never unlink SQLite
            // WAL/SHM files underneath open Dawn connections.
            if (context is KartPadActivity) {
                KartPadVulkanOptions.scheduleVulkanDriverCacheClear(context.cacheDir)
            } else {
                KartPadVulkanOptions.clearVulkanDriverCache(context.cacheDir)
            }
        }.isSuccess

    private fun runDriverActionAsync(
        activity: Activity,
        title: String,
        message: String,
        work: () -> Boolean,
        onComplete: (Boolean) -> Unit,
    ) {
        val progress = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .show()
        Thread {
            val ok = runCatching { work() }.getOrDefault(false)
            activity.runOnUiThread {
                runCatching { progress.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                onComplete(ok)
            }
        }.apply {
            isDaemon = true
            name = "KartPadGpuDriverAction"
            start()
        }
    }

    /** Deletes an installed custom driver directory. Reverts to Phone's Driver if it was selected. */
    fun removeDriver(context: Context, folderName: String): Boolean = runCatching {
        require(KartPadGpuDriverCatalog.isSafeFolderName(folderName))
        val root = driversDir(context).canonicalFile
        val target = File(root, folderName)
        if (!target.exists()) return@runCatching false
        require(target.canonicalFile.parentFile == root)
        val wasSelected = readSelectedFolder(context) == folderName
        if (wasSelected) {
            check(select(context, null))
        }
        check(target.deleteRecursively())
        true
    }.getOrDefault(false)

    fun show(activity: Activity, onChanged: () -> Unit) {
        val drivers = installed(activity)
        val current = selected(activity)
        val problem = loadProblem(activity)
        val gpu = runCatching { KartPadPhoneAdviceDialog.gpu() }.getOrNull()
        val header = KartPadGpuDriverCatalog.headerSummary(gpu, current?.name, problem)
        var choice = drivers.indexOfFirst { it.dir == current?.dir } + 1
        val labels = (listOf("Phone's Driver (Default)") +
            drivers.map { driver ->
                listOfNotNull(
                    driver.name,
                    driver.details.ifBlank { null },
                    if (driver.dir == current?.dir && problem != null) "Didn't load last start ($problem)" else null,
                ).joinToString("\n")
            }).toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("GPU Driver (Snapdragon)")
            .setCustomTitle(android.widget.TextView(activity).apply {
                text = "GPU Driver (Snapdragon)\n$header"
                textSize = 15f
                setPadding(48, 36, 48, 12)
            })
            .setSingleChoiceItems(labels, choice) { _, which -> choice = which }
            .setNeutralButton(if (drivers.isEmpty()) "Add Driver…" else "Add / Manage…") { _, _ ->
                showAddOrManageDriver(activity, drivers.isNotEmpty(), onChanged)
            }
            .setNegativeButton("Back", null)
            .setPositiveButton("Save") { _, _ ->
                val driver = drivers.getOrNull(choice - 1)
                if (driver?.dir == current?.dir) return@setPositiveButton
                runDriverActionAsync(
                    activity = activity,
                    title = "GPU Driver",
                    message = if (driver != null) "Applying ${driver.name}…" else "Switching to Phone's Driver…",
                    work = { select(activity, driver) },
                ) { ok ->
                    if (!ok) {
                        Toast.makeText(activity, "The driver choice could not be saved.", Toast.LENGTH_LONG).show()
                        return@runDriverActionAsync
                    }
                    onChanged()
                }
            }
            .show()
    }

    private fun showAddOrManageDriver(activity: Activity, hasInstalled: Boolean, onChanged: () -> Unit) {
        val items = buildList {
            add("Download a Driver…")
            add("Install from a .zip File…")
            if (hasInstalled) add("Remove an Installed Driver…")
            add("Clear Vulkan Driver Cache")
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("GPU Driver Tools")
            .setItems(items) { _, which ->
                when (items[which]) {
                    "Download a Driver…" -> showSources(activity, onChanged)
                    "Install from a .zip File…" -> pickZip(activity)
                    "Remove an Installed Driver…" -> showRemoveDriver(activity, onChanged)
                    "Clear Vulkan Driver Cache" -> {
                        if (activity is KartPadActivity) {
                            KartPadVulkanOptions.scheduleVulkanDriverCacheClear(activity.cacheDir)
                            Toast.makeText(
                                activity,
                                "Vulkan driver cache will clear on next restart so pipelines rebuild cleanly.",
                                Toast.LENGTH_LONG,
                            ).show()
                            show(activity, onChanged)
                        } else {
                            val progress = AlertDialog.Builder(activity)
                                .setTitle("Vulkan Driver Cache")
                                .setMessage("Clearing cached shader pipelines…")
                                .setCancelable(false)
                                .show()
                            Thread {
                                val cleared = runCatching {
                                    KartPadVulkanOptions.clearVulkanDriverCache(activity.cacheDir)
                                }.getOrDefault(0)
                                activity.runOnUiThread {
                                    runCatching { progress.dismiss() }
                                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                                    val message = if (cleared > 0) {
                                        "Cleared Vulkan driver cache ($cleared files). KartPad will rebuild pipelines cleanly on next start."
                                    } else {
                                        "Vulkan driver cache is already empty."
                                    }
                                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                                    show(activity, onChanged)
                                }
                            }.apply {
                                isDaemon = true
                                name = "KartPadClearVulkanCache"
                                start()
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Back") { _, _ -> show(activity, onChanged) }
            .show()
    }

    private fun showRemoveDriver(activity: Activity, onChanged: () -> Unit) {
        val drivers = installed(activity)
        if (drivers.isEmpty()) {
            show(activity, onChanged)
            return
        }
        val current = selected(activity)
        val labels = drivers.map { driver ->
            val suffix = if (driver.dir == current?.dir) " (Active)" else ""
            listOfNotNull("${driver.name}$suffix", driver.details.ifBlank { null }).joinToString("\n")
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Remove Installed Driver")
            .setItems(labels) { _, which ->
                val driver = drivers[which]
                val wasActive = driver.dir == current?.dir
                AlertDialog.Builder(activity)
                    .setTitle("Remove ${driver.name}?")
                    .setMessage(if (wasActive) {
                        "This driver is currently selected. Removing it switches back to Phone's Driver and clears the Vulkan driver cache."
                    } else {
                        "Remove ${driver.name} from KartPad's installed drivers?"
                    })
                    .setPositiveButton("Remove") { _, _ ->
                        runDriverActionAsync(
                            activity = activity,
                            title = "Removing Driver",
                            message = "Removing ${driver.name}…",
                            work = { removeDriver(activity, driver.dir.name) },
                        ) { ok ->
                            if (ok) {
                                Toast.makeText(activity, "Removed ${driver.name}.", Toast.LENGTH_SHORT).show()
                                if (wasActive) onChanged() else show(activity, onChanged)
                            } else {
                                Toast.makeText(activity, "Could not remove ${driver.name}.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    .setNegativeButton("Cancel") { _, _ -> showRemoveDriver(activity, onChanged) }
                    .show()
            }
            .setNegativeButton("Back") { _, _ -> show(activity, onChanged) }
            .show()
    }

    private fun showSources(activity: Activity, onChanged: () -> Unit) {
        val gpu = runCatching { KartPadPhoneAdviceDialog.gpu() }.getOrNull()
        val curated = KartPadGpuDriverCatalog.curateSources(gpu, sources)
        val labels = curated.map { it.label }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Download a Driver")
            .setItems(labels) { _, which -> listDownloads(activity, curated[which].source, gpu, onChanged) }
            .setNegativeButton("Back") { _, _ -> showAddOrManageDriver(activity, installed(activity).isNotEmpty(), onChanged) }
            .show()
    }

    private fun listDownloads(
        activity: Activity,
        source: KartPadGpuDriverCatalog.SourceSpec,
        gpu: KartPadPhoneAdvice.Gpu?,
        onChanged: () -> Unit,
    ) {
        val waiting = AlertDialog.Builder(activity).setTitle(source.title)
            .setMessage("Looking for drivers…").setCancelable(false).show()
        Thread {
            val result = runCatching { fetchDownloads(source, gpu) }
            activity.runOnUiThread {
                runCatching { waiting.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val downloads = result.getOrNull()
                if (downloads.isNullOrEmpty()) {
                    AlertDialog.Builder(activity).setTitle("No Drivers Found")
                        .setMessage("KartPad couldn't list drivers from ${source.repository}. Check the connection, " +
                            "or download a driver .zip in a browser and use Install from a .zip File.")
                        .setPositiveButton("OK") { _, _ -> showSources(activity, onChanged) }.show()
                    return@runOnUiThread
                }
                AlertDialog.Builder(activity)
                    .setTitle(source.title)
                    .setItems(downloads.map { it.label }.toTypedArray()) { _, which ->
                        download(activity, downloads[which], onChanged)
                    }
                    .setNegativeButton("Back") { _, _ -> showSources(activity, onChanged) }
                    .show()
            }
        }.start()
    }

    /** The newest releases' .zip assets, curated for the detected Adreno generation. */
    private fun fetchDownloads(
        source: KartPadGpuDriverCatalog.SourceSpec,
        gpu: KartPadPhoneAdvice.Gpu?,
    ): List<Download> {
        val bodyBytes = httpGet("https://api.github.com/repos/${source.repository}/releases?per_page=8") { input ->
            val bytes = input.readBytesBounded(MAX_JSON_BYTES)
            if (bytes.size > MAX_JSON_BYTES) error("The driver list response is larger than expected.")
            bytes
        }
        val releases = JSONArray(bodyBytes.toString(Charsets.UTF_8))
        val assets = mutableListOf<KartPadGpuDriverCatalog.ReleaseAsset>()
        for (i in 0 until releases.length()) {
            val release = releases.getJSONObject(i)
            if (release.optBoolean("draft")) continue
            val title = release.optString("name").ifBlank { release.optString("tag_name") }
            val date = release.optString("published_at").take(10)
            val list = release.optJSONArray("assets") ?: continue
            for (j in 0 until list.length()) {
                val asset = list.getJSONObject(j)
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (!name.endsWith(".zip", ignoreCase = true) ||
                    !KartPadGpuDriverCatalog.isAllowedDownloadUrl(url)
                ) continue
                if (asset.optLong("size") > MAX_PACKAGE_BYTES) continue
                assets += KartPadGpuDriverCatalog.ReleaseAsset(name, title, date, url)
            }
        }
        return KartPadGpuDriverCatalog.curateAssets(gpu, source.id, assets.take(24))
            .map { Download(it.label, it.asset.url) }
    }

    private fun download(activity: Activity, item: Download, onChanged: () -> Unit) {
        val waiting = AlertDialog.Builder(activity).setTitle("Downloading Driver")
            .setMessage(item.label.substringBefore('\n')).setCancelable(false).show()
        Thread {
            val result = runCatching { httpGet(item.url) { install(activity, it) } }
            activity.runOnUiThread {
                runCatching { waiting.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val installedDriver = result.getOrNull()
                if (installedDriver == null) {
                    val error = result.exceptionOrNull()?.let { it.message ?: it.toString() } ?: "Unknown error."
                    AlertDialog.Builder(activity).setTitle("Driver Not Installed").setMessage(error)
                        .setPositiveButton("OK", null).show()
                } else {
                    promptActivateInstalledDriver(activity, installedDriver, onChanged)
                }
            }
        }.start()
    }

    private fun promptActivateInstalledDriver(activity: Activity, driver: Driver, onChanged: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("Driver Installed")
            .setMessage("${driver.name} is ready. Switch to it now?\n\n" +
                "KartPad clears Dawn's previous Vulkan cache automatically and reverts to the phone's driver if a new driver fails to start.")
            .setPositiveButton("Use ${driver.name}") { _, _ ->
                runDriverActionAsync(
                    activity = activity,
                    title = "GPU Driver",
                    message = "Applying ${driver.name}…",
                    work = { select(activity, driver) },
                ) { ok ->
                    if (!ok) {
                        Toast.makeText(activity, "The driver choice could not be saved.", Toast.LENGTH_LONG).show()
                    } else {
                        onChanged()
                    }
                }
            }
            .setNegativeButton("Choose Later") { _, _ -> show(activity, onChanged) }
            .show()
    }

    private fun <T> httpGet(url: String, read: (InputStream) -> T): T {
        var currentUri = URI(url)
        var redirects = 0
        while (true) {
            check(KartPadGpuDriverCatalog.isAllowedDownloadUri(currentUri)) {
                "Unexpected driver download address."
            }
            val connection = currentUri.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
                connection.setRequestProperty("User-Agent", "KartPad/${BuildConfig.VERSION_NAME}")
                val code = connection.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_SEE_OTHER ||
                    code == 307 || code == 308
                ) {
                    val location = connection.getHeaderField("Location")
                        ?: error("The download redirect had no destination.")
                    redirects += 1
                    check(redirects <= MAX_REDIRECTS) {
                        "Too many redirects while downloading the driver."
                    }
                    currentUri = currentUri.resolve(location)
                    continue
                }
                if (code !in 200..299) {
                    error("The download failed (HTTP $code).")
                }
                return connection.inputStream.use(read)
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun pickZip(activity: Activity) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            // Packages are often named *.adpkg.zip and reported with assorted MIME types.
            .setType("*/*")
        activity.startActivityForResult(intent, REQUEST_PICK_ZIP)
    }

    /** From the activity's onActivityResult for [REQUEST_PICK_ZIP]. */
    fun onZipPicked(activity: Activity, uri: Uri?, onChanged: () -> Unit) {
        if (uri == null) return
        Thread {
            val result = runCatching {
                val input = activity.contentResolver.openInputStream(uri) ?: error("Could not open that file.")
                input.use { install(activity, it) }
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val installedDriver = result.getOrNull()
                if (installedDriver == null) {
                    val error = result.exceptionOrNull()?.let { it.message ?: it.toString() } ?: "Unknown error."
                    AlertDialog.Builder(activity)
                        .setTitle("Driver Not Installed")
                        .setMessage(error)
                        .setPositiveButton("OK", null)
                        .show()
                } else {
                    promptActivateInstalledDriver(activity, installedDriver, onChanged)
                }
            }
        }.start()
    }

    private const val MAX_PACKAGE_BYTES = 512L * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 64
    private const val MAX_META_BYTES = 64 * 1024
    private const val MAX_JSON_BYTES = 4 * 1024 * 1024
    private const val MAX_REDIRECTS = 5

    private fun install(context: Context, input: InputStream): Driver {
        val driversRoot = driversDir(context).apply { mkdirs() }.canonicalFile
        val staging = File(driversRoot, ".staging")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            ZipInputStream(input).use { zip ->
                val buffer = ByteArray(1 shl 16)
                var total = 0L
                var entries = 0
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries += 1
                    if (entries > MAX_ZIP_ENTRIES) {
                        error("That archive has too many files to be a driver package.")
                    }
                    // Packages are flat; keeping only the file name also rules out path tricks.
                    val name = File(entry.name).name
                    if (entry.isDirectory || name.isEmpty() || name.startsWith(".") ||
                        '/' in name || '\\' in name || '\u0000' in name
                    ) {
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_PACKAGE_BYTES) error("That file is too large to be a driver package.")
                        }
                        continue
                    }
                    val outFile = File(staging, name)
                    require(outFile.canonicalFile.parentFile == staging.canonicalFile) {
                        "The driver package contains an unsafe file name."
                    }
                    outFile.outputStream().use { output ->
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_PACKAGE_BYTES) error("That file is too large to be a driver package.")
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
            val metaFile = File(staging, "meta.json")
            if (!metaFile.isFile) error("That is not a driver package (there is no meta.json inside the zip).")
            val metaBytes = metaFile.inputStream().use { it.readBytesBounded(MAX_META_BYTES) }
            if (metaBytes.size > MAX_META_BYTES) error("The package's meta.json is too large.")
            val meta = runCatching { JSONObject(metaBytes.toString(Charsets.UTF_8)) }
                .getOrElse { error("The package's meta.json could not be read.") }
            val library = meta.optString("libraryName")
            if (library.isBlank() || library == "." || library == ".." ||
                '/' in library || '\\' in library || '\u0000' in library ||
                !File(staging, library).let { it.isFile && it.canonicalFile.parentFile == staging.canonicalFile }
            ) {
                error("The driver package is incomplete: its driver file is missing.")
            }
            if (meta.optInt("minApi", 0) > Build.VERSION.SDK_INT) {
                error("This driver needs a newer Android version than this phone has.")
            }
            val name = meta.optString("name").ifBlank { "driver" }
            val folder = KartPadGpuDriverCatalog.sanitizeFolderName(name)
            require(KartPadGpuDriverCatalog.isSafeFolderName(folder)) {
                "That package name is invalid."
            }
            val target = File(driversRoot, folder)
            require(target.canonicalFile.parentFile == driversRoot) {
                "That driver destination path is unsafe."
            }
            target.deleteRecursively()
            if (!staging.renameTo(target)) error("Could not store the driver.")
            return readDriver(target) ?: error("The driver package could not be verified after install.")
        } finally {
            staging.deleteRecursively()
        }
    }
}
