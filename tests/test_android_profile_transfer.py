"""Exercise Android full profile transfer (#234/#203): console identity, Miis, saves, ratings, and country."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "android/app/src/main/java/dev/kartpad/android"


class AndroidProfileTransferTests(unittest.TestCase):
    def test_profile_transfer_roundtrip_validation_and_backups(self):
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
            self.skipTest("Requires Java and the project's cached Kotlin compiler + org.json")

        with tempfile.TemporaryDirectory(prefix="kartpad-profile-transfer-") as temporary:
            work = Path(temporary)
            stubs = {
                "Stubs.kt": '''package dev.kartpad.android
import java.io.File
internal object KartPadAtomicFile {
 fun write(file: File, bytes: ByteArray) {
  file.parentFile?.mkdirs()
  file.writeBytes(bytes)
 }
 fun syncDirectory(file: File) {}
}
internal object KartPadIdentityStorage {
 val paths = linkedMapOf(
  "original" to "NAND/title/00010004/524d4350/data/rksys.dat",
  "retro_rewind" to "RetroRewind/riivolution/save/RetroWFC/RMCP/rksys.dat",
  "retro_rewind_separate" to "RetroRewind/riivolution/save/RetroWFC2/RMCP/rksys.dat",
  "mii" to "NAND/shared2/menu/FaceLib/RFL_DB.dat",
 )
 val titles = mapOf(
  "original" to "Original Mario Kart Wii",
  "retro_rewind" to "Retro Rewind",
  "retro_rewind_separate" to "Retro Rewind (Separate Save)",
  "mii" to "Mii",
 )
 fun hasPending(files: File) = false
}
internal object KartPadRatingStorage {
 fun hasPending(files: File) = false
 fun applyPending(files: File): String? = null
}
internal object KartPadFriendStorage {
 fun hasPending(files: File) = false
 fun applyPending(files: File): String? = null
 fun backupAndClearIfPresent(files: File) {}
}
''',
            }
            for name, contents in stubs.items():
                (work / name).write_text(contents)

            compile_cp = os.pathsep.join([str(dependencies[1]), str(dependencies[5])])
            compile_result = subprocess.run([
                java, "-cp", os.pathsep.join(map(str, dependencies)),
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
                "-jvm-target", "17", "-classpath", compile_cp,
                "-d", str(work / "tests.jar"),
                str(SOURCE / "KartPadSaveStorage.kt"),
                str(SOURCE / "KartPadMiiStorage.kt"),
                str(SOURCE / "KartPadRatingCompanion.kt"),
                str(SOURCE / "KartPadProfileTransfer.kt"),
                str(ROOT / "tests/android_profile_transfer/ProfileTransferTests.kt"),
                *map(str, work.glob("*.kt")),
            ], capture_output=True, text=True)
            self.assertEqual(compile_result.returncode, 0, compile_result.stdout + compile_result.stderr)

            run_cp = os.pathsep.join([str(work / "tests.jar"), str(dependencies[1]), str(dependencies[5])])
            run_result = subprocess.run([
                java, "-cp", run_cp,
                "dev.kartpad.android.ProfileTransferTestsKt",
            ], capture_output=True, text=True)
            self.assertEqual(run_result.returncode, 0, run_result.stdout + run_result.stderr)

    def test_activity_wires_profile_transfer_with_unique_request_codes(self):
        activity = (SOURCE / "KartPadActivity.kt").read_text()
        self.assertIn("KartPadProfileTransfer.applyPending(filesDir)", activity)
        self.assertIn("Transfer Full Profile…", activity)
        self.assertIn("REQUEST_EXPORT_PROFILE", activity)
        self.assertIn("REQUEST_IMPORT_PROFILE", activity)
        # Verify all REQUEST_* integer codes are unique.
        codes = re.findall(r"private const val (REQUEST_[A-Z0-9_]+)\s*=\s*([0-9_]+)", activity)
        values = [int(v.replace("_", "")) for _, v in codes]
        self.assertEqual(len(values), len(set(values)), f"Duplicate Android picker request codes: {codes}")


if __name__ == "__main__":
    unittest.main()
