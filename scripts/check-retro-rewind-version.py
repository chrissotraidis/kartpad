#!/usr/bin/env python3
"""Fail when the official Retro Rewind feed or RWFC payload drifts from KartPad's pin."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import urllib.parse
import urllib.request
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
PROFILE = ROOT / "builder/profiles/mkwii-rmcp01-rev0.json"
ALLOWED_PAYLOAD_HOSTS = {"nas.play.rwfc.net", "rwfc.net"}


def version_key(version: str) -> tuple[int, ...]:
    parts = version.split(".")
    if not 2 <= len(parts) <= 4 or any(not part.isdigit() for part in parts):
        raise ValueError(f"invalid Retro Rewind version: {version!r}")
    return tuple(int(part) for part in parts)


def latest_release(text: str) -> tuple[str, str]:
    releases: list[tuple[str, str]] = []
    for line in text.splitlines():
        fields = line.split()
        if not fields:
            continue
        version_key(fields[0])
        if len(fields) < 2 or not fields[1].startswith(
            "https://cdn.update.rwfc.net/RetroRewind/zip/"
        ):
            raise ValueError("official Retro Rewind feed contains an invalid archive URL")
        releases.append((fields[0], fields[1]))
    if not releases:
        raise ValueError("official Retro Rewind feed is empty")
    return max(releases, key=lambda release: version_key(release[0]))


def verify_payload_bytes(image: bytes) -> bool:
    builder_root = str(ROOT / "builder")
    if builder_root not in sys.path:
        sys.path.insert(0, builder_root)
    import hmac
    from kartpad_builder import retro_rewind as rr

    if len(image) < 0x130 or len(image) > rr.RWFC_MAX_BYTES:
        return False
    if image[:12] != b"WWFC/Payload":
        return False
    if int.from_bytes(image[0x0C:0x10], "big") != len(image):
        return False
    signature = image[rr.RWFC_SIGNATURE_OFFSET:rr.RWFC_SIGNED_REGION_OFFSET]
    encoded = pow(int.from_bytes(signature, "big"), rr.RWFC_SIGNING_EXPONENT, rr.RWFC_SIGNING_MODULUS)
    encoded_message = encoded.to_bytes(len(signature), "big")
    digest_info = rr.SHA256_DIGEST_INFO_PREFIX + hashlib.sha256(
        image[rr.RWFC_SIGNED_REGION_OFFSET:]
    ).digest()
    padding_length = len(signature) - len(digest_info) - 3
    if padding_length < 8:
        return False
    expected_message = b"\x00\x01" + b"\xff" * padding_length + b"\x00" + digest_info
    return hmac.compare_digest(encoded_message, expected_message)


def fetch_payload(url: str) -> tuple[int, str, bool]:
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme not in ("http", "https") or parsed.netloc not in ALLOWED_PAYLOAD_HOSTS:
        raise ValueError(f"RWFC payload URL uses unexpected host: {url!r}")
    request = urllib.request.Request(
        url,
        headers={"User-Agent": "KartPad-Retro-Rewind-Version-Watch/1"},
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        data = response.read()
    return len(data), hashlib.sha256(data).hexdigest(), verify_payload_bytes(data)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--json", action="store_true", help="emit machine-readable status")
    parser.add_argument("--profile", type=Path, default=PROFILE, help="path to release profile")
    parser.add_argument(
        "--skip-payload",
        action="store_true",
        help="check only RetroRewindVersion.txt without fetching the live RWFC payload",
    )
    args = parser.parse_args()
    profile = json.loads(args.profile.read_text())
    config = profile["retroRewind"]
    request = urllib.request.Request(
        config["versionManifestUrl"],
        headers={"User-Agent": "KartPad-Retro-Rewind-Version-Watch/1"},
    )
    with urllib.request.urlopen(request, timeout=30) as response:
        current, update_url = latest_release(response.read().decode("utf-8"))
    pinned = config["version"]
    version_update_required = version_key(current) > version_key(pinned)

    payload_pin = config["payload"]
    payload_pinned_bytes = payload_pin["bytes"]
    payload_pinned_sha256 = payload_pin["sha256"]
    if args.skip_payload:
        payload_current_bytes = payload_pinned_bytes
        payload_current_sha256 = payload_pinned_sha256
        payload_signature_valid = True
        payload_update_required = False
    else:
        payload_current_bytes, payload_current_sha256, payload_signature_valid = fetch_payload(
            payload_pin["url"]
        )
        payload_update_required = (
            payload_current_bytes != payload_pinned_bytes
            or payload_current_sha256 != payload_pinned_sha256
        )

    update_required = version_update_required or payload_update_required
    if args.json:
        print(json.dumps({
            "pinned": pinned,
            "current": current,
            "updateUrl": update_url,
            "versionUpdateRequired": version_update_required,
            "payloadUrl": payload_pin["url"],
            "payloadPinnedBytes": payload_pinned_bytes,
            "payloadPinnedSha256": payload_pinned_sha256,
            "payloadCurrentBytes": payload_current_bytes,
            "payloadCurrentSha256": payload_current_sha256,
            "payloadSignatureValid": payload_signature_valid,
            "payloadUpdateRequired": payload_update_required,
            "updateRequired": update_required,
        }, separators=(",", ":")))
    else:
        print(f"KartPad pins Retro Rewind {pinned}; official feed reports {current}")
        if not args.skip_payload:
            sig_note = "valid RSA signature" if payload_signature_valid else "INVALID RSA signature"
            print(
                f"KartPad pins RWFC payload {payload_pinned_bytes} B ({payload_pinned_sha256[:12]}); "
                f"live endpoint reports {payload_current_bytes} B ({payload_current_sha256[:12]}, {sig_note})"
            )
    return 2 if update_required else 0


if __name__ == "__main__":
    raise SystemExit(main())
