"""Exercise Android Retro Rewind asset mod manager and C++ Riivolution XML contract (#617)."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "android/app/src/main/java/dev/kartpad/android"
RIIVOLUTION_HEADER = ROOT / "vendor/runtimes/android/runtime/include/hle/riivolution_contract.h"


class AndroidRetroRewindModsTests(unittest.TestCase):
    def test_mod_storage_code_patch_rejection_and_riivolution_xml_contract(self):
        jdk = Path(os.environ.get("KARTPAD_TEST_JDK", str(ROOT / ".android-bootstrap/jdk-17.0.20.1+1/Contents/Home")))
        java = str(jdk / "bin/java") if (jdk / "bin/java").is_file() else shutil.which("java")
        cache = Path.home() / ".gradle/caches/modules-2/files-2.1"

        def jar(relative):
            return next((p for p in (cache / relative).glob("*/*.jar")
                         if not p.name.endswith(("-sources.jar", "-javadoc.jar"))), None)

        dependencies = [jar(p) for p in (
            "org.jetbrains.kotlin/kotlin-compiler-embeddable/2.2.21",
            "org.jetbrains.kotlin/kotlin-stdlib/2.2.21",
            "org.jetbrains/annotations/13.0",
            "org.jetbrains.kotlin/kotlin-reflect/2.2.0",
            "org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.8.0",
            "org.json/json/20240303",
        )]
        if not java or not all(dependencies):
            self.skipTest("Requires Java and the project's cached Kotlin compiler")

        with tempfile.TemporaryDirectory(prefix="kartpad-retro-mods-") as temporary:
            work = Path(temporary)
            stubs = {
                "ContentResolver.kt": '''package android.content
abstract class ContentResolver {
 abstract fun openInputStream(uri: android.net.Uri): java.io.InputStream?
 fun query(uri: android.net.Uri, columns: Array<String>, selection: String?, args: Array<String>?, sort: String?): Cursor? = null
}
class Cursor : java.io.Closeable { fun moveToFirst() = false; fun moveToNext() = false; fun getString(index: Int) = ""; override fun close() {} }
''',
                "Uri.kt": "package android.net\nclass Uri\n",
                "DocumentsContract.kt": '''package android.provider
object DocumentsContract {
 object Document { const val MIME_TYPE_DIR = "dir"; const val COLUMN_DOCUMENT_ID = "id"; const val COLUMN_DISPLAY_NAME = "name"; const val COLUMN_MIME_TYPE = "mime" }
 fun getTreeDocumentId(uri: android.net.Uri) = ""
 fun buildChildDocumentsUriUsingTree(uri: android.net.Uri, id: String) = uri
 fun buildDocumentUriUsingTree(uri: android.net.Uri, id: String) = uri
}
''',
                "AtomicFile.kt": '''package android.util
class AtomicFile(val baseFile: java.io.File) {
 fun startWrite() = java.io.FileOutputStream(baseFile)
 fun finishWrite(stream: java.io.FileOutputStream) { stream.close() }
 fun failWrite(stream: java.io.FileOutputStream) { stream.close() }
}
''',
            }
            for name, contents in stubs.items():
                (work / name).write_text(contents)

            compile_cp = os.pathsep.join(map(str, dependencies[:5]))
            runtime_cp = os.pathsep.join(map(str, [dependencies[1], dependencies[5]]))
            compile_result = subprocess.run([
                java, "-cp", compile_cp,
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
                "-jvm-target", "17", "-classpath", runtime_cp,
                "-d", str(work / "tests.jar"),
                str(SOURCE / "KartPadRetroRewindMods.kt"),
                str(SOURCE / "RetroRewindRelease.java"),
                str(ROOT / "tests/android_retro_mods/RetroRewindModsTests.kt"),
                *map(str, work.glob("*.kt")),
            ], capture_output=True, text=True)
            self.assertEqual(compile_result.returncode, 0, compile_result.stdout + compile_result.stderr)

            # Run the actual native validator through Kotlin, using only synthetic catalogs.
            cxx = os.environ.get("CXX", shutil.which("clang++") or shutil.which("g++"))
            native_args = []
            if cxx and (jdk / "include/jni.h").is_file() and sys.platform in ("darwin", "linux"):
                flags = [cxx, "-std=c++20", "-I", str(ROOT / "runtime/include")]
                helper = work / "config-test"
                subprocess.run(flags + [str(ROOT / "runtime/tests/retro_config_text_tests.cpp"),
                                        "-o", str(helper)], check=True)
                subprocess.run([str(helper), str(work)], check=True)
                library = work / "libconfig.so"
                subprocess.run(flags + ["-shared", "-fPIC", "-I", str(jdk / "include"),
                                        "-I", str(jdk / "include" / sys.platform),
                                        str(ROOT / "android/app/src/main/cpp/kartpad_retro_ghost_jni.cpp"),
                                        "-o", str(library)], check=True)
                native_args = [str(library)]
            xml_out = work / "generated-kartpad-mods.xml"
            run_result = subprocess.run([
                java, "-cp", os.pathsep.join([str(work / "tests.jar"), runtime_cp]),
                "dev.kartpad.android.RetroRewindModsTestsKt",
                str(work / "fixtures"), str(xml_out), *native_args,
            ], capture_output=True, text=True)
            self.assertEqual(run_result.returncode, 0, run_result.stdout + run_result.stderr)
            self.assertTrue(xml_out.is_file())

            # Verify the generated XML against the real C++ RiivolutionContract parser.
            if cxx and RIIVOLUTION_HEADER.is_file():
                probe_cpp = work / "riivo_probe.cpp"
                probe_cpp.write_text(r'''
#include <cassert>
#include <fstream>
#include <sstream>
#include <string>
#include "hle/riivolution_contract.h"

int main(int argc, char** argv) {
    assert(argc == 2);
    std::ifstream in(argv[1]);
    std::ostringstream ss;
    ss << in.rdbuf();
    auto disc = RiivolutionContract::ParseString(ss.str());
    assert(disc.has_value());
    assert(disc->IsValidForGame("RMCP01", std::nullopt, std::nullopt));
    auto patches = disc->GeneratePatches("RMCP01");
    assert(patches.size() == 2);
    // Mod 0 has disc/ and byname/ (mounted both by-name and under /patches create=true, #617).
    assert(patches[0].memoryPatches.empty());
    assert(patches[0].savegamePatches.empty());
    assert(patches[0].folderPatches.size() == 3);
    assert(patches[0].folderPatches[0].disc == "/");
    assert(patches[0].folderPatches[0].create == true);
    assert(patches[0].folderPatches[1].disc.empty());
    assert(patches[0].folderPatches[1].recursive == true);
    assert(patches[0].folderPatches[1].create == false);
    assert(patches[0].folderPatches[2].disc == "/patches");
    assert(patches[0].folderPatches[2].recursive == true);
    assert(patches[0].folderPatches[2].create == true);
    // Mod 1 has byname/ only (by-name + /patches create=true).
    assert(patches[1].memoryPatches.empty());
    assert(patches[1].folderPatches.size() == 2);
    assert(patches[1].folderPatches[0].disc.empty());
    assert(patches[1].folderPatches[1].disc == "/patches");
    assert(patches[1].folderPatches[1].create == true);
    return 0;
}
''')
                probe_bin = work / "riivo_probe"
                pugixml_dir = ROOT / "vendor/runtimes/android/runtime/third_party/pugixml"
                subprocess.run([
                    cxx, "-std=c++20", "-Wall", "-Wextra", "-Werror",
                    "-I", str(RIIVOLUTION_HEADER.parents[1]),
                    "-I", str(pugixml_dir),
                    str(probe_cpp), str(pugixml_dir / "pugixml.cpp"),
                    "-o", str(probe_bin),
                ], check=True)
                subprocess.run([str(probe_bin), str(xml_out)], check=True)

    def test_activity_and_docs_wire_retro_rewind_mods(self):
        activity = (SOURCE / "KartPadActivity.kt").read_text()
        report = (SOURCE / "KartPadReportContext.kt").read_text()
        settings_doc = (ROOT / "docs/SETTINGS.md").read_text()

        self.assertIn('MenuRow("Retro Rewind Mods…"', activity)
        self.assertIn("KartPadRetroRewindMods.syncForLaunch(filesDir, runtimeProfile)", activity)
        self.assertIn("KartPadRetroRewindMods.setMasterEnabled(filesDir", activity)
        self.assertIn("KartPadRetroRewindMods.removeAll(filesDir)", activity)
        self.assertIn("retro_rewind_mods_enabled", report)
        self.assertIn("Retro Rewind Mods", settings_doc)


if __name__ == "__main__":
    unittest.main()
