"""Exercise Android GameManager active-gameplay hints (#554) and intentional-restart driver health (#104)."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "android/app/src/main/java/dev/kartpad/android"


class AndroidGameStateAndRestartTests(unittest.TestCase):
    def test_game_state_transitions_and_api_gating(self):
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

        with tempfile.TemporaryDirectory(prefix="kartpad-game-state-") as temporary:
            work = Path(temporary)
            stubs = {
                "GameStateStub.kt": '''package android.app
class GameState(val isLoading: Boolean, val mode: Int) {
 companion object {
  const val MODE_GAMEPLAY_INTERRUPTIBLE = 2
  const val MODE_GAMEPLAY_UNINTERRUPTIBLE = 3
 }
}
class GameManager {
 val history = mutableListOf<GameState>()
 fun setGameState(state: GameState) { history += state }
}
''',
                "ContextStub.kt": '''package android.content
class Context(private val gameManager: android.app.GameManager?) {
 @Suppress("UNCHECKED_CAST")
 fun <T> getSystemService(serviceClass: Class<T>): T? =
  if (serviceClass == android.app.GameManager::class.java) gameManager as T? else null
}
''',
                "BuildStub.kt": '''package android.os
object Build { object VERSION { var SDK_INT: Int = 35 } }
''',
                "LogStub.kt": '''package android.util
object Log {
 fun i(tag: String, msg: String): Int = 0
 fun w(tag: String, msg: String): Int = 0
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
                str(SOURCE / "KartPadGameState.kt"),
                str(ROOT / "tests/android_game_state/GameStateTests.kt"),
                *map(str, work.glob("*.kt")),
            ], capture_output=True, text=True)
            self.assertEqual(compile_result.returncode, 0, compile_result.stdout + compile_result.stderr)

            run_result = subprocess.run([
                java, "-cp", os.pathsep.join(map(str, [work / "tests.jar", dependencies[1]])),
                "dev.kartpad.android.GameStateTestsKt",
            ], capture_output=True, text=True)
            self.assertEqual(run_result.returncode, 0, run_result.stdout + run_result.stderr)

    def test_activity_wires_game_state_keep_screen_on_and_intentional_restart_driver_reset(self):
        activity = (SOURCE / "KartPadActivity.kt").read_text()
        report = (SOURCE / "KartPadReportContext.kt").read_text()

        # #554: GameManager state and FLAG_KEEP_SCREEN_ON are wired across lifecycle and menus.
        self.assertIn("KartPadGameState.phaseFor(", activity)
        self.assertIn("KartPadGameState.update(this, phase)", activity)
        self.assertIn("FLAG_KEEP_SCREEN_ON", activity)
        self.assertIn('"game_state"', report)

        # #104: Intentional restart to selector clears both graphics engine AND GPU driver start counters
        # so switching engines or games within 60s never falsely reverts a working Turnip driver.
        restart_idx = activity.index("private fun restartToGameSelector()")
        restart_body = activity[restart_idx:restart_idx + 400]
        self.assertIn("KartPadNativeRuntime.markStarted(filesDir)", restart_body)
        self.assertIn("KartPadGpuDriverSettings.markStarted(this)", restart_body)


if __name__ == "__main__":
    unittest.main()
