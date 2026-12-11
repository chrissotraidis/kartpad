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


if __name__ == "__main__":
    unittest.main()
