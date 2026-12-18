# KartPad to-do

**Single canonical document for all planned changes and enhancements to KartPad.**
Add new feature work, UX improvements, and behavioral changes here rather than
creating separate enhancement docs. Each item says why, what "done" looks like,
and where the work lives.

## Retro Rewind 6.14 online save, rating and friend-list transfer

*Added 16 December 2026, from a Discord iOS player report after 0.8.14. Implemented in the 0.8.15 candidate (build 281); field confirmation on physical iOS/Android devices pending.*

**Why.** An iOS player imported their PC/Wheel Wizard `rksys.dat` into KartPad
0.8.14 (Retro Rewind 6.14.0). Their PC friend code transferred (it lives inside
`rksys.dat`), but Retro Rewind still showed 5000 VR, E rank and their previous
KartPad profile's friend list. Checking Retro Rewind 6.14's Pulsar code
(`RRRating.cpp`, `RRFriend.cpp`, `ServersideRating.cpp`) against KartPad's
transfer code turned up four gaps across iOS and Android:

- **Ratings moved and changed format in 6.14.0.** Retro Rewind 6.14 stores
  VR/BR in `NAND/shared2/Pulsar/RRRating/RRRating.pul` using v2 format
  (`magic = 0x52525254`, `version = 2`, `capacity = 100`, 12-byte
  `{u32 pid, u32 vr, u32 br}` entries up to `1,000,000`, plus an optional
  appended 8-byte `PendingRace {u32 pid, u32 penalizedVR}`). Both
  `Transfer Full Profile…` (iOS & Android) and Android's
  `Restore Retro Ratings…` still hardcode the pre-6.14 path
  (`NAND/shared2/Pulsar/RetroRewind6/RRRating.pul`) and v1 float format
  (`version = 1`, 1608/1640 bytes, max `10000.0`).
- **Expanded friend list is a separate file in 6.14.0.** Retro Rewind 6.14
  stores its 120-friend roster in `NAND/shared2/Pulsar/RRFriend/RRFriend.pul`
  (`4 × 0x3a20 = 59,520` bytes). Neither `Manage Saves…` nor
  `Transfer Full Profile…` transfers or clears it. When a player imports a new
  `rksys.dat` over an existing KartPad install, the existing `RRFriend.pul`
  overrides the friend list inside the imported save.
- **No PC / Wheel Wizard companion import on iOS.** iOS `Manage Saves…` only
  imports raw `rksys.dat`, and `Transfer Full Profile…` only accepts
  KartPad-exported `.zip` bundles (`manifest.json` + SHA-256). iOS has no way
  to import PC/Dolphin/Wheel Wizard `RRRating.pul` or `RRFriend.pul` files.
- **Server-side VR reporting risk and NHTTP check.** In 6.14.0
  (`ServersideRating.cpp`), finishing an online race calls
  `SaveAndReportRatings()` and reports local VR/BR to RWFC, which can
  overwrite a player's server-side rating if they race at 5000 VR before
  importing ratings. We also have not verified whether KartPad's NHTTP layer
  reaches `http://play.rwfc.net/api/mkw_rating?pid=<pid>` during login.

**What to do, in order:**

1. **Update `RRRating.pul` handling to 6.14.0 v2 on Android and iOS.**
   Support `NAND/shared2/Pulsar/RRRating/RRRating.pul` (v2 validation, bounds
   up to `1,000,000`, safe handling of the optional 8-byte `PendingRace` tail)
   while keeping legacy v1 `RetroRewind6/RRRating.pul` read/migration support
   for older PC backups. Update `KartPadProfileTransfer.kt`,
   `KartPadRatingStorage.kt`, `KartPadRatingCompanion.kt`, and
   `KartPadRetroRewindInstaller.mm`.
2. **Add `RRFriend.pul` to full profile transfer and `rksys.dat` restores (Android and iOS).**
   Include `NAND/shared2/Pulsar/RRFriend/RRFriend.pul` (exact 59,520-byte
   check) in `Transfer Full Profile…` on both platforms. When restoring a
   standalone Retro Rewind `rksys.dat` via `Manage Saves…`, back up and clear
   any existing local `RRFriend.pul` (or let the player import a matching
   `RRFriend.pul`) so old KartPad friends do not mask the imported save's
   friend list.
3. **Add PC / Wheel Wizard companion import on iOS (and align Android).**
   Under **Manage Saves…** (or **Transfer Full Profile…**), let iOS and
   Android players import standalone PC/Dolphin/Wheel Wizard `RRRating.pul`
   (v1 or v2) and `RRFriend.pul` files alongside a restored Retro Rewind
   `rksys.dat`, with automatic pre-import backups and cold-restart application.
4. **Warn before racing at default VR and verify SSVR NHTTP.**
   After a standalone Retro Rewind `rksys.dat` restore, remind the player in
   the confirmation dialog to check VR offline (and import `RRRating.pul`
   first) before racing online so 5000 VR is not reported back to RWFC.
   Separately verify whether KartPad's NHTTP stack completes
   `GET http://play.rwfc.net/api/mkw_rating?pid=<pid>` on Retro WFC login.
5. **Update `docs/SUPPORT.md`.**
   Bring `docs/SUPPORT.md` up to date with `Transfer Full Profile…` on iOS and
   Android, the 6.14.0 `RRRating.pul` / `RRFriend.pul` paths, and the updated
   PC/Wheel Wizard import steps.

**Done when:**

- Automated tests validate v2 `RRRating.pul` (with and without `PendingRace`),
  legacy v1 `RRRating.pul`, and `RRFriend.pul` on Android and iOS.
- Importing PC/Wheel Wizard `rksys.dat` + `RRRating.pul` + `RRFriend.pul` on
  iOS and Android shows the matching friend code, VR/BR, rank, and friend list
  offline after a cold restart, with pre-import backups preserved.
- Exporting and importing a full KartPad profile `.zip` between Android and
  iOS preserves 6.14.0 ratings and expanded friend lists.
- `docs/SUPPORT.md` matches the shipped flows.

**Where the work lives:** `apple/ios/KartPadRetroRewindInstaller.mm`,
`apple/ios/KartPadRuntimeOverlayHost.mm`, `apple/shared/KartPadMiiManager.mm`,
`android/app/src/main/java/dev/kartpad/android/KartPadProfileTransfer.kt`,
`KartPadRatingStorage.kt`, `KartPadRatingCompanion.kt`, `KartPadActivity.kt`,
and `docs/SUPPORT.md`.

## To do: week of 7 December 2026

Already in main for the next build: [#610](https://github.com/chrissotraidis/kartpad/pull/610) (external runtime profiles), [#612](https://github.com/chrissotraidis/kartpad/pull/612) (dated diagnostic log names) and [#613](https://github.com/chrissotraidis/kartpad/pull/613) (the performance hint line in `console.log`).

1. **Mac menus (below).** Chris gives the go-ahead, then the work is built and Chris plays a race on each Speed preset before the build goes out.
2. **TV orientations.** The branch `codex/tv-extended-display-rebased` goes into the next release once Chris's TV retest passes.
3. **Chris decides:** close [#510](https://github.com/chrissotraidis/kartpad/issues/510) (confirmed smooth on 0.8.13), fold the Snapdragon duplicates into [#104](https://github.com/chrissotraidis/kartpad/issues/104), and post the Retro Rewind upstream report from [reply drafts](artifacts/2026-11-28/reply-drafts.md).
4. **Old draft.** Keep or close [#375](https://github.com/chrissotraidis/kartpad/pull/375) (ghost transfer).

## Next week: Mac menus match Android, iPhone and iPad

0.8.13 gave Android, iPhone and iPad one menu structure (Speed & Graphics with Speed, same page and row names, see [SETTINGS.md](SETTINGS.md)). The Mac wasn't changed and still has its own menu bar (KartPad, Game, Data, Controls, Help) and Settings tabs (Graphics, Audio, Controllers, Game & Data, Advanced). To match:

1. Port 30 FPS Races and Simpler Computer Karts to the Mac runtime. `frame_rate_lock.cpp` and `low_detail_karts.cpp` exist only in the Android and iOS runtimes.
2. Add Speed & Graphics with the Speed choice to the Mac Settings window.
3. Rename and regroup the menu bar and Settings tabs to the shared names ("Controller Settings…", "Frame interpolation" and so on), and update SETTINGS.md.

Check with a local Mac build, a race on each preset, and the Mac player check (release loop goal R7).

## Next build: help slow Android phones without new hardware

*Added 20 November 2026, after 0.8.12.*

**Status after 0.8.13 (28 November):** items 1, 3 and 4 shipped in 0.8.13, plus a **Speed** choice
(Smoothest, Balanced, Best Quality) that the slow-race offer switches to. Items 2, 5 and 6 are still open;
the [after-0.8.13 loop](POST-0.8.13-LOOP.md) tracks them.

**Why.** Almost every open issue is Android, and most are slow phones (#510,
#554, #566, #576, #584, #339) or the Snapdragon 512.762 character fault (#104
and its duplicates). The cause is known: the game runs on one CPU core, and a
race frame takes about 14.5 ms on a Pixel 9 Pro XL, about 29 ms on a Dimensity
7300 and about 45 ms on a Helio G85, against 16.7 ms for 60 FPS. Closing a 2–3×
gap needs structural engine work, and we decided (11 October, confirmed 20
November) not to buy slow test phones, so that work would be measured blind.
These items don't make slow phones faster. They help players get the most out
of the phone they have, and turn "so laggy" reports into numbers we can use.

**What to do, in order:**

1. **Merge the #554 diagnostics** ([#579](https://github.com/chrissotraidis/kartpad/pull/579)):
   touch idle time and CPU clocks in the log, so we can see whether a phone
   slows its CPU when no finger is on the screen.
2. **A one-tap performance check (Android).** **⋯ → Speed & Graphics →
   Check This Phone's Speed** runs about 30 seconds of the game's own attract
   demo and shows a plain result: game-thread milliseconds per frame, the
   expected frame rate, CPU clock range and thermal state, and what to turn on.
   For example: "Your phone needs about 38 ms per frame; 60 FPS needs 16.7 ms.
   Expect about 25 FPS. 30 FPS Races will make races smooth." A **Copy Result**
   button puts a one-line summary on the clipboard for a GitHub issue or
   Discord. The numbers already exist (`KartPadSched`, `KartPadCPU`,
   `[KartPadDiagnostic] kind=frame`); this only gathers and explains them.
3. **Offer the right setting after a slow race (Android).** If a race averages
   under about 50 FPS with 30 FPS Races off, show once: "Races are running slow
   on this phone. Turn on 30 FPS Races and Simpler Computer Karts?" with
   **Turn On** and **Not Now**. Don't ask again after Not Now. On a Snapdragon
   phone on Qualcomm's 512.762 driver, offer Turnip once at first start, using
   the rules in `KartPadPhoneAdvice.kt`.
4. **Hide 120 FPS Races on the Classic engine.** On the Pixel 9 Pro XL it held
   120 FPS on Beta but dropped Classic races to 47–57 FPS with stutter. Show
   the switch only with the WiiCompiled 0.9 (Beta) engine, or show "Needs the
   Beta graphics engine" and turn it off when the player switches to Classic.
5. **Set expectations up front.** Keep the README's
   [What to expect on your phone](../README.md#what-to-expect-on-your-phone)
   table current, ask for the performance check result in the bug report
   template, and answer slow-phone duplicates with a link to the table and the
   check.
6. **Fold the Snapdragon duplicates** (#301, #472, #492, #552) into #104, so the
   512.762 fault has one thread. Needs Chris's OK, because closing notifies
   reporters.

**Done when:** a player on a slow phone gets smooth races without hunting
through menus, and a slow-phone report arrives with a performance check result
we can compare against the table.

**Not in this plan:** the structural speed work (moving graphics bookkeeping
off the game thread, the per-access memory cost, translator code quality).
It's in [Android performance](ANDROID-PERFORMANCE-HANDOFF.md#next-steps-in-order)
and needs a phone that reproduces the slowness before a result can be trusted.

## Updates on iPhone, iPad and Mac

*Added 5 October 2026, after 0.7.14.*

**The gap.** From 0.7.14, Android KartPad updates itself: **Update available →
Update Now** downloads the new APK, checks it and Android installs it. iPhone,
iPad and Mac can't do that:

- **iPhone and iPad:** Apple doesn't let a sideloaded app install apps, so
  KartPad can't replace itself.
- **Mac:** each copy is built by PadMint from the player's own disc, and no
  Mac app is published, so an update means a rebuild.

**Status, 15 October:** step 1 shipped in 0.8.0 and is in the current 0.8.1
release. **Update available** appears on the iPhone/iPad game chooser, and Mac
has **Help → Check for Updates…**. Installing still means a PadMint rebuild.
Step 2, the one-click rebuild in PadMint, is still open.

**What to do, in order:**

1. **An "Update available" notice in KartPad on iPhone, iPad and Mac (done in 0.8.0).** Use the
   same hourly GitHub check Android uses (`KartPadUpdateCheck.kt`): on the game
   chooser, show that a newer version is out and say to rebuild it with
   PadMint, with a link to the release notes. This is in 0.8.0 and later, in
   `apple/ios` and `apple/macos`.
2. **One-click update in PadMint.** PadMint already knows the player's disc and
   settings, so it can offer to rebuild when a new KartPad is out. On Mac
   it can replace the app; on iPhone and iPad it hands the new IPA to the
   player's sideloading tool (Sideloadly, AltStore or SideStore), which still
   does the install. This belongs in the PadMint redesign, not in KartPad.

**Not planned:** AltStore/SideStore source auto-updates. They need a published,
downloadable IPA, and from 0.7.14 we publish only the Android APK.

**Done when:** a player on iPhone, iPad or Mac learns about a new version inside
KartPad, and updating takes one action in PadMint with saves kept.

## Optional touch item hold (#473)

**Done in 0.8.4** (Android and iPhone/iPad; the hold was shortened to 0.67
seconds in 0.8.5). The original plan is kept below for reference.

Requested on Pixel 10a / Android 17 / KartPad 0.8.1, with matching behavior
wanted on iPhone/iPad. Holding L to trail a defensive item competes with
steering and drifting on a touchscreen.

Keep it separate from auto-accelerate and off by default. Proposed behavior:
hold L to lock, press L again to release, show the locked state, and clear it
on menu entry, app backgrounding, controller handoff and layout editing. A short
tap must keep its ordinary item behavior; accessibility needs an equivalent
lock/release action. No saved held button across launches.

Not implemented. Before shipping, check defensive-item trailing and release,
ordinary item use, multiple touches and lifecycle cancellation on Android and
iPhone/iPad. [Request and reply](https://github.com/chrissotraidis/kartpad/issues/473#issuecomment-6159856629).
