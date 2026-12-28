"""Tests for Retro Rewind version + RWFC payload drift watching and profile refresh."""

from __future__ import annotations

import importlib.util
import io
import json
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch


REPO = Path(__file__).resolve().parents[1]


def _load_script(name: str):
    path = REPO / "scripts" / name
    spec = importlib.util.spec_from_file_location(name.replace("-", "_").removesuffix(".py"), path)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class _FakeResponse:
    def __init__(self, payload: bytes) -> None:
        self._payload = payload

    def read(self) -> bytes:
        return self._payload

    def __enter__(self) -> "_FakeResponse":
        return self

    def __exit__(self, *_exc) -> None:
        return None


class RetroRewindWatchTests(unittest.TestCase):
    def setUp(self) -> None:
        self.checker = _load_script("check-retro-rewind-version.py")
        self.updater = _load_script("update-retro-rewind-profile.py")

    def _write_profile(self, directory: Path, version: str = "6.14.3", payload_bytes: int = 30720, payload_sha: str = "a" * 64) -> Path:
        profile_path = directory / "profile.json"
        profile_path.write_text(json.dumps({
            "retroRewind": {
                "version": version,
                "versionManifestUrl": "https://update.rwfc.net/RetroRewind/RetroRewindVersion.txt",
                "payload": {
                    "url": "http://nas.play.rwfc.net/payload?g=RMCPD00",
                    "bytes": payload_bytes,
                    "sha256": payload_sha,
                },
            }
        }))
        return profile_path

    def test_payload_drift_alone_sets_exit_code_2_and_json_flags(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            profile = self._write_profile(Path(tmp), payload_bytes=28992, payload_sha="0" * 64)
            feed = b"6.14.3 https://cdn.update.rwfc.net/RetroRewind/zip/6.14.3.zip /6.14.3.zip Assets\n"
            out = io.StringIO()
            with patch.object(self.checker.urllib.request, "urlopen", return_value=_FakeResponse(feed)), \
                 patch.object(self.checker, "fetch_payload", return_value=(30720, "b" * 64, True)), \
                 patch.object(sys, "argv", ["check-retro-rewind-version.py", "--json", "--profile", str(profile)]), \
                 redirect_stdout(out):
                rc = self.checker.main()
            self.assertEqual(rc, 2)
            report = json.loads(out.getvalue())
            self.assertFalse(report["versionUpdateRequired"])
            self.assertTrue(report["payloadUpdateRequired"])
            self.assertTrue(report["updateRequired"])
            self.assertTrue(report["payloadSignatureValid"])
            self.assertEqual(report["payloadCurrentBytes"], 30720)
            self.assertEqual(report["payloadCurrentSha256"], "b" * 64)

    def test_matching_version_and_payload_returns_zero(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            profile = self._write_profile(Path(tmp), payload_bytes=30720, payload_sha="c" * 64)
            feed = b"6.14.3 https://cdn.update.rwfc.net/RetroRewind/zip/6.14.3.zip /6.14.3.zip Assets\n"
            out = io.StringIO()
            with patch.object(self.checker.urllib.request, "urlopen", return_value=_FakeResponse(feed)), \
                 patch.object(self.checker, "fetch_payload", return_value=(30720, "c" * 64, True)), \
                 patch.object(sys, "argv", ["check-retro-rewind-version.py", "--json", "--profile", str(profile)]), \
                 redirect_stdout(out):
                rc = self.checker.main()
            self.assertEqual(rc, 0)
            report = json.loads(out.getvalue())
            self.assertFalse(report["updateRequired"])
            self.assertFalse(report["payloadUpdateRequired"])

    def test_fetch_payload_rejects_unexpected_host(self) -> None:
        with self.assertRaisesRegex(ValueError, "unexpected host"):
            self.checker.fetch_payload("https://evil.example/payload?g=RMCPD00")

    def test_refresh_payload_rejects_unsigned_payload(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            profile = self._write_profile(root)
            bad_payload = root / "bad.bin"
            bad_payload.write_bytes(b"WWFC/Payload" + (400).to_bytes(4, "big") + b"\x00" * (400 - 16))
            with self.assertRaises(Exception):
                self.updater.refresh_payload_pin(profile, bad_payload)

    def test_workflow_tracks_payload_update_separately(self) -> None:
        workflow = (REPO / ".github/workflows/retro-rewind-version-watch.yml").read_text()
        self.assertIn("payload_update_required", workflow)
        self.assertIn("Retro-WFC payload update", workflow)
        self.assertIn("--refresh-payload", workflow)


if __name__ == "__main__":
    unittest.main()
