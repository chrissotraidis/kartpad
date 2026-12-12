# After 0.8.13: follow-up loop

Started 28 November 2026, the day 0.8.13 (build 279) was published as Latest. It tracks what 0.8.13 fixed,
which players we're waiting on, and what's still left, until every row is confirmed, closed by Chris or
moved to a later loop with a reason. The release itself is in [the 0.8.13 release loop](RELEASE-0.8.13-LOOP.md).

## Each pass

1. **Check the issues** in *Waiting on players* for new comments:
   `gh issue list --repo chrissotraidis/kartpad --state all --search "updated:>=<last pass date>"`.
   Write what each reporter said into the table, with the date.
2. **A reporter confirms a fix:** thank them, move the row to *Confirmed*, update KNOWN-ISSUES and STATUS,
   and ask Chris before closing the issue (closing notifies everyone on it).
3. **A reporter says it still happens:** download their log, note the version and setting, and move the
   item to *Remaining work* with what the log shows.
4. **Work *Remaining work* top-down.** Each item gets its own PR with its checks, and updates the docs it
   changes in the same PR (README, SETTINGS, KNOWN-ISSUES, STATUS, TODO).
5. **Read the docs list** at the end, and fix any stale wording you find.
6. **Add a journal line** with the date, what changed and what's next.

## Fixed in 0.8.13

| Change | Issues | Checked | Confirmed by a player |
| --- | --- | --- | --- |
| Retro Rewind award archives mapped for every language, so cups end without a crash | #131, #493 | Emulator, Retro Rewind in Spanish: trophy ceremony and low-finish ending both return to the menu; crashed before the fix | Waiting |
| **Speed & Graphics** with **Speed** (Smoothest, Balanced, Best Quality) on Android, iPhone and iPad | #576, #510, #566 | Emulator and Pixel 9 Pro XL: presets, Custom, settings kept on update, `result=30_forced` races. iPhone/iPad compiled and passed the player check only | Waiting |
| Slow-race offer switches to Smoothest | #599 | Emulator end to end in #599; this build's emulator races hold 60, so it didn't appear | Waiting (slow phone) |
| Turnip offered once at start on the 512.762 driver; Mr. Purple's Turnip in the download list | #104, #301 | Emulator shows the non-Snapdragon path; no Adreno phone | Waiting |
| Native menu-video decoding | #584 | Emulator: video thread about 43% less work at the main menu and Select Cup | Waiting (Helio G99) |
| Graphics engines labelled Vulkan | #576 | Emulator and Pixel | Done |
| 120 FPS Races only with the Beta engine | #596 | Emulator and Pixel | Done |
| Touch-idle and CPU-clock fields in the diagnostic log | #554 | Emulator log | Waiting (log) |

## Waiting on players

Replies posted 28 November. None closed.

| Issue | Reporter | We asked for | Latest |
| --- | --- | --- | --- |
| [#131](https://github.com/chrissotraidis/kartpad/issues/131) | iStraySh | Finish a Retro Rewind cup in Spanish on 0.8.13 | — |
| [#493](https://github.com/chrissotraidis/kartpad/issues/493) (closed) | jossol27 | The same | — |
| [#576](https://github.com/chrissotraidis/kartpad/issues/576) | AchieveFreedom | Try Smoothest; a log from a slow moment | — |
| [#584](https://github.com/chrissotraidis/kartpad/issues/584) | kevinguerrero1826-cpu | Whether character and track select feel better; a Select Cup log | — |
| [#104](https://github.com/chrissotraidis/kartpad/issues/104) | Snapdragon 512.762 players | The start-up Turnip offer and the confirmed builds | — |
| [#301](https://github.com/chrissotraidis/kartpad/issues/301) | PeriTheFrost | The same, and Smoothest for speed | — |
| [#554](https://github.com/chrissotraidis/kartpad/issues/554) | Sharik7 | One online race with the gas latched, one holding A, then a log | — |
| [#566](https://github.com/chrissotraidis/kartpad/issues/566) | motoharu-reiMa | A long session on 0.8.13 with Smoothest | — |
| [#510](https://github.com/chrissotraidis/kartpad/issues/510) | Michele | The same | 28 Nov: no lag over three cups on 0.8.13 (Galaxy S10 Lite, Smoothest); log shows steady 30 FPS, no throttling, texture memory flat. Asked for a log if it comes back. Also asked for Wiimmfi (#90) |

## Confirmed

| Issue | What the reporter saw | Date | Next |
| --- | --- | --- | --- |
| [#510](https://github.com/chrissotraidis/kartpad/issues/510) | Three cups on 0.8.13 with Smoothest, no lag (log: 30 FPS, no throttling, texture memory flat) | 28 Nov | Chris decides whether to close; one more long session would make it firmer |

## Remaining work

1. **Mac menus match Android, iPhone and iPad** (next week): port 30 FPS Races and Simpler Computer Karts to
   the Mac runtime, add Speed & Graphics, use the shared names. See [to-do](TODO.md#next-week-mac-menus-match-android-iphone-and-ipad).
2. **iPhone/iPad menus in the Simulator.** The Simulator build stops on the Dawn archive: the pinned hash is
   `feb5c4e0…`, the cached copies are `1bf95e9f…`. Rebuild it with `scripts/build-dawn-ios-simulator.sh`,
   then run release checks 7–11 in the Simulator.
3. **Retro Rewind upstream report.** Chris posts the note in
   [reply drafts](artifacts/2026-11-28/reply-drafts.md) as a new rr-pulsar issue if he wants Retro Rewind to
   fix its XML. KartPad's mapping steps aside once the XML lists the files.
4. **The eight-course memory loop.** `scripts/android-course-memory-loop.sh` loses sync with the menus (it
   must start on the title screen, and short taps don't register reliably). Make it wait for the title
   screen and hold each press, then record a 0.8.13 baseline for release check 6.
5. **Measure the Speed presets** on the emulator, free and shared core (release loop R4), including whether
   Balanced helps on its own. The README says neither has been measured on a phone.
6. **iOS runtime pin.** 0.8.13 pins `25e015d`; `kartpad-ios` also has `515f901` (iPad portrait
   orientations for the TV-display work). Decide together with that work before the next iOS repin.
7. **Runtime comment fix** (wiicompiled #44–#47, comment only): pin with the next runtime change.
8. **Slow-phone plan items left** ([to-do](TODO.md#next-build-help-slow-android-phones-without-new-hardware)):
   the one-tap performance check, the bug-report template field, and folding the Snapdragon duplicates into
   #104 (needs Chris).
9. **Interrupt-flag fix** (release loop R8, DriftDroid parity loop P2).
10. **#537** (online "disc error" kick) still needs the reporter's `ERROR: DVD read failed` line. It isn't
    the #131 cause.
11. **Next release notes:** the 0.8.13 source archive carries the first wording of the movie claim ("decodes
    the same as before"); nothing to change in 0.8.13, but keep the corrected wording.

## Docs updated for 0.8.13

README (current release, speed table, menu paths), STATUS, CURRENT-LOOP, SETTINGS (map, Speed, where things
moved), KNOWN-ISSUES (#131, menu paths), TODO (Mac, slow-phone plan status), FUTURE-FEATURES, MAINTENANCE-BOARD,
INSTALL_ANDROID, RELEASING_ANDROID, release notes. When touching a doc, check it says **Speed & Graphics**
(Graphics & Performance only in history) and doesn't call a 0.8.13 change "the next version".

## Journal

Newest first.

- **11 December (Wave 8 — Runtime GX HLE CPU optimizations across all 4 `wiicompiled` forks + live DSU ObjC++ loopback execution test):**
  - **Unchanged-texture `GXLoadTexObj` bind-only fast path (`wiicompiled#49`–`#52`, adapted from DriftDroid `ef99dbe`):** added `TexObjSlot::loadValidated` cleared on every slot mutation (`gx_internal.h`, `gx_objects.cpp`, `gx_texture.cpp`), skipping metadata re-derivation/re-validation on unchanged non-palette textures (~0.7 ms/frame single-core CPU win on slow ARM64 devices).
  - **4,096-slot cache-line display-list front cache with successor prefetch (`wiicompiled#49`–`#52`, adapted from DriftDroid `1d10913` / `ef99dbe`):** upgraded `gx_dl.cpp` to 64-byte aligned `FrontSlot[4096]` with inline probe fields (avoiding cold `DlScanCacheRecord` pointer chases on register-only lists) and `LinkAndPrefetchDlSuccessor` (`__builtin_prefetch` on the next call's slot, record, and guest bytes).
  - **#91 verification:** added a compiled & executed Objective-C++ localhost UDP loopback test for `KartPadDsuController` in `tests/test_apple_120fps_and_mac_speed.py` proving background DSUC subscription, DSUS pad/tilt ingestion, Classic Controller button/stick merge, physical-stick priority, and `stop` state clearing.

- **11 December (Wave 7 — Android heat warning, Mac `.rkg` ghost & save manager parity, and live Apple TV/iOS DSU motion controller `#91`):**
  - **Android Heat Warning (`docs/FUTURE-FEATURES.md`, `#566`, `#576`, `#339`):** extended `KartPadThermalMonitor` (`KartPadThermalScaler.kt`) with `PowerManager.OnThermalStatusChangedListener` (API 29+) and `KartPadThermalNotice` (10-minute cooldown, scaling-aware message when thermal status reaches `MODERATE+` or when **Thermal Resolution Scaling** steps down), wired into `KartPadActivity` and covered by Kotlin JVM unit tests in `tests/android_vulkan_driver_options/VulkanDriverOptionsTests.kt`.
  - **Mac `.rkg` Ghost Import/Export (`#295`) & Save Backup/Restore (`#234`, `#203`):** wired `showGhostManager:` (`KartPadOriginalGhosts`, `KartPadStageOriginalGhost`, `KartPadCancelPendingGhost`), `showSaveManager:` (`KartPadReadSave`, `KartPadStageSaveRestore`, `KartPadCancelSaveRestore`), and startup `KartPadApplyPendingRetroGhost` into `apple/macos/KartPadMacShell.mm`, the **Data** menu bar, and **KartPad Settings → Game & Data** (`apple/macos/KartPadMacSettings.inc.mm`).
  - **#91 (DSU / Cemuhook live motion controller on Apple TV & iPhone/iPad):** added shared `apple/mobile/KartPadDsuController.inc.mm` (dedicated background poll thread over `kartpad::input::dsu::UdpClient`, lock-free disabled fast path, one-shot trick latch, background stop/clear) wired into `apple/tvos/KartPadTVRuntimeHost.mm` (**DSU Motion…** setup button + controller gate + Player 1 Classic input merge) and `apple/ios/KartPadRuntimeOverlayHost.mm` (**⋯ → Controls → DSU Motion Controller (Experimental)…**).

- **11 December (Wave 6 — Background shader worker priority/checkpointing across all 4 runtimes + iOS external-display scene guard + issue updates):**
  - **Shader worker CPU throttling & prewarm checkpoints (`wiicompiled#49`–`#52`):** lowered background `ShaderWorker` priority (`nice +10` on Android, `QOS_CLASS_UTILITY` on Apple Efficiency cores) while keeping first-use priority compiles at normal/`QOS_CLASS_USER_INITIATED` priority, named the thread `ShaderWorker`, and added 1,000-pipeline Vulkan prewarm checkpoints on Android (`aurora-main/lib/gfx/pipeline_cache.cpp`) so interrupted shader precompiles keep progress across restarts (`#614`, `#576`, `#609`, `#339`).
  - **#100 (iOS external-display scene selection hardening):** added `KartPadPrimaryApplicationWindowScene()` in `apple/ios/KartPadRuntimeOverlayHost.mm` so the game chooser, ProMotion refresh detection, and fatal-error alert always target the active `UIWindowSceneSessionRoleApplication` scene rather than an external display scene returned first from `connectedScenes`.
  - Posted concise progress updates on `#304`, `#609`, `#576`, and `#91`.

- **11 December (Wave 5 — iOS 120 FPS ProMotion, Mac Speed parity, and live DSU UDP client `#91`):**
  - **Native 120 FPS Races on iPhone & iPad ProMotion:** added `CADisableMinimumFrameDurationOnPhone = true` to `apple/ios/Info.plist` and `apple/ios/RuntimeInfo.plist`, implemented `KartPadProMotionPacer` (120 Hz `CADisplayLink` pinned via `CAFrameRateRangeMake(80, 120, 120)` only while active in foreground), startup crash-guard auto-reset, mutual exclusion with `30 FPS Races` / `Smoothest`, and **⋯ → Speed & Graphics → 120 FPS Races (Experimental)** calling `aurora_set_frame_interpolation_fps(120)` live.
  - **Mac Speed & Graphics parity (`docs/TODO.md`):** opened [wiicompiled#53](https://github.com/chrissotraidis/wiicompiled/pull/53) porting `frame_rate_lock.cpp` and `low_detail_karts.cpp` to `kartpad-macos`, and added **Speed** preset, **30 FPS Races**, and **Simpler Computer Karts** to **KartPad Settings → Speed & Graphics** (`apple/macos/KartPadMacSettings.inc.mm`, persisted in `Config.toml` and live-applied via `dlsym`).
  - **#91 (DSU/Cemuhook live UDP client):** added portable non-blocking POSIX UDP client `runtime/include/kartpad/input/dsu_client.h` (`UdpClient`: DSUC subscription/renewal, source-address filtering, DSUS pad ingestion, stale timeout clear) with real localhost UDP loopback tests in `runtime/tests/dsu_protocol_tests.cpp`.

- **11 December (Wave 4 — Apple Speed & Graphics parity + upstream `wiicompiled` runtime PRs across all 4 forks):**
  - Added **Skip Unready Shaders**, **Disable Wii Copy Filter**, and **Shader Cache…** (size readout + Metal-only or full shader cache clear) to iPhone/iPad **⋯ → Speed & Graphics** (`apple/ios/KartPadRetroRewindInstaller.{h,mm}`, `apple/ios/KartPadRuntimeOverlayHost.mm`), and **Clear Shader Cache…** to Mac **KartPad Settings → Game & Data** (`apple/macos/KartPadMacSettings.inc.mm`, `apple/macos/KartPadMacShell.mm`), with compiled Objective-C++ tests in `tests/test_apple_texture_replacements.py`.
  - Opened four runtime PRs in `chrissotraidis/wiicompiled` porting the remaining DriftDroid Vulkan/memory/P2 runtime wins: [wiicompiled#49](https://github.com/chrissotraidis/wiicompiled/pull/49) (`kartpad-android`: Vulkan `FeatureLevel::Compatibility` fallback, boot-time `SURFACE_LOST` recovery, Tint shader-module RAM release, P2 interrupt-flag carry), plus shared Tint RAM release + P2 interrupt-flag carry on [wiicompiled#50](https://github.com/chrissotraidis/wiicompiled/pull/50) (`kartpad-ios`), [wiicompiled#51](https://github.com/chrissotraidis/wiicompiled/pull/51) (`kartpad-macos`), and [wiicompiled#52](https://github.com/chrissotraidis/wiicompiled/pull/52) (`kartpad-tvos`).

- **11 December (Wave 3 — DriftDroid Vulkan & driver audit + Android submenu overhaul, PR #623):**
  - Audited DriftDroid v1.4.1 (`dorPXP/driftdroid` `63d48fa`) Vulkan, Dawn, Aurora, display pacing, thermal scaling, and AdrenoTools driver handling against KartPad.
  - Added **⋯ → Speed & Graphics → Vulkan & Driver Options** submenu (`KartPadVulkanOptions.kt`, `KartPadDisplayRefresh.kt`, `KartPadThermalScaler.kt`) with live JNI toggles for **Skip Unready Shaders** (`aurora_set_skip_unready_pipelines`) and **Disable Wii Copy Filter** (`aurora_set_disable_copy_filter`), **Match Display Refresh Rate** (`preferredDisplayModeId` 60 Hz / 120 Hz lock), **Sustained Performance Mode**, opt-in **Thermal Resolution Scaling** (`PowerManager.getThermalHeadroom(0)` stepped auto-cool for `#566` / `#339`), and **Clear Vulkan Shader Cache…** (driver-only or full cache reset with size readout).
  - Upgraded **GPU Driver** (`KartPadGpuDriverCatalog.kt` + `KartPadGpuDriverSettings.kt`) with detected GPU/active driver header, Adreno-generation source ranking & build badges (promoting Mr. Purple T30 on Adreno 7xx, K11MCH1 Turnip on Adreno 6xx, warning on Mainline Turnip v32 on Adreno 750), **Remove an Installed Driver…**, **Clear Vulkan Driver Cache**, and a one-tap post-install activation prompt.
  - Recorded the 3 remaining upstream `vendor/runtimes/android` Vulkan candidates (`FeatureLevel::Compatibility` fallback, Tint shader-module cache release, boot-time `SURFACE_LOST` recovery) in `docs/DRIFTDROID-PARITY-LOOP.md`.

- **11 December.** Open-issue fix, optimization, and reply pass on branch `agent/issue-fixes-2026-12-11` (PR #623):
  - **#554 / #566 / #339 (touch-idle clock & refresh drop on HyperOS/LTPO Android 11–16):** added `KartPadGameState` (`GameManager.setGameState(MODE_GAMEPLAY_UNINTERRUPTIBLE)` during play / `loading` during launch shader precompile / `MODE_GAMEPLAY_INTERRUPTIBLE` when menu/editor open or paused), `FLAG_KEEP_SCREEN_ON`, and `KartPadSurfaceFrameRate` (`Surface.setFrameRate` 60 Hz default / 120 Hz on Beta 120 FPS Races, DriftDroid parity P6), all logged and surfaced in `KartPadReportContext`.
  - **#339 / #576 / #609 / #566 (one-tap Phone Speed Check + bug template):** added **⋯ → Speed & Graphics → Check This Phone's Speed** (`KartPadSpeedCheck.kt`) summarizing frame time, game-thread CPU ms/frame, CPU clocks, thermal status, RAM, and Speed recommendation with one-tap **Copy Result**, and updated `.github/ISSUE_TEMPLATE/bug_report.yml`.
  - **#104 / #301 (false custom GPU driver fallback):** `KartPadActivity.restartToGameSelector()` now clears `KartPadGpuDriverSettings.markStarted(this)` alongside `KartPadNativeRuntime.markStarted(filesDir)`, so intentional restarts within 60 s no longer falsely revert a working Turnip driver to Qualcomm 512.762.
  - **#234 / #203 (cross-device full profile transfer):** added **⋯ → Game Data & Saves → Transfer Full Profile…** on Android (`KartPadProfileTransfer.kt`) and iPhone/iPad (`KartPadRetroRewindInstaller` + `KartPadRuntimeOverlayHost`), exporting/importing console identity (`setting.txt`), Mii database (`RFL_DB.dat`), saves (`rksys.dat`), Retro ratings (`RRRating.pul`), and country in one SHA-256-verified `.zip` with cold-launch atomic apply and automatic pre-import backups.
  - **#617 (Retro Rewind mods parity on iPhone, iPad, and Mac):** ported Retro Rewind asset-override mod management (`RetroRewindMods`, `riivolution/kartpad-mods.xml`, `[paths] overlay_roots` Retro-only sync, and `.pul`/`.dol`/`.rel`/`.gct`/`<memory>` code-patch rejection) to iPhone/iPad (`KartPadRetroRewindInstaller` + `KartPadRuntimeOverlayHost`) and added **Open Retro Rewind Mods Folder** on Mac.
  - **#618 (HD texture replacements across all platforms):** added iPhone/iPad in-app **⋯ → Speed & Graphics → HD Textures…** importer/toggle and Mac Settings toggle + folder button, plus an O(1) mtime-keyed summary cache on Android and iOS so opening Speed & Graphics with large HD packs never walks thousands of files on the UI thread.
  - **#614 (launch shader precompile optimization):** gated default-off `pipeline_cache.db` cleanup behind a `precompile_batches.active` marker so default launches no longer open SQLite READWRITE on the UI thread.
  - **#91 (DSU/Cemuhook portable protocol core):** added header-only C++20 `runtime/include/kartpad/input/dsu_protocol.h` (DSUC/DSUS framing, IEEE CRC-32, low-pass gravity separation, tilt calibration, shake-to-trick, and stale-input timeout clearing) with ASAN/UBSAN test `kartpad.input.dsu-protocol`.
  - **Release reliability:** hardened `scripts/android-course-memory-loop.sh` to wait for `KartPadPerf` title screen and hold touch presses (`swipe` 180 ms) instead of instant taps.
  - Verified across iPad Air 11-inch (M4) Simulator, iPhone 18 Pro Simulator, all three Apple Objective-C++ SDKs (`iphonesimulator`, `iphoneos`, `macosx`), macOS AppKit Settings UI test, Android Debug APK (`build-android-fixture.sh`) live on Android 16 Emulator (`emulator-5554`), portable C++20/ASAN/UBSAN suites, and the full pytest suite.

- **28 November, evening.** Chris posted the Discord announcement. Michele (#510) reported no lag over
  three cups on 0.8.13 with Smoothest; his log confirms it; replied, and pointed his Wiimmfi request to
  #90. CURRENT-LOOP's 18–20 November list is marked superseded by this loop.

- **28 November.** 0.8.13 published as Latest (Chris's decision; the release loop had planned a prerelease
  because no slow or Snapdragon phone ran it). Files downloaded anonymously and matched SHA256SUMS; the
  in-app update API reports v0.8.13. Replies posted on #104, #131, #301, #493, #510, #554, #566, #576, #584.
  Discord post and banner made. After publishing, the PadMint player checks against Latest passed for Android (6 min), iPhone/iPad (5 min) and Mac (12 min), from PadMint `main` (`cea6b43`).
