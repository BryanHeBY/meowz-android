#!/usr/bin/env python3
"""Prepare the exact pinned MeowZ FFI headers for host-only Rust validation."""

import argparse
import hashlib
import re
import subprocess
import tempfile
import zipfile
from pathlib import Path

PIN = Path(__file__).resolve().parents[1] / "gradle/meowz-android-bundle.properties"
ARM64_PIN = PIN.with_name("meowz-android-arm64-preview.properties")
HEADERS = ("meowz_ffi.h", "meowz_zerotier.h")
ARM64_HEADERS = (*HEADERS, "meowz_scoped_dns_ffi.h")
RELEASE_ROOT = "https://github.com/BryanHeBY/MeowZ/releases/download"


def read_pin(path, *, arm64_preview=False):
    pin = {}
    for line in path.read_text(encoding="ascii").splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        key, sep, value = line.partition("=")
        if not sep or key in pin:
            raise ValueError("Invalid MeowZ Android bundle pin")
        pin[key] = value
    expected_keys = {"releaseTag", "archiveSha256"}
    if arm64_preview:
        expected_keys.add("kernelCommit")
    if (
        set(pin) != expected_keys
        or (arm64_preview and not re.fullmatch(r"[0-9a-f]{40}", pin["kernelCommit"]))
        or not re.fullmatch(r"v\d+\.\d+\.\d+(?:-[A-Za-z0-9.-]+)?", pin["releaseTag"])
        or not re.fullmatch(r"[0-9a-f]{64}", pin["archiveSha256"])
    ):
        raise ValueError("Invalid MeowZ Android bundle pin")
    return pin["releaseTag"], pin["archiveSha256"]


def verify_and_extract(archive, expected, output, *, arm64_preview=False):
    with archive.open("rb") as fp:
        actual = hashlib.file_digest(fp, "sha256").hexdigest()
        if actual != expected:
            raise ValueError(f"{archive.name} failed SHA-256 verification ({actual})")
        with zipfile.ZipFile(fp) as package:
            headers = {}
            for name in (ARM64_HEADERS if arm64_preview else HEADERS):
                path = f"include/{name}"
                candidates = [e for e in package.infolist() if e.filename == path]
                if len(candidates) != 1:
                    raise ValueError(f"{archive.name} must contain exactly one {path}")
                entry = candidates[0]
                if not 0 < entry.file_size <= 1024 * 1024:
                    raise ValueError(f"Invalid size for {path}")
                headers[name] = package.read(entry)
    # Validate all headers before creating any output. Never extract arbitrary ZIP paths.
    include = output / "include"
    include.mkdir(parents=True, exist_ok=True)
    for name, content in headers.items():
        (include / name).write_bytes(content)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--archive", type=Path, help="Use a local copy of the pinned ZIP")
    parser.add_argument("--arm64-preview", action="store_true", help="Use the local ARM64 development pin")
    args = parser.parse_args()
    if args.arm64_preview:
        if args.archive is None:
            parser.error("--arm64-preview requires --archive")
        _, expected = read_pin(ARM64_PIN, arm64_preview=True)
        verify_and_extract(args.archive, expected, args.output, arm64_preview=True)
        return
    tag, expected = read_pin(PIN)
    if args.archive is not None:
        verify_and_extract(args.archive, expected, args.output)
        return
    asset = f"meowz-android-ffi-{tag}-full.zip"
    with tempfile.TemporaryDirectory() as work:
        archive = Path(work) / asset
        subprocess.run(
            ["curl", "--fail", "--silent", "--show-error", "--location",
             "--proto", "=https", "--connect-timeout", "15", "--max-time", "120",
             "--output", str(archive), f"{RELEASE_ROOT}/{tag}/{asset}"],
            check=True,
        )
        verify_and_extract(archive, expected, args.output)


if __name__ == "__main__":
    main()
