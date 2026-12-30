# KartPad future features

> **Use [docs/TODO.md](TODO.md) for all planned application changes and enhancements.**
> `TODO.md` is the single canonical document for what needs to change in KartPad.
> Do not add new planned items here; existing entries below are kept only as
> archived design notes for earlier proposals.

This document records credible product opportunities that are not part of the
current release priority. An entry here is not a shipping promise and should
not be presented as supported until its implementation and acceptance gates
pass. See [Android speed work](TODO.md#slow-android-phones) for what shipped
and the [release handoff](CURRENT-LOOP.md) for the next build.

## Ideas for slow Android phones, after the next build

These build on the performance check and settings offer in the to-do. None
needs new hardware.

- **Performance profiles.** One choice, **Smooth**, **Balanced** or **Best
  Looking**, that sets 30 FPS Races, Simpler Computer Karts, render resolution
  and bloom together, picked automatically from the performance check.
- **Anonymous speed table from player results.** Players paste their check
  result into a GitHub discussion; the README's
  [What to expect](../README.md#what-to-expect-on-your-phone) table grows from
  real phones instead of three measured ones.
- **Heat warning (implemented in PR #623).** `KartPadThermalMonitor` observes `PowerManager.OnThermalStatusChangedListener` (API 29+) and shows a 10-minute rate-limited notice when Android hits `THERMAL_STATUS_MODERATE` or when **Thermal Resolution Scaling** steps down, so players understand thermal slowdowns instead of reading them as a bug.
- **Remote device labs** for the Snapdragon character fault: Samsung's Remote
  Test Lab may offer a Galaxy S24 to reproduce the 512.762 fault without
  buying one. Availability isn't checked.

## Android D-pad and shoulder remapping

**Status:** Implemented in [PR #219](https://github.com/chrissotraidis/kartpad/pull/219)
and delivered in Android 0.4.17/code 80. The affected AYN Thor/Odin controller
trial remains open.

R and D-pad Up are configurable in Android Controller Button Mapping. Assigning
Right Shoulder to D-pad Up swaps the old R assignment so actions remain distinct.
Existing valid custom mappings migrate without a reset. Native mapping and
Kotlin migration tests passed. Analog-trigger expansion remains separately scoped.

Acceptance: press/release and held input, diagonals, simultaneous buttons,
conflicts, reset, persistence across restart, disconnect/reconnect and touch
handoff. Validate trick/wheelie and menus in Original and Retro on the named
controller; unaffected default mappings must continue working. Android delivery
does not establish iOS/macOS/tvOS parity. The next step is exact-candidate
controller acceptance, not another implementation of the same mapping.

## RetroAchievements

**Status:** Researched; deferred.

RetroAchievements could add community-authored achievements, leaderboards, and
rich presence to the original Mario Kart Wii mode. Mario Kart Wii already has
an active achievement set and a supported PAL disc hash. The feature should be
optional and eventually entered through a `RetroAchievements…` item in the
three-dot menu.

### Recommended reusable design

- Pin an official stable `rcheevos` release as the shared C runtime.
- Provide a small adapter per static-recompilation runtime: console ID, memory
  reads, frame processing, reset/pause state, and imported-game identity.
- Put Apple-specific HTTP, token storage, badge caching, notifications, and UI
  in a reusable Objective-C++ layer.
- Store the returned login token in Keychain; never persist the password.
- Keep credentials per app initially. A cross-app Keychain access group depends
  on consistent signing teams and entitlements and is unsuitable as the first
  sideloaded implementation.
- Expose the menu item only when the client is compiled in. Show whether the
  current game hash is recognized before enabling a session.

### KartPad integration points

- The Wii runtime exposes MEM1 and MEM2 through `Memory::GetPointer`; map the
  official Wii achievement address ranges onto those buffers.
- Call `rc_client_do_frame` once for every emulated frame, not merely every
  displayed frame. Call the idle path while gameplay is paused.
- Hash the user's WBFS/ISO during import, before KartPad removes a temporary
  picker copy, and persist only the resulting hash/game identifier.
- An extracted DATA folder cannot safely reproduce the official encrypted-disc
  hash. Do not infer identity solely from `main.dol`, even though KartPad uses
  that file as one compatibility check.
- Do not identify Retro Rewind as the retail Mario Kart Wii set. Leave
  RetroAchievements disabled for that mode unless its exact hash or a compatible
  subset is officially registered.

### Delivery stages

1. Build a developer-only Casual-mode proof with login, hashing, memory reads,
   per-frame evaluation, and log-only unlock events.
2. Add achievement list/status UI, unlock popups, badge caching, rich presence,
   leaderboards, network error handling, and secure offline retry behavior.
3. Validate retail PAL memory semantics and supported hashes with
   RetroAchievements administrators before public release.
4. Extract the Apple client layer only after KartPad proves the interface; keep
   console and engine mappings in per-project adapters.
5. Consider Hardcore only as a later project. It requires strict reset and mode
   transitions, disabled cheats/rewind/slowdown/frame advance/save-state loads,
   offline queuing, complete UI visibility, a stable unique user agent, privacy
   documentation, and RetroAchievements compliance approval.

### Priority decision

Do not schedule this ahead of current import reliability, lifecycle stability,
performance, physical-device coverage, or production online acceptance. It is a
medium-to-large reusable feature, not a small menu addition.

## DSU / Cemuhook motion controllers on Apple TV

**Status:** Experimental implementation landed in PR #623 (`runtime/include/kartpad/input/dsu_protocol.h`, `runtime/include/kartpad/input/dsu_client.h`, `apple/mobile/KartPadDsuController.inc.mm`, wired into `apple/tvos/KartPadTVRuntimeHost.mm` and `apple/ios/KartPadRuntimeOverlayHost.mm`); off by default, awaiting physical Apple TV + phone DSU app acceptance.

Issue [#91](https://github.com/chrissotraidis/kartpad/issues/91) proposes using a
phone or a controller bridge on the local network for Wiimote-style tilt
steering on Apple TV. The
[maintainer review](https://github.com/chrissotraidis/kartpad/issues/91#issuecomment-5568259122)
found the approach feasible with moderate implementation complexity. DSU input
would map into KartPad's existing Classic Controller controls; it would not
provide Dolphin's full Wii Remote/Nunchuk emulation.

### Recommended first scope

- tvOS only, disabled by default, with manual server address/port entry and
  selection of one DSU pad for Player 1.
- One verified phone app and layout, providing buttons and calibrated tilt,
  with sensitivity, inversion, recentering, and clear connection status.
- Keep a button available for tricks. Validate shake detection separately.
- Defer motion-only pairing with a physical pad, DSU players 2–4, additional
  platform UIs, discovery, rumble, IR, and DSU server mode.

### Integration work and limits

- Parse and validate DSU packets separately from asynchronous UDP reception.
  Keep network work off the game thread, bound sample handling, and clear held
  input on timeout, disconnect, or shutdown. Handle packet reordering, sequence
  wraparound, and server restarts.
- Convert sensor orientation and timestamps, estimate gravity for tilt, and
  separate gravity from acceleration before reusing the shake detector. The
  existing CoreMotion helpers and tests do not establish DSU motion support.
- Extend controller source bookkeeping and reconciliation explicitly; the
  current manager only retains GameController devices. Preserve physical-pad
  assignments and button-edge latching. Do not use a DSU MAC alone as identity,
  since the protocol permits an all-zero value.
- Start the client during tvOS setup so a connected full DSU pad can satisfy
  the gameplay gate before runtime installation. Preserve Siri Remote setup
  navigation and provide recovery when a phone sleeps or loses its connection.
- Verify button mappings for the selected app. DSU carries generic pad fields;
  apps do not necessarily expose the same Wii Remote layout. DSUController's
  documented Wii Remote/Nunchuk setup uses two phones.

Protocol details should follow the
[Cemuhook reference](https://v1993.github.io/cemuhook-protocol/): its controller
payload offsets exclude the first 20 bytes of the packet, analog R2 is at
payload offset 34, and L2 is at 35. Compatibility references include the
[WiiMoteDSU profile](https://github.com/marcowindt/WiiMoteDSU/blob/master/WiiMoteDSU.ini)
and [DSUController guide](https://github.com/breeze2/dsu-controller-guides#faq).

### Acceptance and next decision

Require protocol fixtures, malformed-packet rejection, calibration and motion
tests, and connection lifecycle tests before a hardware trial. Physical Apple
TV acceptance must cover setup, phone-only game-menu navigation, Original and
Retro Rewind races, steering feel and latency under Wi-Fi jitter, phone sleep,
disconnect/reconnect, and coexistence with physical controllers.

The requester has offered Apple TV testing. Confirm their Apple TV/tvOS and
phone/app versions, and whether they want sideways phone steering or a bridged
physical Wii Remote/Nunchuk, before choosing the first compatibility target.
Keep this deferred until separately prioritized; listing it here does not
commit it to the next build or establish hardware support.

## Android custom Vulkan driver comparison

**Status:** Driver import and selection shipped in [0.8.6](releases/v0.8.6.md).
From [0.8.12](releases/v0.8.12.md), **Recommended for This Phone** detects
Qualcomm's 512.762 driver and recommends Turnip, which drew every character on
both phones that tried it (Galaxy S24 Ultra, Moto G85); see
[known issues](KNOWN-ISSUES.md#graphics-android). From [0.8.13](releases/v0.8.13.md)
it offers Turnip once at start on that driver, and Mr. Purple's Turnip is in the download list.
On supported Snapdragon devices, **⋯ → Speed & Graphics → GPU Driver**
accepts AdrenoTools driver packages (`.zip`), including compatible
[Mesa Turnip](https://docs.mesa3d.org/drivers/freedreno.html) packages. Select the
installed driver, save, and restart through the app's prompt. KartPad retains
the phone's driver as the default and falls back if the selected driver cannot
start graphics.

The S24 reporter's [first attempt](https://github.com/chrissotraidis/kartpad/issues/104#issuecomment-6400448324)
failed because 0.8.6 to 0.8.8 never actually loaded a chosen driver; from
0.8.9 Turnip loads and fixes the characters, so Turnip is a working workaround,
not a fix for Qualcomm's driver.
A useful comparison needs the same failing scene and the active driver from
its diagnostic log. Keep the actual-draw investigation in
[#104](https://github.com/chrissotraidis/kartpad/issues/104) open; neither a failed
driver experiment nor a successful one alone establishes the defect's cause.
