"""Exercise Android Vulkan & Driver Options submenu, display refresh matching, thermal scaling, and GPU driver curation."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "android/app/src/main/java/dev/kartpad/android"
CPP = ROOT / "android/app/src/main/cpp"


class AndroidVulkanDriverOptionsTests(unittest.TestCase):
    def test_vulkan_driver_options_behavior(self):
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

        with tempfile.TemporaryDirectory(prefix="kartpad-vulkan-opts-") as temporary:
            work = Path(temporary)
            stubs = {
                "AndroidOsStubs.kt": '''package android.os
object Build {
 object VERSION { var SDK_INT: Int = 35 }
 object VERSION_CODES {
  const val Q = 29
  const val R = 30
  const val S = 31
 }
}
object SystemClock {
 fun elapsedRealtime(): Long = 0L
}
class Looper { companion object { fun getMainLooper(): Looper = Looper() } }
open class HandlerThread(name: String) : Thread(name) {
 val looper: Looper = Looper()
 fun quitSafely(): Boolean = true
}
class Handler(val looper: Looper) {
 fun post(r: Runnable): Boolean = true
 fun postDelayed(r: Runnable, delayMs: Long): Boolean = true
 fun removeCallbacks(r: Runnable) {}
 fun removeCallbacksAndMessages(token: Any?) {}
}
class PowerManager {
 fun interface OnThermalStatusChangedListener {
  fun onThermalStatusChanged(status: Int)
 }
 fun getThermalHeadroom(forecastSeconds: Int): Float = Float.NaN
 fun addThermalStatusListener(listener: OnThermalStatusChangedListener) {}
 fun removeThermalStatusListener(listener: OnThermalStatusChangedListener) {}
}
''',
                "AndroidUtilStubs.kt": '''package android.util
import java.io.File
import java.io.FileOutputStream
object Log {
 fun i(tag: String, msg: String): Int = 0
 fun w(tag: String, msg: String): Int = 0
}
class AtomicFile(val baseFile: File) {
 private val tmp = File(baseFile.parentFile, baseFile.name + ".tmp")
 fun startWrite(): FileOutputStream = FileOutputStream(tmp)
 fun finishWrite(out: FileOutputStream) {
  out.close()
  if (baseFile.exists()) baseFile.delete()
  check(tmp.renameTo(baseFile)) { "rename failed" }
 }
 fun failWrite(out: FileOutputStream) {
  runCatching { out.close() }
  tmp.delete()
 }
}
''',
                "AndroidContextStubs.kt": '''package android.content
open class Context {
 open fun <T> getSystemService(serviceClass: Class<T>): T? = null
}
''',
                "AndroidAppStubs.kt": '''package android.app
import android.content.Context
import android.view.Display
import android.view.Window
import android.view.WindowManager
open class Activity : Context() {
 open val window: Window? = null
 open val display: Display? = null
 open val windowManager: WindowManager = WindowManager()
}
''',
                "AndroidViewStubs.kt": '''package android.view
class Display {
 data class Mode(val modeId: Int, val physicalWidth: Int, val physicalHeight: Int, val refreshRate: Float)
 var displayId: Int = 0
 var mode: Mode? = null
 var supportedModes: Array<Mode> = emptyArray()
}
class WindowManager {
 class LayoutParams {
  var preferredDisplayModeId: Int = 0
  var preferredRefreshRate: Float = 0f
 }
 val defaultDisplay: Display? = null
}
class Window {
 var attributes: WindowManager.LayoutParams = WindowManager.LayoutParams()
 var lastSustainedPerformance: Boolean? = null
 var throwOnSustained: Boolean = false
 fun setSustainedPerformanceMode(enable: Boolean) {
  if (throwOnSustained) throw UnsupportedOperationException("no power hal")
  lastSustainedPerformance = enable
 }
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
                str(SOURCE / "KartPadDisplayRefresh.kt"),
                str(SOURCE / "KartPadThermalScaler.kt"),
                str(SOURCE / "KartPadVulkanOptions.kt"),
                str(SOURCE / "KartPadPhoneAdvice.kt"),
                str(SOURCE / "KartPadGpuDriverCatalog.kt"),
                str(ROOT / "tests/android_vulkan_driver_options/VulkanDriverOptionsTests.kt"),
                *map(str, work.glob("*.kt")),
            ], capture_output=True, text=True)
            self.assertEqual(compile_result.returncode, 0, compile_result.stdout + compile_result.stderr)

            run_result = subprocess.run([
                java, "-cp", os.pathsep.join([str(work / "tests.jar"), str(dependencies[1])]),
                "dev.kartpad.android.VulkanDriverOptionsTestsKt",
            ], capture_output=True, text=True)
            self.assertEqual(run_result.returncode, 0, run_result.stdout + run_result.stderr)

    def test_vulkan_options_and_driver_wiring_contracts(self):
        activity = (SOURCE / "KartPadActivity.kt").read_text()
        driver = (SOURCE / "KartPadGpuDriverSettings.kt").read_text()
        jni = (CPP / "kartpad_runtime_settings_jni.cpp").read_text()
        fixture_jni = (CPP / "kartpad_runtime_settings_fixture_jni.cpp").read_text()
        report = (SOURCE / "KartPadReportContext.kt").read_text()

        # Activity exposes Vulkan & Driver Options submenu and wires refresh/thermal/pipeline controls.
        for expected in (
            "Vulkan & Driver Options",
            "Skip Unready Shaders",
            "Disable Wii Copy Filter",
            "Match Display Refresh Rate",
            "Sustained Performance",
            "Thermal Resolution Scaling",
            "Vulkan Shader Cache…",
            "nativeApplySkipUnreadyPipelines",
            "nativeApplyDisableCopyFilter",
            "KartPadDisplayRefresh.apply(",
            "KartPadThermalScaler.effectiveScale(",
        ):
            self.assertIn(expected, activity)

        # GPU driver picker has smart curation, remove driver, and post-install activation prompt.
        for expected in (
            "KartPadGpuDriverCatalog.curateSources",
            "KartPadGpuDriverCatalog.curateAssets",
            "fun removeDriver(",
            "Remove an Installed Driver…",
            "Clear Vulkan Driver Cache",
            "promptActivateInstalledDriver",
        ):
            self.assertIn(expected, driver)

        # Chooser Help, Character Graphics Test, Recommended for This Phone, and Report a Problem
        # all surface the Snapdragon GPU Driver (Turnip) fix so players don't hit dead ends.
        chooser = (SOURCE / "KartPadLaunchActivity.kt").read_text()
        char_dialog = (SOURCE / "KartPadCharacterGraphicsTestDialog.kt").read_text()
        advice_dialog = (SOURCE / "KartPadPhoneAdviceDialog.kt").read_text()
        report_activity = (SOURCE / "KartPadProblemReportActivity.kt").read_text()
        self.assertIn("GPU Driver (Fix Invisible Characters)…", chooser)
        self.assertIn("KartPadGpuDriverSettings.REQUEST_PICK_ZIP", chooser)
        self.assertIn("GPU Driver…", char_dialog)
        self.assertIn("!advice(activity).autoPrompt", advice_dialog)
        self.assertIn("Snapdragon tip:", report_activity)

        # JNI bridges both Vulkan controls in runtime and fixture targets.
        self.assertIn("aurora_set_skip_unready_pipelines", jni)
        self.assertIn("aurora_set_disable_copy_filter", jni)
        self.assertIn("Java_dev_kartpad_android_KartPadActivity_nativeApplySkipUnreadyPipelines", jni)
        self.assertIn("Java_dev_kartpad_android_KartPadActivity_nativeApplyDisableCopyFilter", jni)
        self.assertIn("Java_dev_kartpad_android_KartPadActivity_nativeApplySkipUnreadyPipelines", fixture_jni)
        self.assertIn("Java_dev_kartpad_android_KartPadActivity_nativeApplyDisableCopyFilter", fixture_jni)

        # Diagnostic report records new display/thermal/Vulkan settings.
        for key in (
            '"display_refresh_mode"',
            '"sustained_performance_mode"',
            '"thermal_auto_scale"',
            '"skip_unready_pipelines"',
            '"disable_copy_filter"',
        ):
            self.assertIn(key, report)

        # #637 / #638: Sustained Performance and Match Display Refresh default to opt-in (false),
        # and GitHub Problem Reports surface active engine, driver, speed, and Vulkan/display state.
        touch_settings = (SOURCE / "KartPadTouchSettings.kt").read_text()
        self.assertIn(".getBoolean(MATCH_DISPLAY_REFRESH, false)", touch_settings)
        self.assertIn(".getBoolean(SUSTAINED_PERFORMANCE, false)", touch_settings)
        for expected in (
            "Graphics engine:",
            "GPU driver:",
            "Speed preset:",
            "Vulkan & display:",
        ):
            self.assertIn(expected, activity)

    def test_pgo_release_guard_and_runtime_regression_fixes(self):
        # build-game-pack.sh must fail fast when KARTPAD_ANDROID_REQUIRE_PGO=1 and PGO is omitted.
        with tempfile.TemporaryDirectory(prefix="kartpad-pgo-guard-") as tmp:
            t = Path(tmp)
            shards_dir = t / "translation/build_shards"
            shards_dir.mkdir(parents=True)
            (shards_dir / "shards.cmake").write_text("# stub\n")
            runtime_lib = t / "libmain.so"
            runtime_lib.write_bytes(b"stub")
            env = os.environ.copy()
            env.pop("KARTPAD_GAME_PACK_PGO", None)
            env["KARTPAD_ANDROID_REQUIRE_PGO"] = "1"
            result = subprocess.run(
                [
                    "bash",
                    str(ROOT / "scripts/build-game-pack.sh"),
                    "android",
                    str(t / "translation"),
                    str(runtime_lib),
                    str(t / "out.so"),
                ],
                capture_output=True,
                text=True,
                env=env,
            )
            script_text = (ROOT / "scripts/build-game-pack.sh").read_text()
            self.assertIn("KARTPAD_ANDROID_REQUIRE_PGO", script_text)
            self.assertIn("WARNING: building unprofiled Android game pack", script_text)
            self.assertEqual(result.returncode, 64, result.stdout + result.stderr)
            self.assertIn("KARTPAD_ANDROID_REQUIRE_PGO=1 requires KARTPAD_GAME_PACK_PGO=use=", result.stderr)

        # All four runtimes keep bounded 32-entry shader-module burst caching and clear on prewarm drain & scene switch.
        for platform in ("android", "ios", "macos", "tvos"):
            pipe = (ROOT / f"vendor/runtimes/{platform}/aurora-main/lib/gx/pipeline.cpp").read_text()
            cache = (ROOT / f"vendor/runtimes/{platform}/aurora-main/lib/gfx/pipeline_cache.cpp").read_text()
            self.assertIn("constexpr size_t kShaderModuleCacheLimit = 32;", pipe, platform)
            self.assertNotIn("release_shader_module(", pipe, platform)
            self.assertIn("gx::clear_shader_module_cache();", cache, platform)

        # Android audio recovery guards against recording-device removals and reset re-entrancy (#633, #637).
        audio = (ROOT / "vendor/runtimes/android/runtime/src/audio_backend.cpp").read_text()
        for marker in (
            "event.adevice.recording",
            "g_resettingAudioSubsystem",
            "kSubsystemResetCooldownMs",
            "ResettingAudioSubsystemGuard",
        ):
            self.assertIn(marker, audio)


if __name__ == "__main__":
    unittest.main()
