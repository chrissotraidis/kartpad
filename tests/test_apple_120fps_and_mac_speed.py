"""Verify iOS 120 FPS Races (ProMotion) plist/runtime hooks and Mac Speed & Graphics parity."""
from __future__ import annotations

from pathlib import Path
import plistlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class Apple120FpsAndMacSpeedTests(unittest.TestCase):
    def test_ios_plists_enable_promotion_120hz(self) -> None:
        for rel in ("apple/ios/Info.plist", "apple/ios/RuntimeInfo.plist"):
            with (ROOT / rel).open("rb") as f:
                data = plistlib.load(f)
            self.assertIs(data.get("CADisableMinimumFrameDurationOnPhone"), True, f"{rel} must unlock 120 Hz on iPhone Pro")

    def test_ios_overlay_wires_120fps_promotion_pacer_and_guard(self) -> None:
        host = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        for expected in (
            "aurora_set_frame_interpolation_fps",
            "KartPadProMotionPacer",
            "CAFrameRateRangeMake(80.0f, 120.0f, 120.0f)",
            "KartPadSupports120HzDisplay",
            "KartPadReconcile120FpsStartupGuard",
            "KartPadPrimaryApplicationWindowScene",
            "UIWindowSceneSessionRoleApplication",
            'actionWithTitle:@"120 FPS Races (Experimental)"',
            'identifier:@"dev.kartpad.120fps-races"',
        ):
            self.assertIn(expected, host)

    def test_ios_120fps_promotion_code_compiles_for_simulator(self) -> None:
        if not shutil.which("xcrun"):
            self.skipTest("Apple SDK unavailable")
        sdk = subprocess.check_output(["xcrun", "--sdk", "iphonesimulator", "--show-sdk-path"], text=True).strip()
        host = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        decl_start = host.index('extern "C" void RuntimeSetThirtyFpsRaces')
        decl_end = host.index('static NSString *const kKartPadAutoAccelerateKey', decl_start)
        impl_start = host.index('static UIWindowScene *KartPadPrimaryApplicationWindowScene()')
        impl_end = host.index('#include "../mobile/KartPadDsuController.inc.mm"', impl_start)
        with tempfile.TemporaryDirectory(prefix="kartpad-ios120-") as tmp:
            src = Path(tmp) / "ios120.mm"
            src.write_text(
                "#import <UIKit/UIKit.h>\n"
                "#import <QuartzCore/QuartzCore.h>\n"
                + host[decl_start:decl_end]
                + "\n"
                + host[impl_start:impl_end]
                + "\nvoid check_ios120() { KartPadReconcile120FpsStartupGuard(); KartPadApplyPerformanceSettings(); (void)KartPadSupports120HzDisplay(); }\n"
            )
            subprocess.run([
                "xcrun", "clang++", "-std=c++20", "-fobjc-arc", "-fsyntax-only",
                "-Wall", "-Wextra", "-Werror",
                "-target", "arm64-apple-ios16.0-simulator", "-isysroot", sdk,
                str(src),
            ], check=True)

    def test_mac_settings_exposes_speed_presets_and_switches(self) -> None:
        mac = (ROOT / "apple/macos/KartPadMacSettings.inc.mm").read_text()
        shell = (ROOT / "apple/macos/KartPadMacShell.mm").read_text()
        for expected in (
            'settingsPage:@"Speed & Graphics"',
            '@"video.speed_preset"',
            '@"video.thirty_fps_races"',
            '@"video.simpler_computer_karts"',
            'RuntimeSetThirtyFpsRaces',
            'RuntimeSetLowDetailComputerKarts',
            'showGhostManager:',
            'showSaveManager:',
        ):
            self.assertIn(expected, mac)
        for expected in (
            "- (void)showGhostManager:",
            "KartPadOriginalGhosts(",
            "KartPadStageOriginalGhost(",
            "- (void)showSaveManager:",
            "KartPadReadSave(",
            "KartPadStageSaveRestore(",
            "KartPadApplyPendingRetroGhost(",
        ):
            self.assertIn(expected, shell)

    def test_mac_startup_applies_saved_race_settings(self) -> None:
        shell = (ROOT / "apple/macos/KartPadMacShell.mm").read_text()
        prepare = shell.split("bool KartPadMacShellPrepareGameData(void) {", 1)[1]
        before_launch = prepare.split("return true;", 1)[0]
        self.assertIn('KPApplyMacSpeedSettings(KPReadVideoBoolSetting("thirty_fps_races", false),', before_launch)
        self.assertIn('KPReadVideoBoolSetting("simpler_computer_karts", false)', before_launch)

    def test_dsu_motion_controller_compiles_for_ios_and_tvos(self) -> None:
        if not shutil.which("xcrun"):
            self.skipTest("Apple SDK unavailable")
        ios_host = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text()
        tv_host = (ROOT / "apple/tvos/KartPadTVRuntimeHost.mm").read_text()
        self.assertIn('#include "../mobile/KartPadDsuController.inc.mm"', ios_host)
        self.assertIn('#include "../mobile/KartPadDsuController.inc.mm"', tv_host)
        self.assertIn("dev.kartpad.dsu-controller", ios_host)
        self.assertIn("DSU Motion…", tv_host)

        with tempfile.TemporaryDirectory(prefix="kartpad-dsu-apple-") as tmp:
            driver = Path(tmp) / "dsu_driver.mm"
            driver.write_text('#include "KartPadDsuController.inc.mm"\n')
            for sdk_name, target in (
                ("iphonesimulator", "arm64-apple-ios16.0-simulator"),
                ("appletvsimulator", "arm64-apple-tvos16.0-simulator"),
            ):
                sdk = subprocess.check_output(
                    ["xcrun", "--sdk", sdk_name, "--show-sdk-path"], text=True
                ).strip()
                subprocess.run([
                    "xcrun", "clang++", "-std=c++20", "-fobjc-arc", "-fsyntax-only",
                    "-Wall", "-Wextra", "-Werror",
                    "-target", target, "-isysroot", sdk,
                    "-I", str(ROOT / "apple/mobile"),
                    "-I", str(ROOT / "apple/third_party/sunpad"),
                    "-I", str(ROOT / "runtime/include"),
                    str(driver),
                ], check=True)

            # Also compile and execute KartPadDsuController end-to-end against a real
            # localhost UDP loopback server on macOS to verify background polling, Classic
            # Controller button + tilt merge, physical-stick priority, and stop clearing.
            run_src = Path(tmp) / "dsu_loopback_test.mm"
            run_exe = Path(tmp) / "dsu_loopback_test"
            run_src.write_text(
                r'''#import <Foundation/Foundation.h>
static NSNotificationName const UIApplicationWillResignActiveNotification = @"UIApplicationWillResignActiveNotification";
static NSNotificationName const UIApplicationDidBecomeActiveNotification = @"UIApplicationDidBecomeActiveNotification";
#define UIKIT_STUBBED 1
#include "KartPadClassicInput.h"
#include "kartpad/input/dsu_client.h"
#include <arpa/inet.h>
#include <cassert>
#include <chrono>
#include <cstring>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#include <thread>
#include <unistd.h>
''' + (ROOT / "apple/mobile/KartPadDsuController.inc.mm").read_text().replace("#import <UIKit/UIKit.h>", "// UIKit stubbed for macOS host test").replace("#pragma once", "") + r'''
int main() { @autoreleasepool {
  int srv = ::socket(AF_INET, SOCK_DGRAM, 0);
  assert(srv >= 0);
  sockaddr_in addr{};
  addr.sin_family = AF_INET;
  addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  addr.sin_port = 0;
  assert(::bind(srv, reinterpret_cast<const sockaddr *>(&addr), sizeof(addr)) == 0);
  socklen_t len = sizeof(addr);
  assert(::getsockname(srv, reinterpret_cast<sockaddr *>(&addr), &len) == 0);
  const uint16_t port = ntohs(addr.sin_port);

  KartPadDsuController *ctrl = [[KartPadDsuController alloc] init];
  ctrl.serverHost = @"127.0.0.1";
  ctrl.serverPort = port;
  ctrl.padSlot = 0;
  ctrl.inverted = NO;
  ctrl.sensitivity = 1.0f;
  ctrl.enabled = YES;
  [ctrl start];

  // Wait for the background thread's DSUC subscribe packet.
  pollfd pfd{srv, POLLIN, 0};
  assert(::poll(&pfd, 1, 1500) > 0);
  uint8_t req[64]{};
  sockaddr_in clientAddr{};
  socklen_t clientLen = sizeof(clientAddr);
  ssize_t got = ::recvfrom(srv, req, sizeof(req), 0, reinterpret_cast<sockaddr *>(&clientAddr), &clientLen);
  assert(got == 28 && req[0] == 'D' && req[1] == 'S' && req[2] == 'U' && req[3] == 'C');

  // Send a valid DSUS pad packet with Cross (accelerate), R1 (drift), and rightward tilt.
  std::array<uint8_t, 100> pkt{};
  pkt[0] = 'D'; pkt[1] = 'S'; pkt[2] = 'U'; pkt[3] = 'S';
  kartpad::input::dsu::WriteLE16(pkt.data() + 4, kartpad::input::dsu::kProtocolVersion);
  kartpad::input::dsu::WriteLE16(pkt.data() + 6, 84);
  kartpad::input::dsu::WriteLE32(pkt.data() + 12, 0x11223344u);
  kartpad::input::dsu::WriteLE32(pkt.data() + 16, kartpad::input::dsu::kMsgPadData);
  pkt[20] = 0; // slot 0
  pkt[21] = kartpad::input::dsu::kSlotConnected;
  pkt[31] = 1; // connected
  kartpad::input::dsu::WriteLE32(pkt.data() + 32, 1); // packetNumber
  pkt[37] = 0x40u | 0x08u; // Cross (bit 6) + R1 (bit 3)
  kartpad::input::dsu::WriteLE64(pkt.data() + 68, 1000000ULL);
  kartpad::input::dsu::WriteLEFloat(pkt.data() + 76, 0.0f);
  kartpad::input::dsu::WriteLEFloat(pkt.data() + 80, 0.55f); // tilt right
  kartpad::input::dsu::WriteLEFloat(pkt.data() + 84, -0.83f);
  kartpad::input::dsu::WriteLE32(pkt.data() + 8, kartpad::input::dsu::Crc32(pkt.data(), pkt.size()));
  assert(::sendto(srv, pkt.data(), pkt.size(), 0, reinterpret_cast<const sockaddr *>(&clientAddr), clientLen) == 100);

  // Wait up to 500 ms for the background worker to ingest the packet.
  bool merged = false;
  KartPadClassicInputState state{};
  for (int i = 0; i < 50; ++i) {
    state = {};
    if ([ctrl mergeIntoClassicInput:state]) {
      merged = true;
      break;
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(10));
  }
  assert(merged);
  assert(state.connected);
  assert((state.buttons & kartpad::mobile::kClassicButtonA) != 0);
  assert((state.buttons & kartpad::mobile::kClassicButtonR) != 0);
  assert(state.leftStickX > 20);

  // Physical stick deflection must not be overridden by DSU tilt.
  KartPadClassicInputState phys{};
  phys.leftStickX = -90;
  assert([ctrl mergeIntoClassicInput:phys]);
  assert(phys.leftStickX == -90);

  // Stop clears state immediately.
  [ctrl stop];
  KartPadClassicInputState afterStop{};
  assert(![ctrl mergeIntoClassicInput:afterStop]);
  assert(!ctrl.isConnected);
  ctrl.enabled = NO;
  ::close(srv);
  return 0;
} }
'''
            )
            subprocess.run([
                "xcrun", "clang++", "-std=c++20", "-fobjc-arc", "-Wall", "-Wextra", "-Werror",
                "-framework", "Foundation",
                "-I", str(ROOT / "apple/mobile"),
                "-I", str(ROOT / "apple/third_party/sunpad"),
                "-I", str(ROOT / "runtime/include"),
                str(run_src), "-o", str(run_exe),
            ], check=True)
            subprocess.run([str(run_exe)], check=True)


if __name__ == "__main__":
    unittest.main()
