# KartPad

<p align="center">
  <img src="apple/ios/Assets.xcassets/AppIcon.appiconset/KartPadIcon-1024.png" width="128" height="128" alt="KartPad app icon">
</p>

<p align="center">
  <a href="https://github.com/chrissotraidis/kartpad/releases/latest"><img alt="Release 0.8.17" src="https://img.shields.io/badge/release-0.8.17-FF9F0A"></a>
  <img alt="Android 9+ ARM64" src="https://img.shields.io/badge/Android-9%2B%20ARM64-3DDC84?logo=android">
  <img alt="iOS and iPadOS 16+" src="https://img.shields.io/badge/iOS%20%2F%20iPadOS-16%2B-0A84FF?logo=apple">
  <img alt="macOS 14+ on Apple Silicon" src="https://img.shields.io/badge/macOS-14%2B%20Apple%20Silicon-0A84FF?logo=apple">
  <img alt="Vulkan on Android, Metal on Apple platforms" src="https://img.shields.io/badge/renderer-Vulkan%20%2F%20Metal-5E5CE6">
  <img alt="Ahead-of-time static recompilation" src="https://img.shields.io/badge/PowerPC-static%20recompilation-FF9F0A">
  <img alt="tvOS experimental preview" src="https://img.shields.io/badge/tvOS-experimental%20preview-FFD60A">
  <img alt="Retro Rewind 6.14.3" src="https://img.shields.io/badge/Retro%20Rewind-6.14.3-FF375F">
  <img alt="Game data not included" src="https://img.shields.io/badge/game%20data-not%20included-FF453A">
  <a href="https://github.com/chrissotraidis/padmint"><img alt="Build KartPad with PadMint" src="https://img.shields.io/badge/PadMint-build%20your%20own-3EB489"></a>
  <a href="https://discord.gg/xwHfUD2bxW"><img alt="Join the KartPad Discord" src="https://img.shields.io/badge/Discord-Join%20the%20community-5865F2?logo=discord&amp;logoColor=white"></a>
</p>

**Mario Kart Wii and Retro Rewind on Android, iPhone, iPad and Mac, running statically recompiled game code natively.**
KartPad brings touch controls, motion steering, controllers, local split-screen,
Retro WFC online play and optional Retro Rewind content to Mario Kart Wii, with
Vulkan on Android and Metal on Apple platforms. tvOS is an experimental preview.
Supply your own copy of the game.

KartPad builds on [WiiCompiled](https://github.com/patchzyy/Wiicompiled), the
original Mario Kart Wii static recompilation project created by
[patchzyy](https://github.com/patchzyy). WiiCompiled provides the foundational
translator and runtime. KartPad maintains the Apple and Android integration,
native controls, game chooser, game-data management, packaging and releases.
The projects are independently maintained.

> [!IMPORTANT]
> **Bring your own game data.** KartPad requires a legally obtained supported
> PAL `RMCP01` revision 0 Mario Kart Wii image. tvOS remains experimental.

> [!NOTE]
> **AI disclosure:** KartPad uses substantial AI assistance for code, tests,
> documentation, debugging and maintenance. Some support replies and maintenance
> tasks are automated. There is no audited percentage of AI-generated code.
> Build, test and device records describe what was checked. This disclosure
> concerns KartPad's workflow, not the authorship of its upstream projects.

<a id="downloads"></a>
## Get KartPad

KartPad is free. On Android, download it from the
[releases page](https://github.com/chrissotraidis/kartpad/releases/latest). On
iPhone, iPad and Mac, [PadMint](https://github.com/chrissotraidis/padmint)
builds it on your own computer from your own disc. Either way, you add your own
Mario Kart Wii game data the first time you open it. The Android download
includes KartPad's translated game code but no game files, courses, music,
textures or console keys.

**You need** your own Mario Kart Wii, PAL (Europe) **RMCP01** revision 0. Other
regions are not supported.

- **Android:** an ARM64 phone or tablet with Vulkan and Android 9 or newer,
  with about 6 GB free.
- **iPhone and iPad:** iOS or iPadOS 16 or newer, and Sideloadly, AltStore or
  SideStore with your own Apple ID, plus a computer to run PadMint: Windows,
  Linux or a Mac. On an Intel Mac this is experimental and needs PadMint 0.5.1
  or newer.
- **Mac:** an Apple Silicon Mac with macOS 14 or newer, to run PadMint and play.

### Your game data

KartPad needs your game's files once. The easiest way is an extracted folder.
In [Dolphin](https://dolphin-emu.org), right-click Mario Kart Wii →
**Properties → Filesystem**, right-click the disc, choose **Extract Entire Disc**
and keep the `DATA` folder it makes. PadMint also saves one, named `KartPad game data`,
for iPhone, iPad and Android.

KartPad on iPhone, iPad and Android can also import an ISO or WBFS directly
(Android also accepts RVZ), but only with your own Wii's 16-byte common key
saved as `common-key.bin`. KartPad does not include it and we cannot provide it. If
KartPad says **Game Data Import Failed** and asks for that key, import the
extracted folder instead.

### Android

1. Install `KartPad-v0.8.17-android.apk`. It updates an older KartPad and keeps your
   saves, so don't uninstall first.
2. Copy your game data folder to the phone. All of its roughly 2,000 files must
   arrive, so use a USB cable, or zip the folder and extract it with
   **Files by Google**. KartPad can't pick a folder inside Google Drive.
3. Open KartPad and tap **Import Game** on the Mario Kart Wii card. At
   **Game Data & Saves**, tap **Import from Extracted Game Data Folder…**, pick
   the folder, tap **Use this folder** and **Allow**, then **Done**.
4. For Retro Rewind, tap **Set Up Game** on its card and KartPad downloads the
   official pack.

> [!TIP]
> **Characters invisible (or only floating faces showing) on a Snapdragon phone?**
> Tracks, karts and items look normal, but riders vanish on both Original and Retro Rewind. This is a Qualcomm stock Vulkan driver bug on Adreno 6xx/7xx (not your game data or Retro Rewind). Fix it inside KartPad by switching to a custom Turnip driver:
> open **⋯ → Speed & Graphics → GPU Driver → Add Driver… → Download a Driver…** (or **Help → GPU Driver** on the start screen in newer builds), install **Mr. Purple's Turnip (T30)** for Adreno 7xx or **Turnip and Qualcomm (K11MCH1)** for Adreno 6xx and Adreno 710/720 (such as Snapdragon 7 Gen 3 / Honor 400), activate it and restart. If a driver fails on launch, KartPad automatically reverts to your phone's driver on the next start. See [Android troubleshooting](docs/INSTALL_ANDROID.md#invisible-characters-on-snapdragon-phones).

Later updates install from inside the app: tap **Update available → Update Now**
on the game chooser and confirm Android's prompt. See [Android setup](docs/INSTALL_ANDROID.md).

### iPhone and iPad

1. In [PadMint](https://github.com/chrissotraidis/padmint), choose **Mario Kart Wii**,
   your disc image and **iPhone/iPad**. Install the IPA it makes with
   Sideloadly, AltStore or SideStore. PadMint also makes your
   `KartPad game data` folder.
2. First time only, get your game data folder onto the device with AirDrop, a
   zip you unzip in Files, iCloud Drive once it has fully downloaded, or a USB
   drive. In KartPad, tap **Import Game** on the Mario Kart Wii card, then
   **Import from Extracted Folder…**, and pick the folder.

To update, build the new version with PadMint and install it over your KartPad
with the same tool and Apple ID. See [iPhone/iPad setup](docs/INSTALL_IPA.md).

### Mac

1. In [PadMint](https://github.com/chrissotraidis/padmint) **0.5.1 or newer**,
   choose **Mario Kart Wii**, your disc image and **This Mac** under **Where
   will you play?**, then move the **KartPad** app it makes to Applications.
2. If macOS says it can't check the app, choose **Done**, then
   **System Settings → Privacy & Security → Open Anyway**.
3. Choose your extracted game data folder when KartPad asks for it. You can
   [reuse the files PadMint prepared](docs/INSTALL_MACOS.md#reuse-padmints-game-files).

Only seeing iPhone/iPad and Android in PadMint? See
[the Mac option troubleshooting steps](docs/INSTALL_MACOS.md#missing-this-mac-option).

### Apple TV

Apple TV is an experimental developer build with no download. Developers can
build it from source with the [tvOS guide](docs/INSTALL_TVOS.md).

Which release file is which, the PadMint game pack and older ready-to-play
downloads are covered in the [full FAQ](docs/FAQ.md#which-file-is-which).

## Current status

**KartPad 0.8.17** (build 283) updates KartPad's pinned Retro-WFC network payload
(30,720 bytes) following Retro Rewind's 27 December server maintenance so QR2
heartbeats include the GPCM login ticket (`wwfc_lt`), restoring Room Browser
VR/BR reporting, leaderboard updates, and fresh PadMint builds (`#642`). Retro
Rewind stays on **6.14.3** ([release notes](docs/releases/v0.8.17.md)).
The previous release, **KartPad 0.8.16** (build 282, 24 December), fixed the
Android slowdowns reported after 0.8.14 and 0.8.15 (`#638`, `#637`, `#566`), a
Classic texture-cache bug on every platform, online disconnect crashes, live
aspect-ratio switching (`#625`), and post-resume audio (`#633`), and added Mac
Retro Rewind ghost import/export (`#295`).
0.8.17 was tested on Android 16 emulators (fresh install, `0.8.16 -> 0.8.17`
in-place update, live Retro WFC Worldwide VS Room Browser VR/BR verification,
eight-course memory loop, and Original and Retro Rewind races on both graphics
engines), and fresh PadMint builds for Android, iPhone/iPad and Mac before and
after publishing. The slowdown fixes on a real Retroid Pocket 5 and Razr Ultra
2025, 120 Hz screens, Turnip drivers on a real Snapdragon, USB-C controller
audio, and a complete two-player Retro WFC finish remain to be confirmed in the
field.

Android Original gameplay with a Razer Kishi was accepted on a Pixel 9 Pro XL,
where Retro WFC login and worldwide lobby entry also worked. The iPad release
candidate has owner-accepted controller gameplay and menu checks. Frame drops,
stutter, complete online results and reconnect remain open, and native
private-room hosting and Wiimmfi support for Original are unfinished. Startup
shader compilation, track-dependent dips and warm slowdown are known issues.

### What to expect on your phone

KartPad runs the game on one processor core, so its speed depends mostly on how
fast that core is. These are typical results in races with twelve racers:

| Your device | Typical races | Speed to choose |
|---|---|---|
| Recent flagship Android phones (for example Pixel 9, Galaxy S24) | 60 FPS | **Best Quality** (the default). On a 120 Hz screen you can try **120 FPS Races** with the Beta engine |
| Mid-range Android (for example Dimensity 7300, Snapdragon 6 Gen 4) | 30–60 FPS | **Smoothest** if races slow down. **Balanced** keeps 60 FPS and saves less processor time. Neither is measured on these phones yet |
| Budget Android (for example Helio G85, G99) | 20–30 FPS | **Smoothest**. A steady 30 is the realistic goal |
| Recent iPhones and iPads, Apple Silicon Mac | 60 FPS (older iPhones aren't measured) | **Best Quality** |

On Android, **⋯ → Speed & Graphics → Recommended for This Phone** names your
graphics chip and says what to use. See [status](docs/STATUS.md),
[known issues](docs/KNOWN-ISSUES.md#performance), [online status](docs/ONLINE.md)
and [technical debt](docs/TECH-DEBT.md).

## Frequently asked questions

<details>
<summary><strong>It asks for a Wii common key. What does that mean?</strong></summary>

You selected a disc image (an ISO or WBFS file) instead of the extracted game
folder. You don't need the key. Extract the disc with Dolphin's
**Extract Entire Disc**, copy the `DATA` folder to the device and import that.
If Dolphin made `DATA`, `UPDATE` and `CHANNEL` folders, pick `DATA` or the folder that
holds all three. See the [full steps](docs/FAQ.md#game-data-import-failed).

</details>

<details>
<summary><strong>Does online multiplayer work?</strong></summary>

Retro WFC requires matching Retro Rewind game code. See the
[0.8.15 release notes](docs/releases/v0.8.15.md) for the 6.14.3 update.
With the older 6.13.1 pack, KartPad 0.8.0 signed in on a Pixel 9
Pro XL, and on the Android emulator 0.7.15 joined a worldwide room and raced
against other players. It isn't verified on every device or network. If
finding a room fails on mobile data but works on Wi-Fi, your carrier is
blocking the direct player-to-player connections the game uses
([#405](https://github.com/chrissotraidis/kartpad/issues/405)). See
[online status](docs/ONLINE.md).

</details>

<details>
<summary><strong>Does KartPad support Retro Rewind, and what if it updates?</strong></summary>

Yes. **KartPad 0.8.17 uses Retro Rewind 6.14.3** with the updated 27 December
Retro-WFC payload (0.8.15 and 0.8.16 also used 6.14.3, with the earlier payload). Retro Rewind updates often change the mod's game code, which KartPad
compiles into the app, so a new Retro Rewind needs a new KartPad build.
**Update KartPad first, then install the Retro Rewind version it supports.**
On Mac, use the [Mac Retro Rewind guide](docs/INSTALL_MACOS.md#retro-rewind).

</details>

<details>
<summary><strong>How do touch controls and controllers work?</strong></summary>

On iPhone and iPad, hold **A for one uninterrupted second** to lock acceleration
and tap A again to release it. Touch controls can be moved, resized and hidden,
and motion steering is optional. Pair controllers in the operating system,
choose Multiplayer in the game and press each pad's A button to register. Mac
also supports the keyboard. See [controls and multiplayer](docs/MULTIPLAYER.md).

</details>

<details>
<summary><strong>Why is it slow, or why are characters missing or invisible?</strong></summary>

Mid-range and budget phones can't always hold 60 FPS, and a race that can't keep
up runs in slow motion. Choose **⋯ → Speed & Graphics → Speed → Smoothest** and
start at **1×**.

If character bodies are invisible (often showing only floating faces or eyes while
tracks, karts and items look fine) on a Snapdragon phone (Adreno 6xx/7xx), Qualcomm's
stock Vulkan driver is the cause — not Retro Rewind or your game data. Switch to a
Turnip driver inside KartPad: **⋯ → Speed & Graphics → GPU Driver → Add Driver… →
Download a Driver…** (start with **Mr. Purple's Turnip T30** on Adreno 7xx, or
**Turnip and Qualcomm (K11MCH1)** on Adreno 6xx and Adreno 710/720 such as the
Honor 400 / Snapdragon 7 Gen 3). Avoid Mainline Turnip v32 on Adreno 7xx. See
[Android troubleshooting](docs/INSTALL_ANDROID.md#invisible-characters-on-snapdragon-phones)
and [known issues](docs/KNOWN-ISSUES.md#graphics-android).

</details>

<details>
<summary><strong>Do saves survive an update?</strong></summary>

Yes, when you install over your existing copy with the same signing identity.
Don't uninstall or clear app data. On iPhone and iPad, **••• → Game Data &
Saves → Manage Saves… → Export Save Backup…** saves `rksys.dat` to Files. See
[save transfer](docs/SUPPORT.md).

</details>

<details>
<summary><strong>Is KartPad an emulator, or does it use a JIT?</strong></summary>

Neither. It is a game-specific static recompilation for supported Mario Kart Wii
and Retro Rewind profiles. PowerPC code is translated ahead of time by
WiiCompiled and compiled into the app as native ARM64 code. KartPad does use
Dolphin-derived components, including game-data handling.

</details>

<details>
<summary><strong>Where are the other answers?</strong></summary>

The [full FAQ](docs/FAQ.md) covers playable downloads, app updates on each platform, black screens
after import, switching games, player names and Miis, Wii Remotes on Mac,
storage, Apple TV, Retro rating transfer and more.

</details>

## Report a problem

On Android, iPhone and iPad, open **⋯ → Report a Problem…** in the game. It
opens a GitHub draft or saves a diagnostic log for you to review. On Mac, use
**Help → Save Diagnostics Report…**. Include your KartPad version, device and
OS, the game you chose, your settings and the steps that led to it. The
[reporting guide](docs/REPORTING.md) explains when a runtime bug belongs in
[WiiCompiled's issues](https://github.com/patchzyy/Wiicompiled/issues/new/choose)
and when in [KartPad's](https://github.com/chrissotraidis/kartpad/issues).

Review logs before sharing. Never attach disc images, game data, saves, account
identifiers or signing material.

## Build and contribute

To build your own unsigned IPA from your disc with the [Personal IPA Builder](docs/BUILDER.md):

```sh
./scripts/build-user-ipa.sh bootstrap
./scripts/build-user-ipa.sh build /path/to/Mario-Kart-Wii.wbfs
```

Maintainers and automated support agents start at the
[support-agent hub](docs/SUPPORT-AGENTS.md).

[Apple builds](docs/BUILDING.md) · [Android builds](android/README.md) ·
[Source maintenance](docs/source-maintenance/README.md) ·
[Documentation](docs/README.md) · [Maintenance board](docs/MAINTENANCE-BOARD.md)

## Community and support

[Join the Discord](https://discord.gg/xwHfUD2bxW) for help and news. It is one
community for KartPad and its sibling projects, such as BlueWake, MeleePad and
SunPad. Ask about setup, installing and building with PadMint, share how it
runs on your device, and hear about new releases first.

Found a bug? [Open an issue](https://github.com/chrissotraidis/kartpad/issues)
with your device, its OS version and the steps that led to it.

## License

KartPad builds on [WiiCompiled](https://github.com/patchzyy/Wiicompiled),
Aurora/Dawn, SDL and Dolphin-derived work. SunPad supplies the pinned mobile
touch/menu component. [Its provenance](apple/third_party/sunpad/UPSTREAM.md)
and [third-party notices](THIRD_PARTY_NOTICES.md) record attribution and licenses.
[Original artwork provenance](branding/PROVENANCE.md) is recorded separately.
Aedan Pilkington contributed the native macOS controller and settings
enhancements ([guide](docs/MACOS_CONTROLLER_OVERHAUL.md)).

KartPad is free software under [GPLv3](LICENSE), including its WiiCompiled
modifications and the integrated application where GPLv3 requires. GPL rights
to use, modify and redistribute the software are separate from game-content
rights. See [rights, licenses and Corresponding Source](RIGHTS_AND_LICENSES.md).
Mario Kart, Wii and game imagery belong to their respective rights holders.
KartPad is not affiliated with or endorsed by Nintendo.

## Legal

KartPad is an unofficial, fan-made project. It is not affiliated with, endorsed
by, or sponsored by Nintendo. Mario Kart Wii and related names and marks are
trademarks of Nintendo (and their respective owners). The source code in this
repository contains no game data, disc images, or extracted assets. To use it,
you need your own legally obtained copy of the game. On iPhone, iPad and Mac,
you build it yourself on your own machine. Please don't share game files or
builds made from them.
