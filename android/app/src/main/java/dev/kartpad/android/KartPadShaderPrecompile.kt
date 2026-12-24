package dev.kartpad.android

import android.app.ActivityManager
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Opt-in shader precompilation at launch (#614).
 *
 * Classic Aurora caps launch prewarm at 128 shaders on phones under 6 GB RAM and
 * 512 shaders on 6 GB+ phones, while the bundled seed already holds 1,332 shaders
 * and Retro Rewind character-select animations add more at higher frame numbers.
 * When opted in, this helper:
 * 1. Computes a safe per-device RAM shader budget (staying bounded on <6 GB phones).
 * 2. Prioritizes menu / character-select shaders (including Retro Rewind's) plus
 *    remaining cached recipes beyond the built-in boot cap into deterministic
 *    384-shader scene replay batches in `pipeline_cache.db` before Aurora opens it.
 * 3. Drives a launch progress overlay that replays each batch across all parallel
 *    priority shader workers, or tracks Beta's background warmup queue, with a Skip
 *    button and safety timeouts.
 */
internal object KartPadShaderPrecompile {
    private const val GIB = 1L shl 30
    internal const val MAX_SCENE_BATCH = 384
    internal const val MAX_LAUNCH_BATCHES = 16
    // Reserved positive 64-bit scene ID range ("KPPREW\0\0" .. +15), never colliding with
    // FNV-1a hashes of game archive paths.
    internal const val LAUNCH_BATCH_SCENE_BASE = 0x4B50505245570000L
    internal const val POLL_INTERVAL_MS = 150L
    internal const val RUNTIME_READY_TIMEOUT_MS = 10_000L
    internal const val TOTAL_TIMEOUT_MS = 180_000L
    internal const val BATCH_SETTLE_POLLS = 2
    internal const val BATCHES_MARKER_NAME = "precompile_batches.active"

    private val MENU_SCENE_NAMES = listOf(
        "scene/ui/menusingle",
        "scene/ui/menumulti",
        "scene/ui/menuother",
        "scene/ui/title",
        "scene/ui/globe",
        "scene/ui/channel",
    )

    internal val MENU_SCENE_IDS: Set<Long> = MENU_SCENE_NAMES.map(::fnv1a64SceneId).toSet()

    data class Budget(
        val maxShaders: Int,
        val defaultBootBudget: Int,
        val lowMemoryCapped: Boolean,
    )

    data class RecipeKey(val type: Int, val hash: Long)

    data class CachedRecipe(
        val type: Int,
        val hash: Long,
        val firstFrameUsed: Long,
        val rowId: Long,
    ) {
        val key: RecipeKey get() = RecipeKey(type, hash)
    }

    data class PlannedBatch(
        val sceneId: Long,
        val recipes: List<CachedRecipe>,
    )

    data class BatchPlan(
        val bootCount: Int,
        val batches: List<PlannedBatch>,
        val prioritizedMenuCount: Int,
    ) {
        val extraCount: Int get() = batches.sumOf { it.recipes.size }
        val totalPlanned: Int get() = bootCount + extraCount
    }

    data class LaunchPlan(
        val enabled: Boolean,
        val runtimeProfile: String,
        val engine: String,
        val budget: Budget,
        val batchSceneIds: List<Long>,
        val bootCount: Int,
        val extraCount: Int,
    ) {
        val expectedTotal: Int get() = bootCount + extraCount

        companion object {
            fun disabled(runtimeProfile: String, engine: String, budget: Budget) = LaunchPlan(
                enabled = false,
                runtimeProfile = runtimeProfile,
                engine = engine,
                budget = budget,
                batchSceneIds = emptyList(),
                bootCount = 0,
                extraCount = 0,
            )
        }
    }

    /** Matches `NotePipelineSceneForRead` FNV-1a 64-bit hash in `runtime/src/hle/storage/dvd.cpp`. */
    internal fun fnv1a64SceneId(text: String): Long {
        var key = 1469598103934665603L
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            key = (key xor (byte.toLong() and 0xFFL)) * 1099511628211L
        }
        return if (key == 0L) 1L else key
    }

    /** Safe launch precompile shader budget based on device physical RAM. */
    internal fun budgetForMemory(totalRamBytes: Long): Budget = when {
        totalRamBytes <= 0L || totalRamBytes < 4L * GIB -> Budget(
            maxShaders = 256,
            defaultBootBudget = 128,
            lowMemoryCapped = true,
        )
        totalRamBytes < 6L * GIB -> Budget(
            maxShaders = 512,
            defaultBootBudget = 128,
            lowMemoryCapped = true,
        )
        totalRamBytes < 10L * GIB -> Budget(
            maxShaders = 2048,
            defaultBootBudget = 512,
            lowMemoryCapped = false,
        )
        else -> Budget(
            maxShaders = 4096,
            defaultBootBudget = 512,
            lowMemoryCapped = false,
        )
    }

    /**
     * Pure planner: selects recipes beyond Classic Aurora's built-in boot budget,
     * prioritizing saved menu / character-select shaders (fixing Retro Rewind
     * character-select stutters) and chunking into 384-shader scene replay batches.
     */
    internal fun planExtraBatches(
        recipes: List<CachedRecipe>,
        menuLinkedKeys: Set<RecipeKey>,
        budget: Budget,
    ): BatchPlan {
        if (recipes.isEmpty()) return BatchPlan(0, emptyList(), 0)
        // Classic load_pipeline_cache() loads Clear (type=0) first, then GX (type=1),
        // ordered by first_frame_used ASC, rowid ASC, up to defaultBootBudget.
        val bootOrdered = recipes.sortedWith(
            compareBy<CachedRecipe>({ it.type }, { it.firstFrameUsed }, { it.rowId }),
        )
        val bootCount = minOf(budget.defaultBootBudget, bootOrdered.size)
        val extraCapacity = (budget.maxShaders - bootCount).coerceAtLeast(0)
        if (extraCapacity == 0 || bootOrdered.size <= bootCount) {
            return BatchPlan(bootCount, emptyList(), 0)
        }
        val remaining = bootOrdered.subList(bootCount, bootOrdered.size)
        val menuFirst = remaining.filter { it.key in menuLinkedKeys }
            .sortedWith(compareBy<CachedRecipe>({ it.firstFrameUsed }, { it.rowId }))
        val others = remaining.filterNot { it.key in menuLinkedKeys }
        val selected = (menuFirst + others).take(extraCapacity)
        val prioritizedMenuCount = selected.count { it.key in menuLinkedKeys }
        val batches = selected.chunked(MAX_SCENE_BATCH)
            .take(MAX_LAUNCH_BATCHES)
            .mapIndexed { index, chunk ->
                PlannedBatch(LAUNCH_BATCH_SCENE_BASE + index.toLong(), chunk)
            }
        return BatchPlan(bootCount, batches, prioritizedMenuCount)
    }

    fun deviceTotalMemoryBytes(context: Context): Long = runCatching {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(info)
        info.totalMem
    }.getOrDefault(0L)

    fun menuDetail(context: Context): String {
        val budget = budgetForMemory(deviceTotalMemoryBytes(context))
        return if (budget.lowMemoryCapped) {
            "Builds saved shaders on a loading screen at launch to reduce menu and race stutters. Capped at ${budget.maxShaders} on phones under 6 GB RAM. Next launch."
        } else {
            "Builds saved shaders on a loading screen at launch to reduce menu and race stutters (up to ${budget.maxShaders} on this phone). Next launch."
        }
    }

    /**
     * Prepares `pipeline_cache.db` BEFORE `aurora_initialize()` opens it in `super.onCreate()`.
     * Never throws; on any storage/SQLite error it safely falls back without blocking game startup.
     */
    fun prepareForLaunch(context: Context, runtimeProfile: String): LaunchPlan {
        val engine = KartPadNativeRuntime.activeEngine(context.filesDir)
        val budget = budgetForMemory(deviceTotalMemoryBytes(context))
        val cacheDir = File(context.cacheDir, "KartPad")
        val classicDb = File(cacheDir, "pipeline_cache.db")
        val marker = File(cacheDir, BATCHES_MARKER_NAME)
        if (!KartPadTouchSettings.precompileShadersAtLaunch(context)) {
            // Avoid opening SQLite on every default launch; only clean up when synthetic
            // precompile batches were previously written.
            if (marker.isFile) {
                if (classicDb.isFile) {
                    runCatching { clearSyntheticBatches(classicDb) }
                }
                marker.delete()
            }
            return LaunchPlan.disabled(runtimeProfile, engine, budget)
        }
        if (engine == KartPadNativeRuntime.WIICOMPILED) {
            val betaDb = File(cacheDir, "pipeline_cache_wiicompiled.db")
            val seedBeta = File(context.filesDir, "KartPad/RuntimeResources/a2-v1/pipeline/initial_pipeline_cache_wiicompiled.db")
            val rowCount = runCatching {
                countCacheRows(if (betaDb.isFile) betaDb else seedBeta)
            }.getOrDefault(0)
            // Match aurora-wiicompiled's Android mobile launch prewarm cap (128 <6 GB, 512 >=6 GB).
            val expected = minOf(rowCount, budget.defaultBootBudget)
            return LaunchPlan(
                enabled = true,
                runtimeProfile = runtimeProfile,
                engine = engine,
                budget = budget,
                batchSceneIds = emptyList(),
                bootCount = expected,
                extraCount = 0,
            )
        }
        return runCatching {
            prepareClassicDatabase(context.filesDir, cacheDir, classicDb, runtimeProfile, budget)
        }.getOrElse {
            LaunchPlan(
                enabled = true,
                runtimeProfile = runtimeProfile,
                engine = engine,
                budget = budget,
                batchSceneIds = emptyList(),
                bootCount = budget.defaultBootBudget,
                extraCount = 0,
            )
        }
    }

    private fun prepareClassicDatabase(
        filesDir: File,
        cacheDir: File,
        dbFile: File,
        runtimeProfile: String,
        budget: Budget,
    ): LaunchPlan {
        cacheDir.mkdirs()
        if (!dbFile.isFile) {
            val seed = File(filesDir, "KartPad/RuntimeResources/a2-v1/pipeline/initial_pipeline_cache.db")
            if (seed.isFile) {
                val temp = File(cacheDir, "pipeline_cache.seed.tmp")
                try {
                    Files.copy(seed.toPath(), temp.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    Files.move(temp.toPath(), dbFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    temp.delete()
                }
            }
        }
        if (!dbFile.isFile) {
            return LaunchPlan(
                enabled = true,
                runtimeProfile = runtimeProfile,
                engine = KartPadNativeRuntime.CLASSIC,
                budget = budget,
                batchSceneIds = emptyList(),
                bootCount = budget.defaultBootBudget,
                extraCount = 0,
            )
        }
        val db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            if (!hasSchemaVersion1(db)) {
                return LaunchPlan(
                    enabled = true,
                    runtimeProfile = runtimeProfile,
                    engine = KartPadNativeRuntime.CLASSIC,
                    budget = budget,
                    batchSceneIds = emptyList(),
                    bootCount = budget.defaultBootBudget,
                    extraCount = 0,
                )
            }
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS pipeline_scene (" +
                    "scene INTEGER NOT NULL, type INTEGER NOT NULL, hash INTEGER NOT NULL, " +
                    "seq INTEGER NOT NULL, PRIMARY KEY (scene, type, hash)) WITHOUT ROWID;",
            )
            val recipes = readLatestRecipes(db)
            val menuKeys = readMenuLinkedKeys(db)
            val plan = planExtraBatches(recipes, menuKeys, budget)

            db.beginTransaction()
            try {
                db.execSQL(
                    "DELETE FROM pipeline_scene WHERE scene >= ? AND scene < ?",
                    arrayOf<Any>(LAUNCH_BATCH_SCENE_BASE, LAUNCH_BATCH_SCENE_BASE + MAX_LAUNCH_BATCHES),
                )
                val insert = db.compileStatement(
                    "INSERT OR REPLACE INTO pipeline_scene (scene, type, hash, seq) VALUES (?, ?, ?, ?)",
                )
                try {
                    for (batch in plan.batches) {
                        batch.recipes.forEachIndexed { seq, recipe ->
                            insert.clearBindings()
                            insert.bindLong(1, batch.sceneId)
                            insert.bindLong(2, recipe.type.toLong())
                            insert.bindLong(3, recipe.hash)
                            insert.bindLong(4, seq.toLong())
                            insert.executeInsert()
                        }
                    }
                } finally {
                    insert.close()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            val marker = File(cacheDir, BATCHES_MARKER_NAME)
            if (plan.batches.isNotEmpty()) {
                runCatching { marker.writeText("1") }
            } else {
                marker.delete()
            }
            return LaunchPlan(
                enabled = true,
                runtimeProfile = runtimeProfile,
                engine = KartPadNativeRuntime.CLASSIC,
                budget = budget,
                batchSceneIds = plan.batches.map { it.sceneId },
                bootCount = plan.bootCount,
                extraCount = plan.extraCount,
            )
        } finally {
            db.close()
        }
    }

    private fun clearSyntheticBatches(dbFile: File) {
        val db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            val hasTable = db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='pipeline_scene'",
                null,
            ).use { it.moveToFirst() }
            if (hasTable) {
                db.execSQL(
                    "DELETE FROM pipeline_scene WHERE scene >= ? AND scene < ?",
                    arrayOf<Any>(LAUNCH_BATCH_SCENE_BASE, LAUNCH_BATCH_SCENE_BASE + MAX_LAUNCH_BATCHES),
                )
            }
        } finally {
            db.close()
        }
    }

    private fun hasSchemaVersion1(db: SQLiteDatabase): Boolean = runCatching {
        db.rawQuery("SELECT 1 FROM aurora_schema WHERE value = 1", null).use { it.moveToFirst() }
    }.getOrDefault(false)

    private fun countCacheRows(dbFile: File): Int {
        if (!dbFile.isFile) return 0
        val db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
        return try {
            db.rawQuery("SELECT COUNT(*) FROM pipeline_cache", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
        } finally {
            db.close()
        }
    }

    private fun readLatestRecipes(db: SQLiteDatabase): List<CachedRecipe> {
        val versions = mutableMapOf<Int, Int>()
        db.rawQuery("SELECT type, MAX(config_version) FROM pipeline_cache GROUP BY type", null).use { cursor ->
            while (cursor.moveToNext()) {
                versions[cursor.getInt(0)] = cursor.getInt(1)
            }
        }
        val recipes = mutableListOf<CachedRecipe>()
        for (type in listOf(0, 1)) {
            val version = versions[type] ?: continue
            db.rawQuery(
                "SELECT hash, first_frame_used, rowid FROM pipeline_cache " +
                    "WHERE type = ? AND config_version = ? ORDER BY first_frame_used ASC, rowid ASC",
                arrayOf(type.toString(), version.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    recipes += CachedRecipe(
                        type = type,
                        hash = cursor.getLong(0),
                        firstFrameUsed = cursor.getLong(1),
                        rowId = cursor.getLong(2),
                    )
                }
            }
        }
        return recipes
    }

    private fun readMenuLinkedKeys(db: SQLiteDatabase): Set<RecipeKey> {
        val keys = mutableSetOf<RecipeKey>()
        val placeholders = MENU_SCENE_IDS.joinToString(",") { "?" }
        val args = MENU_SCENE_IDS.map { it.toString() }.toTypedArray()
        db.rawQuery(
            "SELECT DISTINCT type, hash FROM pipeline_scene WHERE scene IN ($placeholders)",
            args,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                keys += RecipeKey(cursor.getInt(0), cursor.getLong(1))
            }
        }
        return keys
    }
}

/**
 * Pure state machine driving the Android launch shader-precompilation overlay (#614).
 */
internal class KartPadShaderPrecompileController(
    private val plan: KartPadShaderPrecompile.LaunchPlan,
    private val startedAtMs: Long,
) {
    enum class Phase { WAITING_FOR_RUNTIME, BOOT_PREWARM, BATCH_REPLAY, DONE }

    data class ProgressSnapshot(
        val prewarmActive: Boolean,
        val prewarmRemaining: Int,
        val prewarmTotal: Int,
        val queuedPipelines: Int,
        val createdPipelines: Int,
    )

    sealed class Action {
        object None : Action()
        data class TriggerScene(val sceneId: Long) : Action()
        object ClearScene : Action()
    }

    data class StepResult(
        val phase: Phase,
        val completed: Int,
        val total: Int,
        val activeBatchIndex: Int,
        val totalBatches: Int,
        val action: Action,
    )

    var phase: Phase = if (plan.enabled) Phase.WAITING_FOR_RUNTIME else Phase.DONE
        private set
    private var observedBootTotal: Int = plan.bootCount
    private var bootBaselineCompleted: Int = 0
    private var currentBatchIndex: Int = -1
    private var batchSettlePolls: Int = 0
    private var batchPeakQueued: Int = 0
    private var triggeredAnyBatch: Boolean = false

    fun skip(): StepResult {
        val action = if (triggeredAnyBatch && phase != Phase.DONE) Action.ClearScene else Action.None
        phase = Phase.DONE
        val total = totalShaders()
        return StepResult(phase, total, total, currentBatchIndex, plan.batchSceneIds.size, action)
    }

    fun step(nowMs: Long, snapshot: ProgressSnapshot): StepResult {
        if (phase == Phase.DONE) {
            val total = totalShaders()
            return StepResult(Phase.DONE, total, total, currentBatchIndex, plan.batchSceneIds.size, Action.None)
        }
        val elapsed = (nowMs - startedAtMs).coerceAtLeast(0L)
        if (elapsed >= KartPadShaderPrecompile.TOTAL_TIMEOUT_MS) {
            return finish()
        }
        return when (phase) {
            Phase.WAITING_FOR_RUNTIME -> handleWaiting(elapsed, snapshot)
            Phase.BOOT_PREWARM -> handleBootPrewarm(snapshot)
            Phase.BATCH_REPLAY -> handleBatchReplay(snapshot)
            Phase.DONE -> StepResult(Phase.DONE, totalShaders(), totalShaders(), currentBatchIndex, plan.batchSceneIds.size, Action.None)
        }
    }

    private fun handleWaiting(elapsedMs: Long, snapshot: ProgressSnapshot): StepResult {
        val runtimeAlive = snapshot.prewarmActive || snapshot.queuedPipelines > 0 || snapshot.createdPipelines > 0
        if (!runtimeAlive) {
            if (elapsedMs >= KartPadShaderPrecompile.RUNTIME_READY_TIMEOUT_MS) {
                return finish()
            }
            return StepResult(phase, 0, totalShaders(), -1, plan.batchSceneIds.size, Action.None)
        }
        if (snapshot.prewarmTotal > 0) {
            observedBootTotal = maxOf(observedBootTotal, snapshot.prewarmTotal)
        } else if (snapshot.queuedPipelines > observedBootTotal) {
            observedBootTotal = snapshot.queuedPipelines
        }
        phase = Phase.BOOT_PREWARM
        return handleBootPrewarm(snapshot)
    }

    private fun handleBootPrewarm(snapshot: ProgressSnapshot): StepResult {
        if (snapshot.prewarmTotal > 0) {
            observedBootTotal = maxOf(observedBootTotal, snapshot.prewarmTotal)
        }
        val remaining = if (snapshot.prewarmActive && snapshot.prewarmTotal > 0) {
            snapshot.prewarmRemaining.coerceIn(0, observedBootTotal)
        } else {
            snapshot.queuedPipelines.coerceAtLeast(0)
        }
        val bootDone = !snapshot.prewarmActive && snapshot.queuedPipelines == 0
        if (!bootDone) {
            val completed = (observedBootTotal - remaining).coerceIn(0, observedBootTotal)
            return StepResult(phase, completed, totalShaders(), -1, plan.batchSceneIds.size, Action.None)
        }
        bootBaselineCompleted = observedBootTotal
        if (plan.batchSceneIds.isEmpty()) {
            return finish()
        }
        return startNextBatch()
    }

    private fun handleBatchReplay(snapshot: ProgressSnapshot): StepResult {
        if (snapshot.queuedPipelines > batchPeakQueued) {
            batchPeakQueued = snapshot.queuedPipelines
        }
        val settled = batchPeakQueued > 0 || batchSettlePolls >= KartPadShaderPrecompile.BATCH_SETTLE_POLLS
        batchSettlePolls += 1
        val completedBeforeBatch = bootBaselineCompleted +
            currentBatchIndex * KartPadShaderPrecompile.MAX_SCENE_BATCH
        if (!settled || snapshot.queuedPipelines > 0) {
            val batchSize = maxOf(batchPeakQueued, snapshot.queuedPipelines)
            val inBatchDone = (batchSize - snapshot.queuedPipelines).coerceAtLeast(0)
            val total = totalShaders()
            val completed = (completedBeforeBatch + inBatchDone).coerceIn(0, total)
            return StepResult(phase, completed, total, currentBatchIndex, plan.batchSceneIds.size, Action.None)
        }
        return startNextBatch()
    }

    private fun startNextBatch(): StepResult {
        currentBatchIndex += 1
        if (currentBatchIndex >= plan.batchSceneIds.size) {
            return finish()
        }
        phase = Phase.BATCH_REPLAY
        batchSettlePolls = 0
        batchPeakQueued = 0
        triggeredAnyBatch = true
        val sceneId = plan.batchSceneIds[currentBatchIndex]
        val completed = (bootBaselineCompleted + currentBatchIndex * KartPadShaderPrecompile.MAX_SCENE_BATCH)
            .coerceIn(0, totalShaders())
        return StepResult(
            phase = phase,
            completed = completed,
            total = totalShaders(),
            activeBatchIndex = currentBatchIndex,
            totalBatches = plan.batchSceneIds.size,
            action = Action.TriggerScene(sceneId),
        )
    }

    private fun finish(): StepResult {
        val action = if (triggeredAnyBatch) Action.ClearScene else Action.None
        phase = Phase.DONE
        val total = totalShaders()
        return StepResult(Phase.DONE, total, total, currentBatchIndex, plan.batchSceneIds.size, action)
    }

    private fun totalShaders(): Int = maxOf(observedBootTotal + plan.extraCount, plan.expectedTotal, 1)
}
