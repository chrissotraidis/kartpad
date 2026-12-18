# KartPad support

Start with [KartPad and WiiCompiled reports](REPORTING.md) to choose a
destination and understand which logs to attach. WiiCompiled is the original
runtime project; a KartPad report must identify the modified app it came from.
You can report suspected shared runtime problems directly to WiiCompiled;
use KartPad for app/platform problems or an uncertain cause. No maintainer
handoff is required.

Maintainers and automated support agents: start at the [support-agent hub](SUPPORT-AGENTS.md)
for priorities, replies, diagnostics and build-test handoffs.

Use the [platform downloads](../README.md#get-kartpad) and include the
exact app version/build in a report. Update over the existing installation;
do not uninstall or clear storage to troubleshoot. Follow the platform's
backup instructions before changing saves or signing identities.

## Read a disc revision without sharing the image

For a raw Wii `.iso` or an extracted `sys/boot.bin`, run this from a KartPad
source checkout with Python 3:

```sh
python3 scripts/inspect-disc-header.py "/path/to/your/game.iso"
```

It reads only the 28-byte header and prints the six-character disc ID, disc
number and numeric revision. It does not upload or modify the file, print its
path, or extract game content. Share only those three metadata fields if asked.
WBFS/RVZ/WIA and other containers are not parsed by this helper; do not rename a
compressed image to `.iso` or assume its first bytes are a raw disc header.

This identifies metadata only. `RMCE01` output does not enable USA compatibility;
KartPad's validated profile remains RMCP01, disc 0, revision 0. The separate
[#203 compatibility request](https://github.com/chrissotraidis/kartpad/issues/203)
still needs a verified translation profile before a playable candidate exists.

## iPhone and iPad save transfer

KartPad's iOS save manager exports and restores a profile's raw `rksys.dat`.
Use **0.8.6 or newer** for restores: 0.8.6 fixes the iOS save picker so the
selected backup reaches KartPad. See the [release notes](releases/v0.8.6.md).

1. Finish your race and let the game save. Open **••• → Game Data & Saves →
   Manage Saves…** while the game is open.
2. Choose **Original Mario Kart Wii**, **Retro Rewind**, or **Retro Rewind
   (Separate Save)**. Use the last option only if you enabled Separate Save
   in Retro Rewind. Each profile needs its own backup.
3. Choose **Export Save Backup…** and save `rksys.dat` to Files, such as
   iCloud Drive. Keep different profiles in separately named folders so their
   identically named files do not overwrite one another. Export requires an
   existing, valid save for the selected profile.
4. Copy the backup to the destination device, or make it available there
   through Files. Set up KartPad and its game data on that device separately.
   Export any existing destination progress before replacing it.
5. On the destination, open **Manage Saves…**, choose the matching profile,
   then **Restore Save Backup… → Choose rksys.dat…** and select the backup.
6. After **Save Restore Scheduled**, fully close KartPad from the app switcher
   and reopen it. Returning to the KartPad menu and resuming is not a restart.
   KartPad validates the save and backs up an existing destination save before
   replacing it. Check the expected licenses and progress offline, keeping the
   source installation and exported backup until you have verified the result.

**What this transfers:** only the selected profile's `rksys.dat`, containing
its licenses and saved progress. When you restore a standalone Retro Rewind
`rksys.dat`, KartPad backs up and clears any existing local `RRFriend.pul`
so an old KartPad friend roster does not mask the imported save's friend list.
After restoring a Retro Rewind save, check your VR and licenses **offline**
first and import your matching `RRRating.pul` before racing online so Retro
Rewind 6.14 does not report default 5000 VR to Retro WFC.

**PC / Dolphin / Wheel Wizard Retro Rewind companions (from 0.8.15):** Under
**Manage Saves…** for either Retro Rewind profile, iPhone and iPad now also
offer **Restore Retro Ratings…** and **Restore Retro Friends…**. Import your
matching `RRRating.pul` (Retro Rewind 6.14 v2 at
`Wii/shared2/Pulsar/RRRating/RRRating.pul` or legacy pre-6.14 v1 at
`Wii/shared2/Pulsar/RetroRewind6/RRRating.pul`, automatically migrated to v2)
and optional expanded 120-friend roster `RRFriend.pul`
(`Wii/shared2/Pulsar/RRFriend/RRFriend.pul`, 59,520 bytes), then fully close
and reopen KartPad so the staged files apply cleanly with automatic backups.

**Moving everything between KartPad devices:** Use **••• → Game Data & Saves →
Transfer Full Profile…** (Android, iPhone, and iPad) to export or import one
private SHA-256-verified `.zip` containing your console identity
(`setting.txt`), Mii database (`RFL_DB.dat`), Original and Retro Rewind saves
(`rksys.dat`), Retro Rewind 6.14 ratings (`RRRating.pul`), Retro Rewind 6.14
expanded friend list (`RRFriend.pul`), and country code. Never share a full
profile `.zip` publicly.

The **On My iPhone/iPad → KartPad** folder exposes Documents, not the private
storage holding live saves and installed game content. Copying that folder
alone is not a full backup. If you need to move more than a save, include your
KartPad version, installation method and destination when asking for help.
Do not uninstall the source app or share saves, identity files or game data
publicly.

## Android save transfer

KartPad stores saves in Android's **internal app-private storage**, so its save
folder is not exposed through a normal file manager under `Android/data`.
KartPad transfers saves for Original, Retro Rewind and Retro Rewind (Separate Save).
Root access is not needed:

1. Copy the PC's raw Mario Kart Wii `rksys.dat` to Downloads on the phone.
   Use a copy and keep the PC original. A Wii `data.bin`, ghost `.rkg`, save
   state, or whole NAND archive is not the supported input.
2. Open Original Mario Kart Wii, then **••• → Game Data & Saves → Manage
   Saves…**, select the matching profile, and use **Export Save Backup…** first
   if you have existing progress.
   Export is enabled once an initialized, valid save exists.
3. Choose **Restore Save Backup…**, check the destination profile, then
   **Choose Backup…** and select the copied `rksys.dat`.
   KartPad validates its size, header, and checksum before staging it.
4. Choose **Restart Now** to apply it before gameplay starts. KartPad also
   retains a backup of the previous save. Check the expected licenses and
   progress offline before continuing.

**Older public build:** `0.4.10-android.1` always targets the Original PAL save,
even when opened while playing Retro Rewind. It does not export or restore Retro
Rewind saves. Update to the current public build for that transfer; keep the PC copy and
verify the resulting progress offline. In the PC WiiCompiled → Android Retro
Rewind/PAL case, the initial save-only restore left ratings at 5000. After the
matching rating companion was imported, the reporter confirmed that ratings
and offline progress transferred correctly in
[#105](https://github.com/chrissotraidis/kartpad/issues/105). This confirms that
manual handoff; whole-Mii-database import and automatic two-way synchronization
remain separate requests.

**Profile selection:** Choose **Original Mario Kart Wii**, **Retro Rewind**, or
**Retro Rewind (Separate Save)** to match the source. The third profile is for
Retro Rewind's Separate Save option. Each export and restore targets only that
profile. Android activity recreation retains the file-picker destination;
missing or invalid destination state rejects the result. Existing pending
Original restores remain compatible. Transfers are manual; automatic Syncthing
synchronization is not implemented.

The importer accepts a raw 2,867,200-byte `RKSD0006` save with a valid core
checksum. That validation does not prove cross-region, cross-mod, or online
identity compatibility. A save transfer does not transfer the Mii database or
console identity. If the source is Dolphin, another WiiCompiled build, or
Retro Rewind, name it and the game region when asking for migration help.
Never post the save or NAND publicly.

**Restoring a backup from the same phone or moving between KartPad devices:**
a standalone `rksys.dat` plus rating/friend companion import does not replace
the Mii database (`RFL_DB.dat`), console identity (`setting.txt`), or country
configuration. To move a complete KartPad profile between Android and
iPhone/iPad without triggering different-serial or country-changed screens,
use **••• → Game Data & Saves → Transfer Full Profile…** (exports and imports
a single private SHA-256-verified `.zip` including `setting.txt`, `RFL_DB.dat`,
Original and Retro saves, `RRRating.pul`, `RRFriend.pul`, and country code).
If an identity or country warning appears, preserve the existing profiles and
backup rather than creating new data or resetting identity to get past it.

**Retro Rewind ratings and expanded friend list:** Raw `rksys.dat` transfer
does not include `RRRating.pul` or `RRFriend.pul`. When you restore a
standalone Retro Rewind `rksys.dat`, KartPad automatically backs up and clears
any existing local `RRFriend.pul` so an old friend roster does not override
the imported save, and reminds you to verify VR offline before racing online.

In a PC Dolphin / Wheel Wizard NAND on Retro Rewind 6.14+, the companion files
live at:
- Ratings: `Wii/shared2/Pulsar/RRRating/RRRating.pul` (v2 format; legacy
  pre-6.14 v1 files from `Wii/shared2/Pulsar/RetroRewind6/RRRating.pul` are
  also accepted and automatically migrated to v2).
- Expanded 120-friend roster: `Wii/shared2/Pulsar/RRFriend/RRFriend.pul`
  (exact 59,520 bytes).

Under **Manage Saves…** for either Retro Rewind profile (on both Android and
iPhone/iPad), use **Restore Retro Ratings…** and **Restore Retro Friends…**
after restoring your matching Retro Rewind `rksys.dat`. KartPad validates
online profile IDs, clears any conflicting `PendingRace` penalty entry, backs
up existing files, and stages the update to apply before gameplay on the next
cold restart. Both Retro save modes share ratings and friends for the same
online ID; unrelated records are preserved.

Keep the original save and companion files backed up and verify licenses,
ratings, and friends **offline** before online play so Retro Rewind 6.14 does
not report default 5000 VR to Retro WFC. Never replace rating or friend files
while the game runs, edit ratings, reset identity, or publish saves, Miis,
or friend codes. Automatic Syncthing/two-way folder synchronization is not
implemented.

On Mac, **Data → Show KartPad Data** opens KartPad's support directory. Quit
the game before backing it up. On Apple TV, use
[`backup-tvos-state.sh`](../scripts/backup-tvos-state.sh) as described in the
[testing guide](TVOS-TESTING.md); its cache storage can be purged by tvOS.
For iPhone/iPad, follow the [iOS save-transfer steps](#iphone-and-ipad-save-transfer)
above.

## Time Trial ghosts (.rkg)

**Game Data & Saves → Time Trial Ghosts (.rkg)…** manages ghosts without
touching either save. Original and Retro Rewind keep separate collections, so
pick the game first.

- **Original** lists the licenses in your Original save, then offers **Export a
  Ghost…** for one of that license's recorded ghosts, or **Import Comparison
  Ghost…**.
- **Retro Rewind** needs the supported Retro Rewind pack installed. Choose
  track, variant and mode, then import one ghost.

An import is staged and applied on the next cold launch rather than
immediately. Wait for **Restart Now**, then fully close KartPad if it asks you
to. A pending Retro import can be cancelled from the same menu until it is
applied.

The two games behave differently on an existing ghost, so read the dialog.
**Original** replaces the downloaded comparison ghost for the course named in
the `.rkg` and backs up your save first; personal-best records are untouched.
**Retro** adds a new comparison file and refuses instead of overwriting: a
ghost already in the selected folder, or one identical to that course's bundled
expert, is rejected rather than replaced.

Ghost transfer moves a recording between installations. It does not convert a
ghost between games or modes, and Original and Retro collections stay
separate. Your licenses, records and saves are left alone.

## Display and performance

**Mac VSync:** the Mac app's graphics settings have an experimental
**VSync** option; quit and reopen KartPad to apply it.

**Original 4:3** and **Widescreen 16:9 (Experimental)** fit the selected aspect
inside the display; black bars can be expected. **Fill Screen (Experimental)**
uses the actual surface aspect and dynamic game projection. It is intended to
expand the view, but some scenes or HUD elements may still distort. It is not
a guarantee that every screen renders correctly at a phone's wider aspect.

For a stretched image, compare 16:9 and Fill Screen on the same track and
camera view. Include both screenshots, app/OS version, and whether it affects
the 3D world, menus/HUD, or both. Use 4:3 or 16:9 as a temporary workaround.
See [#101](https://github.com/chrissotraidis/kartpad/issues/101).

For Android geometry/texture corruption, try a repeat of the same race at
**1x Native / Original 4:3** and report whether the defect persists. Include
phone/OS details, Original versus Retro Rewind, track and character/vehicle,
and startup renderer information plus warnings from the logs below. On a
foldable, include the screen in use and whether folding/resizing preceded the
failure. Similar GPU names do not establish identical drivers or a root cause.
See [#102](https://github.com/chrissotraidis/kartpad/issues/102) and
[#104](https://github.com/chrissotraidis/kartpad/issues/104).

For frame drops, enable KartPad's **Show FPS Counter** and compare a cold and
repeat run of the same course. Record resolution, aspect, game/battery mode,
time since launch, charging state, and whether audio also stutters. Samsung
Game Booster/Game Booster+ battery-saver settings affected the report in
[#103](https://github.com/chrissotraidis/kartpad/issues/103). Compare settings
one at a time; higher resolution is not an established performance fix.
Low GPU utilization alone cannot distinguish CPU, shader compilation,
presentation, or power/thermal limits.

AirPlay mirroring and a dedicated external-display game view are different
paths. Neither is currently accepted as supported iPhone/iPad output.
For black video with working audio, report the phone/tablet and OS, TV/monitor,
cable/adapter or AirPlay receiver, whether the device itself keeps rendering,
and whether connecting before versus after game launch changes the result.
See [#100](https://github.com/chrissotraidis/kartpad/issues/100) and the
[Apple/Android external-display test plan](EXTERNAL-DISPLAYS.md).

## Collect a useful report

Say what happened, what you expected, how to make it happen again, and your
KartPad version, device and OS. Screenshots or a short video help with
graphics problems.

**Android:** in the game, open **⋯ → Report a Problem…** and fill in the three
boxes.

- **Open GitHub Draft** opens a filled-in issue in your browser.
- **Save Diagnostic Log…** asks which game session had the problem and saves its
  log. After a crash, reopen KartPad first; the newest session may not be the
  one that crashed, so pick the right time.
- **Share Report…** shares the summary without logs.

If the game won't start at all, use **Help → Export Private Diagnostics…** on
the game chooser instead. It saves a ZIP with the chosen session's log, any
crash traces Android kept, and a README. Open it yourself and attach the
`console.log` or the relevant part, not the whole ZIP.

**iPhone/iPad:** open **••• → Report a Problem…**, describe it, then choose
**Save Diagnostic Log…** to save the report and log file (the same name as on
Android from 0.8.9; older builds call it **Save or Share Report…**), or **Review & Continue to
GitHub…** to open a draft. If the app crashed, reopen it first; the report
includes the previous session's log.

**Mac:** **Help → Save Diagnostics Report…** saves the settings and the recent
log of this and the previous session.

**Apple TV:** use [`collect-tvos-diagnostics.sh`](../scripts/collect-tvos-diagnostics.sh)
and the [testing guide](TVOS-TESTING.md).

For graphics problems on Android, **Renderer Validation** on the chooser adds
extra checks to the log. It slows the game and isn't a fix; turn it off again
after one test.

Review any log before attaching it. Remove usernames, paths, IP addresses,
friend codes and account IDs you don't want public. Never attach disc images,
game files, saves, NAND backups, keys or signing material.
