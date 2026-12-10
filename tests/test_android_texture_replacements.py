"""Exercise Android HD texture replacement storage, Config.toml wiring, and UI contract (#618)."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "android/app/src/main/java/dev/kartpad/android"


class AndroidTextureReplacementsTests(unittest.TestCase):
    def test_storage_validation_config_and_removal(self):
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
        )]
        if not java or not all(dependencies):
            self.skipTest("Requires Java and the project's cached Kotlin compiler")

        with tempfile.TemporaryDirectory(prefix="kartpad-hd-textures-") as temporary:
            work = Path(temporary)
            stubs = {
                "ContentResolver.kt": '''package android.content
abstract class ContentResolver {
 abstract fun openInputStream(uri: android.net.Uri): java.io.InputStream?
 fun query(uri: android.net.Uri, columns: Array<String>, selection: String?, args: Array<String>?, sort: String?): Cursor? = null
}
class Cursor : java.io.Closeable { fun moveToNext() = false; fun getString(index: Int) = ""; override fun close() {} }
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

            compile_result = subprocess.run([
                java, "-cp", os.pathsep.join(map(str, dependencies)),
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
                "-jvm-target", "17", "-classpath", str(dependencies[1]),
                "-d", str(work / "tests.jar"),
                str(SOURCE / "KartPadTextureReplacements.kt"),
                str(ROOT / "tests/android_textures/TextureReplacementTests.kt"),
                *map(str, work.glob("*.kt")),
            ], capture_output=True, text=True)
            self.assertEqual(compile_result.returncode, 0, compile_result.stdout + compile_result.stderr)

            run_result = subprocess.run([
                java, "-cp", os.pathsep.join(map(str, [work / "tests.jar", dependencies[1]])),
                "dev.kartpad.android.TextureReplacementTestsKt", str(work / "fixtures"),
            ], capture_output=True, text=True)
            self.assertEqual(run_result.returncode, 0, run_result.stdout + run_result.stderr)

    def test_activity_and_docs_wire_hd_texture_replacements(self):
        activity = (SOURCE / "KartPadActivity.kt").read_text()
        report = (SOURCE / "KartPadReportContext.kt").read_text()
        settings_doc = (ROOT / "docs/SETTINGS.md").read_text()

        self.assertIn('MenuRow("HD Textures…"', activity)
        self.assertIn("KartPadTextureReplacements.recoverInterruptedImport(filesDir)", activity)
        self.assertIn("Intent.ACTION_OPEN_DOCUMENT_TREE", activity)
        self.assertIn("KartPadTextureReplacements.setEnabled(filesDir", activity)
        self.assertIn("KartPadTextureReplacements.removeAll(filesDir)", activity)
        self.assertIn("texture_replacements_enabled", report)
        self.assertIn("HD Textures (Android)", settings_doc)


if __name__ == "__main__":
    unittest.main()
