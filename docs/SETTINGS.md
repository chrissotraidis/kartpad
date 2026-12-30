# Mobile settings

Android and iPhone/iPad use the same hierarchy for shared controls. The table describes 0.8.17 (unchanged from 0.8.16). When an option is added to one platform, add it to the other in the same release or mark it here as platform-only, with the reason; the release checklist compares both menus against this table. Open **•••** (top right) while a game is running.

| Menu | Options, in order |
| --- | --- |
| Main | Show Touch Controls (iPhone/iPad, only while a controller has hidden them); Return to KartPad Menu; Multiplayer; Controls; Speed & Graphics; Display; Sound; Game Data & Saves; Report a Problem; Test Native Crash (diagnostic builds only) |
| Multiplayer | Local Split-Screen; Controller Setup; Retro WFC Friend Rooms (Retro Rewind only); Country; Experimental Server Settings |
| Controls | Controller Button Mapping; Touch Control Settings; Auto-hide Touch Controls with Controller (iPhone/iPad); Controller Player Setup; Shake to Trick; Motion Steering; DSU Motion Controller (Experimental, iPhone/iPad/Apple TV); Experimental Wii Remote + Nunchuk |
| Speed & Graphics | Speed; Recommended for This Phone (Android); Check This Phone's Speed (Android); 30 FPS Races; Simpler Computer Karts; Graphics Engine (Android); 120 FPS Races (Experimental, Android, Beta engine only); GPU Driver (Android, Snapdragon); HD Textures; Precompile Shaders at Launch (Android); Graphics Diagnostics (Android) |
| Display | Show FPS Counter; FPS Counter Size; Aspect Ratio; Render Resolution; Disable Bloom; App Icon |
| Game Data & Saves | Player Identity; Time Trial Ghosts; Manage Saves; Transfer Full Profile; Manage Retro Rewind; Retro Rewind Music; Retro Rewind Mods; Import from Extracted Folder; Import or Reimport Wii Disc Image; Remove Stored Game Data |

## Speed

From 0.8.13, **Speed** is the first row of **Speed & Graphics** on Android, iPhone and iPad. It sets the two speed switches below it in one choice:

| Speed | 30 FPS Races | Simpler Computer Karts | For |
| --- | --- | --- | --- |
| Smoothest | On | On | Devices that slow down in races |
| Balanced | Off | On | Devices that hold 60 FPS with a little help |
| Best Quality (the default) | Off | Off | Fast phones, iPads and Macs |

Speed stores nothing of its own. It shows the preset the two switches match, or **Custom** when 30 FPS Races is on and Simpler Computer Karts is off, so changing a switch by hand never loses anything. Players updating from 0.8.12 keep their switches and see the matching preset. Render Resolution, Disable Bloom and 120 FPS Races stay separate: these devices wait on the processor, so a lower resolution rarely helps. On Android, choosing Smoothest turns 120 FPS Races off, as turning on 30 FPS Races always has. After a race (not a Time Trial) that ran mostly below 50 FPS with 30 FPS Races off, Android offers once to switch to Smoothest. The diagnostic log and Report a Problem already record both switches, which identify the preset.

Stored keys, unchanged since 0.8.9: `thirty_fps_races` and `simpler_computer_karts` in Android's touch-settings preferences, `KartPadThirtyFpsRaces` and `KartPadSimplerComputerKarts` in the iPhone/iPad user defaults.

## Where things moved in 0.8.13

| 0.8.12 | 0.8.13 |
| --- | --- |
| ⋯ → Graphics & Performance, after Display | ⋯ → **Speed & Graphics**, before Display |
| — | **Speed** (Smoothest, Balanced, Best Quality), first in Speed & Graphics |
| Graphics Engine, second in Graphics & Performance (Android) | After Simpler Computer Karts, with the other Android-only rows |
| Graphics Engine choices *Classic* and *WiiCompiled 0.9 (Beta)* | *Classic (Vulkan)* and *WiiCompiled 0.9 Beta (Vulkan)*, on the in-game menu and the start screen |
| Slow-race offer: **Turn On** (30 FPS Races and Simpler Computer Karts) | **Use Smoothest**, which sets the same two switches |

The Mac keeps its own Settings window in 0.8.13 (see below). It has no 30 FPS Races, Simpler Computer Karts or Speed yet.

On iPhone and iPad the touch controls hide while a controller is Player 1, whom touch shares; a controller on Player 2–4 does not hide them. **Show Touch Controls** brings them back with the controller still connected and turns **Auto-hide Touch Controls with Controller** off until it is turned on again; that setting is the same one as the **Hide on controller** switch in Touch Control Settings. Android keeps only its own switch for now.

On Android, on/off settings show a switch and a one-line description, and tapping one flips it without leaving the menu; settings with choices show the current choice under their name. From 0.8.9 iPhone and iPad have this page too (called Graphics & Performance before 0.8.13), with Speed, 30 FPS Races and Simpler Computer Karts; Recommended for This Phone, the graphics engine choice, 120 FPS Races, GPU Driver and Graphics Diagnostics stay Android-only because they have no iPhone/iPad equivalent. The slow-race offer is Android-only too, because only the Android runtime reports race frame rates to the app so far. The Mac has its own layout: the menu bar and **KartPad → Settings…** (Graphics, Audio, Controllers, Game & Data, Advanced). It has no touch, motion or Android-only options, and it has no in-app save backup, ghost transfer or soundtrack import. On Mac, **Data → Show KartPad Data** opens `~/Library/Application Support/KartPad`, where settings and Original saves live, and soundtrack files go in Retro Rewind's `MyStuff` folder (see below and the [Mac install guide](INSTALL_MACOS.md)). Native file pickers and Retro Rewind installation workflows differ between platforms.

## Time Trial Ghosts

Open **Game Data & Saves → Time Trial Ghosts**. Original and Retro Rewind keep separate collections, so choose the game first.

For **Original**, choose the license and use the import/export actions for `.rkg` files. Imports are validated and applied at the next complete app restart. Importing replaces the downloaded comparison ghost, not the personal best. Pending imports apply to the latest save, preserving progress made before restarting; a backup is retained. Exports support personal-best and downloaded ghosts. On Mac, open **Data → Ghosts (.rkg)…** or **KartPad → Settings… → Game & Data → Ghosts (.rkg)…** for `.rkg` import/export, and **Save Backup & Restore…** for `rksys.dat` export/restore.

Since 0.7.15, a compressed Original import expands a validated `.rkg` into the native comparison slot before replay. Exporting that imported ghost therefore produces an uncompressed 10,240-byte file with the same recorded inputs, rather than the original compressed file bytes. Ghosts imported by older builds need to be imported again from their source file to receive this correction; existing saves are not automatically rewritten.

For **Retro Rewind**, the supported Retro Rewind pack must be installed. Choose the track, variant and mode, then export an existing ghost or stage one comparison `.rkg` for the next cold launch. Pending Retro imports are bound to the installed config identity, can be cancelled from the same menu before launch, and never overwrite existing ghosts, leaderboard records or either Retro save. Ghost transfer does not convert recordings between games or modes. If a file fails, report the app build, course and import/export step; do not post your full save or identity publicly.

## Retro Rewind music

Retro Rewind soundtrack packs work from 0.8.4. Each track is a `.brstm` file named like one in Retro Rewind's own `strm` folder, for example `104_N.brstm` and `104_F.brstm` for that track's final lap. A file with that name replaces the track; the others keep Retro Rewind's music. Changes apply the next time KartPad starts, and your music stays when Retro Rewind updates. [#441](https://github.com/chrissotraidis/kartpad/issues/441)

- **Android and iPhone/iPad:** **Game Data & Saves → Retro Rewind Music… → Add Music…**, then choose `.brstm` files or a pack's `.zip`. **Remove All** goes back to Retro Rewind's music.
- **Mac:** put the files in the `MyStuff` folder inside the `RetroRewind6` folder you chose for KartPad, as you would for Dolphin.

## Retro Rewind mods

**Game Data & Saves → Retro Rewind Mods…** (Android, iPhone, and iPad) imports Retro Rewind asset-override mods (characters, karts, HUD/menus, tracks, textures, sounds, voice packs including `.silent` and suffixed `.brwsd.*`/`.brbnk.*` files, and music from folders or `.zip` packs such as `My Stuff`, `Character/`, `Patches/`, or `CT-MKWii/Mods` overrides, including Retro Rewind custom character slots in `byname/`) into KartPad's app-private `KartPad/RetroRewindMods/` folder. You can enable or disable all mods or individual packs, and remove individual mods or all mods without affecting existing Retro Rewind music (`RetroRewind6/MyStuff`), game data, or saves. Changes apply on the next Retro Rewind launch; Original Mario Kart Wii never loads these overlays. On Mac, open `RetroRewindMods/` from **KartPad → Settings… → Game & Data → Open Retro Rewind Mods Folder**.

**Track names on Android, iPhone and iPad.** Install the matching Retro Rewind
pack first. Edit the message text in a copy of its `ConfigRT.pul`, `ConfigCT.pul`
or `ConfigBT.pul`. Choose **Add Mod ZIP or Asset Files…** for a single file or
ZIP, or **Add Mod Folder…** for a folder. Keep the original filenames. Restart
Retro Rewind to see the changes. Remove or disable the mod to restore the
original names. After a pack update, import a new edit based on that pack.

KartPad checks the message layout, formatting commands, track slots, CRCs and
file list. A pack with changed course tables or executable patches is refused.
Do not include the full Retro Rewind distribution in a text mod.
[#643](https://github.com/chrissotraidis/kartpad/issues/643)

Because KartPad runs ahead-of-time translated code, executable code patches (`Code.pul`, `Loader.pul`, `.dol`, `.rel`, `.gct`, or Riivolution XML `<memory>` patches) cannot be loaded at runtime and are refused during import with an explanation. [#617](https://github.com/chrissotraidis/kartpad/issues/617)

## Controls and display

Controller Button Mapping supports D-pad directions and triggers, optional shared physical actions, and the Use L1 for Items preset. Controller Player Setup remains separate. Touch layout controls and motion steering remain available.

**Rumble** (Android, from 0.8.4) is in Controller Button Mapping and is on by default. A controller with its own motor rumbles; when player one's controller has none, such as a handheld's built-in controls, the device vibrates instead. Touch-only play does not vibrate.

**Android controller mapping:** L3 and R3 stick clicks are available as physical buttons. Assign **D-pad Up — Trick / Wheelie**, or choose **Use L3 for Tricks**. **Rumble strength** runs from 0% to 200%; 100% is standard strength. It scales controller motors and handheld device vibration where amplitude control is supported.

**Touch auto-accelerate** is under Controls → Touch Control Settings. OFF uses ordinary touch A press/hold/release; ON retains the one-second touch hold-to-latch behavior. The choice persists and does not change physical controller buttons.

**Touch item hold** (Android and iPhone/iPad) is beside it and off by default. With it on, holding touch L for 0.67 seconds keeps the item held behind your kart after you lift your finger, so you can steer and drift while trailing a shell or banana; L turns blue. Press L again to let go. Opening the menu or leaving the game lets go too. [#473](https://github.com/chrissotraidis/kartpad/issues/473)

Motion steering supports calibration and sensitivity. **Controls → Shake to Trick…** is a separate option on Android and iPhone/iPad, off by default. From 0.8.9 it has **Sensitivity**: Low, Standard (the default, unchanged from before), High and Very High; a higher setting counts a lighter shake as a trick, with the same levels on both platforms ([#553](https://github.com/chrissotraidis/kartpad/issues/553)). It sends D-pad Up for tricks in the air and wheelies on bikes; tilt steering can stay off. With a controller connected, shaking does nothing unless **Shake with a Controller** is on (from 0.8.8, off by default); it then still presses D-pad Up, for clip-on controllers without motion sensors, while tilt steering stays off. If the device has no supported motion sensor, the option explains that D-pad Up is still available. Mac and Apple TV do not offer handset shake input.

FPS Counter Size offers Small, Medium and Large on both platforms. Render Resolution can reduce GPU workload; it does not fix a CPU bottleneck or guarantee a faster race. Start with 1x Native on Android.

**Disable Bloom** (Android and iPhone/iPad, from 0.8.7) is under **Display**. It removes the glow around bright areas when the next scene loads and keeps that choice after restarting KartPad. Bloom stays enabled by default. Mac already offers the same setting under **KartPad → Settings… → Graphics** (also **Game → Game Settings…**).

## Saves and reports

Player Identity contains license rename and Mii selection/repair. Save restore validates size/checksums, stages changes and preserves backups; for Retro Rewind profiles, **Manage Saves…** on both Android and iPhone/iPad also offers **Restore Retro Ratings…** (`RRRating.pul` v2 or legacy v1 migrated to v2) and **Restore Retro Friends…** (`RRFriend.pul`, 59,520 bytes), backs up and clears stale `RRFriend.pul` when restoring a standalone Retro `rksys.dat`, and warns players to verify VR offline before racing online. **Game Data & Saves → Transfer Full Profile…** (Android, iPhone, and iPad) exports or imports a single private `.zip` containing your managed console identity (`setting.txt`), Mii database (`RFL_DB.dat`), Original and Retro Rewind saves (`rksys.dat`), Retro Rewind 6.14 ratings (`RRRating.pul`), Retro Rewind 6.14 expanded friend list (`RRFriend.pul`), and country code so you can move between KartPad devices without triggering the different-serial or country-changed screens. Imports are validated, staged, and applied on the next cold launch with automatic pre-import backups; never share your profile `.zip` publicly. [#234](https://github.com/chrissotraidis/kartpad/issues/234) [#634](https://github.com/chrissotraidis/kartpad/issues/634) Export first before destructive data management. Keep the existing app and signing identity when updating.

**Speed & Graphics → Check This Phone's Speed** (Android) summarizes recent frame rate, game-thread CPU ms/frame, CPU clock range, thermal state, memory, and recommended Speed preset, with a one-tap **Copy Result** button for GitHub reports and Discord. When Android reports thermal throttling during gameplay, KartPad also shows a rate-limited heat warning (once per 10 minutes) so slowdowns are clearly explained and players can enable **Thermal Resolution Scaling**. [#339](https://github.com/chrissotraidis/kartpad/issues/339) [#566](https://github.com/chrissotraidis/kartpad/issues/566)

Report a Problem offers a reviewable diagnostic flow. The iPhone/iPad form scrolls and adapts to the keyboard. Android private diagnostic ZIPs may include bounded retained system crash/ANR traces; these are excluded from public issue metadata. Apple reports add lifecycle, thermal, memory and display context. More diagnostics help investigations; they do not establish that a crash or performance problem is fixed.

## 120 FPS Races (Android, iPhone, and iPad — experimental)

**120 FPS Races (Experimental)** (off by default) draws an in-between frame after each of the game's frames during races, for fast devices with 120 Hz screens. The game itself still runs at 60. It roughly doubles the work of drawing each frame, so it's for fast devices only; when the device can't keep up, KartPad drops the extra frames. Turning it on turns off 30 FPS Races, and the other way round.

- **Android** (from 0.8.12): from 0.8.13 the switch appears only with the WiiCompiled 0.9 (Beta) engine: on Classic the extra frames made races stutter (47–57 FPS on a Pixel 9 Pro XL), so Classic leaves them off and keeps your choice for when you switch to Beta.
- **iPhone and iPad ProMotion (120 Hz):** appears under **⋯ → Speed & Graphics** on 120 Hz ProMotion screens (both `Info.plist` and `RuntimeInfo.plist` set `CADisableMinimumFrameDurationOnPhone = true` so iPhone Pro displays unlock 120 Hz, and a lightweight 120 Hz `CADisplayLink` engages only while 120 FPS Races is active in the foreground). A startup crash guard automatically resets to 60 FPS if a 120 FPS session ends unexpectedly.

## Mac Speed & Graphics

On Mac, **KartPad → Settings… → Speed & Graphics** exposes the same **Speed** preset (**Best Quality**, **Balanced**, **Smoothest**, **Custom**), **30 FPS Races**, and **Simpler Computer Karts** toggles alongside Render resolution, Display mode, Frame interpolation (60 / 120 / 180 FPS), Disable bloom, Skip draws while shaders compile, and HD texture replacements. **Game & Data → Clear Shader Cache…** shows current Metal and shader-list cache sizes and clears either the Metal driver cache or all shader caches.

## GPU Driver (Android, Snapdragon)

From 0.8.12, **⋯ → Speed & Graphics → Recommended for This Phone** names the phone's GPU (and, on Snapdragon, Qualcomm's driver build) and says what to use. On Qualcomm's **512.762** driver behind missing or white characters on Adreno 6xx/7xx it recommends Turnip, and **Get a Driver…** opens GPU Driver. From 0.8.13, on that driver KartPad also shows this advice once, a few seconds after the game first starts, unless a custom driver is already chosen. From 0.8.15:

- The one-time startup prompt covers Qualcomm **512.762 and newer** (`build >= 762`) on Adreno 6xx/7xx, and **Recommended for This Phone** appends *Turnip recommended* on those builds and always keeps **Get a Driver…** available on every Adreno 6xx/7xx phone so players whose characters disappear on an unrecognised or newer driver aren't hit with a dead end.
- **Adreno 710 / 720** devices (such as Snapdragon 7 Gen 3 / Honor 400) get explicit guidance naming both **Mr. Purple's Turnip (T30)** and **Turnip and Qualcomm (K11MCH1)**, with K11MCH1 promoted second in **Download a Driver…** and its `a710`/`a720` Turnip assets badged.
- The start screen's **Help** menu exposes **GPU Driver (Fix Invisible Characters)…** directly on Snapdragon devices (supporting both downloads and `.zip` installs), **Character Graphics Test…** warns that it doesn't fix Qualcomm's driver bug and offers a **GPU Driver…** shortcut, and **Report a Problem** shows a Snapdragon Turnip tip while the phone's stock driver is active.

Elsewhere **Recommended for This Phone** recommends the phone's driver, plus Speed → Smoothest if races slow down. It can't tell how fast a particular phone is; it only reads the GPU and driver. From 0.8.13, Android also watches races: after a race (not a Time Trial) that ran mostly below 50 FPS with 30 FPS Races off, it offers once to switch to Speed → Smoothest.

**⋯ → Speed & Graphics → GPU Driver** chooses the Vulkan driver the game uses and shows your detected GPU and active driver status right at the top. **Add / Manage… → Download a Driver…** lists recent AdrenoTools packages from four public sources (Mr. Purple's Turnip, K11MCH1's Turnip and Qualcomm builds, whitebelyash's Mainline and Stable Turnip, and Weab-chan's Turnip CI), automatically ranking confirmed sources first for your Adreno generation and flagging known-problematic builds (such as Mainline Turnip v32 on Adreno 750). **Install from a .zip File…** takes a package you downloaded yourself; **Remove an Installed Driver…** deletes unused or broken driver packages cleanly; **Clear Vulkan Driver Cache** resets Dawn's driver-specific pipeline cache without losing your shader list. After installing a driver, KartPad asks immediately if you want to switch to it and restart. From 0.8.9, if the chosen driver doesn't load, the GPU Driver row reads *Phone's driver (… didn't load)* and the driver list shows the reason; if the game can't start graphics with it, the next start goes back to the phone's driver by itself. Before 0.8.9 a chosen driver never loaded (see [known issues](KNOWN-ISSUES.md)).

## Vulkan & Driver Options (Android)

**⋯ → Speed & Graphics → Vulkan & Driver Options** exposes Android-specific Vulkan, display pacing, thermal, and cache controls:

- **Skip Unready Shaders** (on by default; `[video] skip_unready_pipelines` in `Config.toml`): compiles newly seen Vulkan shaders asynchronously in the background to prevent frame freezes. Turn off if objects briefly pop in or while debugging missing models.
- **Disable Wii Copy Filter** (on by default; `[video] disable_copy_filter` in `Config.toml`): removes the Wii's vertical deflicker blur for a sharper image.
- **Match Display Refresh Rate** (off by default): locks 120 Hz+ screens to 60 Hz (`preferredDisplayModeId`) to cut display power and heat during long sessions ([#566](https://github.com/chrissotraidis/kartpad/issues/566), [#554](https://github.com/chrissotraidis/kartpad/issues/554)). Off by default so 120/165 Hz displays avoid 60 Hz Vulkan FIFO half-rate drops and Android Adaptive Refresh Rate conflicts ([#637](https://github.com/chrissotraidis/kartpad/issues/637)); Beta **120 FPS Races** still requests 120 Hz, and `Surface.setFrameRate` remains active to prevent LTPO idle drops.
- **Sustained Performance** (off by default): asks Android's Power HAL for steady clocks over long sessions by capping peak CPU/GPU frequencies from launch. Off by default so handhelds and foldables keep full peak performance ([#637](https://github.com/chrissotraidis/kartpad/issues/637), [#638](https://github.com/chrissotraidis/kartpad/issues/638)).
- **Thermal Resolution Scaling** (off by default, Android 12+ / API 31+): monitors `PowerManager.getThermalHeadroom(0)` every 10 seconds and steps the live render scale factor down (`100% → 85% → 70% → 55%`) before thermal throttling hits, recovering after 3 consecutive cool readings without changing your saved Render Resolution setting ([#566](https://github.com/chrissotraidis/kartpad/issues/566), [#339](https://github.com/chrissotraidis/kartpad/issues/339)).
- **Vulkan Shader Cache…** (Android) / **Shader Cache…** (iPhone and iPad, under **Speed & Graphics**) / **Clear Shader Cache…** (Mac, under **Game & Data**): displays current cache sizes and clears either Dawn's driver-specific Vulkan/Metal pipeline cache (`dawn_cache*.db`) or all shader caches (`pipeline_cache*.db` as well). On iPhone and iPad, **Skip Unready Shaders** and **Disable Wii Copy Filter** also appear directly under **Speed & Graphics** (applying live and persisting in `Config.toml`).

## HD Textures

**⋯ → Speed & Graphics → HD Textures…** (Android, iPhone, and iPad, off by default) imports Dolphin and WiiCompiled custom texture packs (`.png` or `.dds` files named `tex1_<W>x<H>_<hash>[_<tlut>]_<format>.png/.dds`, plus optional `_mipN` sidecars) into KartPad's app-private `KartPad/texture_replacements/` folder and toggles `[video] texture_replacements` in `KartPad/Config.toml`. Choose a folder with **Add Folder…** or `.zip`/texture files with **Add ZIP or Texture Files…**, then restart KartPad so the graphics engine indexes the pack at launch (works on both Android Classic and Beta engines, and on iPhone/iPad). **Remove All…** deletes the imported texture folder and turns the switch off without touching game data, saves, or Retro Rewind. On Mac, toggle **Enable HD texture replacements** under **KartPad → Settings… → Graphics** and open `texture_replacements/` from **Game & Data → Open HD Textures Folder**. [#618](https://github.com/chrissotraidis/kartpad/issues/618)

## Precompile Shaders at Launch (Android)

**⋯ → Speed & Graphics → Precompile Shaders at Launch** (Android-only, off by default) shows a progress screen at launch while KartPad compiles cached shaders before gameplay starts, with a **Skip** button if you want to jump straight in. By default, Classic graphics builds only the first 512 cached shaders at launch on 6 GB+ phones (128 under 6 GB), which leaves later bundled shaders and Retro Rewind character-select shaders (such as character selection animations) to compile on first use. When turned on, KartPad prioritizes saved menu and character-select shaders first and compiles additional cached shaders in parallel across worker threads within a device memory cap (256 under 4 GB RAM, 512 for 4 to 6 GB, 2,048 for 6 to 10 GB, and 4,096 for 10 GB+). On the Beta engine, the overlay waits while Beta's startup shader warmup queue drains. Stored key: `precompile_shaders_at_launch` in Android's touch-settings preferences. iPhone/iPad does not have this launch toggle yet. [#614](https://github.com/chrissotraidis/kartpad/issues/614)
