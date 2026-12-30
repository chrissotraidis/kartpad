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
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Retro Rewind asset-override mods / patches (#617).
 *
 * KartPad runs ahead-of-time translated code, so executable code patches
 * (Code.pul, Loader.pul, .dol, .rel, .gct, or Riivolution <memory> patches) cannot be applied
 * at runtime and are rejected with an honest message. Asset overrides
 * (characters, karts, HUD/menus, courses, textures, sounds, and music) are
 * stored in app-private `KartPad/RetroRewindMods/` and mounted at highest
 * precedence via `[paths] overlay_roots` only when launching Retro Rewind.
 * Existing Retro Rewind music (`RetroRewind6/MyStuff`), saves, Miis, and game
 * data are never modified.
 */
internal object KartPadRetroRewindMods {
    private const val SUPPORT_DIR = "KartPad"
    internal const val OVERLAY_DIR_NAME = "RetroRewindMods"
    private const val PACKS_DIR = "packs"
    private const val RIIVOLUTION_DIR = "riivolution"
    private const val GENERATED_XML_NAME = "kartpad-mods.xml"
    private const val MANIFEST_NAME = "mods.json"
    private const val STAGING_PREFIX = "RetroRewindMods.import-"
    private const val LOCK_NAME = "RetroRewindMods.transaction.lock"
    private val IN_PROCESS_LOCK = ReentrantLock()
    private const val MAX_DEPTH = 16
    private const val MAX_FILES_PER_MOD = 10_000
    private const val MAX_FILE_BYTES = 256L shl 20
    private const val MAX_MOD_BYTES = 2L shl 30
    private const val MAX_XML_SCAN_BYTES = 512 * 1024

    private val CONFIG_NAMES = listOf("ConfigRT.pul", "ConfigCT.pul", "ConfigBT.pul")
    private fun configName(name: String) = CONFIG_NAMES.firstOrNull { it.equals(name, ignoreCase = true) }
    private external fun nativeConfigTextMatches(installed: String, staged: String): Boolean

    private val CODE_PATCH_EXTENSIONS = setOf(".pul", ".dol", ".rel", ".gct")
    private val ASSET_EXTENSIONS = setOf(
        ".szs", ".arc", ".u8", ".brres", ".brlyt", ".brlan",
        ".bmg", ".kmp", ".kcl", ".breff", ".breft", ".thp",
        ".tpl", ".brfnt", ".brstm", ".brsar", ".brwsd", ".brbnk", ".brseq",
        ".silent",
    )
    private val VOICE_OVERRIDE_PATTERN = Regex("""^.+\.(?:brwsd|brbnk)\.[a-z0-9_]+$""")
    private val DISC_TOP_LEVEL_DIRS = mapOf(
        "race" to "Race",
        "scene" to "Scene",
        "sound" to "sound",
        "thp" to "thp",
        "effect" to "Effect",
        "demo" to "Demo",
        "patches" to "patches",
    )
    private val CHARACTER_SUBDIR_MAP = mapOf(
        "driver" to listOf("Scene", "Model", "Driver"),
        "allkart" to listOf("Scene", "Model", "Kart"),
        "map" to listOf("Race", "Map"),
        "portrait" to listOf("Race", "Portrait"),
        "sound" to listOf("sound"),
        "miioutfitc" to listOf("Race", "Kart"),
    )
    private val WRAPPER_DIRS = setOf(
        "ct-mkwii", "mods", "my stuff", "mystuff", "retrorewind6", "files", "data",
    )
    private val MEMORY_PATCH_TAG = Regex("<\\s*memory(?:[\\s/>]|$)", RegexOption.IGNORE_CASE)

    private const val CODE_MOD_UNSUPPORTED =
        "This mod contains executable code patches (Code.pul, Loader.pul, .dol, .rel, .gct, or Riivolution <memory> patches). " +
            "KartPad runs ahead-of-time translated code and supports asset override mods only " +
            "(characters, vehicles, HUD/menus, tracks, sounds, and music)."

    data class ModEntry(
        val id: String,
        val name: String,
        val enabled: Boolean,
        val files: Int,
        val bytes: Long,
        val hasDisc: Boolean,
        val hasByName: Boolean,
        val configVersion: String = "",
    )

    data class State(
        val enabled: Boolean,
        val mods: List<ModEntry>,
    ) {
        val enabledCount: Int get() = mods.count { it.enabled && (it.hasDisc || it.hasByName) }
    }

    data class ImportResult(val mod: ModEntry, val skipped: Int)

    fun supportRoot(filesDir: File): File = File(filesDir, SUPPORT_DIR)

    fun overlayRoot(filesDir: File): File = File(supportRoot(filesDir), OVERLAY_DIR_NAME)

    fun packsDir(filesDir: File): File = File(overlayRoot(filesDir), PACKS_DIR)

    fun generatedXmlFile(filesDir: File): File =
        File(File(overlayRoot(filesDir), RIIVOLUTION_DIR), GENERATED_XML_NAME)

    fun manifestFile(filesDir: File): File = File(overlayRoot(filesDir), MANIFEST_NAME)

    fun configFile(filesDir: File): File = File(supportRoot(filesDir), "Config.toml")

    fun loadState(filesDir: File): State {
        val file = manifestFile(filesDir)
        if (!file.isFile) return State(enabled = false, mods = emptyList())
        return runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val enabled = json.optBoolean("enabled", false)
            val array = json.optJSONArray("mods") ?: JSONArray()
            val mods = mutableListOf<ModEntry>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id", "").takeIf { isValidModId(it) } ?: continue
                val packDir = File(packsDir(filesDir), id)
                if (!Files.isDirectory(packDir.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                val version = item.optString("configVersion", "")
                mods += ModEntry(
                    id = id,
                    name = item.optString("name", id).ifBlank { id },
                    enabled = item.optBoolean("enabled", true) &&
                        (version.isEmpty() || version == RetroRewindRelease.PACK_VERSION),
                    configVersion = version,
                    files = item.optInt("files", 0).coerceAtLeast(0),
                    bytes = item.optLong("bytes", 0L).coerceAtLeast(0L),
                    hasDisc = item.optBoolean("hasDisc", File(packDir, "disc").isDirectory),
                    hasByName = item.optBoolean("hasByName", File(packDir, "byname").isDirectory),
                )
            }
            State(enabled = enabled, mods = mods)
        }.getOrElse { State(enabled = false, mods = emptyList()) }
    }

    fun menuDetail(filesDir: File): String {
        val state = loadState(filesDir)
        val total = state.mods.size
        if (total == 0) return if (state.enabled) "On · No mods" else "Off"
        val active = state.enabledCount
        return if (state.enabled) {
            "On · $active of $total ${if (total == 1) "mod" else "mods"}"
        } else {
            "Off · $total ${if (total == 1) "mod" else "mods"}"
        }
    }

    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    private fun <T> withModLock(filesDir: File, blocking: Boolean = true, block: () -> T): T? {
        val support = supportRoot(filesDir)
        if (!support.isDirectory && !support.mkdirs()) {
            return if (blocking) throw IllegalStateException("Retro Rewind mod storage is unavailable.") else null
        }
        val lockFile = File(support, LOCK_NAME)
        if (Files.isSymbolicLink(lockFile.toPath())) {
            throw IOException("Retro Rewind mod lock path is invalid.")
        }
        val acquiredInProcess = if (blocking) {
            IN_PROCESS_LOCK.lock()
            true
        } else {
            IN_PROCESS_LOCK.tryLock()
        }
        if (!acquiredInProcess) return null
        try {
            RandomAccessFile(lockFile, "rw").use { raf ->
                val lock = if (blocking) raf.channel.lock() else raf.channel.tryLock()
                if (lock == null) return null
                return try {
                    block()
                } finally {
                    lock.release()
                }
            }
        } finally {
            IN_PROCESS_LOCK.unlock()
        }
    }

    private fun recoverInterruptedImportLocked(filesDir: File) {
        val support = supportRoot(filesDir)
        if (!support.isDirectory) return
        support.listFiles().orEmpty()
            .filter { it.name.startsWith(STAGING_PREFIX) }
            .forEach { it.deleteRecursively() }
        // Prune orphaned packs/mod-* directories left behind by an interrupted commit.
        val packs = packsDir(filesDir)
        if (packs.isDirectory) {
            val referenced = loadState(filesDir).mods.map { it.id }.toSet()
            packs.listFiles().orEmpty()
                .filter { it.name.startsWith("mod-") && it.name !in referenced }
                .forEach { it.deleteRecursively() }
        }
    }

    fun recoverInterruptedImport(filesDir: File) {
        val support = supportRoot(filesDir)
        if (!support.isDirectory) return
        runCatching {
            withModLock(filesDir, blocking = false) {
                recoverInterruptedImportLocked(filesDir)
            }
        }
    }

    fun setMasterEnabled(filesDir: File, enabled: Boolean): State =
        requireNotNull(withModLock(filesDir, blocking = true) {
            val updated = loadState(filesDir).copy(enabled = enabled)
            saveStateAndXml(filesDir, updated)
            updated
        })

    fun setModEnabled(filesDir: File, modId: String, enabled: Boolean): State =
        requireNotNull(withModLock(filesDir, blocking = true) {
            val current = loadState(filesDir)
            if (enabled) {
                val version = current.mods.find { it.id == modId }?.configVersion.orEmpty()
                require(version.isEmpty() || version == RetroRewindRelease.PACK_VERSION) {
                    "Import a text mod made for this version of Retro Rewind."
                }
            }
            val updated = current.copy(
                mods = current.mods.map { if (it.id == modId) it.copy(enabled = enabled) else it },
            )
            saveStateAndXml(filesDir, updated)
            updated
        })

    fun removeMod(filesDir: File, modId: String): State {
        require(isValidModId(modId)) { "Invalid mod identifier." }
        return requireNotNull(withModLock(filesDir, blocking = true) {
            val current = loadState(filesDir)
            val packDir = File(packsDir(filesDir), modId)
            if (Files.exists(packDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                check(packDir.deleteRecursively()) { "The selected mod could not be removed." }
            }
            val remaining = current.mods.filterNot { it.id == modId }
            val updated = current.copy(
                enabled = if (remaining.isEmpty()) false else current.enabled,
                mods = remaining,
            )
            saveStateAndXml(filesDir, updated)
            updated
        })
    }

    fun removeAll(filesDir: File): Int =
        requireNotNull(withModLock(filesDir, blocking = true) {
            recoverInterruptedImportLocked(filesDir)
            val removed = loadState(filesDir).mods.size
            val root = overlayRoot(filesDir)
            if (Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                check(root.deleteRecursively()) { "Installed Retro Rewind mods could not be removed." }
            }
            syncConfigOverlayRoot(filesDir, attach = false)
            removed
        })

    /**
     * Synchronizes the generated Riivolution XML and `Config.toml` `[paths] overlay_roots`
     * right before native runtime startup so mods apply only to Retro Rewind and never to
     * Original Mario Kart Wii.
     */
    fun syncForLaunch(filesDir: File, runtimeProfile: String) {
        withModLock(filesDir, blocking = true) {
            recoverInterruptedImportLocked(filesDir)
            val state = loadState(filesDir)
            val shouldAttach = runtimeProfile == "retro_rewind" && state.enabled && state.enabledCount > 0
            if (shouldAttach) {
                writeGeneratedXml(filesDir, state)
            }
            syncConfigOverlayRoot(filesDir, attach = shouldAttach)
        }
    }

    /** Imports a SAF mod folder (for example a CT-MKWii/Mods or WheelWizard mod folder). */
    fun importTree(
        resolver: ContentResolver,
        tree: Uri,
        filesDir: File,
        fallbackName: String = "Imported Mod",
        progress: (String) -> Unit = {},
    ): ImportResult = requireNotNull(withModLock(filesDir, blocking = true) {
        val support = supportRoot(filesDir)
        check(support.isDirectory || support.mkdirs()) { "Retro Rewind mod storage is unavailable." }
        recoverInterruptedImportLocked(filesDir)
        val staging = File(support, "$STAGING_PREFIX${UUID.randomUUID()}")
        check(staging.mkdir()) { "The mod staging folder could not be created." }
        try {
            val navigator = TreeNavigator(resolver, tree)
            val modName = sanitizeDisplayName(navigator.rootDisplayName() ?: fallbackName)
            val state = ImportState()
            progress("Scanning selected mod folder…")
            copyTree(navigator, navigator.treeRoot, emptyList(), staging, 0, state, progress)
            commitStagedMod(filesDir, staging, modName, state)
        } finally {
            staging.deleteRecursively()
        }
    })

    /** Imports a single mod archive (.zip) or supported asset override file (.szs, .brstm, etc.). */
    fun importFileStream(
        filesDir: File,
        displayName: String,
        input: InputStream,
        progress: (String) -> Unit = {},
    ): ImportResult {
        val lower = displayName.lowercase(Locale.ROOT)
        if (isCodePatchFile(baseName(displayName))) {
            throw IllegalArgumentException(CODE_MOD_UNSUPPORTED)
        }
        val isZip = lower.endsWith(".zip")
        val isAsset = isSupportedAssetFile(baseName(displayName))
        if (!isZip && !isAsset) {
            throw IllegalArgumentException(
                "Choose a mod .zip archive or a supported Mario Kart Wii asset file (.szs, .brstm, .bmg, .breff, etc.).",
            )
        }
        return requireNotNull(withModLock(filesDir, blocking = true) {
            val support = supportRoot(filesDir)
            check(support.isDirectory || support.mkdirs()) { "Retro Rewind mod storage is unavailable." }
            recoverInterruptedImportLocked(filesDir)
            val staging = File(support, "$STAGING_PREFIX${UUID.randomUUID()}")
            check(staging.mkdir()) { "The mod staging folder could not be created." }
            try {
                val state = ImportState()
                val modName = sanitizeDisplayName(stripExtension(baseName(displayName)))
                if (isZip) {
                    progress("Reading mod archive…")
                    stageZipStream(input, staging, state, progress)
                } else {
                    val safeName = baseName(displayName)
                    val target = classifyAssetPath(listOf(safeName))
                        ?: throw IllegalArgumentException("The selected file has an unsafe name.")
                    stageStream(staging, target, input, state)
                }
                commitStagedMod(filesDir, staging, modName, state)
            } finally {
                staging.deleteRecursively()
            }
        })
    }

    internal enum class TargetBucket(val folder: String) {
        DISC("disc"),
        BY_NAME("byname"),
    }

    internal data class ClassifiedPath(val bucket: TargetBucket, val relativeParts: List<String>)

    internal fun isSupportedAssetFile(filename: String): Boolean {
        val lower = filename.lowercase(Locale.ROOT)
        if (configName(filename) != null || ASSET_EXTENSIONS.any { lower.endsWith(it) }) return true
        return VOICE_OVERRIDE_PATTERN.matches(lower)
    }

    internal fun isCodePatchFile(filename: String): Boolean {
        val lower = filename.lowercase(Locale.ROOT)
        return configName(filename) == null && CODE_PATCH_EXTENSIONS.any { lower.endsWith(it) }
    }

    internal fun xmlContainsMemoryPatch(xmlContent: String): Boolean =
        MEMORY_PATCH_TAG.containsMatchIn(xmlContent)

    internal fun classifyAssetPath(rawParts: List<String>): ClassifiedPath? {
        if (rawParts.isEmpty() || rawParts.size > MAX_DEPTH) return null
        if (rawParts.any { it.isBlank() || it == "." || it == ".." || '\\' in it || '/' in it || '\u0000' in it }) {
            return null
        }
        if (rawParts.any { it.equals("__MACOSX", ignoreCase = true) || it.startsWith("._") }) {
            return null
        }
        configName(rawParts.last())?.let {
            return ClassifiedPath(TargetBucket.DISC, listOf("Binaries", it))
        }
        val discStart = rawParts.indexOfFirst { it.lowercase(Locale.ROOT) in DISC_TOP_LEVEL_DIRS }
        if (discStart >= 0 && discStart < rawParts.size - 1) {
            val canonicalTop = DISC_TOP_LEVEL_DIRS.getValue(rawParts[discStart].lowercase(Locale.ROOT))
            val parts = listOf(canonicalTop) + rawParts.subList(discStart + 1, rawParts.size)
            return ClassifiedPath(TargetBucket.DISC, parts)
        }
        val charStart = rawParts.indexOfFirst { it.equals("character", ignoreCase = true) }
        if (charStart >= 0 && charStart < rawParts.size - 1) {
            val rest = rawParts.subList(charStart + 1, rawParts.size)
            val mappedPrefix = if (rest.size >= 2) CHARACTER_SUBDIR_MAP[rest[0].lowercase(Locale.ROOT)] else null
            if (mappedPrefix != null) {
                return ClassifiedPath(TargetBucket.DISC, mappedPrefix + rest.subList(1, rest.size))
            }
            if (rest.size == 1 && rest[0].lowercase(Locale.ROOT).endsWith(".szs")) {
                return ClassifiedPath(TargetBucket.DISC, listOf("Race", "Kart", rest[0]))
            }
        }
        val strmStart = rawParts.indexOfFirst { it.equals("strm", ignoreCase = true) }
        if (strmStart >= 0 && strmStart < rawParts.size - 1) {
            val parts = listOf("sound", "strm") + rawParts.subList(strmStart + 1, rawParts.size)
            return ClassifiedPath(TargetBucket.DISC, parts)
        }
        var start = 0
        while (start < rawParts.size - 1 && rawParts[start].lowercase(Locale.ROOT) in WRAPPER_DIRS) {
            start += 1
        }
        val trimmed = rawParts.subList(start, rawParts.size)
        return ClassifiedPath(TargetBucket.BY_NAME, trimmed)
    }

    /** Generates a Riivolution v1 XML matching `RiivolutionContract::ParseString` for RMCP01. */
    internal fun renderRiivolutionXml(state: State): String {
        val active = if (state.enabled) {
            state.mods.filter { it.enabled && (it.hasDisc || it.hasByName) }
        } else {
            emptyList()
        }
        val builder = StringBuilder()
        builder.append("<wiidisc version=\"1\" root=\"/\">\n")
        builder.append("  <id game=\"RMC\">\n")
        builder.append("    <region type=\"P\" />\n")
        builder.append("  </id>\n")
        if (active.isNotEmpty()) {
            builder.append("  <options>\n")
            builder.append("    <section name=\"KartPad Retro Rewind Mods\">\n")
            builder.append("      <option id=\"kartpad_rr_mods\" name=\"Enabled Mods\" default=\"1\">\n")
            builder.append("        <choice name=\"Enabled\">\n")
            active.forEachIndexed { index, _ ->
                builder.append("          <patch id=\"mod_").append(index).append("\" />\n")
            }
            builder.append("        </choice>\n")
            builder.append("      </option>\n")
            builder.append("    </section>\n")
            builder.append("  </options>\n")
            active.forEachIndexed { index, mod ->
                val escapedId = escapeXmlAttr(mod.id)
                builder.append("  <patch id=\"mod_").append(index).append("\">\n")
                if (mod.hasDisc) {
                    builder.append("    <folder disc=\"/\" external=\"/")
                        .append(PACKS_DIR).append('/').append(escapedId)
                        .append("/disc\" recursive=\"true\" create=\"true\" />\n")
                }
                if (mod.hasByName) {
                    builder.append("    <folder external=\"/")
                        .append(PACKS_DIR).append('/').append(escapedId)
                        .append("/byname\" recursive=\"true\" create=\"false\" />\n")
                    // Also mount flat/My Stuff files under /patches with create="true" so
                    // Retro Rewind Pulsar's IOOverrides discovers brand-new custom character
                    // slots that do not exist on the base disc (#617).
                    builder.append("    <folder disc=\"/patches\" external=\"/")
                        .append(PACKS_DIR).append('/').append(escapedId)
                        .append("/byname\" recursive=\"true\" create=\"true\" />\n")
                }
                builder.append("  </patch>\n")
            }
        }
        builder.append("</wiidisc>\n")
        return builder.toString()
    }

    internal fun withOverlayRoot(config: String, attach: Boolean): String {
        val normalized = config.replace("\r\n", "\n")
        val lines = if (normalized.isEmpty()) mutableListOf() else normalized.split("\n").toMutableList()
        val activeRegex = Regex("^[\\t ]*overlay_roots[\\t ]*=(.*)$")
        val commentedRegex = Regex("^[\\t ]*#[\\t ]*overlay_roots[\\t ]*=(.*)$")
        var pathsHeader = -1
        var pathsEnd = lines.size
        val activeLines = mutableListOf<Int>()
        var firstCommented = -1
        var existingEntries = mutableListOf<String>()
        for (i in lines.indices) {
            val headerLine = lines[i].substringBefore('#').trim()
            if (headerLine.startsWith("[") && !headerLine.startsWith("[[") && headerLine.endsWith("]")) {
                val section = headerLine.substring(1, headerLine.length - 1).trim()
                if (pathsHeader >= 0) {
                    pathsEnd = i
                    break
                }
                if (section == "paths") {
                    pathsHeader = i
                }
            } else if (pathsHeader >= 0) {
                val activeMatch = activeRegex.matchEntire(lines[i])
                if (activeMatch != null) {
                    if (activeLines.isEmpty()) {
                        existingEntries = parseTomlStringList(activeMatch.groupValues[1]).toMutableList()
                    }
                    activeLines.add(i)
                } else if (firstCommented < 0 && commentedRegex.matches(lines[i])) {
                    firstCommented = i
                }
            }
        }
        val filtered = existingEntries.filterNot { it == OVERLAY_DIR_NAME }.toMutableList()
        if (attach) {
            filtered.add(0, OVERLAY_DIR_NAME)
        }
        val formattedLine = if (filtered.isEmpty()) {
            null
        } else {
            val quoted = filtered.joinToString(", ") { "\"${escapeTomlString(it)}\"" }
            "overlay_roots = [$quoted]"
        }
        if (activeLines.isNotEmpty()) {
            for (extra in activeLines.drop(1).asReversed()) {
                lines.removeAt(extra)
            }
            val target = activeLines[0]
            if (formattedLine != null) {
                lines[target] = formattedLine
            } else {
                lines.removeAt(target)
            }
            return lines.joinToString("\n")
        }
        if (firstCommented >= 0) {
            if (formattedLine != null) {
                lines[firstCommented] = formattedLine
            }
            return lines.joinToString("\n")
        }
        if (formattedLine == null) return normalized
        if (pathsHeader >= 0) {
            var insertAt = pathsEnd
            while (insertAt > pathsHeader + 1 && lines[insertAt - 1].isBlank()) {
                insertAt -= 1
            }
            lines.add(insertAt, formattedLine)
            return lines.joinToString("\n")
        }
        val prefix = normalized.trimEnd()
        return if (prefix.isEmpty()) {
            "[paths]\n$formattedLine\n"
        } else {
            "$prefix\n\n[paths]\n$formattedLine\n"
        }
    }

    private fun stripUnquotedTomlComment(rawValue: String): String {
        var inQuotes = false
        var escaped = false
        for (i in rawValue.indices) {
            val ch = rawValue[i]
            if (inQuotes) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inQuotes = false
                }
            } else {
                if (ch == '"') {
                    inQuotes = true
                } else if (ch == '#') {
                    return rawValue.substring(0, i)
                }
            }
        }
        return rawValue
    }

    private fun parseTomlStringList(rawValue: String): List<String> {
        val withoutComment = stripUnquotedTomlComment(rawValue).trim()
        val matches = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(withoutComment)
        return matches.map { match ->
            match.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
        }.filter { it.isNotBlank() }.toList()
    }

    private fun escapeTomlString(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun escapeXmlAttr(value: String): String = value
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun isValidModId(id: String): Boolean =
        id.isNotEmpty() && id.length <= 64 && id.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_'
        }

    private fun sanitizeDisplayName(raw: String): String {
        val cleaned = raw.trim().replace(Regex("[\\r\\n\\t]+"), " ").take(64).trim()
        return cleaned.ifEmpty { "Imported Mod" }
    }

    private fun stripExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    private fun baseName(path: String): String {
        val slash = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
        return if (slash >= 0) path.substring(slash + 1) else path
    }

    private fun saveStateAndXml(filesDir: File, state: State) {
        val root = overlayRoot(filesDir)
        check(root.isDirectory || root.mkdirs()) { "Retro Rewind mod storage could not be created." }
        val json = JSONObject()
            .put("schema", 1)
            .put("enabled", state.enabled)
            .put(
                "mods",
                JSONArray().apply {
                    for (mod in state.mods) {
                        put(
                            JSONObject()
                                .put("id", mod.id)
                                .put("name", mod.name)
                                .put("enabled", mod.enabled)
                                .put("files", mod.files)
                                .put("bytes", mod.bytes)
                                .put("hasDisc", mod.hasDisc)
                                .put("hasByName", mod.hasByName)
                                .put("configVersion", mod.configVersion),
                        )
                    }
                },
            )
        writeAtomicUtf8(manifestFile(filesDir), json.toString(2) + "\n")
        writeGeneratedXml(filesDir, state)
    }

    private fun writeGeneratedXml(filesDir: File, state: State) {
        val xmlFile = generatedXmlFile(filesDir)
        xmlFile.parentFile?.mkdirs()
        writeAtomicUtf8(xmlFile, renderRiivolutionXml(state))
    }

    private fun syncConfigOverlayRoot(filesDir: File, attach: Boolean) {
        val file = configFile(filesDir)
        if (!attach && !file.isFile) return
        file.parentFile?.mkdirs()
        val original = if (file.isFile) file.readText(Charsets.UTF_8) else ""
        val updated = withOverlayRoot(original, attach)
        if (updated == original) return
        writeAtomicUtf8(file, updated)
    }

    private fun writeAtomicUtf8(file: File, text: String) {
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(text.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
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
                    require(state.entries <= MAX_FILES_PER_MOD) {
                        "This mod exceeds KartPad's limit of $MAX_FILES_PER_MOD files."
                    }
                    val raw = entry.name.replace('\\', '/').trimEnd('/')
                    if (raw.isEmpty() || entry.isDirectory) {
                        drainBounded(zip, state)
                        continue
                    }
                    val rawParts = raw.split('/')
                    if (rawParts.any { it.isBlank() || it == "." || it == ".." || '\u0000' in it }) {
                        throw IllegalArgumentException("The mod archive contains an unsafe file name.")
                    }
                    if (rawParts.any { it.equals("__MACOSX", ignoreCase = true) || it.startsWith("._") }) {
                        drainBounded(zip, state)
                        continue
                    }
                    val filename = rawParts.last()
                    if (isCodePatchFile(filename)) {
                        throw IllegalArgumentException(CODE_MOD_UNSUPPORTED)
                    }
                    if (filename.lowercase(Locale.ROOT).endsWith(".xml")) {
                        val xmlText = readBoundedUtf8(zip, MAX_XML_SCAN_BYTES, state)
                        if (xmlContainsMemoryPatch(xmlText)) {
                            throw IllegalArgumentException(CODE_MOD_UNSUPPORTED)
                        }
                        state.skipped += 1
                        continue
                    }
                    if (!isSupportedAssetFile(filename)) {
                        drainBounded(zip, state)
                        state.skipped += 1
                        continue
                    }
                    val classified = classifyAssetPath(rawParts)
                        ?: throw IllegalArgumentException("The mod archive contains an unsafe file path.")
                    stageStream(staging, classified, zip, state)
                    if (state.files % 32 == 0) {
                        progress("Checking and copying mod files… ${state.files} items")
                    }
                }
            }
        } catch (error: IOException) {
            if (error is ZipException || error is EOFException) {
                throw IllegalArgumentException(
                    "The mod zip is damaged or incomplete. Copy it to the phone again and retry.",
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
        require(depth < MAX_DEPTH) { "The selected mod folder is nested too deeply." }
        for (child in navigator.children(folderId)) {
            state.entries += 1
            require(state.entries <= MAX_FILES_PER_MOD) {
                "This mod exceeds KartPad's limit of $MAX_FILES_PER_MOD files."
            }
            if (child.name.isBlank() || child.name == "." || child.name == ".." ||
                '/' in child.name || '\\' in child.name || '\u0000' in child.name
            ) {
                throw IllegalArgumentException("The selected mod folder contains an unsafe file name.")
            }
            if (child.name.equals("__MACOSX", ignoreCase = true) || child.name.startsWith("._")) {
                continue
            }
            val rawParts = prefix + child.name
            if (child.directory) {
                copyTree(navigator, child.id, rawParts, staging, depth + 1, state, progress)
            } else {
                if (isCodePatchFile(child.name)) {
                    throw IllegalArgumentException(CODE_MOD_UNSUPPORTED)
                }
                if (child.name.lowercase(Locale.ROOT).endsWith(".xml")) {
                    val xmlText = navigator.open(child).use { readBoundedUtf8(it, MAX_XML_SCAN_BYTES, state) }
                    if (xmlContainsMemoryPatch(xmlText)) {
                        throw IllegalArgumentException(CODE_MOD_UNSUPPORTED)
                    }
                    state.skipped += 1
                    continue
                }
                if (!isSupportedAssetFile(child.name)) {
                    state.skipped += 1
                    continue
                }
                val classified = classifyAssetPath(rawParts)
                    ?: throw IllegalArgumentException("The selected mod folder contains an unsafe file path.")
                navigator.open(child).use { input ->
                    stageStream(staging, classified, input, state)
                }
                if (state.files % 32 == 0) {
                    progress("Checking and copying mod files… ${state.files} items")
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
            require(state.decompressedBytes <= MAX_MOD_BYTES) {
                "This mod exceeds KartPad's 2 GB import limit."
            }
        }
    }

    private fun readBoundedUtf8(input: InputStream, limit: Int, state: ImportState): String {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            state.decompressedBytes += read
            require(total <= limit) {
                "An XML file in this mod exceeds KartPad's size limit."
            }
            require(state.decompressedBytes <= MAX_MOD_BYTES) {
                "This mod exceeds KartPad's 2 GB import limit."
            }
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun stageStream(
        staging: File,
        classified: ClassifiedPath,
        input: InputStream,
        state: ImportState,
    ) {
        require(state.files + 1 <= MAX_FILES_PER_MOD) {
            "This mod exceeds KartPad's limit of $MAX_FILES_PER_MOD files."
        }
        val bucketDir = File(staging, classified.bucket.folder)
        val target = File(bucketDir, classified.relativeParts.joinToString("/"))
        val stagingCanonical = staging.toPath().toAbsolutePath().normalize()
        val targetNormalized = target.toPath().toAbsolutePath().normalize()
        require(targetNormalized.startsWith(stagingCanonical) && targetNormalized != stagingCanonical) {
            "Unsafe mod file path."
        }
        target.parentFile?.let { parent ->
            check(parent.isDirectory || parent.mkdirs()) { "A mod staging folder could not be created." }
        }
        val config = configName(target.name)
        if (config != null) require(!target.exists()) { "Duplicate $config in this mod." }
        var fileBytes = 0L
        FileOutputStream(target).use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                fileBytes += read
                state.decompressedBytes += read
                require(config == null || fileBytes <= 1024 * 1024) { "$config exceeds the 1 MB config limit." }
                require(fileBytes <= MAX_FILE_BYTES) {
                    "A file in this mod exceeds KartPad's 256 MB per-file limit."
                }
                require(state.bytes + fileBytes <= MAX_MOD_BYTES && state.decompressedBytes <= MAX_MOD_BYTES) {
                    "This mod exceeds KartPad's 2 GB import limit."
                }
                out.write(buffer, 0, read)
            }
        }
        if (config != null) {
            val pack = File(staging.parentFile, "RetroRewind/${RetroRewindRelease.ROOT}")
            val version = File(pack, "version.txt")
            require(version.isFile && version.readText().trim() == RetroRewindRelease.PACK_VERSION) {
                "Install the matching Retro Rewind pack before importing $config."
            }
            require(nativeConfigTextMatches(File(pack, "Binaries/$config").path, target.path)) {
                "$config must be a text-only edit of the installed Retro Rewind config."
            }
            state.configVersion = RetroRewindRelease.PACK_VERSION
        }
        state.files += 1
        state.bytes += fileBytes
        if (classified.bucket == TargetBucket.DISC) state.hasDisc = true else state.hasByName = true
    }

    private fun commitStagedMod(
        filesDir: File,
        staging: File,
        modName: String,
        state: ImportState,
    ): ImportResult {
        if (state.files == 0) {
            throw IllegalArgumentException(
                "No supported Mario Kart Wii asset override files (.szs, .brstm, .bmg, .breff, etc.) were found.",
            )
        }
        val packs = packsDir(filesDir)
        check(packs.isDirectory || packs.mkdirs()) { "The Retro Rewind mods folder could not be created." }
        val modId = "mod-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val destination = File(packs, modId)
        try {
            Files.move(
                staging.toPath(),
                destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(staging.toPath(), destination.toPath())
        }
        val entry = ModEntry(
            id = modId,
            name = modName,
            enabled = true,
            files = state.files,
            bytes = state.bytes,
            hasDisc = state.hasDisc,
            hasByName = state.hasByName,
            configVersion = state.configVersion,
        )
        val current = loadState(filesDir)
        val updated = current.copy(
            enabled = true,
            mods = current.mods + entry,
        )
        try {
            saveStateAndXml(filesDir, updated)
        } catch (error: Throwable) {
            destination.deleteRecursively()
            throw error
        }
        return ImportResult(entry, state.skipped)
    }

    private class ImportState(
        var entries: Int = 0,
        var files: Int = 0,
        var skipped: Int = 0,
        var bytes: Long = 0L,
        var decompressedBytes: Long = 0L,
        var hasDisc: Boolean = false,
        var hasByName: Boolean = false,
        var configVersion: String = "",
    )

    private data class TreeNode(val id: String, val name: String, val mime: String) {
        val directory: Boolean get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
    }

    private class TreeNavigator(private val resolver: ContentResolver, private val tree: Uri) {
        val treeRoot: String = DocumentsContract.getTreeDocumentId(tree)

        fun rootDisplayName(): String? {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, treeRoot)
            return runCatching {
                resolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name: String? = cursor.getString(0)
                        name?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                }
            }.getOrNull()
        }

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
            } ?: throw IllegalArgumentException("The selected mod folder could not be read.")
            return result
        }

        fun open(node: TreeNode): InputStream = resolver.openInputStream(
            DocumentsContract.buildDocumentUriUsingTree(tree, node.id),
        ) ?: throw IllegalArgumentException("A selected mod file could not be opened.")
    }
}
