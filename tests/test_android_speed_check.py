"""Exercise Android Surface.setFrameRate (#554/#566/#339) and one-tap Phone Speed Check (#339/#576/#609)."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "android/app/src/main/java/dev/kartpad/android"


class AndroidSpeedCheckAndSurfaceFrameRateTests(unittest.TestCase):
    def test_speed_check_and_surface_frame_rate_logic(self):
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

        with tempfile.TemporaryDirectory(prefix="kartpad-speed-check-") as temporary:
            work = Path(temporary)
            stubs = {
                "AndroidStubs.kt": '''package android.os
object Build {
 object VERSION { var SDK_INT: Int = 35 }
 object VERSION_CODES {
  const val R = 30
  const val S = 31
 }
}
''',
                "LogStub.kt": '''package android.util
object Log {
 fun i(tag: String, msg: String): Int = 0
 fun w(tag: String, msg: String): Int = 0
}
''',
                "ContextStub.kt": '''package android.content
open class Context
''',
                "SurfaceStub.kt": '''package android.view
class Surface(val valid: Boolean = true) {
 val calls = mutableListOf<Triple<Float, Int, Int>>()
 fun isValid(): Boolean = valid
 fun setFrameRate(frameRate: Float, compatibility: Int) {
  calls += Triple(frameRate, compatibility, -1)
 }
 fun setFrameRate(frameRate: Float, compatibility: Int, changeFrameRateStrategy: Int) {
  calls += Triple(frameRate, compatibility, changeFrameRateStrategy)
 }
 companion object {
  const val FRAME_RATE_COMPATIBILITY_FIXED_SOURCE = 1
  const val CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS = 0
 }
}
interface SurfaceHolder {
 val surface: Surface?
}
''',
                "SdlSurfaceStub.kt": '''package org.libsdl.app
import android.content.Context
import android.view.SurfaceHolder
open class SDLSurface(val context: Context) {
 open val holder: SurfaceHolder? = null
 open fun surfaceCreated(holder: SurfaceHolder) {}
 open fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
 open fun surfaceDestroyed(holder: SurfaceHolder) {}
}
''',
                "TouchSettingsStub.kt": '''package dev.kartpad.android
import android.content.Context
internal object KartPadTouchSettings {
 fun activeFrameInterpolationFps(context: Context): Int = 0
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
                str(SOURCE / "KartPadSurface.kt"),
                str(SOURCE / "KartPadSpeedCheck.kt"),
                str(ROOT / "tests/android_speed_check/SpeedCheckTests.kt"),
                *map(str, work.glob("*.kt")),
            ], capture_output=True, text=True)
            self.assertEqual(compile_result.returncode, 0, compile_result.stdout + compile_result.stderr)

            run_cp = os.pathsep.join([str(work / "tests.jar"), str(dependencies[1]), str(dependencies[5])])
            run_result = subprocess.run([
                java, "-cp", run_cp,
                "dev.kartpad.android.SpeedCheckTestsKt",
            ], capture_output=True, text=True)
            self.assertEqual(run_result.returncode, 0, run_result.stdout + run_result.stderr)

    def test_activity_wires_speed_check_and_surface_frame_rate(self):
        activity = (SOURCE / "KartPadActivity.kt").read_text()
        report = (SOURCE / "KartPadReportContext.kt").read_text()
        bug_template = (ROOT / ".github/ISSUE_TEMPLATE/bug_report.yml").read_text()

        self.assertIn("Check This Phone's Speed", activity)
        self.assertIn("KartPadSpeedCheck.evaluate(", activity)
        self.assertRegex(activity, r"refreshFrameRate\(")
        self.assertIn('"surface_frame_rate_hz"', report)
        self.assertIn("Check This Phone's Speed", bug_template)


if __name__ == "__main__":
    unittest.main()
