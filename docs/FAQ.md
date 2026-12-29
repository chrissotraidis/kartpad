# KartPad FAQ and setup details

The full list of questions and the setup details that don't fit in the
[README](../README.md).

## Which file is which

| File on the release page | What it is |
|---|---|
| `KartPad-v…-android.apk` | **Android: install this.** Ready to play with your game data |
| `KartPad-v…-ios-for-padmint.ipa` | The iPhone app without game code. PadMint uses it; don't install it by itself |
| `KartPad-v…-padmint.json`, `SHA256SUMS` | Used by PadMint and for checking downloads |
| `KartPad-v…-source.tar.gz`, `KartPad-v…-notices.zip` | Source code and license notices |

0.7.9 to 0.7.13 also had ready-to-play iPhone/iPad and Mac downloads. They stay
on those release pages but won't get updates; build newer versions with PadMint.

**PadMint.** [PadMint](https://github.com/chrissotraidis/padmint) builds KartPad from your
own disc on your own computer: choose **Mario Kart Wii**, your disc image and where
you'll play. For iPhone, iPad and Android, it also exports a `KartPad game data`
folder. The Mac build saves an app ZIP; its extracted game files can be reused
with the [Mac setup steps](INSTALL_MACOS.md#reuse-padmints-game-files).
From 0.7.14, PadMint is how iPhone, iPad and Mac get KartPad, and it still works
for Android.

## Setup details

### Your game data

KartPad needs your game's files once. Either:

- **An extracted folder (easiest).** In [Dolphin](https://dolphin-emu.org),
  right-click Mario Kart Wii → **Properties → Filesystem**, right-click the
  disc, choose **Extract Entire Disc** and keep the `DATA` folder it makes
  (KartPad doesn't need `UPDATE` or `CHANNEL`).
  [PadMint](https://github.com/chrissotraidis/padmint) also saves one, named
  `KartPad game data`, for iPhone, iPad and Android. For Mac, you can
  [reuse the files PadMint prepared](INSTALL_MACOS.md#reuse-padmints-game-files).
- **Your disc image (iPhone, iPad and Android).** KartPad can import an ISO or
  WBFS directly (Android also accepts RVZ). This needs your own Wii's 16-byte
  common key saved as `common-key.bin`, for example from a BootMii NAND backup of your console.
  KartPad does not include it and we cannot provide it.

If KartPad says **Game Data Import Failed** and asks for a Wii common key, you
selected a disc image. You do not need that key. Use the extracted folder
above instead.

### Android

If you played before, your game data is already there: on the Mario Kart Wii
card, tap **Play Game**.

Coming from a PadMint game pack? Install the new APK over it. KartPad no longer
needs the pack and frees the space it took.

From 0.7.14, you can start an update inside KartPad: when **Update available**
shows on the game chooser, tap it and **Update Now**, then confirm Android's
installation prompt. The first time, allow KartPad to install apps.

### iPhone and iPad

First time only: get your game data folder onto the device (AirDrop from a
Mac, a zip you unzip in the Files app, iCloud Drive once it has fully
downloaded, or a USB drive). In KartPad, tap
**Import Game** on the Mario Kart Wii card, then **Import from Extracted
Folder…**, and pick the folder in the Files window that opens. If a dialog
says **Game Data Import Failed** and tells you to save `common-key.bin` in
**On My iPhone/iPad → KartPad**, you picked an ISO or WBFS. Tap OK and import
the extracted folder instead.

### Mac

**Only seeing iPhone/iPad and Android?** Open the latest PadMint from its newly
extracted folder. KartPad for Mac needs Apple Silicon; PadMint 0.5.2 can also
hide the option when running under Rosetta. See
[the Mac option troubleshooting steps](INSTALL_MACOS.md#missing-this-mac-option).

### Updating KartPad

- **Android:** from 0.7.14, choose **Update available → Update Now** inside
  KartPad, then confirm Android's installation prompt. You can also install
  the new APK over your current KartPad.
- **iPhone, iPad and Mac:** build the new version with PadMint and install it
  over your current KartPad. From 0.8.0, KartPad tells you when a new version
  is out: **Update available** on the iPhone/iPad game chooser, or
  **Help → Check for Updates…** on Mac.

Your saves and game data stay. See [why updates work this way](#automatic-updates).

## Playing

**Need help or found a bug?** [Where to report and follow up](REPORTING.md).
Suspected runtime bugs can go [directly to WiiCompiled](https://github.com/patchzyy/Wiicompiled/issues/new/choose); identify your KartPad build.
Use KartPad for app/platform problems or when the cause is unclear.

[Frequently asked questions](#frequently-asked-questions) · [Controls](MULTIPLAYER.md) · [Save transfer and troubleshooting](SUPPORT.md)

- Choose **Mario Kart Wii** or **Retro Rewind** when KartPad opens. Retro
  Rewind content installs separately. KartPad 0.8.17 uses Retro Rewind 6.14.3
  with the updated 27 December Retro-WFC payload. Follow your platform's setup
  guide above.
- Touch controls, motion steering and controllers are available on mobile;
  Mac also supports keyboard input. Touch layouts can be moved, resized and
  hidden. See [controls and multiplayer](MULTIPLAYER.md).
- On iPhone/iPad, **••• → Return to KartPad Menu** pauses the current game.
  **Resume** continues it; switching games or applying license edits requires
  fully closing and reopening the app. See [iPhone/iPad setup](INSTALL_IPA.md).
- For save transfer, player identity, display settings or diagnostics, see the
  [support guide](SUPPORT.md) and [known issues](KNOWN-ISSUES.md).

Android Original gameplay with a Razer Kishi was accepted on Pixel 9 Pro XL;
earlier Android testing confirmed Retro WFC login and worldwide
lobby entry on that device. Frame drops, stutter, complete results and reconnect
remain open.
The iPad release candidate has owner-accepted controller gameplay and menu
checks. These results do not establish every device, complete online results or
reconnect behavior. Native private-room hosting and Wiimmfi support for
Original remain unfinished. [Online status](ONLINE.md) records the limits.

Startup shader compilation, track-dependent dips and warm slowdown remain
known issues. Android's suggested starting point is **1x Native**.
External-display output is not generally verified. See
[what to expect on your phone](../README.md#what-to-expect-on-your-phone).

### Speed settings

From 0.8.13, **⋯ → Speed & Graphics → Speed** sets this in one choice on
Android, iPhone and iPad. **Smoothest** turns on 30 FPS Races and Simpler
Computer Karts, **Balanced** only Simpler Computer Karts, and **Best Quality**
neither; you can still change each switch yourself. Both switches keep races
at normal speed: when a phone can't keep up, the race otherwise runs in slow
motion. On Android, **Recommended for This Phone** names your graphics chip
and says what to use, and if characters are missing or white on a Snapdragon
phone it points you to a Turnip driver. [Known issues](KNOWN-ISSUES.md#performance)
has the details for each device family.

## Releases

The earlier move onto maintained WiiCompiled source is recorded in
[source maintenance](source-maintenance/VALIDATION.md).

The Mac menus are unchanged in 0.8.13.

**Earlier: KartPad 0.8.12** (build 278) added **Recommended for This Phone** and
experimental **120 FPS Races** on Android, and brought start-up and memory fixes
to the Mac ([release notes](releases/v0.8.12.md)).

The latest published files are on the [releases page](https://github.com/chrissotraidis/kartpad/releases/latest).
What changed and what remains open are in [status](STATUS.md) and
[known issues](KNOWN-ISSUES.md).

## Mac controller and settings work

Aedan Pilkington contributed the native macOS controller and settings
enhancements, including controller assignment and remapping, persistent
profiles, keyboard remapping, settings shortcuts, and fullscreen/notch
integration. See the [macOS controller and settings guide](MACOS_CONTROLLER_OVERHAUL.md)
for implementation details and source-build testing instructions. These are
source-build enhancements; they should not be read as features of the
published Mac release until a corresponding release is published.

## Frequently asked questions

<details>
<summary>Can I download an IPA or playable app?</summary>

On Android, yes: the APK on the releases page is ready to play, and you add
your own game data the first time. On iPhone, iPad and Mac, build KartPad with
PadMint from your own disc (from 0.7.14; 0.7.9 to 0.7.13 had ready-to-play
downloads that won't get updates). See [Get KartPad](../README.md#get-kartpad).

</details>

<a id="automatic-updates"></a>
<details>
<summary>Why do I need a new app file? Can't KartPad update automatically inside the app?</summary>

An update can change the code KartPad runs, so it needs a new app build.
How that build gets installed depends on your platform:

- **iPhone and iPad:** KartPad can tell you an update is available, but it
  cannot replace its own signed app. iOS/iPadOS
  [requires executable code to be signed](https://support.apple.com/guide/security/app-code-signing-process-sec7c917bf14/web).
  With KartPad's current distribution, PadMint builds your personal copy from
  your own disc, then your sideloading tool signs and installs the new IPA.
  Use the same tool and Apple ID and install over the existing app. Refreshing
  its signature only keeps the installed version usable; it doesn't upgrade
  KartPad to a new release.
- **Android:** you can already update from inside KartPad (from 0.7.14).
  Tap **Update available → Update Now** on the game chooser. KartPad downloads
  and checks the new APK, then opens Android's installation confirmation.
  The first time, enable **Allow from this source** for KartPad and return
  to the app. This updater needs your confirmation; it doesn't silently
  install releases in the background. You don't need to find the APK yourself.
- **Mac:** **Help → Check for Updates…** tells you about new releases.
  Build the new version with PadMint, quit KartPad and replace the app in
  Applications. KartPad currently uses personal PadMint builds and has no
  built-in Mac installer; this is its current update workflow, not a general
  macOS restriction on automatic updates.

**Updating should not mean setting everything up again.** Install over your
existing copy; don't uninstall or clear its storage. With the same app/signing
identity, your saves, settings and imported game data stay. See the
[Android](INSTALL_ANDROID.md#updating),
[iPhone/iPad](INSTALL_IPA.md) or [Mac](INSTALL_MACOS.md#install) guide.

</details>

<a id="game-data-import-failed"></a>
<details>
<summary>It says "Game Data Import Failed" or asks for a Wii common key. What does that mean?</summary>

You selected a disc image (an ISO or WBFS file) instead of the extracted game
folder. KartPad can read a disc image only with a key from your own Wii, and
it cannot give you one.

On iPhone and iPad the dialog is titled **Game Data Import Failed**. It tells
you to save your own 16-byte `common-key.bin` in **On My iPhone/iPad →
KartPad**, then import the disc image again. From KartPad 0.7.11 it also says
to use Dolphin's **Extract Entire Disc**. On Android the same choice is titled
**Disc Images Need Your Wii's Key**, with a **Use Extracted Folder…** button.

You do not need the key. Use the extracted folder instead:

1. On a computer, open [Dolphin](https://dolphin-emu.org). Right-click Mario
   Kart Wii, choose **Properties → Filesystem**, right-click the disc, and
   choose **Extract Entire Disc**.
2. Copy the `DATA` folder it makes onto the device. On iPhone or iPad, use
   AirDrop, a zip you unzip in Files, or a USB drive. On Android, a USB cable
   or one zip is the reliable way. A folder that is still downloading from
   iCloud or Google Drive will be missing files.
3. In KartPad, tap **Import Game** on the Mario Kart Wii card, then **Import
   from Extracted Folder…** (on Android, **Import from Extracted Game Data
   Folder…**). Pick `DATA`.

Only if you already have your own key: on iPhone or iPad, put `common-key.bin`
in **Files → On My iPhone/iPad → KartPad**, then import the disc image again.
On Android, choose `common-key.bin` from the dialog. The extracted folder is
still the easier path. See [Your game data](../README.md#your-game-data).

</details>

<details>
<summary>Dolphin made DATA, UPDATE and CHANNEL folders. Which one do I use?</summary>

`DATA`. You can also pick the folder that contains all three; KartPad finds
`DATA` inside it.

</details>

<details>
<summary>It says "Ready to play" but the game goes black or crashes on start</summary>

Usually some game files didn't copy, often from a cloud drive that hadn't
finished downloading. KartPad 0.7.10 and newer check every file and tell you
which are missing. Copy the folder again (a USB cable, or one zip file) and
import it again. See [Android](INSTALL_ANDROID.md#3-copy-it-to-the-phone)
or [iPhone/iPad](INSTALL_IPA.md#3-copy-it-to-the-device).

</details>

<details>
<summary>Characters are invisible (only faces show, while tracks and karts look fine) on Android</summary>

Your game data and Retro Rewind install are fine. This is a known Qualcomm
stock Vulkan driver bug on Snapdragon (Adreno 6xx/7xx) phones — including
Galaxy S24/S24 Ultra, Moto G85, OnePlus tablets and Snapdragon 7 Gen 3 /
Adreno 720 phones like the Honor 400.

Switch to a custom **Turnip** driver inside KartPad:

1. Open **⋯ → Speed & Graphics → GPU Driver** while in a game (or **Help → GPU
   Driver (Fix Invisible Characters)…** on the start screen in newer builds).
2. Tap **Add Driver…** → **Download a Driver…**.
3. Pick **Mr. Purple's Turnip (T30)** on Adreno 7xx. On **Adreno 710 / 720**
   (such as Honor 400 / Snapdragon 7 Gen 3), if T30 freezes or doesn't fix
   characters, try a recent build from **Turnip and Qualcomm (K11MCH1)**. On
   **Adreno 6xx** (such as Moto G85), pick a Turnip build from **K11MCH1**.
   Skip Mainline Turnip v32 on Adreno 7xx.
4. Activate the driver and restart the game.

If a driver fails to start, KartPad automatically reverts to your phone's
driver on the next launch. See [Android troubleshooting](INSTALL_ANDROID.md#invisible-characters-on-snapdragon-phones)
and [known issues](KNOWN-ISSUES.md#graphics-android).

</details>

<details>
<summary>PadForge says "KartPad cannot be built for android yet"</summary>

PadForge is PadMint's old name. From KartPad 0.7.1, only PadMint can read
KartPad's build recipe. Download
[PadMint](https://github.com/chrissotraidis/padmint/releases/latest) and run it
instead: it moves your PadForge folder over and reuses the tools it already
downloaded.

</details>

<details>
<summary>Are Android and Apple TV supported?</summary>

Android targets ARM64/Vulkan on Android 9+. Device-specific graphics corruption, freezes and slowdowns remain unresolved; a successful Pixel run does not certify other phones. Apple TV is an **experimental** tvOS 17+ preview with separate controller and hardware acceptance. See [Android setup](INSTALL_ANDROID.md) and [Apple TV setup](INSTALL_TVOS.md).

</details>

<details>
<summary>Does online multiplayer work?</summary>

KartPad 0.8.17 includes Retro Rewind 6.14.3 and the updated 27 December
Retro-WFC payload so Room Browser VR/BR and leaderboard reporting work after
Retro Rewind's maintenance (`#642`). See [its check results](releases/v0.8.17.md)
for online testing on this version.
Earlier, KartPad 0.8.0 signed in with Retro Rewind 6.13.1 on a Pixel 9
Pro XL. On the Android emulator, 0.7.15 signed in, joined a worldwide room and
raced against other players; the room disconnected twice during a race, and
each time the app returned to the menu and could sign in again. It isn't verified on every device
or network. Native room hosting and Original Wiimmfi compatibility remain
unfinished. See [online status](ONLINE.md) and
[friend-room guidance](MULTIPLAYER.md#private-friend-rooms).

If finding a room fails on mobile data but works on Wi-Fi, your carrier is
blocking the direct player-to-player connections the game uses. Use Wi-Fi or a
VPN ([#405](https://github.com/chrissotraidis/kartpad/issues/405)).

</details>

<details>
<summary>Does KartPad support Retro Rewind, and what if it updates?</summary>

Yes. KartPad 0.8.17 uses **Retro Rewind 6.14.3** with the updated 27 December
Retro-WFC payload (0.8.15 and 0.8.16 also used 6.14.3, with the earlier payload).
Retro Rewind updates often change the mod's game code (`Code.pul`), as well as
its data. KartPad translates and compiles that code into native code when the
app is built. When the mod's code changes, it needs a new KartPad build;
downloading a new pack or replacing `Code.pul` alone cannot update the code
already compiled into your app.

On Android and iPhone/iPad, KartPad can download the supported Retro Rewind
content inside the app. That is separate from installing a new KartPad build.
**Update KartPad first, then install the Retro Rewind version it supports.**
On Mac, use the matching Retro Rewind files prepared by PadMint or follow the
[Mac Retro Rewind guide](INSTALL_MACOS.md#retro-rewind). The app checks
that the content matches its supported version. See
[how app updates work on each platform](#automatic-updates).

</details>

<details>
<summary>How do I switch between Mario Kart Wii and Retro Rewind?</summary>

Choose the game when KartPad opens. On iPhone/iPad, **••• → Return to KartPad Menu** pauses the session; **Resume** continues it. Choose **Use on Next Launch** for the other game, fully close the app, then reopen it. Returning to the chooser alone does not apply pending license edits. Mac game selection also applies after reopening. See the platform installation guides for their distinct flows.

</details>

<details>
<summary>How do touch controls, acceleration lock and motion steering work?</summary>

On iPhone/iPad, hold **A for one uninterrupted second** to lock acceleration; tap A again to release it. Touch settings let you move, resize, hide and restore controls, including the normally hidden D-pad for tricks. Motion steering is optional and offers recenter, inversion and sensitivity. See the [mobile controls guide](MULTIPLAYER.md#iphone-and-ipad-touch-and-motion-controls) for floating-stick behavior and controller handoff. Android has its own [controls/settings guide](INSTALL_ANDROID.md).

</details>

<details>
<summary>Can I use controllers or local split-screen?</summary>

Yes. Pair controllers in the operating system, choose Multiplayer in the game and press each pad’s mapped A button to register. On iPhone/iPad, the first controller shares Player 1 with touch; the other players keep stable slots. Full three/four-player and reconnect acceptance remains incomplete. See [controller setup and adapter limits](MULTIPLAYER.md).

</details>

<details>
<summary>Can KartPad set my player name or import a custom Mii?</summary>

On iPhone/iPad, **••• → Game Data & Saves → Player Identity…** manages names and exact license slots. Restart to apply edits. Standard 74-byte `.mii` appearance import is experimental, not a full Wii Mii editor. Renaming a Mii and renaming one license are different actions. See [identity instructions](INSTALL_IPA.md#player-identity). Android save/rating transfer does not include the Mii database.

</details>

<details>
<summary>Can I connect a Wii Remote and Nunchuk without a DolphinBar?</summary>

Experimentally, on **macOS only**, using the direct Bluetooth pairing flow. It still needs broader original-hardware, reconnect and long-session testing; it is not an iPhone/iPad feature. See [pairing instructions and hardware limits](INSTALL_MACOS.md#experimental-wii-remote-and-nunchuk).

</details>

<details>
<summary>How much storage does KartPad use?</summary>

Package size varies by platform and version; the iPhone/iPad app is about **65 MB**. Extracted base-game data is roughly **2.5 GiB**, and Retro content, the original image and temporary installation files require more. Android setup recommends at least **6 GiB free**. Check the platform guide and leave room for updates; the app size is not the installed-data footprint.

</details>

<details>
<summary>Does this repository include Mario Kart Wii?</summary>

No disc image or extracted retail assets are included. Supply your own legally obtained supported PAL **RMCP01 revision 0** image. Public packages contain compiled translated logic, so software licensing and game-content rights are separate; see [rights and provenance](../RIGHTS_AND_LICENSES.md). Do not request or attach game data in issues.

</details>

<details>
<summary>Is KartPad a general Wii emulator?</summary>

No. It is a game-specific static recompilation for supported Mario Kart Wii and Retro Rewind profiles, not a loader for arbitrary Wii games.

</details>

<details>
<summary>Is KartPad using Dolphin or streaming from a Mac?</summary>

The game runs locally as native ARM64 code translated by WiiCompiled, with Vulkan on Android and Metal on Apple platforms. It is not streamed from another computer or run inside the Dolphin emulator. KartPad does use Dolphin-derived components, including game-data handling; [third-party notices](../THIRD_PARTY_NOTICES.md) preserve that attribution.

</details>

<details>
<summary>Does KartPad use a PowerPC JIT on iPhone or iPad?</summary>

No. PowerPC code is translated ahead of time and compiled into the app. The iPhone/iPad app does not JIT-compile PowerPC or execute a newly downloaded PowerPC patch. New executable profiles require a compatible app build.

</details>

<details>
<summary>Why is it slow or freezing, and are distorted graphics fixed?</summary>

**Slow:** the game runs on one processor core, so mid-range and budget Android phones can't always hold 60 FPS, and a race that can't keep up runs in slow motion. Choose **⋯ → Speed & Graphics → Speed → Smoothest** (30 FPS Races and Simpler Computer Karts); see [what to expect on your phone](../README.md#what-to-expect-on-your-phone). The first time a menu or course appears, KartPad prepares its graphics, which causes short pauses; heat and higher render resolutions make things slower. Start at **1×**.

**Broken characters** on Android depend on the GPU, and from 0.8.12 **⋯ → Speed & Graphics → Recommended for This Phone** tells you what to do on yours: Snapdragon 8 Elite (Adreno 8xx) is fixed by **Automatic** in 0.7.10. 0.8.0's automatic change for older Adreno GPUs hid characters on some phones, so 0.8.1 puts Automatic back. Snapdragon phones on Qualcomm's 512.762 graphics driver (Galaxy S24 and S24 Ultra, Moto G85 and others) still draw characters with invisible bodies; a Turnip driver from **⋯ → Speed & Graphics → GPU Driver** fixed that on the two phones that have tried one. PowerVR is still open. [Known issues](KNOWN-ISSUES.md) lists what's open for each device family.

</details>

<details>
<summary>Why are the inherited experimental modes absent?</summary>

Those settings applied to Sunshine-specific CPU-clock and 60 FPS behavior and did not affect KartPad’s Mario Kart Wii runtime. They were removed because they were misleading no-ops. Use actual display controls and the [performance guidance](PERF.md).

</details>

<details>
<summary>Can I extract or transfer my KartPad data on iPhone or iPad?</summary>

**Yes, you can export and restore saves.** Use **0.8.6 or newer** for the iOS
save-picker fix. During a game, open **••• → Game
Data & Saves → Manage Saves…**, choose Original Mario Kart Wii, Retro Rewind
or Retro Rewind (Separate Save), then **Export Save Backup…** to save
`rksys.dat` to Files. On the destination, back up its existing save, choose
the matching profile and **Restore Save Backup… → Choose rksys.dat…**, then
fully close KartPad from the app switcher and reopen it.

This transfers that profile's save, not the whole app: it does not include
game files, settings, Miis, console identity or Retro Rewind's separate rating
file. Keep the source installation until you have checked the restored
progress. See [iPhone/iPad save transfer](SUPPORT.md#iphone-and-ipad-save-transfer)
for the steps and limits.

</details>

<details>
<summary>Do saves survive an update, and can I transfer Retro ratings?</summary>

Supported in-place updates preserve saves; **do not uninstall or clear app data**. Keep backups and the same signing identity/bundle ID. Android private previews have a different signer and need a planned migration. Raw save backups do not include every companion file: Android preview 1 adds matched offline Retro rating restore, and the reporter confirmed that workflow succeeded. Mii transfer and online/server synchronization remain separate unfinished work. See [save and rating transfer](SUPPORT.md).

</details>

<details>
<summary>Is everything finished? How do I report a problem?</summary>

No. Check [current platform acceptance](STATUS.md), [known issues](KNOWN-ISSUES.md) and [technical debt](TECH-DEBT.md). Report your exact build, device/OS, selected game, settings and reproducible steps using the [reporting guide to choose KartPad or WiiCompiled](REPORTING.md). Export a problem report using the [support guide](SUPPORT.md), review it before sharing, and keep saves, identities and game data private.

</details>
