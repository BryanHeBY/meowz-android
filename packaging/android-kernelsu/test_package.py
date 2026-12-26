#!/usr/bin/env python3
"""Verify MeowZ KernelSU module ZIP layout, permissions, shell syntax, and ELF."""

import argparse
import hashlib
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile

PKG_DIR = Path(__file__).resolve().parent


def check_shell_syntax() -> None:
    for name in ("common.sh", "customize.sh", "service.sh", "action.sh", "uninstall.sh", "meowz-cli"):
        path = PKG_DIR / name
        subprocess.run(["sh", "-n", str(path)], check=True)
    subprocess.run(["bash", "-n", str(PKG_DIR / "build.sh")], check=True)


def check_zip(zip_path: Path, expected_apk: Path | None = None) -> None:
    assert zip_path.is_file(), f"missing ZIP: {zip_path}"
    required = {
        "skip_mount",
        "module.prop",
        "sepolicy.rule",
        "common.sh",
        "customize.sh",
        "service.sh",
        "action.sh",
        "uninstall.sh",
        "bin/meowz-daemon",
        "bin/meowz-cli",
        "META-INF/com/google/android/update-binary",
        "META-INF/com/google/android/updater-script",
    }
    exec_files = {
        "bin/meowz-daemon",
        "bin/meowz-cli",
        "common.sh",
        "customize.sh",
        "service.sh",
        "action.sh",
        "uninstall.sh",
        "META-INF/com/google/android/update-binary",
    }
    allowed_needed = {"libc.so", "libdl.so", "libm.so", "liblog.so", "libandroid.so", "libz.so"}

    with ZipFile(zip_path, "r") as zf:
        names = zf.namelist()
        assert names == sorted(names), "ZIP entries are not sorted deterministically"
        name_set = set(names)
        missing = required - name_set
        assert not missing, f"missing required entries: {sorted(missing)}"
        system_entries = [n for n in names if n.startswith("system/")]
        assert not system_entries, f"zero-mount module must not contain system/: {system_entries}"

        for name in exec_files:
            info = zf.getinfo(name)
            mode = (info.external_attr >> 16) & 0o777
            assert mode == 0o755, f"expected 0755 for {name}, got {oct(mode)}"

        prop = zf.read("module.prop").decode("utf-8")
        assert "id=meowz-ksu" in prop, f"bad module.prop: {prop}"
        assert "@VERSION" not in prop, "unexpanded template token in module.prop"
        assert "metamodule" not in prop.lower(), "zero-mount module must not reference metamodule"
        for sh_name in ("common.sh", "customize.sh", "service.sh", "action.sh", "uninstall.sh"):
            assert "metamodule" not in zf.read(sh_name).decode("utf-8").lower(), (
                f"{sh_name} must not depend on metamodule"
            )

        sepolicy = zf.read("sepolicy.rule").decode("utf-8")
        assert "meowz_sock_file" in sepolicy
        assert "netlink_tcpdiag_socket" in sepolicy

        with tempfile.TemporaryDirectory() as tmp:
            bin_path = Path(tmp) / "meowz-daemon"
            bin_path.write_bytes(zf.read("bin/meowz-daemon"))
            readelf = shutil.which("readelf")
            if readelf:
                hdr = subprocess.check_output([readelf, "-h", str(bin_path)], text=True)
                assert "ELF64" in hdr and "AArch64" in hdr, "binary is not ELF64 AArch64"
                # This checks the packaged ABI only. The Android guest separately
                # exercises the production lease, since other users of flock
                # (e.g. traffic history) can keep the same import live.
                symbols = subprocess.check_output(
                    [readelf, "--dyn-syms", "--wide", str(bin_path)], text=True
                )
                assert re.search(r"\bUND\s+flock(?:@LIBC)?(?:\s|$)", symbols), (
                    "Android daemon missing libc flock"
                )
                dyn = subprocess.check_output([readelf, "-d", str(bin_path)], text=True)
                needed = re.findall(r"\(NEEDED\).*?\[([^\]]+)\]", dyn)
                unexpected = [lib for lib in needed if lib not in allowed_needed]
                assert not unexpected, f"unexpected DT_NEEDED libs: {unexpected}"
                print(f"Verified ELF DT_NEEDED={needed}")

        has_apk = "apk/meowz-ksu.apk" in name_set
        if expected_apk is not None:
            assert expected_apk.is_file(), f"missing expected APK: {expected_apk}"
            assert has_apk, "ZIP is missing apk/meowz-ksu.apk"
            embedded_bytes = zf.read("apk/meowz-ksu.apk")
            expected_bytes = expected_apk.read_bytes()
            embedded_sha = hashlib.sha256(embedded_bytes).hexdigest()
            expected_sha = hashlib.sha256(expected_bytes).hexdigest()
            assert embedded_bytes == expected_bytes, (
                f"ZIP APK SHA-256 ({embedded_sha}) != standalone APK SHA-256 ({expected_sha})"
            )
            print(f"Verified byte-identical bundled APK SHA-256={embedded_sha}")
        print(f"Verified {zip_path} ({len(names)} entries, bundled_apk={has_apk})")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("zip_path", nargs="?", type=Path)
    parser.add_argument("--expected-apk", type=Path, default=None)
    args = parser.parse_args()
    check_shell_syntax()
    print("Verified shell syntax for all packaging scripts")
    if args.zip_path is not None:
        check_zip(args.zip_path, expected_apk=args.expected_apk)
    elif args.expected_apk is not None:
        parser.error("--expected-apk requires zip_path")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
