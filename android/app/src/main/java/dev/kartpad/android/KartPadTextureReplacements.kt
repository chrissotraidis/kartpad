package dev.kartpad.android

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Dolphin/WiiCompiled custom HD texture replacements (#618).
 *
 * Both Android graphics engines (aurora-main and aurora-wiicompiled) read
 * `[video] texture_replacements` from `KartPad/Config.toml` once at startup and
 * recursively index `.png` and `.dds` files in `KartPad/texture_replacements/`.
 * Game data, saves, Miis, and Retro Rewind are kept in separate directories and
 * never modified here.
 */
internal object KartPadTextureReplacements {
    private const val SUPPORT_DIR = "KartPad"
    private const val REPLACEMENTS_DIR = "texture_replacements"
    private const val SUMMARY_CACHE_FILE = "texture_replacements.summary"
    private const val STAGING_PREFIX = "texture_replacements.import-"
    private const val MAX_DEPTH = 16
    private const val MAX_FILES_PER_IMPORT = 50_000
    private const val MAX_FILE_BYTES = 64L shl 20
    private const val MAX_IMPORT_BYTES = 4L shl 30

    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    private val DDS_MAGIC = byteArrayOf(0x44, 0x44, 0x53, 0x20) // "DDS "

    data class Summary(val textures: Int, val sidecarMips: Int, val bytes: Long) {
        val totalFiles: Int get() = textures + sidecarMips
    }

    data class ImportResult(val addedTextures: Int, val addedMips: Int, val skipped: Int, val bytes: Long)

    fun supportRoot(filesDir: File): File = File(filesDir, SUPPORT_DIR)

    fun directory(filesDir: File): File = File(supportRoot(filesDir), REPLACEMENTS_DIR)

    fun configFile(filesDir: File): File = File(supportRoot(filesDir), "Config.toml")

    /** Returns true only when `[video] texture_replacements = true` is set in Config.toml. */
    fun isEnabled(filesDir: File): Boolean {
        val file = configFile(filesDir)
        if (!file.isFile) return false
        return runCatching { parseEnabled(file.readText(Charsets.UTF_8)) }.getOrDefault(false)
    }

    /** Writes `[video] texture_replacements` atomically to Config.toml. Takes effect on next start. */
    fun setEnabled(filesDir: File, enabled: Boolean) {
        val file = configFile(filesDir)
        file.parentFile?.mkdirs()
        val original = if (file.isFile) file.readText(Charsets.UTF_8) else ""
        val updated = withTextureReplacements(original, enabled)
        if (updated == original) return
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(updated.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }

    private val backgroundScanActive = java.util.concurrent.atomic.AtomicBoolean(false)
    private val stagingLock = Any()

    /** Non-blocking summary lookup: reads the mtime-keyed cache only and never walks disk on the UI thread. */
    fun cachedSummary(filesDir: File): Summary? {
        val root = directory(filesDir)
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return Summary(0, 0, 0L)
        }
        return readSummaryCache(filesDir, root.lastModified())
    }

    private fun refreshSummaryAsync(filesDir: File) {
        if (!backgroundScanActive.compareAndSet(false, true)) return
        Thread({
            try {
                runCatching { summary(filesDir) }
            } finally {
                backgroundScanActive.set(false)
            }
        }, "KartPadTexSummary").apply { isDaemon = true; start() }
    }

    fun menuDetail(filesDir: File): String {
        val enabled = isEnabled(filesDir)
        val info = runCatching { cachedSummary(filesDir) }.getOrNull()
        val state = if (enabled) "On" else "Off"
        if (info == null) {
            refreshSummaryAsync(filesDir)
            return state
        }
        return when {
            info.textures == 0 -> state
            info.textures == 1 -> "$state · 1 texture"
            else -> "$state · ${info.textures} textures"
        }
    }

    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    fun recoverInterruptedImport(filesDir: File) {
        synchronized(stagingLock) {
            val support = supportRoot(filesDir)
            if (!support.isDirectory) return
            support.listFiles().orEmpty()
                .filter { it.name.startsWith(STAGING_PREFIX) }
                .forEach { it.deleteRecursively() }
        }
    }

    fun summaryCacheFile(filesDir: File): File = File(supportRoot(filesDir), SUMMARY_CACHE_FILE)

    /**
     * Returns valid base replacement textures and sidecar mipmaps installed in texture_replacements/.
     * Uses an atomic summary cache keyed by directory mtime so opening Speed & Graphics with large
     * HD packs (thousands of PNG/DDS files) stays O(1) on the UI thread instead of walking flash.
     */
    fun summary(filesDir: File): Summary {
        val root = directory(filesDir)
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            summaryCacheFile(filesDir).delete()
            return Summary(0, 0, 0L)
        }
        val dirMtime = root.lastModified()
        readSummaryCache(filesDir, dirMtime)?.let { return it }
        val scanned = scanSummary(root)
        writeSummaryCache(filesDir, scanned, dirMtime)
        return scanned
    }

    private fun scanSummary(root: File): Summary {
        var textures = 0
        var mips = 0
        var bytes = 0L
        root.walkTopDown().forEach { entry ->
            val path = entry.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return@forEach
            val kind = classifyFilename(entry.name) ?: return@forEach
            if (kind == FileKind.TEXTURE) textures += 1 else mips += 1
            bytes += entry.length()
        }
        return Summary(textures, mips, bytes)
    }

    private fun readSummaryCache(filesDir: File, expectedMtime: Long): Summary? {
        val cache = summaryCacheFile(filesDir)
        if (!cache.isFile) return null
        return runCatching {
            val parts = cache.readText(Charsets.UTF_8).trim().split(':')
            if (parts.size != 5 || parts[0] != "v1") return null
            val cachedMtime = parts[4].toLongOrNull() ?: return null
            if (cachedMtime != expectedMtime) return null
            val textures = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val mips = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val bytes = parts[3].toLongOrNull()?.takeIf { it >= 0L } ?: return null
            Summary(textures, mips, bytes)
        }.getOrNull()
    }

    private fun writeSummaryCache(filesDir: File, summary: Summary, dirMtime: Long) {
        runCatching {
            val cache = summaryCacheFile(filesDir)
            cache.parentFile?.mkdirs()
            val atomic = AtomicFile(cache)
            val output = atomic.startWrite()
            try {
                output.write("v1:${summary.textures}:${summary.sidecarMips}:${summary.bytes}:$dirMtime\n".toByteArray(Charsets.UTF_8))
                atomic.finishWrite(output)
            } catch (error: Throwable) {
                atomic.failWrite(output)
                throw error
            }
        }
    }

    /** Removes all installed texture replacements and disables the setting; leaves saves and game data untouched. */
    fun removeAll(filesDir: File): Int = synchronized(stagingLock) {
        recoverInterruptedImport(filesDir)
        val removed = summary(filesDir).textures
        val root = directory(filesDir)
        if (Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            check(root.deleteRecursively()) { "Installed texture replacements could not be removed." }
        }
        summaryCacheFile(filesDir).delete()
        setEnabled(filesDir, false)
        removed
    }

    /** Imports a SAF folder tree into texture_replacements/ through an atomic staging directory. */
    fun importTree(
        resolver: ContentResolver,
        tree: Uri,
        filesDir: File,
        progress: (String) -> Unit = {},
    ): ImportResult = synchronized(stagingLock) {
        val support = supportRoot(filesDir)
        check(support.isDirectory || support.mkdirs()) { "Texture-replacement storage is unavailable." }
        recoverInterruptedImport(filesDir)
        val staging = File(support, "$STAGING_PREFIX${UUID.randomUUID()}")
        check(staging.mkdir()) { "The texture-replacement staging folder could not be created." }
        try {
            val state = ImportState()
            val navigator = TreeNavigator(resolver, tree)
            progress("Scanning selected texture folder…")
            copyTree(navigator, navigator.treeRoot, emptyList(), staging, 0, state, progress)
            finalizeStaging(filesDir, staging, state, "That folder has no Dolphin/WiiCompiled texture replacements (.png or .dds files named tex1_...).")
        } finally {
            staging.deleteRecursively()
        }
    }

    /** Imports one or more picked files (.zip packs, .png, or .dds textures) atomically. */
    fun importFileStream(
        filesDir: File,
        displayName: String,
        input: InputStream,
        progress: (String) -> Unit = {},
    ): ImportResult = synchronized(stagingLock) {
        val lower = displayName.lowercase(Locale.ROOT)
        val isZip = lower.endsWith(".zip")
        val isImage = lower.endsWith(".png") || lower.endsWith(".dds")
        if (!isZip && !isImage) {
            throw IllegalArgumentException(
                "Choose Dolphin/WiiCompiled .png or .dds texture files, or a .zip texture pack.",
            )
        }
        val support = supportRoot(filesDir)
        check(support.isDirectory || support.mkdirs()) { "Texture-replacement storage is unavailable." }
        recoverInterruptedImport(filesDir)
        val staging = File(support, "$STAGING_PREFIX${UUID.randomUUID()}")
        check(staging.mkdir()) { "The texture-replacement staging folder could not be created." }
        try {
            val state = ImportState()
            if (isZip) {
                progress("Reading texture pack zip…")
                stageZipStream(input, staging, state, progress)
                finalizeStaging(
                    filesDir,
                    staging,
                    state,
                    "That zip has no valid Dolphin/WiiCompiled texture replacements (.png or .dds files named tex1_...).",
                )
            } else {
                val baseName = baseName(displayName)
                val kind = classifyFilename(baseName)
                if (kind == null) {
                    throw IllegalArgumentException(
                        "$baseName does not match the Dolphin/WiiCompiled texture name format (tex1_<W>x<H>_<hash>_<format>.png/.dds).",
                    )
                }
                if (!stageStreamEntry(staging, listOf(baseName), kind, input, state)) {
                    throw IllegalArgumentException("$baseName is not a valid PNG or DDS texture file.")
                }
                finalizeStaging(
                    filesDir,
                    staging,
                    state,
                    "$baseName is not a valid replacement texture.",
                )
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    internal enum class FileKind { TEXTURE, SIDECAR_MIP }

    /**
     * Matches Aurora's `parse_replacement_filename` and `is_sidecar_mip` rules in both
     * `aurora-main/lib/gfx/texture_replacement.cpp` and `aurora-wiicompiled/lib/gfx/texture_replacement.cpp`.
     */
    internal fun classifyFilename(filename: String): FileKind? {
        val dot = filename.lastIndexOf('.')
        if (dot <= 0) return null
        val ext = filename.substring(dot).lowercase(Locale.ROOT)
        if (ext != ".png" && ext != ".dds") return null
        val stem = filename.substring(0, dot)
        val mipMatch = Regex("^(.+)_mip([0-9]+)$").matchEntire(stem)
        if (mipMatch != null) {
            val baseStem = mipMatch.groupValues[1]
            return if (isValidReplacementStem(baseStem)) FileKind.SIDECAR_MIP else null
        }
        return if (isValidReplacementStem(stem)) FileKind.TEXTURE else null
    }

    internal fun isValidReplacementStem(stem: String): Boolean {
        if (!stem.startsWith("tex1_")) return false
        val parts = stem.split('_')
        if (parts.size < 4 || parts.size > 6 || parts[0] != "tex1") return false
        val dims = parts[1].split('x')
        if (dims.size != 2) return false
        val width = dims[0].toUIntOrNull() ?: return false
        val height = dims[1].toUIntOrNull() ?: return false
        if (width == 0u || height == 0u) return false

        var index = 2
        if (parts[index] == "m") {
            index += 1
        }
        var remaining = parts.size - index
        if (remaining < 2 || remaining > 4) return false

        val texHash = parts[index]
        if (texHash != "$" && !isHex(texHash)) return false

        var formatPart = parts[parts.size - 1]
        if (formatPart == "arb") {
            if (parts.size - 2 <= index) return false
            formatPart = parts[parts.size - 2]
            remaining -= 1
        }
        if (remaining != 2 && remaining != 3) return false
        if (formatPart.toUIntOrNull() == null) return false

        if (remaining == 3) {
            val tlutPart = parts[index + 1]
            if (tlutPart != "$" && !isHex(tlutPart)) return false
        }
        return true
    }

    internal fun isSupportedImageMagic(filename: String, header: ByteArray, length: Int): Boolean {
        val lower = filename.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".png") -> length >= PNG_MAGIC.size &&
                PNG_MAGIC.indices.all { header[it] == PNG_MAGIC[it] }
            lower.endsWith(".dds") -> length >= DDS_MAGIC.size &&
                DDS_MAGIC.indices.all { header[it] == DDS_MAGIC[it] }
            else -> false
        }
    }

    internal fun normalizeRelativeParts(rawParts: List<String>): List<String>? {
        if (rawParts.isEmpty() || rawParts.size > MAX_DEPTH) return null
        if (rawParts.any { it.isBlank() || it == "." || it == ".." || '\\' in it || '/' in it || '\u0000' in it }) {
            return null
        }
        if (rawParts.any { it.equals("__MACOSX", ignoreCase = true) || it.startsWith("._") }) {
            return emptyList()
        }
        val marker = rawParts.indexOfFirst { it.equals(REPLACEMENTS_DIR, ignoreCase = true) }
        val trimmed = if (marker >= 0 && marker + 1 < rawParts.size) {
            rawParts.subList(marker + 1, rawParts.size)
        } else {
            rawParts
        }
        return trimmed.takeIf { it.isNotEmpty() && it.size <= MAX_DEPTH }
    }

    internal fun parseEnabled(config: String): Boolean {
        var inVideo = false
        for (rawLine in config.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                inVideo = trimmed.substring(1, trimmed.length - 1).trim() == "video"
                continue
            }
            if (!inVideo) continue
            val match = Regex("^texture_replacements[\\t ]*=[\\t ]*(true|false)(?:[\\t ]*(?:#.*)?)?$")
                .matchEntire(trimmed)
            if (match != null) {
                return match.groupValues[1] == "true"
            }
        }
        return false
    }

    internal fun withTextureReplacements(config: String, enabled: Boolean): String {
        val value = if (enabled) "true" else "false"
        val normalized = config.replace("\r\n", "\n").replace("\r", "\n")
        val lines = if (normalized.isEmpty()) mutableListOf() else normalized.split("\n").toMutableList()
        val activeKeyRegex = Regex("^[\\t ]*texture_replacements[\\t ]*=.*$")
        val commentedKeyRegex = Regex("^[\\t ]*#[\\t ]*texture_replacements[\\t ]*=.*$")
        var videoHeaderIndex = -1
        var videoEndIndex = lines.size
        val activeKeyIndices = mutableListOf<Int>()
        var commentedKeyIndex = -1
        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                val section = trimmed.substring(1, trimmed.length - 1).trim()
                if (videoHeaderIndex >= 0) {
                    videoEndIndex = i
                    break
                }
                if (section == "video") {
                    videoHeaderIndex = i
                }
            } else if (videoHeaderIndex >= 0) {
                if (activeKeyRegex.matches(lines[i])) {
                    activeKeyIndices.add(i)
                } else if (commentedKeyIndex < 0 && commentedKeyRegex.matches(lines[i])) {
                    commentedKeyIndex = i
                }
            }
        }
        if (activeKeyIndices.isNotEmpty()) {
            lines[activeKeyIndices.first()] = "texture_replacements = $value"
            for (idx in activeKeyIndices.drop(1).asReversed()) {
                lines.removeAt(idx)
            }
            return lines.joinToString("\n")
        }
        if (commentedKeyIndex >= 0) {
            lines[commentedKeyIndex] = "texture_replacements = $value"
            return lines.joinToString("\n")
        }
        if (videoHeaderIndex >= 0) {
            var insertAt = videoEndIndex
            while (insertAt > videoHeaderIndex + 1 && lines[insertAt - 1].isBlank()) {
                insertAt -= 1
            }
            lines.add(insertAt, "texture_replacements = $value")
            return lines.joinToString("\n")
        }
        val prefix = normalized.trimEnd()
        return if (prefix.isEmpty()) {
            "[video]\ntexture_replacements = $value\n"
        } else {
            "$prefix\n\n[video]\ntexture_replacements = $value\n"
        }
    }

    private fun isHex(value: String): Boolean =
        value.isNotEmpty() && value.length <= 16 && value.all {
            it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
        }

    private fun baseName(path: String): String {
        val slash = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
        return if (slash >= 0) path.substring(slash + 1) else path
    }

    private fun stageZipStream(
        input: InputStream,
        staging: File,
        state: ImportState,
        progress: (String) -> Unit,
    ) {
        try {
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    state.entries += 1
                    require(state.entries <= MAX_FILES_PER_IMPORT) {
                        "This import exceeds KartPad's limit of $MAX_FILES_PER_IMPORT texture files."
                    }
                    val raw = entry.name.replace('\\', '/').trimEnd('/')
                    if (raw.isEmpty() || entry.isDirectory) {
                        drainBounded(zip, state)
                        continue
                    }
                    val rawParts = raw.split('/')
                    val parts = normalizeRelativeParts(rawParts)
                        ?: throw IllegalArgumentException("The zip contains an unsafe file name.")
                    if (parts.isEmpty()) {
                        drainBounded(zip, state)
                        continue
                    }
                    val kind = classifyFilename(parts.last())
                    if (kind == null) {
                        drainBounded(zip, state)
                        state.skipped += 1
                        continue
                    }
                    if (!stageStreamEntry(staging, parts, kind, zip, state)) {
                        drainBounded(zip, state)
                        state.skipped += 1
                        continue
                    }
                    if (state.totalAdded % 64 == 0) {
                        progress("Checking and copying textures… ${state.addedTextures} found")
                    }
                }
            }
        } catch (error: IOException) {
            if (error is ZipException || error is EOFException) {
                throw IllegalArgumentException(
                    "The zip is damaged or incomplete. Copy it to the phone again and retry.",
                )
            }
            throw error
        }
    }

    private fun copyTree(
        navigator: TreeNavigator,
        folderId: String,
        prefix: List<String>,
        staging: File,
        depth: Int,
        state: ImportState,
        progress: (String) -> Unit,
    ) {
        require(depth < MAX_DEPTH) { "The selected texture folder is nested too deeply." }
        for (child in navigator.children(folderId)) {
            state.entries += 1
            require(state.entries <= MAX_FILES_PER_IMPORT) {
                "This import exceeds KartPad's limit of $MAX_FILES_PER_IMPORT texture files."
            }
            val rawParts = prefix + child.name
            val parts = normalizeRelativeParts(rawParts)
                ?: throw IllegalArgumentException("The selected folder contains an unsafe file name.")
            if (parts.isEmpty()) continue
            if (child.directory) {
                copyTree(navigator, child.id, parts, staging, depth + 1, state, progress)
            } else {
                val kind = classifyFilename(parts.last())
                if (kind == null) {
                    state.skipped += 1
                    continue
                }
                navigator.open(child).use { input ->
                    if (!stageStreamEntry(staging, parts, kind, input, state)) {
                        state.skipped += 1
                    }
                }
                if (state.totalAdded % 64 == 0) {
                    progress("Checking and copying textures… ${state.addedTextures} found")
                }
            }
        }
    }

    private fun drainBounded(input: InputStream, state: ImportState) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            state.decompressedBytes += read
            require(state.decompressedBytes <= MAX_IMPORT_BYTES) {
                "This texture pack exceeds KartPad's 4 GB import limit."
            }
        }
    }

    private fun stageStreamEntry(
        staging: File,
        relativeParts: List<String>,
        kind: FileKind,
        input: InputStream,
        state: ImportState,
    ): Boolean {
        require(state.totalAdded + 1 <= MAX_FILES_PER_IMPORT) {
            "This import exceeds KartPad's limit of $MAX_FILES_PER_IMPORT texture files."
        }
        val target = File(staging, relativeParts.joinToString("/"))
        val stagingCanonical = staging.toPath().toAbsolutePath().normalize()
        val targetNormalized = target.toPath().toAbsolutePath().normalize()
        require(targetNormalized.startsWith(stagingCanonical) && targetNormalized != stagingCanonical) {
            "Unsafe texture path."
        }
        target.parentFile?.let { parent ->
            check(parent.isDirectory || parent.mkdirs()) { "A texture staging folder could not be created." }
        }
        val header = ByteArray(8)
        var headerRead = 0
        while (headerRead < header.size) {
            val read = input.read(header, headerRead, header.size - headerRead)
            if (read < 0) break
            headerRead += read
        }
        state.decompressedBytes += headerRead
        require(state.decompressedBytes <= MAX_IMPORT_BYTES) {
            "This texture pack exceeds KartPad's 4 GB import limit."
        }
        if (!isSupportedImageMagic(relativeParts.last(), header, headerRead)) {
            return false
        }
        var fileBytes = headerRead.toLong()
        try {
            FileOutputStream(target).use { out ->
                out.write(header, 0, headerRead)
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    fileBytes += read
                    state.decompressedBytes += read
                    require(fileBytes <= MAX_FILE_BYTES) {
                        "A texture file exceeds KartPad's 64 MB per-file limit."
                    }
                    require(state.bytes + fileBytes <= MAX_IMPORT_BYTES &&
                        state.decompressedBytes <= MAX_IMPORT_BYTES
                    ) {
                        "This texture pack exceeds KartPad's 4 GB import limit."
                    }
                    out.write(buffer, 0, read)
                }
            }
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
        if (kind == FileKind.TEXTURE) state.addedTextures += 1 else state.addedMips += 1
        state.bytes += fileBytes
        return true
    }

    private fun finalizeStaging(
        filesDir: File,
        staging: File,
        state: ImportState,
        emptyMessage: String,
    ): ImportResult {
        if (state.addedTextures == 0 && state.addedMips == 0) {
            throw IllegalArgumentException(emptyMessage)
        }
        val destinationRoot = directory(filesDir)
        check(destinationRoot.isDirectory || destinationRoot.mkdirs()) {
            "The texture_replacements folder could not be created."
        }
        val stagingRootPath = staging.toPath()
        val destinationRootPath = destinationRoot.toPath()
        staging.walkTopDown().forEach { entry ->
            if (!entry.isFile) return@forEach
            val relative = stagingRootPath.relativize(entry.toPath())
            val target = destinationRootPath.resolve(relative)
            target.parent?.let { parent ->
                Files.createDirectories(parent)
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
            ) {
                throw IOException("A conflicting non-file entry exists at $relative.")
            }
            try {
                Files.move(
                    entry.toPath(),
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(entry.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        // Refresh cached summary right after staging moves finish (on the background import thread).
        summaryCacheFile(filesDir).delete()
        writeSummaryCache(filesDir, scanSummary(destinationRoot), destinationRoot.lastModified())
        return ImportResult(state.addedTextures, state.addedMips, state.skipped, state.bytes)
    }

    private class ImportState(
        var entries: Int = 0,
        var addedTextures: Int = 0,
        var addedMips: Int = 0,
        var skipped: Int = 0,
        var bytes: Long = 0L,
        var decompressedBytes: Long = 0L,
    ) {
        val totalAdded: Int get() = addedTextures + addedMips
    }

    private data class TreeNode(val id: String, val name: String, val mime: String) {
        val directory: Boolean get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
    }

    private class TreeNavigator(private val resolver: ContentResolver, private val tree: Uri) {
        val treeRoot: String = DocumentsContract.getTreeDocumentId(tree)

        fun children(parentId: String): List<TreeNode> {
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            val result = mutableListOf<TreeNode>()
            resolver.query(uri, columns, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id: String? = cursor.getString(0)
                    val name: String? = cursor.getString(1)
                    val mime: String? = cursor.getString(2)
                    if (id == null || name == null || mime == null) continue
                    result += TreeNode(id, name, mime)
                }
            } ?: throw IllegalArgumentException("The selected texture folder could not be read.")
            return result
        }

        fun open(node: TreeNode): InputStream = resolver.openInputStream(
            DocumentsContract.buildDocumentUriUsingTree(tree, node.id),
        ) ?: throw IllegalArgumentException("A selected texture file could not be opened.")
    }
}
