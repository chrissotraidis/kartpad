package dev.kartpad.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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
    val xmlOut = File(args[1])
    root.deleteRecursively()
    root.mkdirs()

    // Seed existing Retro Rewind music & save files to prove they are never modified.
    val musicSentinel = File(root, "KartPad/RetroRewind/RetroRewind6/MyStuff/104_N.brstm").apply {
        parentFile.mkdirs()
        writeBytes(byteArrayOf('R'.code.toByte(), 'S'.code.toByte(), 'T'.code.toByte(), 'M'.code.toByte(), 1, 2, 3, 4))
    }
    val saveSentinel = File(root, "KartPad/RetroRewind/riivolution/save/RetroWFC/RMCP/rksys.dat").apply {
        parentFile.mkdirs()
        writeText("retro-save-sentinel")
    }
    val configFile = KartPadRetroRewindMods.configFile(root).apply {
        parentFile.mkdirs()
        writeText("[paths]\ndvd_root = \"GameData\"\nretro_rewind_root = \"RetroRewind/RetroRewind6\"\n")
    }

    // 1. Default state is empty & disabled.
    check(!KartPadRetroRewindMods.loadState(root).enabled)
    check(KartPadRetroRewindMods.menuDetail(root) == "Off")

    // 2. Import flat CT-MKWii/Mods / My Stuff style character & HUD override ZIP, including
    // Retro Rewind custom character slot layouts, .silent markers, and suffixed voices (#617).
    val flatModZip = zipBytes(
        listOf(
            "CT-MKWii/Mods/fk_kart-allkart.szs" to "szs-kart".toByteArray(),
            "CT-MKWii/Mods/fk-8.brres" to "brres-slot".toByteArray(),
            "CT-MKWii/Mods/Character/Driver/fk-9.brres" to "brres-char".toByteArray(),
            "CT-MKWii/Mods/Character/Sound/GRP_VO_FK-8.brwsd.funky" to "voice".toByteArray(),
            "CT-MKWii/Mods/Character/Sound/fk-8.silent" to byteArrayOf(0),
            "CT-MKWii/Mods/Scene/UI/Race_E.szs" to "szs-hud".toByteArray(),
            "CT-MKWii/Mods/README.txt" to "install notes".toByteArray(),
            "__MACOSX/._fk_kart-allkart.szs" to "mac-meta".toByteArray(),
        ),
    )
    val mod1 = KartPadRetroRewindMods.importFileStream(root, "CustomFunkyHUD.zip", ByteArrayInputStream(flatModZip))
    check(mod1.mod.files == 6) { "Expected 6 asset files, got ${mod1.mod.files}" }
    check(mod1.skipped == 1) { "Expected 1 skipped README.txt, got ${mod1.skipped}" }
    check(mod1.mod.hasByName && mod1.mod.hasDisc)
    check(File(root, "KartPad/RetroRewindMods/packs/${mod1.mod.id}/byname/fk_kart-allkart.szs").isFile)
    check(File(root, "KartPad/RetroRewindMods/packs/${mod1.mod.id}/byname/fk-8.brres").isFile)
    check(File(root, "KartPad/RetroRewindMods/packs/${mod1.mod.id}/disc/Scene/Model/Driver/fk-9.brres").isFile)
    check(File(root, "KartPad/RetroRewindMods/packs/${mod1.mod.id}/disc/sound/GRP_VO_FK-8.brwsd.funky").isFile)
    check(File(root, "KartPad/RetroRewindMods/packs/${mod1.mod.id}/disc/sound/fk-8.silent").isFile)
    check(File(root, "KartPad/RetroRewindMods/packs/${mod1.mod.id}/disc/Scene/UI/Race_E.szs").isFile)

    // 3. Import second single-file asset mod (.szs).
    val mod2 = KartPadRetroRewindMods.importFileStream(
        root,
        "MenuSingle.szs",
        ByteArrayInputStream("szs-menu".toByteArray()),
    )
    check(mod2.mod.files == 1 && mod2.mod.hasByName && !mod2.mod.hasDisc)

    val loaded = KartPadRetroRewindMods.loadState(root)
    check(loaded.enabled && loaded.mods.size == 2 && loaded.enabledCount == 2)
    check(KartPadRetroRewindMods.menuDetail(root) == "On · 2 of 2 mods")

    // 4. Reject executable code mods (.pul, .dol, .rel, .gct, and Riivolution <memory> XML) cleanly.
    val codeCases = listOf(
        "ItemFever.zip" to zipBytes(listOf("Binaries/Code.pul" to byteArrayOf(1, 2), "Scene/UI/Race.szs" to byteArrayOf(3))),
        "DolMod.zip" to zipBytes(listOf("sys/main.dol" to byteArrayOf(1))),
        "RelMod.zip" to zipBytes(listOf("rel/StaticR.rel" to byteArrayOf(1))),
        "GeckoMod.zip" to zipBytes(listOf("codes/RMCP01.gct" to byteArrayOf(1))),
        "XmlMemoryMod.zip" to zipBytes(
            listOf(
                "riivolution/Mod.xml" to """<wiidisc version="1"><patch id="p"><memory offset="0x80001800" value="60000000"/></patch></wiidisc>""".toByteArray(),
                "Race/Kart/fk_kart-allkart.szs" to byteArrayOf(1),
            ),
        ),
    )
    for ((name, bytes) in codeCases) {
        var rejected = false
        try {
            KartPadRetroRewindMods.importFileStream(root, name, ByteArrayInputStream(bytes))
        } catch (error: IllegalArgumentException) {
            rejected = error.message?.contains("code patches") == true
        }
        check(rejected) { "Expected executable code mod $name to be rejected honestly" }
    }
    // Existing mods untouched after rejections.
    check(KartPadRetroRewindMods.loadState(root).mods.size == 2)

    // 5. Path traversal and corrupt ZIP rejected cleanly.
    var rejectedTraversal = false
    try {
        KartPadRetroRewindMods.importFileStream(
            root,
            "traversal.zip",
            ByteArrayInputStream(zipBytes(listOf("../escape.szs" to byteArrayOf(1)))),
        )
    } catch (_: IllegalArgumentException) {
        rejectedTraversal = true
    }
    check(rejectedTraversal)

    // 6. Launch sync attaches overlay_roots ONLY for retro_rewind, and removes it for base (Original).
    KartPadRetroRewindMods.syncForLaunch(root, "retro_rewind")
    val retroConfig = configFile.readText()
    check("""overlay_roots = ["RetroRewindMods"]""" in retroConfig)
    check("""dvd_root = "GameData"""" in retroConfig)
    check("""retro_rewind_root = "RetroRewind/RetroRewind6"""" in retroConfig)
    val generatedXml = KartPadRetroRewindMods.generatedXmlFile(root)
    check(generatedXml.isFile)
    // Export generated XML for C++ RiivolutionContract parser verification.
    xmlOut.writeText(generatedXml.readText())

    KartPadRetroRewindMods.syncForLaunch(root, "base")
    val baseConfig = configFile.readText()
    check("RetroRewindMods" !in baseConfig)
    check("""dvd_root = "GameData"""" in baseConfig)

    // 7. Per-mod toggle, master toggle, single removal, and removeAll.
    KartPadRetroRewindMods.setModEnabled(root, mod2.mod.id, false)
    check(KartPadRetroRewindMods.loadState(root).enabledCount == 1)
    KartPadRetroRewindMods.setMasterEnabled(root, false)
    KartPadRetroRewindMods.syncForLaunch(root, "retro_rewind")
    check("RetroRewindMods" !in configFile.readText())

    KartPadRetroRewindMods.removeMod(root, mod1.mod.id)
    check(KartPadRetroRewindMods.loadState(root).mods.size == 1)

    val removedAll = KartPadRetroRewindMods.removeAll(root)
    check(removedAll == 1)
    check(KartPadRetroRewindMods.loadState(root).mods.isEmpty())
    check(!KartPadRetroRewindMods.overlayRoot(root).exists())

    if (args.size == 3) {
        System.load(args[2])
        val original = File(root.parentFile, "original.pul").readBytes()
        val edited = File(root.parentFile, "edited.pul").readBytes()
        val pack = File(root, "KartPad/RetroRewind/${RetroRewindRelease.ROOT}")
        val binaries = File(pack, "Binaries").apply { mkdirs() }
        File(pack, "version.txt").writeText(RetroRewindRelease.PACK_VERSION)
        fun add(name: String, data: ByteArray) =
            KartPadRetroRewindMods.importFileStream(root, name, data.inputStream()).mod
        for (name in listOf("ConfigRT.pul", "ConfigCT.pul", "ConfigBT.pul")) {
            val installed = File(binaries, name).apply { writeBytes(original) }
            val mod = if (name == "ConfigRT.pul") add(name, edited)
                      else add("names.zip", zipBytes(listOf("wrapper/Binaries/${name.lowercase()}" to edited)))
            check(mod.hasDisc && !mod.hasByName)
            val staged = File(KartPadRetroRewindMods.packsDir(root), "${mod.id}/disc/Binaries/$name")
            check(staged.readBytes().contentEquals(edited))
            check(installed.readBytes().contentEquals(original))
        }
        val manifest = KartPadRetroRewindMods.manifestFile(root)
        val before = manifest.readText()
        val entry = "Binaries/ConfigRT.pul"
        val failures = listOf(
            "Code.pul" to edited, "Loader.pul" to edited, "Other.pul" to edited,
            "ConfigRT.pul" to byteArrayOf(1), "ConfigRT.pul" to ByteArray(1024 * 1024 + 1),
            "mixed.zip" to zipBytes(listOf("Race/a.szs" to edited, entry to byteArrayOf(1))),
            "duplicate.zip" to zipBytes(listOf(entry to edited, "ConfigRT.pul" to original)),
        )
        for ((name, bytes) in failures) {
            check(runCatching { add(name, bytes) }.exceptionOrNull() is IllegalArgumentException)
            check(manifest.readText() == before)
        }
        manifest.writeText(before.replace(RetroRewindRelease.PACK_VERSION, "old-pack"))
        val stale = KartPadRetroRewindMods.loadState(root)
        check(stale.mods.size == 3 && stale.enabledCount == 0)
        check(runCatching { KartPadRetroRewindMods.setModEnabled(root, stale.mods.first().id, true) }.isFailure)
        KartPadRetroRewindMods.syncForLaunch(root, "retro_rewind")
        check("RetroRewindMods" !in configFile.readText())
    }

    // Existing Retro Rewind music & saves untouched.
    check(musicSentinel.readBytes().size == 8)
    check(saveSentinel.readText() == "retro-save-sentinel")
}
