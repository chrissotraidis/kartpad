# KartPad known issues

Current for **KartPad 0.8.17** (28 December 2026). Each item links its GitHub
issue, where updates appear first. If your problem isn't here, see the
[reporting guide](REPORTING.md). The September evidence register is kept in
the [archive](archive/known-issues-through-2026-09.md).

## Setup and game data

- **Fixed in 0.8.6: every PadMint build of 0.8.5 stopped in preflight with
  `WiiCompiled does not match dependencies.lock.json`.** On 23 October the
  upstream WiiCompiled project turned one of its folders into a submodule, and
  0.8.5's setup could no longer check out the version KartPad pins. 0.8.6
  checks out the pinned version directly. Build 0.8.6 with PadMint; you don't
  need to delete anything, because a new release gets a fresh source folder.
  [#509](https://github.com/chrissotraidis/kartpad/issues/509)
- **Mac build stops at `CERTIFICATE_VERIFY_FAILED` before compiling.** A
  secure download failed its certificate check. The 0.8.1 recipe could switch
  from PadMint's own Python to another one on PATH during setup; 0.8.3 keeps
  PadMint's Python. The cause on the reporting Mac isn't confirmed. Keep
  certificate checks on. [#475](https://github.com/chrissotraidis/kartpad/issues/475)
- **KartPad says "Game Data Import Failed" or asks for a "Wii common key".**
  You selected a disc image (ISO or WBFS). On iPhone and iPad the dialog tells
  you to save `common-key.bin` in **On My iPhone/iPad → KartPad** and import
  the disc again. You do not need that key. Choose **Import from Extracted
  Folder…** (on Android, **Import from Extracted Game Data Folder…**, or **Use
  Extracted Folder…** on the **Disc Images Need Your Wii's Key** dialog) with
  a folder from Dolphin's **Extract Entire Disc**. A zip of that folder also
  works (**Import Game Data Zip…** on Android 0.7.11 and newer). Steps:
  [Android](INSTALL_ANDROID.md#2-make-your-game-data-folder),
  [iPhone/iPad](INSTALL_IPA.md#2-make-your-game-data-folder).
- **"Ready to play", then "The game stopped because the game data is
  incomplete" (often naming a movie such as `thp/title/title_SD_50.thp`).**
  The game data copy didn't finish, for example a folder only partly
  downloaded from iCloud Drive or another cloud drive. Make sure the whole
  folder is downloaded (in Files or Finder: **Download Now**), copy it again
  and reimport. From 0.7.14, KartPad checks every file when you import and on
  the game chooser, and names the missing file there instead of after you press
  Play. [#370](https://github.com/chrissotraidis/kartpad/issues/370)
- **Android, fixed in 0.7.13: "The game stopped because DVD data is
  unavailable" the first time you play Retro Rewind right after downloading
  it.** Starting it again worked. Before 0.7.13, the download left the game
  with settings read before KartPad set them up.
- **Only PAL (Europe) RMCP01 revision 0 works.** USA, Japan and Korea discs
  aren't supported yet. [#203](https://github.com/chrissotraidis/kartpad/issues/203)

## Graphics (Android)

- **Characters missing, invisible, white or washed out on Snapdragon phones**, while
  tracks, karts and items look fine; often only a face, eyes or a moustache draws on
  Character Select (and characters may reappear on the trophy presentation screen).
  This happens on both Original Mario Kart Wii and Retro Rewind — it is a Qualcomm
  stock Vulkan driver bug, not a Retro Rewind or game-data issue.
  Every affected phone that has sent a log so far uses Qualcomm's stock driver from
  the **512.762** series: the Galaxy S24 and S24 Ultra and a OnePlus tablet
  (OPD2403), all Adreno 750, and the Moto G85 (Adreno 619). Newer Snapdragon 7 Gen 3
  / Adreno 720 phones (such as the **Honor 400**, reported December 2026) and the
  Honor 400 Smart also show the same missing-body symptom. The two phones seen on
  the older 512.502 driver (Adreno 640 and 650) don't have the problem, and Adreno
  8xx draws characters with **Automatic**.
  **A Turnip driver fixes it on both phones that have tried one.** The Galaxy
  S24 Ultra draws every character on both graphics engines with Turnip v30
  (Mr. Purple's PurpleVK build), and the Moto G85 does on Classic with an
  AdrenoTools driver. Custom drivers really load from 0.8.9 (0.8.6 to 0.8.8
  quietly used the phone's driver whatever you chose), and from 0.8.10 a
  driver that freezes the game or breaks the picture is switched off at the
  next start, so trying one is safe. From 0.8.12, **⋯ → Speed &
  Graphics → Recommended for This Phone** names your GPU and Qualcomm driver
  build, and its **Get a Driver…** button opens step 1 (on `main` for the next
  release, the one-time startup advice covers `512.762+`, **Get a Driver…** is
  always available in **Recommended for This Phone** on Adreno 6xx/7xx, and
  **Help → GPU Driver (Fix Invisible Characters)…** is also reachable from the
  start screen):
  1. **⋯ → Speed & Graphics → GPU Driver → Add Driver…**, then
     **Download a Driver…**. From 0.8.13, **Mr. Purple's Turnip**
     is in that list; on an Adreno 7xx phone such as the S24 Ultra, pick
     **T30**. On **Adreno 710 / 720** phones (such as the Honor 400 / Snapdragon
     7 Gen 3), start with Mr. Purple's **T30**, and if T30 freezes or doesn't
     fix characters, try a recent build from **Turnip and Qualcomm (K11MCH1)**,
     which includes `a710/a720` patches. On **Adreno 6xx** (such as Moto G85),
     pick a Turnip build from **K11MCH1**. Or use **Install from a .zip File…**
     for a package you downloaded yourself.
  2. Activate the driver and restart the game. The **GPU Driver** row says
     whether the driver loaded.

  Not every Turnip build works on every phone. On the S24 Ultra, Mainline
  Turnip v32 froze the game twice and KartPad went back to the phone's driver.
  From 0.8.14, intentionally tapping **Restart to Selector** within 60 seconds
  no longer counts as a failed driver start.
  On the Moto G85 the WiiCompiled 0.9 (Beta) engine shows black screens with
  either driver, so stay on **Classic** there. Turnip can also be slower than
  the phone's driver (a Poco F4 lost frame rate with it). The Galaxy S24,
  OnePlus tablet, Honor 400 and Honor 400 Smart reports haven't confirmed yet
  which specific Turnip build works best on those models.

  The **Character Graphics Test** options under **Graphics Diagnostics…** don't
  fix this on the phone's own driver. The S24 Ultra tried each of them between
  0.7.3 and 0.8.4 (repacked vertices, native uniform buffers, matrix rows like
  Dolphin, a bone index per vertex); the history is in
  [#104](https://github.com/chrissotraidis/kartpad/issues/104). A different
  driver draws the same frames correctly, so the fault is in how Qualcomm's
  stock driver runs KartPad's character shaders. What exactly it trips on isn't
  known, and finding it needs one of these phones.
  [#104](https://github.com/chrissotraidis/kartpad/issues/104),
  [#301](https://github.com/chrissotraidis/kartpad/issues/301),
  [#472](https://github.com/chrissotraidis/kartpad/issues/472),
  [#492](https://github.com/chrissotraidis/kartpad/issues/492),
  [#552](https://github.com/chrissotraidis/kartpad/issues/552)
- **Snapdragon 8 Elite / Adreno 8xx:** fixed by **Automatic** in 0.7.10
  (confirmed on the OnePlus 15). If karts or item boxes go missing in Retro
  Rewind, choose **Experimental: fix broken characters** instead.
  **Automatic** only applies this fix to Qualcomm's own driver. From the
  release after 0.8.11 it stays off with a custom driver such as Turnip or
  PurpleVK (a repackaged Qualcomm driver keeps it), which saves the cost of
  repacking every draw; no Adreno 8xx phone has confirmed how a custom driver
  draws without it. If meshes or textures stretch with one, choose
  **Experimental: fix characters and track textures** in
  **Graphics Diagnostics… → Character Graphics Test**.
- **PowerVR GPUs** (for example Moto G54): the 3D scene breaks up. The cause is
  not found yet; 0.7.10's log ruled out the GPU's shader limit. [#304](https://github.com/chrissotraidis/kartpad/issues/304)
- **Moto G75:** crashes while loading the game; we need a diagnostic log.
  [#332](https://github.com/chrissotraidis/kartpad/issues/332)
- **AYN Thor:** black bars even with full screen. Photos on 0.8.1 still showed
  the bars with Fill Screen on. SDL could switch the game window back out of
  fullscreen after KartPad hid the system bars; 0.8.3 keeps it fullscreen
  (checked on an Android 14 emulator). It still needs confirming on a Thor.
  [#202](https://github.com/chrissotraidis/kartpad/issues/202)

## Setup on iPhone and iPad

- **Choosing the extracted folder in Files: Open does nothing.** Players report
  this on real iPhone and iPad hardware. **Import from Extracted Folder…** opens
  a picker that only chooses folders and always reports back after Open, so a
  current build should return an answer instead of stalling on Open; the
  Simulator passes and device confirmation is still open. Two things to rule
  out first: a folder still stored in the cloud that has not finished
  downloading, and an app installed inside a sandboxing loader such as
  LiveContainer, which is not a verified way to run KartPad. In LiveContainer,
  long-press KartPad, open its **Settings** and turn on **Fix File Picker**; a
  player confirmed that makes Open work (#539). Otherwise, put
  the folder (with `sys` and `files` directly inside) in **On My iPhone/iPad →
  KartPad**, then import it from there. The `ios-for-padmint.ipa` alone cannot
  play the game; importing DATA does not supply the translated game code.
  [#380](https://github.com/chrissotraidis/kartpad/issues/380),
  [#539](https://github.com/chrissotraidis/kartpad/issues/539)

## Graphics (Apple)

- **iPhone 16, iPhone 18 Pro and iPad Air 4th gen:** the screen flickers while
  the Wii safety screen fades out, then plays normally. Cause found: the game
  draws that screen while the Wii's "VI black" is still on, and KartPad showed
  a black frame between the game's own frames; which one reached the screen was
  down to timing, so it wasn't about 60 Hz screens. Fixed in 0.8.9
  (black no longer covers the game's frames); confirmed on the iPhone 18 Pro
  Simulator, not yet on an affected iPhone. [#390](https://github.com/chrissotraidis/kartpad/issues/390)
- **Mac, two players:** characters drawn outside their karts. [#127](https://github.com/chrissotraidis/kartpad/issues/127)

## Performance

- **Short pauses** the first time a menu or course appears, while KartPad
  prepares its graphics. They get rarer the more you play.
- **Slow on mid-range and older phones.** The game runs on one processor core,
  so its speed follows that core's speed. A race frame takes about 14.5 ms on
  a Pixel 9 Pro XL, about 29 ms on a Dimensity 7300 and about 45 ms on a Helio
  G85; 60 FPS needs 16.7 ms. Lowering the render resolution usually helps
  little; resolutions above 1× still cost GPU time, so start at **1×**. Turn on
  **30 FPS Races** and **Simpler Computer Karts**, and see
  [what to expect on your phone](../README.md#what-to-expect-on-your-phone).
  The speed work is tracked in [#339](https://github.com/chrissotraidis/kartpad/issues/339);
  what's planned next is in [to-do](TODO.md#next-build-help-slow-android-phones-without-new-hardware).
- **Android, 120 FPS Races (Experimental, 0.8.12) on the Classic engine:**
  on a Pixel 9 Pro XL, Classic races dropped to 47–57 FPS with stutter with
  the switch on, against 59 FPS with it off. On the WiiCompiled 0.9 (Beta)
  engine the same phone held a steady 120 FPS. Use it with Beta, or leave it
  off. The Beta engine only adds frames on a screen faster than 60 Hz. From
  0.8.13 the switch is only shown with the Beta engine, and Classic
  ignores a saved choice.
- **Android, WiiCompiled 0.9 (Beta) engine: much slower than Classic on many
  phones, in menus and races (fixed in 0.8.7).** The beta locked its
  game, graphics-command and render threads onto a single CPU core. On a Pixel
  9 Pro XL at 4× render resolution, a Luigi Circuit race ran at 19–22 FPS on
  0.8.6's beta and 48–60 FPS with the fix, with the phone cool both times.
  Lowering the resolution doesn't help, because the limit is that one core.
  Because the game's clock follows its frame rate, the slowdown also made
  races run in slow motion. 0.8.7 also reports real frame times to Android, so
  the phone raises its CPU speed when frames run long; on the same Pixel the
  race then held 60 FPS at 3×. On 0.8.6, use **⋯ → Graphics & Performance →
  Graphics Engine → Classic**.
- **Android: slow motion after several cups in a row.** Partly fixed in
  0.8.9. KartPad kept the textures and shaders of every course until it was
  restarted (a Galaxy S10 Lite grew from about 650 MB to 1.1 GB over two
  cups); it now releases them. On 0.8.10 the same phone played four cups in a
  row cleanly, then slowed again after one cup was restarted several times,
  with memory still at 650 MB. Its log shows the game's one busy thread
  working 88–95% of the time even while it holds 60 FPS (about 15.6 ms of
  each 16.7 ms frame), so anything extra, such as the phone warming up, drops
  it below 60 FPS and the race runs in slow motion. On a phone this close to the
  limit, **⋯ → Speed & Graphics → Speed → Smoothest** (30 FPS Races and Simpler
  Computer Karts) keeps races at normal speed. The **WiiCompiled 0.9 (Beta)** graphics engine is also worth a try at
  60 FPS: on the Android emulator its game thread does about a quarter less
  work per frame than Classic's. That hasn't been measured on a phone, and the
  beta still draws wrong on some (see Graphics above).
  [#510](https://github.com/chrissotraidis/kartpad/issues/510)
- **Android: menus drop to 15–30 FPS, often after something interrupts the
  game** (a notification, the volume panel, switching apps), and stay slow
  until the next race. Cause found for the menus that play video thumbnails
  (the main menu and the single-player menus): the game decodes those videos
  on a background thread, and KartPad let that thread finish a whole video
  frame before the game's own frame could start. Once one game frame started
  late, the video fell behind and kept the following frames late too. Fixed in
  0.8.11 ([#564](https://github.com/chrissotraidis/kartpad/pull/564)), measured
  on the Android emulator only. The slow Retro WFC lobby in
  [#554](https://github.com/chrissotraidis/kartpad/issues/554) plays no video
  and isn't explained yet. Races aren't affected.
- **Honor Magic 8 Lite (Snapdragon 6 Gen 4):** much slower since the latest
  update. 0.8.3 cuts the CPU time of the vertex repack both logs show busy
  (27–34% less in large test cases, same output), but there's no phone
  measurement yet and the cause of the slowdown isn't known.
  [#470](https://github.com/chrissotraidis/kartpad/issues/470)

## Controllers

- **Controllers that send nothing, or the wrong buttons:** 0.7.6 to 0.7.8
  fixed several cases (ipega and other "keyboard" gamepads, a controller left
  with no player). Still waiting on confirmation. [#378](https://github.com/chrissotraidis/kartpad/issues/378)
- **Single Joy-Cons** aren't supported. [#324](https://github.com/chrissotraidis/kartpad/issues/324)
- **Mac, fixed in 0.8.0: a controller that shows as connected does nothing.**
  Xbox, PlayStation and Switch Pro controllers assigned to Player 1 were
  ignored because the keyboard was also active for Player 1. From 0.8.0 the
  keyboard and the controller both work.
- **iPadOS 27 Windowed Apps on an external display: controller input stops when
  the mouse pointer moves back to the iPad screen.** Confirmed from a player
  diagnostic log (`0.8.16`, iPadOS 27.2.1, Xbox Wireless Controller) that
  KartPad stays at 60 FPS with zero controller-disconnect or resign-active
  events; iPadOS stops routing `GCController` events to the external window when
  pointer focus leaves it and ignores `GCController.shouldMonitorBackgroundEvents`
  on iPadOS. Workaround: keep the pointer on the external display or use Display
  Mirroring. A dedicated external-display output scene (`UISceneAccessory.externalNonInteractive`)
  is tracked alongside [#100](https://github.com/chrissotraidis/kartpad/issues/100).
  [#644](https://github.com/chrissotraidis/kartpad/issues/644)
- **Mac Wii Remote.** A Classic Controller Pro has input lag and no D-pad
  ([#306](https://github.com/chrissotraidis/kartpad/issues/306)). On 0.8.1, a
  Wii Remote Plus (`RVL-CNT-01-TR`) did not connect, and an original remote
  left Controller Settings when a Nunchuk or Classic Controller was attached
  ([#476](https://github.com/chrissotraidis/kartpad/issues/476)). Both are the
  same Mac Wii Remote path. Up to 0.8.10, Mac builds left out KartPad's
  Wii Remote fixes to SDL, so attaching an extension dropped the remote until
  KartPad restarted and the Classic Controller D-pad never worked. A remote
  could also come up Unassigned because it no longer matched the slot saved
  for it on an earlier connection. 0.8.11 applies those fixes and
  lets an unmatched controller drive Player 1 when Player 1's saved
  controller isn't connected. Neither has been checked on a physical
  controller yet.

## Online

- **Retro Rewind online says "Invalid pack version! Please update or reinstall
  your pack to log in. Error Code: 22010".** Retro WFC accepts only the current
  Retro Rewind, and KartPad compiles Retro Rewind's game code into the app, so
  every platform needs a matching build. KartPad 0.8.17 uses Retro Rewind 6.14.3
  with the updated 27 December Retro-WFC payload (fixing missing Room Browser
  VR/BR and stalled leaderboard updates after Retro Rewind's maintenance;
  [#642](https://github.com/chrissotraidis/kartpad/issues/642)). On Android,
  update the app in place, then install the pack from its card. On Apple
  devices, build the matching version with PadMint. See the
  [0.8.17 release checks](releases/v0.8.17.md) for the status of live online
  play.
- **Finding a room fails on mobile data** (error 86420) while Wi-Fi works. Many
  carriers block the direct player-to-player connections the game uses; use
  Wi-Fi or a VPN. [#405](https://github.com/chrissotraidis/kartpad/issues/405)
- **Retro WFC sign-in or room search drops with Error Code `61010` or `85020`.**
  When Retro WFC's game servers (`gpcm.gs.play.rwfc.net:29900` or
  `mariokartwii.ms19.gs.play.rwfc.net:28910`) are degraded (`Server Status:
  UNSTABLE`) and reset incoming TCP connections, Mario Kart Wii reports `61010`
  (login) or `85020` (Worldwide search). Retrying usually succeeds once a
  connection is accepted; from KartPad 0.8.16, Apple builds also survive
  mid-send TCP resets cleanly instead of exiting on `SIGPIPE`.
- **An online race can drop with "You were disconnected from the other players."** The 0.8.14 candidate signs in to Retro WFC with Retro Rewind 6.14.0. Two Mac worldwide races disconnected before results. All three private Mac–iPad Simulator races disconnected. The iPad showed 83337 with the Mac hosting at 30 FPS and with the iPad hosting at 60 FPS. Both clients could reconnect. In a follow-up race the Mac login connection disappeared before the iPad showed 83337. The same code appeared when the Mac quit before racing. The controlled runs matched the game’s roughly 30-second timeout for unchanged controller input. An actively steered two-player race through results remains unverified. [Disconnect investigation](ONLINE.md#what-error-83337-establishes).
- **Moving an online identity or rating** between devices: raw `rksys.dat` save restore alone does not carry console identity or Miis. From 0.8.14, **Game Data & Saves → Transfer Full Profile…** on Android, iPhone, and iPad exports/imports console identity (`setting.txt`), Miis, saves, Retro ratings, and country together as one validated private `.zip` between KartPad installs (and from 0.8.15, standalone **Restore Retro Ratings…** / **Restore Retro Friends…** also imports `RRRating.pul` / `RRFriend.pul` from PC / Wheel Wizard; [#634](https://github.com/chrissotraidis/kartpad/issues/634)).
  [#234](https://github.com/chrissotraidis/kartpad/issues/234) More in [online status](ONLINE.md).

## Confirmations

The crash after the last race of a Retro Rewind cup ([#131](https://github.com/chrissotraidis/kartpad/issues/131),
[#493](https://github.com/chrissotraidis/kartpad/issues/493)) happens only with Retro Rewind set to a language
other than English: Retro Rewind's XML leaves out the language award archives its code asks for. 0.8.13 maps
them; checked in Spanish on the emulator, both endings. It stays open until a player confirms. On 0.8.12,
setting Retro Rewind to English avoids it. Android updates itself
from 0.7.14, and iPhone, iPad and Mac show an update notice from 0.8.0
([#377](https://github.com/chrissotraidis/kartpad/issues/377)); those Apple
platforms still install through PadMint. Hiding the ⋯ button with a controller
([#402](https://github.com/chrissotraidis/kartpad/issues/402)) was confirmed
and is closed. Shake to Trick ([#430](https://github.com/chrissotraidis/kartpad/issues/430))
and the app icon choice ([#437](https://github.com/chrissotraidis/kartpad/issues/437))
shipped in 0.8.0 and are closed.

## Feature requests

Separate music and game-sound volume ([#411](https://github.com/chrissotraidis/kartpad/issues/411)) is in ••• → **Sound…** on
Android (0.7.14) and iPhone/iPad (0.7.15), and in **Game → Game Settings… →
Audio** on Mac.

iPhone, iPad and Mac can't update themselves: each new KartPad, and almost
every Retro Rewind update, needs a new build from PadMint. From 0.8.0 the apps
say when an update is out.

A second screen on dual-screen Android devices
([#454](https://github.com/chrissotraidis/kartpad/issues/454)) is requested and
not released. The optional touch control that holds the item button shipped in
0.8.5 ([#473](https://github.com/chrissotraidis/kartpad/issues/473)).

Older iOS and macOS versions ([#300](https://github.com/chrissotraidis/kartpad/issues/300)),
AirPlay and external displays ([#100](https://github.com/chrissotraidis/kartpad/issues/100)), DSU controller apps ([#91](https://github.com/chrissotraidis/kartpad/issues/91)) and
Wiimmfi ([#90](https://github.com/chrissotraidis/kartpad/issues/90)). They're open, with no release planned yet.
Time Trial ghosts can be moved for both games: on Android, iPhone and iPad from 0.8.14,
and on Mac from 0.8.16 ([#295](https://github.com/chrissotraidis/kartpad/issues/295)).
