package dev.kartpad.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/**
 * Full cross-device KartPad profile transfer (#234, #203).
 *
 * Exports and stages validated KartPad profile bundles containing the managed
 * console identity (`setting.txt`), Mii database (`RFL_DB.dat`), Original and
 * Retro Rewind saves (`rksys.dat`), Retro Rewind VR/BR ratings (`RRRating.pul`),
 * and optional Wii country code. Never includes game disc data or Wii keys.
 *
 * Imports are staged into `KartPad/PendingProfileTransfer/` and applied at the
 * next cold launch before SDL starts, preserving automatic pre-import backups in
 * `KartPad/ProfileBackups/<uuid>/`.
 */
internal object KartPadProfileTransfer {
    const val SCHEMA_VERSION = 1
    const val SETTING_BYTES = 256
    private const val MAX_ZIP_ENTRIES = 12
    private const val MAX_TOTAL_ZIP_ENTRIES = 64
    private const val MAX_TOTAL_UNCOMPRESSED_BYTES = 16L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 16 * 1024
    private const val SUPPORT_DIR = "KartPad"
    private const val PENDING_DIR = "PendingProfileTransfer"
    private const val BACKUPS_DIR = "ProfileBackups"
    private const val MANAGED_NAND_MARKER = "NAND/.mkw_recompiled_managed_nand"

    internal const val LEGACY_RATING_PATH = "NAND/shared2/Pulsar/RetroRewind6/RRRating.pul"

    internal val COMPONENT_PATHS = linkedMapOf(
        "setting" to "NAND/title/00000001/00000002/data/setting.txt",
        "mii" to "NAND/shared2/menu/FaceLib/RFL_DB.dat",
        "original" to "NAND/title/00010004/524d4350/data/rksys.dat",
        "retro_rewind" to "RetroRewind/riivolution/save/RetroWFC/RMCP/rksys.dat",
        "retro_rewind_separate" to "RetroRewind/riivolution/save/RetroWFC2/RMCP/rksys.dat",
        "retro_rating" to "NAND/shared2/Pulsar/RRRating/RRRating.pul",
        "retro_friend" to "NAND/shared2/Pulsar/RRFriend/RRFriend.pul",
    )

    internal val COMPONENT_LABELS = mapOf(
        "setting" to "Console identity (serial & region)",
        "mii" to "Mii database",
        "original" to "Original Mario Kart Wii save",
        "retro_rewind" to "Retro Rewind save",
        "retro_rewind_separate" to "Retro Rewind separate save",
        "retro_rating" to "Retro Rewind ratings (VR/BR)",
        "retro_friend" to "Retro Rewind friend list",
    )

    data class ExportSummary(
        val components: List<String>,
        val country: String?,
        val totalBytes: Long,
    )

    data class StagedSummary(
        val components: List<String>,
        val country: String?,
        val hasConsoleIdentity: Boolean,
    )

    private fun supportRoot(filesDir: File) = File(filesDir, SUPPORT_DIR)
    private fun pendingDir(filesDir: File) = File(supportRoot(filesDir), PENDING_DIR)
    private fun pendingManifest(filesDir: File) = File(pendingDir(filesDir), "manifest.json")
    private fun backupsRoot(filesDir: File) = File(supportRoot(filesDir), BACKUPS_DIR)
    private fun targetFile(filesDir: File, key: String) = File(supportRoot(filesDir), COMPONENT_PATHS.getValue(key))

    fun hasPending(filesDir: File): Boolean = pendingManifest(filesDir).isFile

    fun cancelPending(filesDir: File) {
        val dir = pendingDir(filesDir)
        if (dir.exists()) {
            check(dir.deleteRecursively()) { "Pending profile transfer could not be cancelled." }
        }
    }

    /** Export all valid present managed profile components into a portable ZIP stream. */
    fun exportToStream(
        filesDir: File,
        output: OutputStream,
        countryCode: String? = null,
        platform: String = "android",
    ): ExportSummary {
        val collected = linkedMapOf<String, ByteArray>()
        for ((key, _) in COMPONENT_PATHS) {
            val file = targetFile(filesDir, key)
            val bytes = when {
                file.isFile -> file.readBytes()
                key == "retro_rating" -> {
                    val legacy = File(supportRoot(filesDir), LEGACY_RATING_PATH)
                    if (legacy.isFile) KartPadRatingCompanion.normalizeToV2(legacy.readBytes()) else continue
                }
                else -> continue
            }
            validateComponent(key, bytes)
            collected[key] = if (key == "retro_rating") KartPadRatingCompanion.normalizeToV2(bytes) else bytes
        }
        require(collected.isNotEmpty()) {
            "No KartPad profile data exists yet. Start the game once to create a profile before exporting."
        }
        val normalizedCountry = countryCode?.trim()?.uppercase(Locale.ROOT)
            ?.takeIf { Regex("^[A-Z]{2}$").matches(it) }

        val filesJson = JSONObject()
        var totalBytes = 0L
        for ((key, bytes) in collected) {
            totalBytes += bytes.size.toLong()
            filesJson.put(
                key,
                JSONObject()
                    .put("path", COMPONENT_PATHS.getValue(key))
                    .put("size", bytes.size)
                    .put("sha256", sha256Hex(bytes)),
            )
        }
        val manifest = JSONObject()
            .put("schema", SCHEMA_VERSION)
            .put("platform", platform)
            .put("files", filesJson)
        if (normalizedCountry != null) {
            manifest.put("country", normalizedCountry)
        }
        val manifestBytes = manifest.toString(2).toByteArray(Charsets.UTF_8)

        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifestBytes)
            zip.closeEntry()
            for ((key, bytes) in collected) {
                zip.putNextEntry(ZipEntry(COMPONENT_PATHS.getValue(key)))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return ExportSummary(
            components = collected.keys.toList(),
            country = normalizedCountry,
            totalBytes = totalBytes,
        )
    }

    /** Validate a profile ZIP and stage it for the next cold launch without touching live files. */
    fun stageImportFromStream(
        filesDir: File,
        input: InputStream,
        hasConflictingPending: Boolean = false,
    ): StagedSummary {
        require(!hasConflictingPending && !hasPending(filesDir)) {
            "Restart KartPad to apply or cancel pending data changes before importing a profile."
        }
        val entries = readValidatedZip(input)
        val manifestBytes = entries["manifest.json"]
            ?: throw IllegalArgumentException("This file is not a KartPad profile backup (missing manifest.json).")
        require(manifestBytes.size <= MAX_MANIFEST_BYTES) { "Profile backup manifest is too large." }
        val manifest = runCatching { JSONObject(String(manifestBytes, Charsets.UTF_8)) }.getOrElse {
            throw IllegalArgumentException("Profile backup manifest is unreadable.")
        }
        require(manifest.optInt("schema", -1) == SCHEMA_VERSION) {
            "Unsupported KartPad profile backup version."
        }
        val filesObj = manifest.optJSONObject("files")
            ?: throw IllegalArgumentException("Profile backup manifest has no files list.")
        val country = manifest.optString("country", "").trim().uppercase(Locale.ROOT)
            .takeIf { Regex("^[A-Z]{2}$").matches(it) }

        val staged = linkedMapOf<String, ByteArray>()
        val allowedEntryNames = mutableSetOf("manifest.json")
        val keys = filesObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val expectedPath = COMPONENT_PATHS[key]
                ?: throw IllegalArgumentException("Profile backup contains an unsupported component: $key.")
            val meta = filesObj.optJSONObject(key)
                ?: throw IllegalArgumentException("Profile backup entry metadata is invalid for $key.")
            val manifestPath = meta.optString("path", "")
            val validPath = manifestPath == expectedPath ||
                (key == "retro_rating" && manifestPath == LEGACY_RATING_PATH)
            require(validPath) {
                "Profile backup path mismatch for $key."
            }
            val data = entries[manifestPath]
                ?: throw IllegalArgumentException("Profile backup is missing $manifestPath.")
            require(meta.optInt("size", -1) == data.size) {
                "Profile backup size mismatch for $key."
            }
            val expectedSha = meta.optString("sha256", "").lowercase(Locale.ROOT)
            require(Regex("^[0-9a-f]{64}$").matches(expectedSha) && sha256Hex(data) == expectedSha) {
                "Profile backup checksum mismatch for $key."
            }
            validateComponent(key, data)
            staged[key] = data
            allowedEntryNames += manifestPath
        }
        require(staged.isNotEmpty()) { "Profile backup contains no supported profile files." }

        // Ensure no unexpected extra files exist inside the archive.
        for (name in entries.keys) {
            require(name in allowedEntryNames) { "Profile backup contains an unexpected file: $name." }
        }

        val stagingTmp = File(supportRoot(filesDir), "$PENDING_DIR.tmp-${UUID.randomUUID()}")
        try {
            check(stagingTmp.mkdirs()) { "Profile staging directory could not be created." }
            for ((key, bytes) in staged) {
                KartPadAtomicFile.write(File(stagingTmp, "$key.bin"), bytes)
            }
            KartPadAtomicFile.write(File(stagingTmp, "manifest.json"), manifestBytes)
            val destination = pendingDir(filesDir)
            if (destination.exists()) check(destination.deleteRecursively())
            check(stagingTmp.renameTo(destination)) { "Profile staging could not be finalized." }
        } catch (error: Throwable) {
            stagingTmp.deleteRecursively()
            throw error
        }

        return StagedSummary(
            components = staged.keys.toList(),
            country = country,
            hasConsoleIdentity = staged.containsKey("setting"),
        )
    }

    /**
     * Apply a staged profile transfer before SDL starts, preserving full backups of
     * every existing file in `KartPad/ProfileBackups/<uuid>/`.
     */
    fun applyPending(
        filesDir: File,
        onCountryRestored: ((String) -> Unit)? = null,
    ): String? {
        val manifestFile = pendingManifest(filesDir)
        if (!manifestFile.isFile) return null
        return runCatching {
            require(manifestFile.length() in 1..MAX_MANIFEST_BYTES) { "Invalid staged profile manifest." }
            val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
            require(manifest.optInt("schema", -1) == SCHEMA_VERSION) { "Unsupported staged profile version." }
            val filesObj = manifest.getJSONObject("files")
            val dir = pendingDir(filesDir)

            val verified = linkedMapOf<String, ByteArray>()
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                require(COMPONENT_PATHS.containsKey(key)) { "Unsupported staged component: $key." }
                val meta = filesObj.getJSONObject(key)
                val bin = File(dir, "$key.bin")
                require(bin.isFile) { "Staged file missing for $key." }
                val bytes = bin.readBytes()
                require(bytes.size == meta.getInt("size")) { "Staged size mismatch for $key." }
                require(sha256Hex(bytes) == meta.getString("sha256").lowercase(Locale.ROOT)) {
                    "Staged checksum mismatch for $key."
                }
                validateComponent(key, bytes)
                verified[key] = bytes
            }
            require(verified.isNotEmpty()) { "Staged profile transfer is empty." }

            // Back up every existing live target before touching any file.
            val backupDir = File(backupsRoot(filesDir), UUID.randomUUID().toString())
            check(backupDir.mkdirs()) { "Profile backup directory could not be created." }
            for ((key, _) in verified) {
                val existing = targetFile(filesDir, key)
                if (existing.isFile) {
                    KartPadAtomicFile.write(File(backupDir, "$key.before"), existing.readBytes())
                }
            }
            val clearsStaleFriends = (verified.containsKey("retro_rewind") || verified.containsKey("retro_rewind_separate")) &&
                !verified.containsKey("retro_friend")
            val existingFriends = targetFile(filesDir, "retro_friend")
            if (clearsStaleFriends && existingFriends.isFile) {
                KartPadAtomicFile.write(File(backupDir, "retro_friend.before"), existingFriends.readBytes())
            }

            // Atomically write each verified component (migrating legacy v1 ratings to 6.14+ v2)
            // and retire PendingProfileTransfer inside one rollback-protected region.
            val managedMarker = File(supportRoot(filesDir), MANAGED_NAND_MARKER)
            var managedMarkerCreated = false
            val writtenKeys = mutableListOf<String>()
            var friendsCleared = false
            val retiredPendingDir = File(dir.parentFile, "PendingProfileTransfer.applied-${UUID.randomUUID()}")
            try {
                if (!managedMarker.exists() && (verified.containsKey("setting") || verified.containsKey("mii") || verified.containsKey("original"))) {
                    managedMarker.parentFile?.mkdirs()
                    KartPadAtomicFile.write(managedMarker, "managed\n".toByteArray(Charsets.UTF_8))
                    managedMarkerCreated = true
                }
                for ((key, bytes) in verified) {
                    val target = targetFile(filesDir, key)
                    target.parentFile?.mkdirs()
                    val outputBytes = if (key == "retro_rating") KartPadRatingCompanion.normalizeToV2(bytes) else bytes
                    KartPadAtomicFile.write(target, outputBytes)
                    writtenKeys.add(key)
                }
                if (clearsStaleFriends && existingFriends.isFile) {
                    check(existingFriends.delete()) { "Stale RRFriend.pul could not be cleared." }
                    friendsCleared = true
                }
                check(dir.renameTo(retiredPendingDir)) { "Staged profile directory could not be retired." }
            } catch (writeFailure: Throwable) {
                if (friendsCleared) {
                    val backupFriends = File(backupDir, "retro_friend.before")
                    if (backupFriends.isFile) {
                        runCatching { KartPadAtomicFile.write(existingFriends, backupFriends.readBytes()) }
                    }
                }
                for (key in writtenKeys.asReversed()) {
                    val target = targetFile(filesDir, key)
                    val backup = File(backupDir, "$key.before")
                    runCatching {
                        if (backup.isFile) {
                            KartPadAtomicFile.write(target, backup.readBytes())
                        } else if (target.exists()) {
                            target.delete()
                        }
                    }
                }
                if (managedMarkerCreated && managedMarker.exists()) {
                    runCatching { managedMarker.delete() }
                }
                throw writeFailure
            }

            runCatching { retiredPendingDir.deleteRecursively() }
            val country = manifest.optString("country", "").trim().uppercase(Locale.ROOT)
                .takeIf { Regex("^[A-Z]{2}$").matches(it) }
            if (country != null) {
                onCountryRestored?.invoke(country)
            }
            null
        }.getOrElse {
            "The pending profile transfer could not be applied safely. Existing saves, identity and backups were preserved."
        }
    }

    internal fun validateComponent(key: String, bytes: ByteArray) {
        when (key) {
            "setting" -> validateSettingTxt(bytes)
            "mii" -> require(KartPadMiiStorage.isValidDatabase(bytes)) {
                "The Mii database in this profile backup is invalid."
            }
            "original", "retro_rewind", "retro_rewind_separate" -> KartPadSaveStorage.validate(bytes)
            "retro_rating" -> KartPadRatingCompanion.validate(bytes)
            "retro_friend" -> KartPadRatingCompanion.validateFriendList(bytes)
            else -> throw IllegalArgumentException("Unsupported profile component: $key.")
        }
    }

    internal fun validateSettingTxt(bytes: ByteArray) {
        require(bytes.size == SETTING_BYTES) { "Console identity setting.txt must be exactly 256 bytes." }
        var key = 0x73b5dbfa
        val decoded = StringBuilder(SETTING_BYTES)
        for (byte in bytes) {
            if (byte == 0.toByte()) break
            decoded.append(((byte.toInt() and 0xff) xor (key and 0xff)).toChar())
            key = Integer.rotateLeft(key, 1)
        }
        val fields = linkedMapOf<String, String>()
        for (line in decoded.toString().split('\r', '\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                fields[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
            }
        }
        val serial = fields["SERNO"].orEmpty()
        require(Regex("^[0-9]{9}$").matches(serial) && serial != "000000000") {
            "Console identity setting.txt has an invalid serial number."
        }
        require(!fields["CODE"].isNullOrBlank() && !fields["AREA"].isNullOrBlank() && !fields["GAME"].isNullOrBlank()) {
            "Console identity setting.txt is missing required region fields."
        }
    }

    internal fun encodeSettingTxtForTest(
        serial: String,
        code: String = "LEH",
        area: String = "EUR",
        game: String = "EU",
    ): ByteArray {
        val text = "AREA=$area\r\nMODEL=RVL-001(EUR)\r\nDVD=0\r\nMPCH=0x7FFE\r\nCODE=$code\r\nSERNO=$serial\r\nVIDEO=PAL\r\nGAME=$game\r\n"
        val out = ByteArray(SETTING_BYTES)
        var key = 0x73b5dbfa
        for (i in text.indices) {
            out[i] = ((text[i].code and 0xff) xor (key and 0xff)).toByte()
            key = Integer.rotateLeft(key, 1)
        }
        return out
    }

    private fun readValidatedZip(input: InputStream): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        var totalBytes = 0L
        var fileCount = 0
        var totalEntries = 0
        val buf = ByteArray(8192)
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                totalEntries++
                require(totalEntries <= MAX_TOTAL_ZIP_ENTRIES) { "Profile backup contains too many files." }
                if (entry.isDirectory) {
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        totalBytes += n.toLong()
                        require(totalBytes <= MAX_TOTAL_UNCOMPRESSED_BYTES) {
                            "Profile backup exceeds the maximum allowed size."
                        }
                    }
                    zip.closeEntry()
                    continue
                }
                fileCount++
                require(fileCount <= MAX_ZIP_ENTRIES) { "Profile backup contains too many files." }
                val name = entry.name.replace('\\', '/')
                require(
                    name.isNotEmpty() &&
                        !name.startsWith("/") &&
                        !name.split('/').any { it == ".." || it == "." || it.isEmpty() },
                ) { "Profile backup contains an unsafe path." }
                val out = ByteArrayOutputStream()
                while (true) {
                    val n = zip.read(buf)
                    if (n < 0) break
                    totalBytes += n.toLong()
                    require(totalBytes <= MAX_TOTAL_UNCOMPRESSED_BYTES) {
                        "Profile backup exceeds the maximum allowed size."
                    }
                    out.write(buf, 0, n)
                }
                require(result.put(name, out.toByteArray()) == null) {
                    "Profile backup contains duplicate entry: $name."
                }
                zip.closeEntry()
            }
        }
        return result
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
