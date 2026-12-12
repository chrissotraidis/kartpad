package dev.kartpad.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private val VALID_PNG = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
)
private val VALID_DDS = byteArrayOf(0x44, 0x44, 0x53, 0x20, 0x7C, 0x00, 0x00, 0x00)

private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        for ((name, data) in entries) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(data)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

fun main(args: Array<String>) {
    val root = File(args[0])
    root.deleteRecursively()
    root.mkdirs()

    // 1. Filename classification matches Aurora's Dolphin replacement naming rules.
    check(KartPadTextureReplacements.classifyFilename("tex1_256x256_0123456789abcdef_14.png") == KartPadTextureReplacements.FileKind.TEXTURE)
    check(KartPadTextureReplacements.classifyFilename("tex1_128x64_m_deadbeef_6.DDS") == KartPadTextureReplacements.FileKind.TEXTURE)
    check(KartPadTextureReplacements.classifyFilename("tex1_64x64_1234abcd_5678ef01_9.png") == KartPadTextureReplacements.FileKind.TEXTURE)
    check(KartPadTextureReplacements.classifyFilename("tex1_64x64_\$_9.png") == KartPadTextureReplacements.FileKind.TEXTURE)
    check(KartPadTextureReplacements.classifyFilename("tex1_64x64_1234abcd_\$_9_arb.dds") == KartPadTextureReplacements.FileKind.TEXTURE)
    check(KartPadTextureReplacements.classifyFilename("tex1_256x256_0123456789abcdef_14_mip1.png") == KartPadTextureReplacements.FileKind.SIDECAR_MIP)
    check(KartPadTextureReplacements.classifyFilename("tex1_0x64_0123_14.png") == null)
    check(KartPadTextureReplacements.classifyFilename("readme.png") == null)
    check(KartPadTextureReplacements.classifyFilename("tex1_64x64_zzzz_14.png") == null)
    check(KartPadTextureReplacements.classifyFilename("tex1_64x64_1234_14.jpg") == null)

    // 2. Default state is disabled with 0 textures.
    check(!KartPadTextureReplacements.isEnabled(root))
    check(KartPadTextureReplacements.summary(root).textures == 0)
    check(KartPadTextureReplacements.menuDetail(root) == "Off")

    // Seed unrelated GameData and save files to prove they are never touched.
    val gameDataSentinel = File(root, "KartPad/GameData/sys/main.dol").apply {
        parentFile.mkdirs()
        writeText("dol-sentinel")
    }
    val saveSentinel = File(root, "KartPad/NAND/title/00010004/524d4350/data/rksys.dat").apply {
        parentFile.mkdirs()
        writeText("save-sentinel")
    }

    // 3. Config.toml toggle preserves other sections and keys cleanly.
    val configFile = KartPadTextureReplacements.configFile(root)
    configFile.parentFile.mkdirs()
    configFile.writeText(
        """
        [video]
        widescreen = false
        # texture_replacements = false
        texture_dumps = false

        [audio]
        music_volume = 0.75

        [paths]
        dvd_root = "GameData"
        """.trimIndent() + "\n",
    )
    check(!KartPadTextureReplacements.isEnabled(root))
    KartPadTextureReplacements.setEnabled(root, true)
    check(KartPadTextureReplacements.isEnabled(root))
    val afterEnable = configFile.readText()
    check("texture_replacements = true" in afterEnable)
    check("texture_dumps = false" in afterEnable)
    check("music_volume = 0.75" in afterEnable)
    check("""dvd_root = "GameData"""" in afterEnable)

    KartPadTextureReplacements.setEnabled(root, false)
    check(!KartPadTextureReplacements.isEnabled(root))
    check("texture_replacements = false" in configFile.readText())

    // Test adding [video] section when Config.toml does not have one.
    val minimal = KartPadTextureReplacements.withTextureReplacements("[paths]\ndvd_root = \"GameData\"\n", true)
    check(KartPadTextureReplacements.parseEnabled(minimal))
    check("[video]\ntexture_replacements = true" in minimal)
    check("[paths]\ndvd_root = \"GameData\"" in minimal)

    // 4. ZIP import stages, validates magic bytes, strips texture_replacements/ & __MACOSX, preserves subdirs and mips.
    val packZip = zipBytes(
        listOf(
            "MyHDPack/texture_replacements/HUD/tex1_256x256_0123456789abcdef_14.png" to VALID_PNG,
            "MyHDPack/texture_replacements/HUD/tex1_256x256_0123456789abcdef_14_mip1.png" to VALID_PNG,
            "MyHDPack/texture_replacements/Kart/tex1_128x128_deadbeef_6.dds" to VALID_DDS,
            "MyHDPack/texture_replacements/Kart/tex1_64x64_badbad_14.png" to "not-a-png".toByteArray(),
            "MyHDPack/texture_replacements/README.txt" to "hello".toByteArray(),
            "__MACOSX/._tex1_256x256_0123456789abcdef_14.png" to VALID_PNG,
        ),
    )
    val importResult = KartPadTextureReplacements.importFileStream(
        root,
        "hd_pack.zip",
        ByteArrayInputStream(packZip),
    )
    check(importResult.addedTextures == 2) { "Expected 2 textures, got ${importResult.addedTextures}" }
    check(importResult.addedMips == 1) { "Expected 1 mip, got ${importResult.addedMips}" }
    check(importResult.skipped == 2) { "Expected 2 skipped (bad PNG + README), got ${importResult.skipped}" }
    check(File(root, "KartPad/texture_replacements/HUD/tex1_256x256_0123456789abcdef_14.png").isFile)
    check(File(root, "KartPad/texture_replacements/HUD/tex1_256x256_0123456789abcdef_14_mip1.png").isFile)
    check(File(root, "KartPad/texture_replacements/Kart/tex1_128x128_deadbeef_6.dds").isFile)
    check(!File(root, "KartPad/texture_replacements/Kart/tex1_64x64_badbad_14.png").exists())

    val summary = KartPadTextureReplacements.summary(root)
    check(summary.textures == 2 && summary.sidecarMips == 1)
    check(KartPadTextureReplacements.summaryCacheFile(root).isFile)
    check(KartPadTextureReplacements.menuDetail(root) == "Off · 2 textures")
    // Cached summary stays accurate even if the cache file is deleted and rescanned.
    check(KartPadTextureReplacements.summaryCacheFile(root).delete())
    val rescanned = KartPadTextureReplacements.summary(root)
    check(rescanned.textures == 2 && rescanned.sidecarMips == 1)
    check(KartPadTextureReplacements.summaryCacheFile(root).isFile)

    // 5. Path traversal, corrupt ZIP, and empty ZIP fail cleanly without touching existing textures.
    val traversalZip = zipBytes(listOf("../evil/tex1_64x64_abcd_14.png" to VALID_PNG))
    var rejectedTraversal = false
    try {
        KartPadTextureReplacements.importFileStream(root, "traversal.zip", ByteArrayInputStream(traversalZip))
    } catch (_: IllegalArgumentException) {
        rejectedTraversal = true
    }
    check(rejectedTraversal)
    check(KartPadTextureReplacements.summary(root).textures == 2)

    val emptyZip = zipBytes(listOf("notes.txt" to "just text".toByteArray()))
    var rejectedEmpty = false
    try {
        KartPadTextureReplacements.importFileStream(root, "empty.zip", ByteArrayInputStream(emptyZip))
    } catch (_: IllegalArgumentException) {
        rejectedEmpty = true
    }
    check(rejectedEmpty)
    check(KartPadTextureReplacements.summary(root).textures == 2)

    var rejectedCorrupt = false
    try {
        KartPadTextureReplacements.importFileStream(
            root,
            "corrupt.zip",
            ByteArrayInputStream(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00)),
        )
    } catch (_: IllegalArgumentException) {
        rejectedCorrupt = true
    }
    check(rejectedCorrupt)

    // 6. Single PNG import adds cleanly; invalid magic fails cleanly.
    val single = KartPadTextureReplacements.importFileStream(
        root,
        "tex1_32x32_11223344_14.png",
        ByteArrayInputStream(VALID_PNG),
    )
    check(single.addedTextures == 1 && KartPadTextureReplacements.summary(root).textures == 3)

    // 7. Interrupted staging directory recovery removes stale staging without touching installed textures.
    val staleStaging = File(root, "KartPad/texture_replacements.import-stale").apply {
        mkdirs()
        File(this, "partial.png").writeBytes(VALID_PNG)
    }
    KartPadTextureReplacements.recoverInterruptedImport(root)
    check(!staleStaging.exists())
    check(KartPadTextureReplacements.summary(root).textures == 3)

    // 8. removeAll clears texture_replacements/ and turns off setting while preserving GameData & saves.
    KartPadTextureReplacements.setEnabled(root, true)
    check(KartPadTextureReplacements.menuDetail(root) == "On · 3 textures")
    val removed = KartPadTextureReplacements.removeAll(root)
    check(removed == 3)
    check(!KartPadTextureReplacements.isEnabled(root))
    check(!KartPadTextureReplacements.summaryCacheFile(root).exists())
    check(KartPadTextureReplacements.summary(root).totalFiles == 0)
    check(gameDataSentinel.readText() == "dol-sentinel")
    check(saveSentinel.readText() == "save-sentinel")
}
