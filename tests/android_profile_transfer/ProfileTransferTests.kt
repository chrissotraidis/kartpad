package dev.kartpad.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private fun makeValidSave(seed: Int): ByteArray {
    val data = ByteArray(KartPadSaveStorage.SAVE_BYTES)
    "RKSD0006".toByteArray(Charsets.US_ASCII).copyInto(data, 0)
    data[0x100] = seed.toByte()
    data[0x200] = (seed * 7).toByte()
    val crc = CRC32().apply { update(data, 0, 0x27ffc) }.value
    ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN).putInt(0x27ffc, crc.toInt())
    KartPadSaveStorage.validate(data)
    return data
}

private fun makeValidMiiDb(seed: Int): ByteArray {
    val db = ByteArray(779_968)
    "RNOD".toByteArray(Charsets.US_ASCII).copyInto(db, 0)
    db[0x20] = seed.toByte()
    var crc = 0
    for (i in 0 until 0x1F1DE) {
        crc = crc xor ((db[i].toInt() and 0xff) shl 8)
        repeat(8) {
            crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x1021) and 0xffff else (crc shl 1) and 0xffff
        }
    }
    db[0x1F1DE] = ((crc ushr 8) and 0xff).toByte()
    db[0x1F1DF] = (crc and 0xff).toByte()
    check(KartPadMiiStorage.isValidDatabase(db))
    return db
}

private fun makeValidRatingV2(profileId: Int, vr: Int, br: Int, withPending: Boolean = true): ByteArray {
    val size = if (withPending) KartPadRatingCompanion.V2_PENDING_BYTES else KartPadRatingCompanion.V2_BASE_BYTES
    val data = ByteArray(size)
    val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
    buf.putInt(0, 0x52525254)
    buf.putShort(4, 2)
    buf.putShort(6, 100)
    buf.putInt(8, profileId)
    buf.putInt(12, vr)
    buf.putInt(16, br)
    KartPadRatingCompanion.validate(data)
    return data
}

private fun makeValidRatingV1(profileId: Int, vr: Float, br: Float): ByteArray {
    val data = ByteArray(KartPadRatingCompanion.V1_TAIL_BYTES)
    val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
    buf.putInt(0, 0x52525254)
    buf.putShort(4, 1)
    buf.putShort(6, 100)
    buf.putInt(8, profileId)
    buf.putFloat(12, vr)
    buf.putFloat(16, br)
    buf.putInt(20, 1)
    KartPadRatingCompanion.validate(data)
    return data
}

private fun makeValidFriendList(seed: Byte): ByteArray =
    ByteArray(KartPadRatingCompanion.FRIEND_LIST_BYTES) { seed }

private fun writeComponent(root: File, key: String, bytes: ByteArray) {
    val rel = KartPadProfileTransfer.COMPONENT_PATHS.getValue(key)
    val f = File(root, "KartPad/$rel")
    f.parentFile?.mkdirs()
    f.writeBytes(bytes)
}

fun main() {
    val base = File(System.getProperty("java.io.tmpdir"), "kp-profile-test-${System.nanoTime()}")
    val devA = File(base, "deviceA").apply { mkdirs() }
    val devB = File(base, "deviceB").apply { mkdirs() }

    try {
        // Seed Device A with full profile (console serial + Miis + Original + Retro + Retro Separate + v2 Rating + Friend list).
        val settingA = KartPadProfileTransfer.encodeSettingTxtForTest("123456789")
        val miiA = makeValidMiiDb(11)
        val origA = makeValidSave(21)
        val retroA = makeValidSave(31)
        val retroSepA = makeValidSave(41)
        val ratingA = makeValidRatingV2(424242, 750_000, 620_000, withPending = true)
        val friendA = makeValidFriendList(0x3A)

        writeComponent(devA, "setting", settingA)
        writeComponent(devA, "mii", miiA)
        writeComponent(devA, "original", origA)
        writeComponent(devA, "retro_rewind", retroA)
        writeComponent(devA, "retro_rewind_separate", retroSepA)
        writeComponent(devA, "retro_rating", ratingA)
        writeComponent(devA, "retro_friend", friendA)

        // Seed Device B with different existing files to verify backup preservation.
        val settingB = KartPadProfileTransfer.encodeSettingTxtForTest("987654321")
        val origB = makeValidSave(99)
        writeComponent(devB, "setting", settingB)
        writeComponent(devB, "original", origB)

        // Export from Device A.
        val zipOut = ByteArrayOutputStream()
        val exportSummary = KartPadProfileTransfer.exportToStream(devA, zipOut, countryCode = "br")
        check(exportSummary.components.size == 7) { "expected 7 components, got ${exportSummary.components}" }
        check(exportSummary.country == "BR") { "expected BR country" }
        val bundleBytes = zipOut.toByteArray()

        // Conflicting pending state must refuse staging.
        check(runCatching {
            KartPadProfileTransfer.stageImportFromStream(devB, ByteArrayInputStream(bundleBytes), hasConflictingPending = true)
        }.isFailure) { "must reject conflicting pending" }

        // Stage onto Device B.
        val staged = KartPadProfileTransfer.stageImportFromStream(devB, ByteArrayInputStream(bundleBytes))
        check(staged.hasConsoleIdentity) { "expected console identity in staged summary" }
        check(staged.country == "BR") { "expected BR country in staged summary" }
        check(KartPadProfileTransfer.hasPending(devB)) { "expected hasPending true" }
        check(KartPadSaveStorage.hasPendingProfileTransfer(devB)) { "KartPadSaveStorage sees pending profile transfer" }

        // Live files on Device B must still be untouched before cold launch apply!
        check(File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["setting"]}").readBytes().contentEquals(settingB))
        check(File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["original"]}").readBytes().contentEquals(origB))

        // Cancel works cleanly, then re-stage.
        KartPadProfileTransfer.cancelPending(devB)
        check(!KartPadProfileTransfer.hasPending(devB))
        KartPadProfileTransfer.stageImportFromStream(devB, ByteArrayInputStream(bundleBytes))

        // Apply on cold launch.
        var restoredCountry: String? = null
        val err = KartPadProfileTransfer.applyPending(devB) { restoredCountry = it }
        check(err == null) { "applyPending failed: $err" }
        check(!KartPadProfileTransfer.hasPending(devB)) { "pending cleared after apply" }
        check(restoredCountry == "BR") { "restoredCountry=$restoredCountry" }

        // Verify byte-exact restoration on Device B.
        check(File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["setting"]}").readBytes().contentEquals(settingA))
        check(File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["mii"]}").readBytes().contentEquals(miiA))
        check(File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["original"]}").readBytes().contentEquals(origA))
        check(File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["retro_rewind"]}").readBytes().contentEquals(retroA))
        check(File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["retro_rewind_separate"]}").readBytes().contentEquals(retroSepA))
        check(File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["retro_rating"]}").readBytes().contentEquals(ratingA))
        check(File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["retro_friend"]}").readBytes().contentEquals(friendA))
        check(File(devB, "KartPad/NAND/.mkw_recompiled_managed_nand").isFile) { "managed NAND marker written" }

        // Exporting a legacy v1 rating from RetroRewind6/RRRating.pul migrates cleanly to 6.14 v2,
        // and importing a Retro save without retro_friend backs up and clears stale RRFriend.pul.
        val devLegacy = File(base, "deviceLegacy").apply { mkdirs() }
        writeComponent(devLegacy, "retro_rewind", retroA)
        val legacyRatingFile = File(devLegacy, "KartPad/${KartPadProfileTransfer.LEGACY_RATING_PATH}")
        legacyRatingFile.parentFile?.mkdirs()
        legacyRatingFile.writeBytes(makeValidRatingV1(424242, 8123.5f, 5400f))
        val legacyZipOut = ByteArrayOutputStream()
        val legacySummary = KartPadProfileTransfer.exportToStream(devLegacy, legacyZipOut)
        check(legacySummary.components == listOf("retro_rewind", "retro_rating"))
        KartPadProfileTransfer.stageImportFromStream(devB, ByteArrayInputStream(legacyZipOut.toByteArray()))
        check(KartPadProfileTransfer.applyPending(devB) == null)
        val migratedRating = File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["retro_rating"]}").readBytes()
        check(migratedRating.size == KartPadRatingCompanion.V2_BASE_BYTES)
        check(ByteBuffer.wrap(migratedRating).order(ByteOrder.BIG_ENDIAN).getInt(12) == 812350)
        check(!File(devB, "KartPad/${KartPadProfileTransfer.COMPONENT_PATHS["retro_friend"]}").exists()) {
            "stale RRFriend.pul must be cleared when importing Retro save without retro_friend"
        }

        // Verify pre-import backups of Device B's old setting + original save exist (plus legacy pass backup).
        val backups = File(devB, "KartPad/ProfileBackups").listFiles().orEmpty()
        check(backups.size == 2) { "expected 2 backup dirs, got ${backups.size}" }
        check(backups.any { File(it, "setting.before").let { f -> f.isFile && f.readBytes().contentEquals(settingB) } })
        check(backups.any { File(it, "original.before").let { f -> f.isFile && f.readBytes().contentEquals(origB) } })
        check(backups.any { File(it, "retro_friend.before").let { f -> f.isFile && f.readBytes().contentEquals(friendA) } })

        // Reject path traversal ZIP.
        val evilZip = ByteArrayOutputStream()
        ZipOutputStream(evilZip).use { z ->
            z.putNextEntry(ZipEntry("../evil.txt"))
            z.write("nope".toByteArray())
            z.closeEntry()
        }
        check(runCatching {
            KartPadProfileTransfer.stageImportFromStream(devB, ByteArrayInputStream(evilZip.toByteArray()))
        }.isFailure) { "must reject path traversal" }

        // Reject zeroed serial setting.txt.
        val badSerial = KartPadProfileTransfer.encodeSettingTxtForTest("000000000")
        check(runCatching { KartPadProfileTransfer.validateSettingTxt(badSerial) }.isFailure) { "must reject zero serial" }

        // Reject corrupt checksum in bundle.
        val tampered = bundleBytes.copyOf()
        tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 0xFF).toByte()
        check(runCatching {
            KartPadProfileTransfer.stageImportFromStream(devB, ByteArrayInputStream(tampered))
        }.isFailure) { "must reject tampered archive" }

        println("ProfileTransfer JVM tests passed.")
    } finally {
        base.deleteRecursively()
    }
}
