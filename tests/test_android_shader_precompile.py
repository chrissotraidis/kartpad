"""Exercise Android opt-in launch shader precompilation planner, controller, and seed SQL contract (#614)."""
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "android/app/src/main/java/dev/kartpad/android"
SEED_DB = ROOT / "vendor/runtimes/android/runtime/assets/pipeline/initial_pipeline_cache.db"


class AndroidShaderPrecompileTests(unittest.TestCase):
    def test_budget_planner_and_controller_state_machine(self):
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

        with tempfile.TemporaryDirectory(prefix="kartpad-shader-precompile-") as temporary:
            work = Path(temporary)
            stubs = {
                "AndroidStubs.kt": '''package android.app
class ActivityManager {
 class MemoryInfo { var totalMem: Long = 0L }
 fun getMemoryInfo(outInfo: MemoryInfo) {}
}
''',
                "ContextStub.kt": '''package android.content
abstract class Context {
 abstract val filesDir: java.io.File
 abstract val cacheDir: java.io.File
 open fun getSystemService(name: String): Any? = null
 companion object { const val ACTIVITY_SERVICE = "activity" }
}
''',
                "SqliteStub.kt": '''package android.database.sqlite
class SQLiteStatement : java.io.Closeable {
 fun clearBindings() {}
 fun bindLong(index: Int, value: Long) {}
 fun executeInsert(): Long = 0L
 override fun close() {}
}
class Cursor : java.io.Closeable {
 fun moveToFirst() = false
 fun moveToNext() = false
 fun getInt(index: Int) = 0
 fun getLong(index: Int) = 0L
 override fun close() {}
}
class SQLiteDatabase : java.io.Closeable {
 fun execSQL(sql: String) {}
 fun execSQL(sql: String, args: Array<Any>) {}
 fun rawQuery(sql: String, args: Array<String>?): Cursor = Cursor()
 fun compileStatement(sql: String): SQLiteStatement = SQLiteStatement()
 fun beginTransaction() {}
 fun setTransactionSuccessful() {}
 fun endTransaction() {}
 override fun close() {}
 companion object {
  const val OPEN_READWRITE = 0
  const val OPEN_READONLY = 1
  fun openDatabase(path: String, factory: Any?, flags: Int): SQLiteDatabase = SQLiteDatabase()
 }
}
''',
                "RuntimeStubs.kt": '''package dev.kartpad.android
object KartPadNativeRuntime {
 const val CLASSIC = "classic"
 const val WIICOMPILED = "wiicompiled"
 fun engine(filesDir: java.io.File) = CLASSIC
 fun activeEngine(filesDir: java.io.File) = engine(filesDir)
}
object KartPadTouchSettings {
 fun precompileShadersAtLaunch(context: android.content.Context) = false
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
                str(SOURCE / "KartPadShaderPrecompile.kt"),
                str(ROOT / "tests/android_shader_precompile/ShaderPrecompileTests.kt"),
                *map(str, work.glob("*.kt")),
            ], capture_output=True, text=True)
            self.assertEqual(compile_result.returncode, 0, compile_result.stdout + compile_result.stderr)

            run_result = subprocess.run([
                java, "-cp", os.pathsep.join(map(str, [work / "tests.jar", dependencies[1]])),
                "dev.kartpad.android.ShaderPrecompileTestsKt",
            ], capture_output=True, text=True)
            self.assertEqual(run_result.returncode, 0, run_result.stdout + run_result.stderr)

    def test_seed_database_schema_and_aurora_scene_replay_query(self):
        if not SEED_DB.is_file():
            self.skipTest("Bundled pipeline seed is not checked out")
        with tempfile.TemporaryDirectory(prefix="kartpad-seed-sql-") as temporary:
            db_path = Path(temporary) / "pipeline_cache.db"
            shutil.copy2(SEED_DB, db_path)
            con = sqlite3.connect(str(db_path))
            try:
                # Exact schema check & pipeline_scene DDL used by Aurora Classic and KartPadShaderPrecompile.
                self.assertEqual(con.execute("SELECT value FROM aurora_schema").fetchone(), (1,))
                con.execute(
                    "CREATE TABLE IF NOT EXISTS pipeline_scene ("
                    "scene INTEGER NOT NULL, type INTEGER NOT NULL, hash INTEGER NOT NULL, "
                    "seq INTEGER NOT NULL, PRIMARY KEY (scene, type, hash)) WITHOUT ROWID;"
                )
                # Verify real bundled seed exceeds Classic's 512 launch cap on >=6 GB phones.
                total_rows = con.execute("SELECT COUNT(*) FROM pipeline_cache").fetchone()[0]
                self.assertGreater(total_rows, 512)

                # Simulate inserting a synthetic launch batch beyond row 512 and running Aurora's exact replay query.
                extra_rows = con.execute(
                    "SELECT type, hash FROM pipeline_cache ORDER BY type ASC, first_frame_used ASC, rowid ASC "
                    "LIMIT 384 OFFSET 512"
                ).fetchall()
                self.assertEqual(len(extra_rows), 384)
                scene_id = 0x4B50505245570000
                con.executemany(
                    "INSERT OR REPLACE INTO pipeline_scene (scene, type, hash, seq) VALUES (?, ?, ?, ?)",
                    [(scene_id, t, h, seq) for seq, (t, h) in enumerate(extra_rows)],
                )
                replayed = con.execute(
                    "SELECT p.type, p.hash, p.config, p.first_frame_used FROM pipeline_scene s "
                    "JOIN pipeline_cache p ON p.type = s.type AND p.hash = s.hash "
                    "WHERE s.scene = ? ORDER BY s.seq ASC LIMIT ?",
                    (scene_id, 384),
                ).fetchall()
                self.assertEqual(len(replayed), 384)
            finally:
                con.close()

    def test_jni_activity_settings_and_docs_wire_launch_shader_precompile(self):
        activity = (SOURCE / "KartPadActivity.kt").read_text()
        settings = (SOURCE / "KartPadTouchSettings.kt").read_text()
        report = (SOURCE / "KartPadReportContext.kt").read_text()
        jni = (ROOT / "android/app/src/main/cpp/kartpad_runtime_settings_jni.cpp").read_text()
        fixture_jni = (ROOT / "android/app/src/main/cpp/kartpad_runtime_settings_fixture_jni.cpp").read_text()
        settings_doc = (ROOT / "docs/SETTINGS.md").read_text()

        self.assertIn('MenuRow("Precompile Shaders at Launch"', activity)
        self.assertIn("KartPadShaderPrecompile.prepareForLaunch(this, runtimeProfile)", activity)
        self.assertIn("nativeGetShaderPrecompileProgress", activity)
        self.assertIn("nativeTriggerShaderPrecompileScene", activity)
        self.assertIn("precompile_shaders_at_launch", settings)
        self.assertIn("precompile_shaders_at_launch", report)
        self.assertIn("Java_dev_kartpad_android_KartPadActivity_nativeGetShaderPrecompileProgress", jni)
        self.assertIn("Java_dev_kartpad_android_KartPadActivity_nativeTriggerShaderPrecompileScene", jni)
        self.assertIn("Java_dev_kartpad_android_KartPadActivity_nativeGetShaderPrecompileProgress", fixture_jni)
        self.assertIn("Java_dev_kartpad_android_KartPadActivity_nativeTriggerShaderPrecompileScene", fixture_jni)
        self.assertIn("Precompile Shaders at Launch (Android)", settings_doc)


if __name__ == "__main__":
    unittest.main()
