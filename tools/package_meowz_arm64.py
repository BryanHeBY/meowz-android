"""Package the verified output of MeowZ's build-android-ffi.sh arm64-v8a for local use.

The upstream release packager needs four ABIs. This single-ABI source bundle uses
its ELF and version checks, and reads the headers and notices from the same
commit as the library. It never changes the Android release pin.
"""

import argparse
import hashlib
import json
import re
import runpy
import subprocess
import sys
import tempfile
import tomllib
import zipfile
from pathlib import Path

from prepare_meowz_headers import ARM64_HEADERS

ABI_INFO = {"arm64-v8a": ("AArch64", "64"), "x86_64": ("Advanced Micro Devices X86-64", "64")}


def package(source, commit, ndk, incoming, output, abi="arm64-v8a", source_pin=False):
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("Use the full MeowZ commit recorded at build time")

    if abi not in ABI_INFO:
        raise ValueError("Unsupported hosted Core ABI")
    library_path = f"jniLibs/{abi}/libmeowz_ffi.so"
    def read(path):
        return subprocess.check_output(["git", "-C", source, "show", f"{commit}:{path}"])

    version = tomllib.loads(read("Cargo.toml").decode())["workspace"]["package"]["version"]
    ffi = "crates/meowz-ffi"
    native = f"{ffi}/native/zerotier"
    zt = re.search(rb"^set\(zt_commit ([0-9a-f]{40})\)$", read(f"{native}/CMakeLists.txt"), re.M)
    if not zt:
        raise ValueError("Missing ZeroTier source revision")
    payload = (incoming / library_path).read_bytes()
    readelf = ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output) as directory:
        work = Path(directory)
        # Both upstream checks must see exactly the bytes passed to the ZIP writer.
        library = work / "libmeowz_ffi.so"
        library.write_bytes(payload)
        verify = work / "verify-android-ffi.py"
        verify.write_bytes(read("scripts/release/verify-android-ffi.py"))
        subprocess.run([sys.executable, verify, readelf, library, *ABI_INFO[abi]], check=True)
        packager = work / "package-android-ffi.py"
        packager.write_bytes(read("scripts/release/package-android-ffi.py"))
        stamp = f"meowz v{version}+{commit[:7]}\0".encode()
        runpy.run_path(str(packager))["verify_library"](library, abi, payload, stamp)

        manifest = {
            "kernel_version": version,
            "kernel_commit": commit,
            "zerotier_source": f"https://github.com/zerotier/ZeroTierOne/tree/{zt[1].decode()}",
            "variant": "full",
            "minimum_android_api": 24,
            "abis": [abi],
            "features": ["zerotier", "scoped-dns-ffi"],
            "libraries": {abi: hashlib.sha256(payload).hexdigest()},
        }
        archive_name = abi if source_pin else "arm64"
        archive = work / f"meowz-android-ffi-v{version}+{commit[:7]}-full-{archive_name}.zip"
        with zipfile.ZipFile(archive, "w") as bundle:
            def add(path, data):
                entry = zipfile.ZipInfo(path)  # Fixed timestamp for identical inputs.
                entry.external_attr = (0o100755 if path == library_path else 0o100644) << 16
                bundle.writestr(entry, data, compress_type=zipfile.ZIP_DEFLATED)

            add(library_path, payload)
            for name in ARM64_HEADERS:
                add("include/" + name, read(f"{ffi}/include/{name}"))
            add("licenses/MeowZ.txt", read("LICENSE"))
            add("licenses/Android-adapter.txt", read(f"{ffi}/LICENSE.android"))
            for name in ("LICENSE-MPL.txt", "LICENSE.http-client.txt", "LICENSE.prometheus.txt"):
                add("licenses/" + name, read(f"{native}/{name}"))
            add("manifest.json", json.dumps(manifest, indent=2) + "\n")
        digest = hashlib.sha256(archive.read_bytes()).hexdigest()
        target = archive.replace(output / archive.name)
        print(target, file=sys.stderr)
        print(f"releaseTag=v{version}\nkernelCommit={commit}\narchiveSha256={digest}")
        if source_pin:
            print(f"abi={abi}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--meowz", type=Path, required=True, help="Trusted upstream MeowZ checkout")
    parser.add_argument("--commit", required=True)
    parser.add_argument("--ndk", type=Path, required=True)
    parser.add_argument("--abi", choices=ABI_INFO, default="arm64-v8a")
    parser.add_argument("--source-pin", action="store_true", help="Emit explicit ABI for source-built CI pin")
    parser.add_argument("incoming", type=Path, help="Output directory of build-android-ffi.sh")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    package(args.meowz, args.commit, args.ndk, args.incoming, args.output, args.abi, args.source_pin)
