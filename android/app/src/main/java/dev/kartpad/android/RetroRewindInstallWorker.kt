package dev.kartpad.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.system.Os
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Durable, unique foreground worker for the production Retro Rewind install. */
internal class RetroRewindInstallWorker(
    appContext: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(appContext, parameters) {
    @Volatile
    private var foregroundAvailable = true

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("Preparing installation…")

    private suspend fun setForegroundSafely(info: ForegroundInfo) {
        if (!foregroundAvailable) return
        try {
            setForeground(info)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IllegalStateException) {
            // Android 12+ throws ForegroundServiceStartNotAllowedException (subclass of
            // IllegalStateException) when WorkManager retries while the app is backgrounded.
            // Continue the install cleanly without foreground promotion instead of crashing.
            foregroundAvailable = false
            Log.w("RetroRewindInstall", "Foreground service promotion unavailable: ${error.message}")
        } catch (error: SecurityException) {
            foregroundAvailable = false
            Log.w("RetroRewindInstall", "Foreground service promotion denied: ${error.message}")
        }
    }

    private fun setForegroundAsyncSafely(info: ForegroundInfo) {
        if (!foregroundAvailable) return
        runCatching { setForegroundAsync(info) }.onFailure { foregroundAvailable = false }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val token = inputData.getString(RetroRewindInstallWork.KEY_TOKEN)
            ?: return@withContext failure("missing-token")
        // Extraction loads the runtime JNI library in this process, which the game may reuse.
        // Export the same directories KartPadActivity does first, so the runtime never caches
        // paths without them and resolves the configured graphics engine.
        Os.setenv("KARTPAD_ANDROID_FILES_DIR", applicationContext.filesDir.absolutePath, true)
        Os.setenv("KARTPAD_ANDROID_CACHE_DIR", applicationContext.cacheDir.absolutePath, true)
        setForegroundSafely(foregroundInfo("Preparing installation…"))
        if (inputData.getBoolean(RetroRewindInstallWork.KEY_DEBUG_FIXTURE, false)) {
            if (!BuildConfig.DEBUG || BuildConfig.GAME_RUNTIME) {
                return@withContext failure("fixture-disabled")
            }
            return@withContext runDebugFixture()
        }
        val cache = applicationContext.cacheDir.toPath()
        try {
            RetroRewindInstallStorage.recover(applicationContext.filesDir)
            // A document copy interrupted by process death cannot be resumed. Reclaim
            // its space before preflight, keeping resumable network downloads separate.
            Files.deleteIfExists(RetroRewindArchiveDownload.importPath(cache))
        } catch (_: Exception) {
            return@withContext failure("recovery")
        }

        val archiveUri = inputData.getString(RetroRewindInstallWork.KEY_ARCHIVE_URI)
        if (archiveUri == null) {
            setForegroundSafely(foregroundInfo("Checking Retro Rewind version…"))
            setPhase("version", 0, 0)
            val version = RetroRewindVersionCheck.checkRelease { isStopped }
            if (!version.isReady) {
                return@withContext failure(
                    if (version.error == RetroRewindVersionCheck.Error.CANCELLED) {
                        "cancelled"
                    } else {
                        "version-${version.error.name.lowercase()}"
                    },
                )
            }
            if (version.updateRequired) {
                return@withContext failure("version-update-required", version.latestVersion)
            }
        } else if (RetroRewindRelease.UPDATE_BYTES != 0L) {
            return@withContext failure("import-update-required")
        }

        setPhase("space", 0, 0)
        val space = RetroRewindSpaceProbe.check(
            applicationContext.filesDir,
            applicationContext.cacheDir,
            importing = archiveUri != null,
        )
        if (!space.isReady) {
            return@withContext failure("space-${space.error.name.lowercase()}")
        }

        val phase = if (archiveUri == null) "download" else "import"
        val label = if (archiveUri == null) "Downloading Retro Rewind…" else "Checking selected ZIP…"
        setForegroundSafely(foregroundInfo(label))
        setPhase(phase, 0, RetroRewindRelease.ARCHIVE_BYTES + RetroRewindRelease.UPDATE_BYTES)
        var lastDownloadPercent = -1L
        val progress = RetroRewindArchiveDownload.Progress { completed, total ->
            val percent = if (total == 0L) 0L else completed * 100L / total
            if (percent != lastDownloadPercent) {
                lastDownloadPercent = percent
                setProgressAsync(progressData(phase, completed, total))
                setForegroundAsyncSafely(foregroundInfo(label, completed, total))
            }
        }
        val download = if (archiveUri == null) {
            RetroRewindArchiveDownload.downloadRelease(cache, { isStopped }, progress)
        } else {
            val uri = android.net.Uri.parse(archiveUri)
            if (uri.scheme != "content") return@withContext failure("import-unreadable")
            val imported = try {
                applicationContext.contentResolver.openInputStream(uri)?.use { input ->
                    RetroRewindArchiveDownload.importArchive(
                        input, cache, RetroRewindRelease.ARCHIVE_BYTES,
                        RetroRewindRelease.ARCHIVE_SHA256, { isStopped }, progress,
                    )
                } ?: return@withContext failure("import-unreadable")
            } catch (_: java.io.IOException) {
                return@withContext failure("import-unreadable")
            } catch (_: SecurityException) {
                return@withContext failure("import-unreadable")
            }
            // A bad or unreadable local document needs a new choice, never a network retry.
            if (!imported.isReady) return@withContext failure("import-${imported.error.name.lowercase()}")
            imported
        }
        when (RetroRewindInstallWorkPolicy.afterDownload(download.error)) {
            RetroRewindInstallWorkPolicy.Action.RETRY -> return@withContext Result.retry()
            RetroRewindInstallWorkPolicy.Action.FAILURE ->
                return@withContext failure("download-${download.error.name.lowercase()}")
            RetroRewindInstallWorkPolicy.Action.CANCELLED ->
                return@withContext failure("cancelled")
            RetroRewindInstallWorkPolicy.Action.CONTINUE -> Unit
        }

        setForegroundSafely(foregroundInfo("Installing Retro Rewind…"))
        setPhase("extract", 0, 0)
        var lastExtractPercent = -1L
        val install = RetroRewindInstallPipeline.install(
            applicationContext.filesDir,
            RetroRewindArchiveDownload.archivePath(cache),
            token,
            { isStopped },
            { completed, total ->
                val percent = if (total == 0L) 0L else completed * 100L / total
                if (percent != lastExtractPercent) {
                    lastExtractPercent = percent
                    setProgressAsync(progressData("extract", completed, total))
                    setForegroundAsyncSafely(
                        foregroundInfo("Installing Retro Rewind…", completed, total),
                    )
                }
            },
        )
        when (RetroRewindInstallWorkPolicy.afterInstall(install)) {
            RetroRewindInstallWorkPolicy.Action.CONTINUE -> Unit
            RetroRewindInstallWorkPolicy.Action.CANCELLED ->
                return@withContext failure("cancelled")
            else -> return@withContext failure("install-${install.error.name.lowercase()}")
        }

        try {
            KartPadRuntimePathConfig.ensureRetroRewindRoot(applicationContext.filesDir)
        } catch (_: Exception) {
            return@withContext failure("runtime-path")
        }

        try {
            Files.deleteIfExists(RetroRewindArchiveDownload.archivePath(cache))
            Files.deleteIfExists(RetroRewindArchiveDownload.updatePath(cache))
        } catch (_: Exception) {
            // A verified cache file is safe to reuse or remove on a later launch.
        }
        setPhase("installed", 1, 1)
        Result.success(progressData("installed", 1, 1))
    }

    private suspend fun setPhase(phase: String, completed: Long, total: Long) {
        setProgress(progressData(phase, completed, total))
    }

    private suspend fun runDebugFixture(): Result {
        if (inputData.getBoolean(
                RetroRewindInstallWork.KEY_DEBUG_RESUME_PROCESS_DEATH,
                false,
            )
        ) {
            return runDebugResumeProcessDeathFixture()
        }
        val steps = inputData.getInt(RetroRewindInstallWork.KEY_DEBUG_FIXTURE_STEPS, 3)
        val delayMillis = inputData.getLong(
            RetroRewindInstallWork.KEY_DEBUG_FIXTURE_DELAY_MILLIS,
            250,
        )
        if (steps !in 1..120 || delayMillis !in 1..5_000) {
            return failure("invalid-fixture-input")
        }
        Log.i(
            LOG_TAG,
            "A3 durable worker fixture started id=$id attempt=$runAttemptCount steps=$steps",
        )
        for (step in 1L..steps.toLong()) {
            if (isStopped) return failure("cancelled")
            setPhase("fixture", step, steps.toLong())
            delay(delayMillis)
        }
        Log.i(LOG_TAG, "A3 durable worker fixture completed id=$id attempt=$runAttemptCount")
        return Result.success(progressData("installed", 1, 1))
    }

    private suspend fun runDebugResumeProcessDeathFixture(): Result {
        val content = DEBUG_RESUME_CONTENT.toByteArray(Charsets.UTF_8)
        val partial = applicationContext.cacheDir.toPath().resolve(
            RetroRewindInstallWork.DEBUG_RESUME_PARTIAL,
        )
        val prefix = try {
            RetroRewindArchiveDownload.preparePartial(
                partial,
                content.size.toLong(),
                DEBUG_RESUME_SHA256,
            )
        } catch (_: Exception) {
            return failure("fixture-storage")
        }
        Log.i(
            LOG_TAG,
            "A3 durable resume fixture started id=$id attempt=$runAttemptCount prefix=$prefix",
        )
        var checkpointLogged = false
        val result = RetroRewindArchiveDownload.transferResuming(
            SlowFixtureInputStream(content, prefix.toInt()),
            partial,
            content.size.toLong(),
            DEBUG_RESUME_SHA256,
            prefix,
            { isStopped },
            { completed, total ->
                setProgressAsync(progressData("fixture-resume", completed, total))
                if (!checkpointLogged && completed >= DEBUG_RESUME_CHECKPOINT) {
                    checkpointLogged = true
                    Log.i(
                        LOG_TAG,
                        "A3 durable resume fixture checkpoint id=$id bytes=$completed",
                    )
                }
            },
        )
        if (result != RetroRewindArchiveDownload.Error.NONE) {
            return failure("fixture-${result.name.lowercase()}")
        }
        Files.deleteIfExists(partial)
        Log.i(
            LOG_TAG,
            "A3 durable resume fixture completed id=$id attempt=$runAttemptCount",
        )
        return Result.success(progressData("installed", 1, 1))
    }

    private fun failure(error: String, latestVersion: String? = null): Result {
        val values = mutableMapOf<String, Any>(
            RetroRewindInstallWork.KEY_PHASE to "failed",
            RetroRewindInstallWork.KEY_ERROR to error,
        )
        if (latestVersion != null) {
            values[RetroRewindInstallWork.KEY_LATEST_VERSION] = latestVersion
        }
        return Result.failure(androidx.work.Data.Builder().putAll(values).build())
    }

    private fun foregroundInfo(
        message: String,
        completed: Long = 0,
        total: Long = 0,
    ): ForegroundInfo {
        val notifications = applicationContext.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(
                NOTIFICATION_CHANNEL,
                "Game data installation",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        val notificationBuilder = Notification.Builder(applicationContext, NOTIFICATION_CHANNEL)
            .setSmallIcon(R.drawable.ic_kartpad)
            .setContentTitle("KartPad")
            .setContentText(message)
            .setContentIntent(
                PendingIntent.getActivity(
                    applicationContext,
                    NOTIFICATION_ID,
                    Intent(applicationContext, RetroRewindInstallActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT >= 31) {
            notificationBuilder.setForegroundServiceBehavior(
                Notification.FOREGROUND_SERVICE_IMMEDIATE,
            )
        }
        if (total > 0 && completed in 0..total) {
            notificationBuilder.setProgress(
                PROGRESS_MAX,
                (completed * PROGRESS_MAX / total).toInt(),
                false,
            )
        } else {
            notificationBuilder.setProgress(0, 0, true)
        }
        val notification = notificationBuilder.build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun progressData(phase: String, completed: Long, total: Long) = workDataOf(
        RetroRewindInstallWork.KEY_PHASE to phase,
        RetroRewindInstallWork.KEY_COMPLETED_BYTES to completed,
        RetroRewindInstallWork.KEY_TOTAL_BYTES to total,
    )

    companion object {
        private const val NOTIFICATION_CHANNEL = "kartpad-game-data-install"
        private const val NOTIFICATION_ID = 0x4b50
        private const val PROGRESS_MAX = 100
        private const val LOG_TAG = "KartPadFixture"
        private const val DEBUG_RESUME_CONTENT =
            "durable-resume-fixture-durable-resume-fixture-" +
                "durable-resume-fixture-durable-resume-fixture-"
        private const val DEBUG_RESUME_SHA256 =
            "4eba5a46f29cdb266bf45bfe41d037dfcbe7cfe9d785f12e59af84ea4ecd3e34"
        private const val DEBUG_RESUME_CHECKPOINT = 4L
    }

    private class SlowFixtureInputStream(
        private val content: ByteArray,
        private var offset: Int,
    ) : InputStream() {
        override fun read(): Int {
            if (offset >= content.size) return -1
            if (!sleep()) return -1
            return content[offset++].toInt() and 0xff
        }

        override fun read(output: ByteArray, outputOffset: Int, length: Int): Int {
            if (offset >= content.size) return -1
            if (length == 0) return 0
            if (!sleep()) return -1
            output[outputOffset] = content[offset++]
            return 1
        }

        private fun sleep(): Boolean = try {
            Thread.sleep(250)
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}
