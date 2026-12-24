package dev.kartpad.android

import android.util.AtomicFile
import java.io.File
import java.util.Locale

/**
 * Persisted Vulkan & renderer options stored in KartPad/Config.toml (`[video]`) and safe
 * inspection/cleanup helpers for Dawn's Vulkan pipeline cache and Aurora's shader list cache.
 */
internal object KartPadVulkanOptions {
    const val KEY_SKIP_UNREADY_PIPELINES = "skip_unready_pipelines"
    const val KEY_DISABLE_COPY_FILTER = "disable_copy_filter"
    const val KEY_FRAME_INTERPOLATION_FPS = "frame_interpolation_fps"

    private val dawnCacheBases = listOf("dawn_cache.db", "dawn_cache_wiicompiled.db")
    private val shaderListBases = listOf("pipeline_cache.db", "pipeline_cache_wiicompiled.db")
    private val sqliteSuffixes = listOf("", "-wal", "-shm", "-journal")
    private const val PENDING_CLEAR_VULKAN = "clear_vulkan_cache.pending"
    private const val PENDING_CLEAR_ALL = "clear_all_caches.pending"

    private data class CachedVideoConfig(
        val path: String,
        val lastModified: Long,
        val length: Long,
        val values: Map<String, String>,
    )

    @Volatile private var cachedVideoConfig: CachedVideoConfig? = null

    private fun readVideoValues(file: File): Map<String, String> {
        if (!file.isFile) return emptyMap()
        val path = file.path
        val mtime = file.lastModified()
        val len = file.length()
        val existing = cachedVideoConfig
        if (existing != null && existing.path == path && existing.lastModified == mtime && existing.length == len) {
            return existing.values
        }
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return emptyMap()
        var inVideo = false
        val parsed = HashMap<String, String>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                inVideo = trimmed.equals("[video]", ignoreCase = true)
                continue
            }
            if (!inVideo || trimmed.startsWith("#")) continue
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                val k = trimmed.substring(0, eq).trim().lowercase(Locale.US)
                val v = trimmed.substring(eq + 1).trim()
                if (k.isNotEmpty() && !parsed.containsKey(k)) {
                    parsed[k] = v
                }
            }
        }
        cachedVideoConfig = CachedVideoConfig(path, mtime, len, parsed)
        return parsed
    }

    data class CacheStats(
        val vulkanBytes: Long,
        val vulkanFiles: Int,
        val shaderListBytes: Long,
        val shaderListFiles: Int,
    ) {
        val totalBytes: Long get() = vulkanBytes + shaderListBytes
    }

    private fun configFile(filesDir: File) = File(filesDir, "KartPad/Config.toml")

    /**
     * Reads a boolean under `[video]` in `Config.toml`, falling back to [defaultValue] if missing.
     * Only inspects keys inside `[video]` so identically named keys in other sections are ignored.
     */
    fun readVideoBool(filesDir: File, key: String, defaultValue: Boolean): Boolean {
        val raw = readVideoValues(configFile(filesDir))[key.lowercase(Locale.US)] ?: return defaultValue
        val token = raw.takeWhile { !it.isWhitespace() && it != '#' }
        return when {
            token.equals("true", ignoreCase = true) -> true
            token.equals("false", ignoreCase = true) -> false
            else -> defaultValue
        }
    }

    /**
     * Writes a boolean under `[video]` in `Config.toml` atomically, preserving all other lines.
     */
    fun writeVideoBool(filesDir: File, key: String, value: Boolean): Boolean =
        writeVideoRaw(filesDir, key, if (value) "true" else "false")

    /**
     * Writes an integer under `[video]` in `Config.toml` atomically, preserving all other lines.
     */
    fun writeVideoInt(filesDir: File, key: String, value: Int): Boolean =
        writeVideoRaw(filesDir, key, value.toString())

    private fun writeVideoRaw(filesDir: File, key: String, rawValue: String): Boolean = runCatching {
        val file = configFile(filesDir)
        val existingRaw = readVideoValues(file)[key.lowercase(Locale.US)]
        if (existingRaw != null && existingRaw.equals(rawValue, ignoreCase = true)) {
            return@runCatching
        }
        file.parentFile?.mkdirs()
        val lines = if (file.isFile) file.readLines(Charsets.UTF_8).toMutableList() else mutableListOf()
        val entry = "$key = $rawValue"
        val keyRegex = Regex("""^\s*#?\s*${Regex.escape(key)}\s*=.*$""")

        var videoStart = -1
        var videoEnd = lines.size
        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                if (trimmed.equals("[video]", ignoreCase = true)) {
                    videoStart = i
                } else if (videoStart >= 0) {
                    videoEnd = i
                    break
                }
            }
        }

        if (videoStart >= 0) {
            var replaced = false
            for (i in (videoStart + 1) until videoEnd) {
                if (keyRegex.matches(lines[i])) {
                    if (lines[i].trim() == entry) {
                        return@runCatching
                    }
                    lines[i] = entry
                    replaced = true
                    break
                }
            }
            if (!replaced) {
                lines.add(videoStart + 1, entry)
            }
        } else {
            if (lines.isNotEmpty() && lines.last().isNotBlank()) lines.add("")
            lines.add("[video]")
            lines.add(entry)
        }

        val text = lines.joinToString("\n") + "\n"
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(text.toByteArray(Charsets.UTF_8))
            output.fd.sync()
            atomic.finishWrite(output)
            cachedVideoConfig = null
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }.isSuccess

    fun skipUnreadyPipelines(filesDir: File): Boolean =
        readVideoBool(filesDir, KEY_SKIP_UNREADY_PIPELINES, defaultValue = true)

    fun setSkipUnreadyPipelines(filesDir: File, enabled: Boolean): Boolean =
        writeVideoBool(filesDir, KEY_SKIP_UNREADY_PIPELINES, enabled)

    fun disableCopyFilter(filesDir: File): Boolean =
        readVideoBool(filesDir, KEY_DISABLE_COPY_FILTER, defaultValue = true)

    fun setDisableCopyFilter(filesDir: File, disabled: Boolean): Boolean =
        writeVideoBool(filesDir, KEY_DISABLE_COPY_FILTER, disabled)

    fun setFrameInterpolationFps(filesDir: File, fps: Int): Boolean =
        writeVideoInt(filesDir, KEY_FRAME_INTERPOLATION_FPS, if (fps == 120) 120 else 0)

    fun inspectCaches(cacheDir: File): CacheStats {
        val dir = File(cacheDir, "KartPad")
        var vulkanBytes = 0L
        var vulkanFiles = 0
        for (base in dawnCacheBases) {
            for (suffix in sqliteSuffixes) {
                val f = File(dir, base + suffix)
                if (f.isFile) {
                    vulkanBytes += f.length()
                    vulkanFiles += 1
                }
            }
        }
        var shaderBytes = 0L
        var shaderFiles = 0
        for (base in shaderListBases) {
            for (suffix in sqliteSuffixes) {
                val f = File(dir, base + suffix)
                if (f.isFile) {
                    shaderBytes += f.length()
                    shaderFiles += 1
                }
            }
        }
        return CacheStats(vulkanBytes, vulkanFiles, shaderBytes, shaderFiles)
    }

    /** Clears Dawn's driver-specific Vulkan pipeline cache; keeps Aurora's driver-independent shader list. */
    fun clearVulkanDriverCache(cacheDir: File): Int {
        val dir = File(cacheDir, "KartPad")
        var deleted = 0
        for (base in dawnCacheBases) {
            for (suffix in sqliteSuffixes) {
                val f = File(dir, base + suffix)
                if (f.isFile && f.delete()) deleted += 1
            }
        }
        return deleted
    }

    /** Clears both Dawn's Vulkan cache and Aurora's shader list caches (plus any active precompile marker). */
    fun clearAllShaderCaches(cacheDir: File, filesDir: File): Int {
        var deleted = clearVulkanDriverCache(cacheDir)
        val dir = File(cacheDir, "KartPad")
        for (base in shaderListBases) {
            for (suffix in sqliteSuffixes) {
                val f = File(dir, base + suffix)
                if (f.isFile && f.delete()) deleted += 1
            }
        }
        val cacheMarker = File(dir, "precompile_batches.active")
        if (cacheMarker.isFile && cacheMarker.delete()) deleted += 1
        val legacyMarker = File(filesDir, "KartPad/precompile_batches.active")
        if (legacyMarker.isFile && legacyMarker.delete()) deleted += 1
        return deleted
    }

    /** Schedules Vulkan cache clearing on next cold launch before Dawn opens its SQLite WAL files. */
    fun scheduleVulkanDriverCacheClear(cacheDir: File): Boolean = runCatching {
        val dir = File(cacheDir, "KartPad").apply { mkdirs() }
        File(dir, PENDING_CLEAR_VULKAN).writeText("1\n", Charsets.UTF_8)
    }.isSuccess

    /** Schedules clearing all shader caches on next cold launch before Aurora/Dawn open SQLite WAL files. */
    fun scheduleAllShaderCachesClear(cacheDir: File): Boolean = runCatching {
        val dir = File(cacheDir, "KartPad").apply { mkdirs() }
        File(dir, PENDING_CLEAR_ALL).writeText("1\n", Charsets.UTF_8)
    }.isSuccess

    /** Applies any scheduled cache clear before native libraries initialize SQLite WAL connections. */
    fun applyPendingCacheClear(cacheDir: File, filesDir: File): Int {
        val dir = File(cacheDir, "KartPad")
        val allMarker = File(dir, PENDING_CLEAR_ALL)
        val vulkanMarker = File(dir, PENDING_CLEAR_VULKAN)
        return when {
            allMarker.isFile -> {
                allMarker.delete()
                vulkanMarker.delete()
                clearAllShaderCaches(cacheDir, filesDir)
            }
            vulkanMarker.isFile -> {
                vulkanMarker.delete()
                clearVulkanDriverCache(cacheDir)
            }
            else -> 0
        }
    }

    fun formatBytes(bytes: Long): String = when {
        bytes <= 0L -> "Empty"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${(bytes + 512L) / 1024L} KB"
        else -> String.format(Locale.US, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
    }

    fun cacheMenuDetail(cacheDir: File): String {
        val stats = inspectCaches(cacheDir)
        if (stats.totalBytes == 0L) return "No cached Vulkan pipelines yet"
        return "Vulkan: ${formatBytes(stats.vulkanBytes)} · Shaders: ${formatBytes(stats.shaderListBytes)}"
    }
}
