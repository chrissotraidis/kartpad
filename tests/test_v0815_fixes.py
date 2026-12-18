"""Regression tests for KartPad 0.8.15 fixes (#630, #632, #633, #634)."""
from __future__ import annotations

from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class Release0815RegressionTests(unittest.TestCase):
    def test_632_120fps_cold_relaunch_guards_and_sync(self) -> None:
        ios_settings = (ROOT / "vendor/runtimes/ios/runtime/src/settings_overlay.cpp").read_text()
        android_settings = (ROOT / "vendor/runtimes/android/runtime/src/settings_overlay.cpp").read_text()
        ios_host = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        android_activity = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadActivity.kt").read_text()
        android_jni = (ROOT / "android/app/src/main/cpp/kartpad_runtime_settings_jni.cpp").read_text()

        # Both mobile runtimes must not overwrite mobile-owned 120 FPS from Config.toml in InitializeRuntimeSettings.
        self.assertIn("#if !(defined(__APPLE__) && TARGET_OS_IOS) && !defined(__ANDROID__)", ios_settings)
        self.assertIn("#if !(defined(__APPLE__) && TARGET_OS_IOS) && !defined(__ANDROID__)", android_settings)
        # Android runtime consumes race-free frame_interpolation_fps on the game thread.
        self.assertIn("ConsumeFrameInterpolationFps", android_settings)
        self.assertIn("PublishFrameInterpolationFps", android_jni)
        # iOS re-applies performance settings once after startup on the main loop.
        service_menu = ios_host.split("KartPadMobileServiceMainMenu()", 1)[1].split("\n}", 1)[0]
        self.assertIn("KartPadApplyPerformanceSettings();", service_menu)
        # Android syncs Config.toml before super.onCreate and forces refreshFrameRate on resume/apply.
        self.assertIn("KartPadVulkanOptions.setFrameInterpolationFps(filesDir, startup120Fps)", android_activity)
        self.assertIn("refreshFrameRate(force = true)", android_activity)

    def test_633_android_audio_background_resume_lifecycle(self) -> None:
        audio_backend = (ROOT / "vendor/runtimes/android/runtime/src/audio_backend.cpp").read_text()
        audio_hle = (ROOT / "vendor/runtimes/android/runtime/src/hle/audio/audio.cpp").read_text()
        android_activity = (ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadActivity.kt").read_text()

        for marker in (
            "SDL_AddEventWatch",
            "SDL_EVENT_WILL_ENTER_BACKGROUND",
            "SDL_EVENT_DID_ENTER_FOREGROUND",
            "SDL_EVENT_AUDIO_DEVICE_REMOVED",
            "ResetAudioSubsystemLocked",
            "[KartPadAudio] suspended for background",
            "[KartPadAudio] reopened playback stream",
        ):
            self.assertIn(marker, audio_backend)
        self.assertIn("do not disable Wii AI DMA on a transient host audio drop", audio_hle)
        self.assertIn("requestGameAudioFocus()", android_activity)
        self.assertIn("abandonGameAudioFocus()", android_activity)

    def test_630_right_stick_passthrough_across_mobile_targets(self) -> None:
        # Android: both Aurora engines, gamepad contract, and kpad.cpp.
        for path in (
            "vendor/runtimes/android/aurora-main/include/aurora/input.hpp",
            "vendor/runtimes/android/aurora-wiicompiled/include/aurora/input.hpp",
        ):
            src = (ROOT / path).read_text()
            self.assertIn("int16_t rightX = 0;", src)
            self.assertIn("int16_t rightY = 0;", src)
        for path in (
            "vendor/runtimes/android/aurora-main/lib/input.cpp",
            "vendor/runtimes/android/aurora-wiicompiled/lib/gamepad.cpp",
        ):
            src = (ROOT / path).read_text()
            self.assertIn("SDL_GAMEPAD_AXIS_RIGHTX", src)
            self.assertIn("SDL_GAMEPAD_AXIS_RIGHTY", src)

        android_kpad = (ROOT / "vendor/runtimes/android/runtime/src/hle/input/kpad.cpp").read_text()
        self.assertIn("raw.right_x = snapshot.rightX;", android_kpad)
        self.assertIn("androidInput.right_stick_x", android_kpad)

        # iOS and tvOS: runtime host header, ObjC++ hosts, and kpad.cpp.
        mobile_header = (ROOT / "runtime/include/kartpad_mobile_runtime_host.h").read_text()
        self.assertIn("float rightStickX = 0.0f;", mobile_header)
        self.assertIn("float rightStickY = 0.0f;", mobile_header)
        for host_path in ("apple/ios/KartPadRuntimeOverlayHost.mm", "apple/tvos/KartPadTVRuntimeHost.mm"):
            host_src = (ROOT / host_path).read_text()
            self.assertIn("snapshot->rightStickX", host_src)
            self.assertIn("snapshot->rightStickY", host_src)
        for kpad_path in (
            "vendor/runtimes/ios/runtime/src/hle/input/kpad.cpp",
            "vendor/runtimes/tvos/runtime/src/hle/input/kpad.cpp",
        ):
            kpad_src = (ROOT / kpad_path).read_text()
            self.assertIn("mobileInput.rightStickX", kpad_src)
            self.assertIn("statusPtr + 0x74", kpad_src)
            self.assertIn("statusPtr + 0x30", kpad_src)

    @unittest.skipUnless(platform.system() == "Darwin" and shutil.which("xcrun"), "Requires Apple SDK")
    def test_634_apple_mii_manager_retro_ratings_and_friends_roundtrip(self) -> None:
        harness = r'''
#import "KartPadMiiManager.h"
#include <cassert>
#include <cstdint>
#include <cstdlib>
#include <cstring>

static uint32_t Crc32(const uint8_t *b, size_t n) {
  uint32_t crc = 0xFFFFFFFFu;
  for (size_t i = 0; i < n; ++i) {
    crc ^= b[i];
    for (int bit = 0; bit < 8; ++bit) crc = (crc & 1u) ? ((crc >> 1) ^ 0xEDB88320u) : (crc >> 1);
  }
  return ~crc;
}
static void PutBE32(uint8_t *p, uint32_t v) {
  p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16); p[2] = (uint8_t)(v >> 8); p[3] = (uint8_t)v;
}
static uint32_t GetBE32(const uint8_t *p) {
  return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}
static NSData *MakeSave(uint32_t pid) {
  NSMutableData *d = [NSMutableData dataWithLength:0x2bc000];
  uint8_t *b = static_cast<uint8_t *>(d.mutableBytes);
  memcpy(b, "RKSD0006", 8);
  PutBE32(b + 8, 0x524b5044u);
  PutBE32(b + 8 + 0x5c, pid);
  PutBE32(b + 0x27ffc, Crc32(b, 0x27ffc));
  return d;
}
static NSData *MakeV2(uint32_t pid, uint32_t vr, uint32_t br, uint32_t pendingPid, uint32_t pendingVr, bool hasPending) {
  NSMutableData *d = [NSMutableData dataWithLength:hasPending ? 1216 : 1208];
  uint8_t *b = static_cast<uint8_t *>(d.mutableBytes);
  PutBE32(b, 0x52525254u);
  b[5] = 2; b[7] = 100;
  PutBE32(b + 8, pid); PutBE32(b + 12, vr); PutBE32(b + 16, br);
  if (hasPending) { PutBE32(b + 1208, pendingPid); PutBE32(b + 1212, pendingVr); }
  return d;
}
static NSData *MakeV1(uint32_t pid, float vr, float br, size_t size) {
  NSMutableData *d = [NSMutableData dataWithLength:size];
  uint8_t *b = static_cast<uint8_t *>(d.mutableBytes);
  PutBE32(b, 0x52525254u);
  b[5] = 1; b[7] = 100;
  PutBE32(b + 8, pid);
  uint32_t vrb = 0, brb = 0;
  memcpy(&vrb, &vr, 4); memcpy(&brb, &br, 4);
  PutBE32(b + 12, vrb); PutBE32(b + 16, brb); PutBE32(b + 20, 1);
  return d;
}

int main(int argc, char **argv) { @autoreleasepool {
  assert(argc == 2);
  NSString *root = [NSString stringWithUTF8String:argv[1]];
  setenv("KARTPAD_MII_TEST_SUPPORT_ROOT", root.UTF8String, 1);
  NSFileManager *fm = NSFileManager.defaultManager;
  NSString *retroSavePath = [root stringByAppendingPathComponent:@"RetroRewind/riivolution/save/RetroWFC/RMCP/rksys.dat"];
  [fm createDirectoryAtPath:retroSavePath.stringByDeletingLastPathComponent withIntermediateDirectories:YES attributes:nil error:nil];
  assert([MakeSave(12345u) writeToFile:retroSavePath atomically:YES]);

  // 1. Fresh v2 RRRating.pul import creates NAND/shared2/Pulsar/RRRating/RRRating.pul.
  NSError *error = nil;
  NSData *v2Src = MakeV2(12345u, 850000u, 610000u, 0, 0, true);
  assert(KartPadStageRetroRating(@"retro_rewind", v2Src, &error));
  assert(KartPadHasPendingRetroRating() && KartPadHasPendingMiiChanges());
  assert(KartPadApplyPendingMiiDatabase(&error));
  assert(!KartPadHasPendingRetroRating());
  NSString *ratingPath = [root stringByAppendingPathComponent:@"NAND/shared2/Pulsar/RRRating/RRRating.pul"];
  NSData *written = [NSData dataWithContentsOfFile:ratingPath];
  assert(written.length == 1208);
  const uint8_t *wb = static_cast<const uint8_t *>(written.bytes);
  assert(GetBE32(wb + 8) == 12345u && GetBE32(wb + 12) == 850000u && GetBE32(wb + 16) == 610000u);

  // 2. Legacy v1 (1608B) import merges into existing v2 and clears matching PendingRace.
  NSData *withPending = MakeV2(12345u, 500000u, 500000u, 12345u, 499790u, true);
  assert([withPending writeToFile:ratingPath atomically:YES]);
  NSData *v1Src = MakeV1(12345u, 7777.5f, 5555.0f, 1608);
  assert(KartPadStageRetroRating(@"retro_rewind", v1Src, &error));
  assert(KartPadApplyPendingMiiDatabase(&error));
  NSData *migrated = [NSData dataWithContentsOfFile:ratingPath];
  assert(migrated.length == 1216);
  const uint8_t *mb = static_cast<const uint8_t *>(migrated.bytes);
  assert(GetBE32(mb + 12) == 777750u && GetBE32(mb + 1208) == 0u && GetBE32(mb + 1212) == 0u);

  // 3. RRFriend.pul (59,520 bytes) import + backup + stale cleanup on standalone Retro rksys.dat restore.
  NSMutableData *friendA = [NSMutableData dataWithLength:59520];
  memset(friendA.mutableBytes, 0x42, 59520);
  assert(!KartPadStageRetroFriend([NSMutableData dataWithLength:59519], &error));
  assert(KartPadStageRetroFriend(friendA, &error));
  assert(KartPadHasPendingRetroFriend());
  assert(KartPadApplyPendingMiiDatabase(&error));
  NSString *friendPath = [root stringByAppendingPathComponent:@"NAND/shared2/Pulsar/RRFriend/RRFriend.pul"];
  assert([[NSData dataWithContentsOfFile:friendPath] isEqualToData:friendA]);

  // Standalone Retro rksys.dat restore clears stale RRFriend.pul after backing it up.
  assert(KartPadStageSaveRestore(@"retro_rewind", MakeSave(54321u), &error));
  assert(KartPadApplyPendingMiiDatabase(&error));
  assert(![fm fileExistsAtPath:friendPath]);
  NSArray *backups = [fm contentsOfDirectoryAtPath:[root stringByAppendingPathComponent:@"SaveBackups"] error:nil];
  BOOL foundFriendBackup = NO;
  for (NSString *name in backups) {
    if ([name hasPrefix:@"friends-cleared-"]) foundFriendBackup = YES;
  }
  assert(foundFriendBackup);
  return 0;
} }
'''
        with tempfile.TemporaryDirectory(prefix="kartpad-apple-634-") as tmp:
            t = Path(tmp)
            src = t / "test_634.mm"
            exe = t / "test_634"
            src.write_text(harness)
            subprocess.run([
                "xcrun", "clang++", "-std=c++20", "-fobjc-arc", "-Wall", "-Wextra",
                "-DKARTPAD_MII_MANAGER_TESTING",
                "-framework", "Foundation",
                "-I", str(ROOT / "apple/shared"),
                "-I", str(ROOT / "runtime/include"),
                str(ROOT / "apple/shared/KartPadMiiManager.mm"),
                str(src), "-o", str(exe),
            ], check=True)
            work = t / "work"
            work.mkdir()
            subprocess.run([str(exe), str(work)], check=True)


if __name__ == "__main__":
    unittest.main()
