package dev.kartpad.android

fun main() {
    val gib = 1L shl 30

    // 1. Safe memory budgets across device RAM tiers.
    val low3gb = KartPadShaderPrecompile.budgetForMemory(3L * gib)
    check(low3gb.maxShaders == 256 && low3gb.defaultBootBudget == 128 && low3gb.lowMemoryCapped)

    val mid4gb = KartPadShaderPrecompile.budgetForMemory(4L * gib)
    check(mid4gb.maxShaders == 512 && mid4gb.defaultBootBudget == 128 && mid4gb.lowMemoryCapped)

    val high8gb = KartPadShaderPrecompile.budgetForMemory(8L * gib)
    check(high8gb.maxShaders == 2048 && high8gb.defaultBootBudget == 512 && !high8gb.lowMemoryCapped)

    val poco12gb = KartPadShaderPrecompile.budgetForMemory(12L * gib)
    check(poco12gb.maxShaders == 4096 && poco12gb.defaultBootBudget == 512 && !poco12gb.lowMemoryCapped)

    // 2. FNV-1a 64-bit menu scene hashes match dvd.cpp NotePipelineSceneForRead.
    val menuSingleHash = KartPadShaderPrecompile.fnv1a64SceneId("scene/ui/menusingle")
    check(menuSingleHash in KartPadShaderPrecompile.MENU_SCENE_IDS)
    check(menuSingleHash != 0L)

    // 3. Batch planner skips Classic's boot budget, prioritizes Retro Rewind menu/character-select
    //    shaders (e.g. Funky Kong at high first_frame_used), and chunks into 384-shader batches.
    val recipes = mutableListOf<KartPadShaderPrecompile.CachedRecipe>()
    for (i in 0 until 6) {
        recipes += KartPadShaderPrecompile.CachedRecipe(type = 0, hash = i.toLong(), firstFrameUsed = i.toLong(), rowId = i.toLong())
    }
    for (i in 0 until 1400) {
        recipes += KartPadShaderPrecompile.CachedRecipe(type = 1, hash = 10_000L + i, firstFrameUsed = 100L + i * 10L, rowId = 100L + i)
    }
    // Retro Rewind Funky Kong character-select pipeline recorded late (frame 99,999, well past row 512).
    val funkyKey = KartPadShaderPrecompile.RecipeKey(type = 1, hash = 999_999L)
    recipes += KartPadShaderPrecompile.CachedRecipe(type = 1, hash = 999_999L, firstFrameUsed = 99_999L, rowId = 99_999L)

    val plan12gb = KartPadShaderPrecompile.planExtraBatches(recipes, setOf(funkyKey), poco12gb)
    check(plan12gb.bootCount == 512)
    check(plan12gb.extraCount == recipes.size - 512)
    check(plan12gb.prioritizedMenuCount == 1)
    check(plan12gb.batches.size == 3) // 895 extra -> 384 + 384 + 127
    check(plan12gb.batches[0].recipes.size == 384)
    check(plan12gb.batches[0].recipes.first().key == funkyKey) { "Retro Rewind menu/character shader must be prioritized first" }
    check(plan12gb.batches[1].recipes.size == 384)
    check(plan12gb.batches[2].recipes.size == 127)
    check(plan12gb.batches[0].sceneId == KartPadShaderPrecompile.LAUNCH_BATCH_SCENE_BASE)
    check(plan12gb.batches[1].sceneId == KartPadShaderPrecompile.LAUNCH_BATCH_SCENE_BASE + 1L)

    // Under 4 GB phone is strictly capped at 256 total (128 boot + 128 extra).
    val plan3gb = KartPadShaderPrecompile.planExtraBatches(recipes, setOf(funkyKey), low3gb)
    check(plan3gb.bootCount == 128 && plan3gb.extraCount == 128 && plan3gb.totalPlanned == 256)
    check(plan3gb.batches.size == 1 && plan3gb.batches[0].recipes.first().key == funkyKey)

    // 4. Controller state machine: Classic multi-batch launch precompile.
    val launchPlan = KartPadShaderPrecompile.LaunchPlan(
        enabled = true,
        runtimeProfile = "retro_rewind",
        engine = "classic",
        budget = poco12gb,
        batchSceneIds = listOf(KartPadShaderPrecompile.LAUNCH_BATCH_SCENE_BASE, KartPadShaderPrecompile.LAUNCH_BATCH_SCENE_BASE + 1L),
        bootCount = 512,
        extraCount = 500,
    )
    val ctrl = KartPadShaderPrecompileController(launchPlan, startedAtMs = 1_000L)
    check(ctrl.phase == KartPadShaderPrecompileController.Phase.WAITING_FOR_RUNTIME)

    // Before Aurora starts: stays WAITING_FOR_RUNTIME.
    val s0 = ctrl.step(1_150L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 0, 0, 0))
    check(s0.phase == KartPadShaderPrecompileController.Phase.WAITING_FOR_RUNTIME && s0.action is KartPadShaderPrecompileController.Action.None)

    // Aurora begins boot prewarm of 512 pipelines.
    val s1 = ctrl.step(1_300L, KartPadShaderPrecompileController.ProgressSnapshot(true, 400, 512, 400, 112))
    check(s1.phase == KartPadShaderPrecompileController.Phase.BOOT_PREWARM && s1.completed == 112 && s1.total == 1012)

    // Boot prewarm finishes -> triggers batch 0.
    val s2 = ctrl.step(2_000L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 512, 0, 512))
    check(s2.phase == KartPadShaderPrecompileController.Phase.BATCH_REPLAY)
    check(s2.action == KartPadShaderPrecompileController.Action.TriggerScene(KartPadShaderPrecompile.LAUNCH_BATCH_SCENE_BASE))

    // Settle poll while writer thread enqueues batch 0.
    val s3 = ctrl.step(2_150L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 512, 0, 512))
    check(s3.phase == KartPadShaderPrecompileController.Phase.BATCH_REPLAY && s3.action is KartPadShaderPrecompileController.Action.None)

    // Batch 0 compiling (384 queued -> 100 left -> 0 left -> triggers batch 1).
    val s4 = ctrl.step(2_300L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 512, 384, 512))
    check(s4.phase == KartPadShaderPrecompileController.Phase.BATCH_REPLAY)
    val s5 = ctrl.step(2_450L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 512, 100, 796))
    check(s5.completed == 512 + 284)
    val s6 = ctrl.step(2_600L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 512, 0, 896))
    check(s6.phase == KartPadShaderPrecompileController.Phase.BATCH_REPLAY)
    check(s6.action == KartPadShaderPrecompileController.Action.TriggerScene(KartPadShaderPrecompile.LAUNCH_BATCH_SCENE_BASE + 1L))

    // Batch 1 drains -> DONE + ClearScene(0).
    ctrl.step(2_750L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 512, 116, 896))
    val sDone = ctrl.step(3_000L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 512, 0, 1012))
    check(sDone.phase == KartPadShaderPrecompileController.Phase.DONE)
    check(sDone.action is KartPadShaderPrecompileController.Action.ClearScene)

    // 5. Skip mid-batch immediately finishes and clears synthetic scene.
    val skipCtrl = KartPadShaderPrecompileController(launchPlan, startedAtMs = 1_000L)
    skipCtrl.step(1_200L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 512, 0, 512))
    val skipped = skipCtrl.skip()
    check(skipped.phase == KartPadShaderPrecompileController.Phase.DONE)
    check(skipped.action is KartPadShaderPrecompileController.Action.ClearScene)

    // 6. Beta engine (no extra batches): waits while queuedPipelines drains, then DONE without ClearScene.
    val betaPlan = KartPadShaderPrecompile.LaunchPlan(
        enabled = true,
        runtimeProfile = "retro_rewind",
        engine = "wiicompiled",
        budget = poco12gb,
        batchSceneIds = emptyList(),
        bootCount = 876,
        extraCount = 0,
    )
    val betaCtrl = KartPadShaderPrecompileController(betaPlan, startedAtMs = 5_000L)
    val b1 = betaCtrl.step(5_200L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 0, 400, 476))
    check(b1.phase == KartPadShaderPrecompileController.Phase.BOOT_PREWARM && b1.completed == 476)
    val b2 = betaCtrl.step(6_000L, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 0, 0, 876))
    check(b2.phase == KartPadShaderPrecompileController.Phase.DONE && b2.action is KartPadShaderPrecompileController.Action.None)

    // 7. Runtime-never-ready timeout dismisses cleanly after RUNTIME_READY_TIMEOUT_MS.
    val timeoutCtrl = KartPadShaderPrecompileController(betaPlan, startedAtMs = 0L)
    val t1 = timeoutCtrl.step(KartPadShaderPrecompile.RUNTIME_READY_TIMEOUT_MS, KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 0, 0, 0))
    check(t1.phase == KartPadShaderPrecompileController.Phase.DONE)
}
