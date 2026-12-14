"""Regression checks for #625 (iPad external-display rotation) and #628 (persistent mobile audio mute)."""
from pathlib import Path
import plistlib
import unittest

ROOT = Path(__file__).resolve().parents[1]

ALL_FOUR_ORIENTATIONS = [
    "UIInterfaceOrientationPortrait",
    "UIInterfaceOrientationPortraitUpsideDown",
    "UIInterfaceOrientationLandscapeLeft",
    "UIInterfaceOrientationLandscapeRight",
]
LANDSCAPE_ORIENTATIONS = [
    "UIInterfaceOrientationLandscapeLeft",
    "UIInterfaceOrientationLandscapeRight",
]


class IPadExternalDisplayAndAudioMuteTests(unittest.TestCase):
    def test_ipad_plists_allow_multitasking_and_all_four_orientations(self) -> None:
        # #625: iPadOS Stage Manager, Windowed Apps, and extended external displays
        # require UIRequiresFullScreen=false and all four orientations in
        # UISupportedInterfaceOrientations~ipad so iPadOS does not rotate the app
        # 90 degrees clockwise on an external landscape monitor.
        for rel in ("apple/ios/Info.plist", "apple/ios/RuntimeInfo.plist"):
            with (ROOT / rel).open("rb") as handle:
                info = plistlib.load(handle)
            self.assertIs(info.get("UIRequiresFullScreen"), False, rel)
            self.assertEqual(
                info.get("UISupportedInterfaceOrientations"),
                LANDSCAPE_ORIENTATIONS,
                rel,
            )
            self.assertEqual(
                info.get("UISupportedInterfaceOrientations~ipad"),
                ALL_FOUR_ORIENTATIONS,
                rel,
            )

    def test_ios_view_controllers_allow_all_orientations_on_ipad(self) -> None:
        for rel in (
            "apple/ios/KartPadRuntimeOverlayHost.mm",
            "apple/ios/KartPadAppDelegate.mm",
            "apple/ios/KartPadShellViewController.mm",
        ):
            text = (ROOT / rel).read_text(encoding="utf-8")
            self.assertIn("UIUserInterfaceIdiomPad", text, rel)
            self.assertIn("UIInterfaceOrientationMaskAll", text, rel)

    def test_mobile_sound_paths_clear_persisted_runtime_mute_flag(self) -> None:
        # #628: mobile has no desktop mute toggle, so a persisted audio.muted=true
        # (for example from pressing '\' on an attached keyboard) trapped players
        # in permanent silence until cleared explicitly.
        ios_host = (ROOT / "apple/ios/KartPadRuntimeOverlayHost.mm").read_text(encoding="utf-8")
        self.assertIn("AudioBackend::Instance().SetMuted(false);", ios_host)
        self.assertIn("RuntimeConfigFile::SetAudioMuted(false);", ios_host)
        self.assertIn("cleared persisted runtime audio.muted flag", ios_host)

        android_kt = (
            ROOT / "android/app/src/main/java/dev/kartpad/android/KartPadSoundSettings.kt"
        ).read_text(encoding="utf-8")
        self.assertIn('withAudioKey(config, "muted", "false")', android_kt)

        android_jni = (
            ROOT / "android/app/src/main/cpp/kartpad_runtime_settings_jni.cpp"
        ).read_text(encoding="utf-8")
        self.assertIn("AudioBackend::Instance().SetMuted(false);", android_jni)


if __name__ == "__main__":
    unittest.main()
