# Decision: Android Power/Display Defaults, PGO Release Guard, and Shader Burst Cache

Date: 2026-12-20  
Issues: [#638](https://github.com/chrissotraidis/kartpad/issues/638), [#637](https://github.com/chrissotraidis/kartpad/issues/637), [#633](https://github.com/chrissotraidis/kartpad/issues/633), [#632](https://github.com/chrissotraidis/kartpad/issues/632)

## Context

Immediately after KartPad `0.8.15` (build 281) shipped on 18 December 2026, two Android performance regression reports arrived:

- `#638` (Retroid Pocket 5, Snapdragon 865, Android 13): dropped from 60 FPS to 30–40 FPS on big Retro Rewind tracks with 8–12 racers at `0.5x` (CPU-bound).
- `#637` (Motorola Razr Ultra 2025, Snapdragon 8 Elite, Android 17): slowdowns every time at race starts with multiple racers, during races, and on end-of-race leaderboards in Original Mario Kart Wii at `1.0x`.

Code and artifact audits across `0.8.13 → 0.8.14 → 0.8.15` isolated four root causes.

## Decisions

1. **Android release game packs must use PGO (`KARTPAD_ANDROID_REQUIRE_PGO=1`).**
   - `0.8.15` accidentally shipped an unprofiled `libkartpad_game.so` (`138,421,744` bytes vs `120,665,792` bytes in `0.8.14` and `116,696,688` bytes in `0.8.13`), losing ~12% game-thread CPU and ~13% code-size/i-cache locality.
   - `scripts/build-game-pack.sh` now warns whenever an Android pack is built without `KARTPAD_GAME_PACK_PGO=use=...` and fails fast when `KARTPAD_ANDROID_REQUIRE_PGO=1`.

2. **Make `Sustained Performance` opt-in (`default = false`).**
   - `0.8.14` enabled `Window.setSustainedPerformanceMode(true)` by default.
   - Android's `POWER_MODE_SUSTAINED_PERFORMANCE` immediately caps peak CPU and GPU clocks from launch—hurting actively cooled handhelds (Retroid Pocket 5) and foldables with tight thermal envelopes (Razr Ultra 2025).
   - Keeping it opt-in restores full peak clocks for upgrading players who never manually enabled it, while preserving the toggle for long-session thermal control (`#566`).

3. **Make `Match Display Refresh Rate` opt-in (`default = false`), while keeping 120 FPS Races and `Surface.setFrameRate` intact.**
   - Forcing `preferredDisplayModeId` to 60 Hz on 120–165 Hz panels turns any >16.67 ms Vulkan FIFO frame into a 33.3 ms (30 FPS) drop and conflicts with Android 15–17 Adaptive Refresh Rate (ARR).
   - `KartPadDisplayRefresh.apply()` now leaves `preferredDisplayModeId` on `system` by default for 60 FPS play, still requests 120 Hz whenever Beta `120 FPS Races` is active (`#632`), tracks `System.identityHashCode(window)` so Activity/Window recreation (e.g. foldable fold/unfold or relaunch in the same process) always re-applies state to the new `Window`, avoids invoking `window.setSustainedPerformanceMode(...)` on fresh windows when `sustainedPerformance == false`, and keeps `Surface.setFrameRate` active to prevent LTPO idle-touch drops (`#554`).

4. **Keep a bounded 32-entry shader-module cache during active bursts and harden Android audio device-removal recovery.**
   - `0.8.14`'s `release_shader_module()` evicted every `wgpu::ShaderModule` immediately on `use_count() == 2`, forcing sequential pipelines sharing a `ShaderConfig` (e.g. 12-racer grids and leaderboard UI) to re-run WGSL/Tint lowering.
   - All four runtimes now keep up to 32 `ShaderModule`s during compilation bursts and call `gx::clear_shader_module_cache()` on prewarm drain and course/scene transitions so Tint AST RAM still drops to zero between courses (`#510`, `#614`).
   - Android `AudioBackend::OnAndroidLifecycleEvent` ignores recording-device removals and removals fired during background teardown or subsystem reset, with a 1 s minimum reset cooldown to prevent reset storms with USB-C controller audio devices (`#633`, `#637`).

5. **Surface active graphics engine, GPU driver, speed preset, and Vulkan/display options in GitHub Problem Reports.**
   - `KartPadActivity.showReportProblem()` now includes those settings directly in the draft body so regression triage does not wait on a separate diagnostic log upload.

## Verification

- Automated Kotlin/Python regression tests in `tests/test_android_vulkan_driver_options.py`, `tests/android_vulkan_driver_options/VulkanDriverOptionsTests.kt`, `tests/test_v0815_fixes.py`, and `tests/test_report_context.py`.
- Full test suite (`python3 -B -m pytest -q -rs tests`) and `scripts/test-shared-runtime-parity.py`.
- Compile verification of the Android runtime and PGO pack compatibility check before cutting `0.8.16`.
