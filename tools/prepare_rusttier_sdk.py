"""Stage a verified, single-ABI RustTier Kotlin SDK as a local Maven repository."""
import argparse
import json
import re
import subprocess
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from android_artifact import ABI, ROOT, properties, require, sha


ABIS = ("arm64-v8a", "x86_64")
JNI = "libRustTierOneJNI.so"
BRIDGE = "org/rusttier/android/RustTierHostedSession.kt"
RELEASE_ROOT = "https://github.com/BryanHeBY/RustTierOne/releases/download"


def verify_sdk(data, abi, pins, upstream):
    """Authenticate the bytes before reading the distribution's own metadata."""
    version = pins["sdkVersion"]
    require(sha(data) == pins[f"{abi}.zipSha256"], "Wrong RustTier SDK ZIP digest or ABI")
    with ZipFile(BytesIO(data)) as sdk:
        names = sdk.namelist()
        require(len(names) == len(set(names)), "Duplicate SDK archive member")
        contents = {name: sdk.read(name) for name in names}
    sums = contents.pop("SHA256SUMS").decode().splitlines()
    digests = {name: sha(blob) for name, blob in contents.items()}
    require(sorted(sums) == sorted(f"{digest}  {name}" for name, digest in digests.items()),
            "RustTier SDK checksums do not cover the exact archive")
    manifest = json.loads(contents["manifest.json"])
    del digests["manifest.json"]
    require(manifest["sha256"] == digests, "RustTier SDK manifest file hashes differ")
    require(manifest["target"] == "android-kotlin" and manifest["source_state"] == "clean" and
            manifest["source_commit"] == pins["revision"] == upstream["rusttierMain"] and
            manifest["version"] == version and manifest["abi"] == abi,
            "Unexpected RustTier SDK source, version or ABI")

    # Only materialize the expected Maven paths. In particular, never combine a
    # cached 0.1.0 UI from another commit with the current revision's JNI.
    output = {"sdk.zip": data, "manifest.json": contents["manifest.json"]}
    jni_module = f"jni-{abi}"
    for module in ("perapp", "sdk", "ui", "sdk-ui", jni_module):
        artifact = f"rusttier-android-{module}"
        base = f"maven/org/rusttier/{artifact}/{version}/{artifact}-{version}"
        for ext in (".aar", ".module", ".pom"):
            output[base + ext] = contents[base + ext]
        coordinate = json.loads(contents[base + ".module"])["component"]
        require((coordinate["group"], coordinate["module"], coordinate["version"]) ==
                ("org.rusttier", artifact, version), f"Unexpected Maven coordinates for {artifact}")
        if module != jni_module:
            output[base + "-sources.jar"] = contents[base + "-sources.jar"]
        if module == "sdk":
            with ZipFile(BytesIO(contents[base + "-sources.jar"])) as sources:
                require(sha(sources.read(BRIDGE)) == upstream["rusttierReferenceBridge"],
                        "Unexpected RustTier Kotlin bridge")
        with ZipFile(BytesIO(contents[base + ".aar"])) as aar:
            libs = [name for name in aar.namelist() if name.endswith(".so")]
            require(libs == ([f"jni/{abi}/{JNI}"] if module == jni_module else []),
                    f"Unexpected native library set in {artifact}")
            if libs:
                binary = aar.read(libs[0])
                require(sha(binary) == manifest["jni_sha256"] == pins[f"{abi}.{JNI}"],
                        "Unexpected RustTier Hosted JNI digest")
                require(len(binary) >= 20 and binary[:4] == b"\x7fELF" and binary[5] == 1 and
                        (binary[4], int.from_bytes(binary[18:20], "little")) == ABI[abi],
                        "Unexpected RustTier Hosted JNI ELF ABI")
    require({k for k in contents if k.startswith("maven/")} == {k for k in output if k.startswith("maven/")},
            "Unexpected RustTier Maven files")
    return output


def prepare(abi, archive=None, download=False):
    pins = properties(ROOT / "gradle/rusttier-sdk.properties")
    upstream = properties(ROOT / "gradle/android-upstreams.properties")
    revision = pins["revision"]
    version = pins["sdkVersion"]
    tag = pins["releaseTag"]
    require(abi in ABIS and re.fullmatch(r"[0-9a-f]{40}", revision)
            and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version)
            and tag == f"v{version}", "Invalid SDK release pin")
    directory = ROOT / "build/rusttier-sdk" / abi / revision
    require(directory.resolve() == directory, "Unexpected SDK path symlink")
    if archive is not None:
        data = archive.read_bytes()
    elif directory.exists():
        cached = directory / "sdk.zip"
        require(cached.is_file() and not cached.is_symlink(), "Missing SDK cache archive")
        data = cached.read_bytes()
    else:
        require(download, "Missing RustTier SDK. Pass --zip FILE or --download.")
        asset = f"rusttier-one-android-sdk-{abi}-{tag}.zip"
        data = subprocess.check_output(["curl", "--fail", "--silent", "--show-error", "--location",
                                        "--proto", "=https", "--proto-redir", "=https",
                                        "--connect-timeout", "15", "--max-time", "120",
                                        f"{RELEASE_ROOT}/{tag}/{asset}"])
    files = verify_sdk(data, abi, pins, upstream)
    if not directory.exists():
        directory.parent.mkdir(parents=True, exist_ok=True)
        with TemporaryDirectory(dir=directory.parent) as tmp:
            staged = Path(tmp) / "sdk"
            for name, blob in files.items():
                dest = staged / name
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(blob)
            try:
                staged.rename(directory)
            except OSError:
                # Another Gradle invocation may have staged the same revision.
                if not directory.is_dir():
                    raise
    actual = {}
    for member in directory.rglob("*"):
        require(not member.is_symlink(), "Unexpected symlink in RustTier SDK cache")
        if not member.is_dir():
            require(member.is_file(), "Invalid RustTier cache entry")
            actual[member.relative_to(directory).as_posix()] = member.read_bytes()
    require(actual == files, f"RustTier SDK cache differs from verified ZIP: {directory}")
    return directory / "maven"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", required=True, choices=ABIS)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--zip", type=Path, help="Pinned Android Kotlin SDK release ZIP")
    source.add_argument("--download", action="store_true", help="Fetch the pinned release ZIP if not cached")
    args = parser.parse_args()
    print(prepare(args.abi, args.zip, args.download))
