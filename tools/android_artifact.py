"""Verify AGP's single output and issue or consume a variant-specific APK receipt."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
APP = "io.github.bryanheby.meowz"
ABI = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86": (1, 3), "x86_64": (2, 62)}
RT_LIBS = {"libRustTierOneJNI.so", "libmeowz_hosted_ordinary.so"}
CORE_LIBS = {"libmeowz_ffi.so", "libmeowz_android_ffi.so"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def properties(path):
    return dict(line.split("=", 1) for line in path.read_text().splitlines() if line and not line.startswith("#"))


def source_identity():
    def git(*args):
        return subprocess.check_output(["git", *args], cwd=ROOT)

    # A dirty checkout has no single Git tree. Include the bytes of added and
    # modified sources without printing paths, local build settings or secrets.
    commit = git("rev-parse", "HEAD").decode().strip()
    tree = git("rev-parse", "HEAD^{tree}").decode().strip()
    files = git("ls-files", "-z", "--cached", "--others", "--exclude-standard").split(b"\0")
    digest = hashlib.sha256()
    for name in sorted(set(files) - {b""}):
        path = ROOT / os.fsdecode(name)
        if path.is_file():
            digest.update(name + b"\0" + hashlib.sha256(path.read_bytes()).digest())
    return {"head": commit, "headTree": tree, "sourceSha256": digest.hexdigest()}


def select_apk(directory, variant, package):
    metadata = json.loads((directory / "output-metadata.json").read_text())
    require(metadata["artifactType"]["type"] == "APK" and metadata["variantName"] == variant,
            "Metadata does not describe the requested APK variant")
    require(metadata["applicationId"] == package, "Unexpected APK application ID")
    entries = metadata["elements"]
    require(len(entries) == 1, "Expected exactly one APK output")
    item = entries[0]
    require(item["type"] == "SINGLE" and item["filters"] == [], "Unexpected APK split")
    name = item["outputFile"]
    require(Path(name).name == name and name.endswith(".apk"), "Invalid APK filename")
    apk = directory / name
    require(apk.is_file() and not apk.is_symlink(), "Missing APK output or unexpected symbolic link")
    return apk, item


def native_libraries(apk, edition, abis, manifest, hosted, profile="release"):
    digests = {}
    for name in apk.namelist():
        if not name.startswith("lib/") or not name.endswith(".so"):
            continue
        _, abi, library = name.split("/")
        require("zerotier" not in library.lower() and not library.lower().startswith("libzt"),
                f"Legacy standalone native library: {name}")
        require(name not in digests and abi in ABI, f"Duplicate native entry or unknown ABI: {name}")
        binary = apk.read(name)
        require(len(binary) >= 20 and binary[:4] == b"\x7fELF" and binary[5] == 1 and
                (binary[4], int.from_bytes(binary[18:20], "little")) == ABI[abi], f"ELF ABI mismatch: {name}")
        digests[name] = sha(binary)
    actual = {name.split("/")[1] for name in digests}
    if edition != "ksu":
        require(actual == set(abis), f"Unexpected APK ABI set: {sorted(actual)}")
    for abi in actual:
        names = {name.split("/")[2] for name in digests if name.startswith(f"lib/{abi}/")}
        required = set() if edition == "ksu" else set(CORE_LIBS)
        if edition == "standard":
            required.add("libRustTierOneJNI.so")
            require(abi in ("arm64-v8a", "x86_64"),
                    "Full requires an admitted public RustTier SDK ABI")

        require(names & (RT_LIBS | CORE_LIBS) == required, f"Missing or unexpected VPN library for {abi}")
        if edition != "ksu":
            require(digests[f"lib/{abi}/libmeowz_ffi.so"] == manifest["libraries"][abi],
                    f"MeowZ library does not match the verified bundle for {abi}")
        if edition == "standard":
            for lib in required & RT_LIBS:
                require(digests[f"lib/{abi}/{lib}"] == hosted.get(f"{abi}.{lib}"),
                        f"Unapproved hosted binary: {abi}/{lib}")
    return digests


def hosted_bridge_identity(abi="arm64-v8a"):
    # Recheck the exact ZIP and Maven files that Gradle resolved. Reading a
    # checked-out Kotlin file would say nothing about the distributed AAR.
    from prepare_rusttier_sdk import BRIDGE, prepare
    reference = properties(ROOT / "gradle/android-upstreams.properties")
    sdk = properties(ROOT / "gradle/rusttier-sdk.properties")
    repo = prepare(abi)
    version = sdk["sdkVersion"]
    base = repo / "org/rusttier/rusttier-android-sdk" / version
    with ZipFile(base / f"rusttier-android-sdk-{version}-sources.jar") as archive:
        digest = sha(archive.read(BRIDGE))
    require(digest == reference["rusttierReferenceBridge"], "Unreviewed RustTier hosted session source")
    return {"comparisonCommit": reference["rusttierMain"],
            "comparisonSdkTree": reference["rusttierAndroidSdkTree"],
            "sdkZipSha256": sdk[f"{abi}.zipSha256"],
            "sdkReleaseTag": sdk["releaseTag"],
            "hostedSessionSha256": digest}


def hosted_identity(apk, pins):
    sdk = properties(ROOT / "gradle/rusttier-sdk.properties")
    require(all(pins[key] == sdk[key] for key in ("revision", "sdkVersion", "arm64-v8a.libRustTierOneJNI.so")),
            "Hosted runtime and Kotlin SDK pins differ")
    require(pins["revision"] == properties(ROOT / "gradle/android-upstreams.properties")["rusttierMain"],
            "The Kotlin SDK and Hosted JNI must come from the same revision")
    package = "io/github/bryanheby/meowz/android"
    owner = (ROOT / f"core/src/main/java/{package}/bg/HostedVpnOwner.kt").read_text()
    ui = (ROOT / f"mobile/src/standard/java/{package}/ui/nav/RustTierTrialUiReceipt.kt").read_text()
    for field, constant in (("revision", "PRODUCT_TREE"), ("sourceArchiveSha256", "RUSTTIER_ARCHIVE")):
        require(f'{constant} = "{pins[field]}"' in owner and f'{field} = "{pins[field]}"' in ui,
                f"Host and UI disagree with the admitted RustTier {field}")
    missing = {pins[key].encode() for key in ("sdkVersion", "revision", "sourceArchiveSha256")}
    for name in apk.namelist():
        if re.fullmatch(r"classes\d*\.dex", name):
            dex = apk.read(name)
            missing = {value for value in missing if value + b"\0" not in dex}
    require(not missing, "Final DEX does not contain the admitted SDK identity")


def inspect_package(apk, item, args):
    badging = subprocess.check_output([args.build_tools / "aapt", "dump", "badging", apk], text=True)
    require(f"package: name='{args.package}' versionCode='{args.version_code}' versionName='{args.version_name}'"
            in badging and item["versionCode"] == args.version_code and item["versionName"] == args.version_name,
            "Compiled package or version disagrees with the requested variant")
    signed = subprocess.run([args.build_tools / "apksigner", "verify", "--print-certs", apk],
                            capture_output=True, text=True)
    certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$", signed.stdout, re.M)
    if apk.name.endswith("-unsigned.apk"):
        require(args.profile != "debug" and signed.returncode != 0 and
                "Missing META-INF/MANIFEST.MF" in signed.stderr + signed.stdout,
                "Unexpected unsigned APK signature status")
        return []
    require(signed.returncode == 0 and certs, "APK signature verification failed")
    return certs


def variant_name(edition, profile):
    return ("ksu" if edition == "ksu" else "standard") + profile[0].upper() + profile[1:]


def write_json(path, data):
    path.parent.mkdir(exist_ok=True, parents=True)
    with tempfile.NamedTemporaryFile("w", dir=path.parent, delete=False) as tmp:
        json.dump(data, tmp, indent=2, sort_keys=True)
        tmp.write("\n")
    os.replace(tmp.name, path)


LEGACY_TYPES = (
    b"/ui/nav/ZeroTierDestination", b"/ui/screens/zerotier/",
    b"/core/ZeroTierNative", b"/repo/OverlaySettingsRepository",
    b"/repo/OverlayAppRepository", b"/bg/HostedOrdinaryLane",
)
HOSTED_TYPES = (b"Lorg/rusttier/", b"/ui/nav/RustTierUiDestination",
                b"/bg/HostedOrdinaryLane")
def verify_edition_dex(apk, edition):
    dexes = []
    for name in apk.namelist():
        if re.fullmatch(r"classes\d*\.dex", name):
            dex = apk.read(name)
            dexes.append(dex)
            require(not any(marker in dex for marker in LEGACY_TYPES),
                    f"Legacy ZeroTier class or reference in {edition} DEX: {name}")
            if edition != "standard":
                require(not any(marker in dex for marker in HOSTED_TYPES),
                        f"Hosted networking code or references in {edition} DEX: {name}")
    if edition == "standard":
        for marker in (b"Lorg/rusttier/android/RustTierHostedNative;", HOSTED_TYPES[1]):
            require(any(marker in dex for dex in dexes),
                    f"Missing hosted Full SDK/navigation type: {marker.decode()}")

def verify_lite_dex(apk):
    verify_edition_dex(apk, "lite")


def verify(args):
    variant = variant_name(args.edition, args.profile)
    apk, item = select_apk(args.directory, variant, args.package)
    digest = sha(apk.read_bytes())
    manifest, hosted = {}, {}
    receipt = {"variant": variant, "edition": args.edition, "package": args.package,
               "versionName": args.version_name, "versionCode": args.version_code, "outputFile": apk.name,
               "invocation": args.invocation, "sha256": digest,
               "certificatesSha256": inspect_package(apk, item, args),
               "source": source_identity(), "buildType": args.profile}
    if args.edition != "ksu":
        manifest = json.loads((ROOT / "core/build/meowz/android-bundle/manifest.json").read_text())
        pin = properties(ROOT / "gradle" / args.bundle_pin)
        require(pin["releaseTag"].removeprefix("v") == manifest["kernel_version"], "Kernel version mismatch")
        receipt.update(kernel=pin, kernelCommit=manifest["kernel_commit"], cargoProfile=args.cargo_profile,
                       targetAbis=args.abis, rusttierHosted=args.edition == "standard")
    with ZipFile(apk) as archive:
        verify_edition_dex(archive, args.edition)
        if args.edition == "lite":
            resources = subprocess.check_output([args.build_tools / "aapt", "dump", "--values", "resources", apk],
                                                text=True)
            require(not re.search(r"\(string\d+\)[^\n]*(?:RustTier|ZeroTier)", resources, re.I),
                    "Overlay wording in Lite resources")
        if args.edition == "standard":
            hosted = properties(ROOT / "gradle/rusttier-hosted.properties")
            sdk = properties(ROOT / "gradle/rusttier-sdk.properties")
            require(hosted["revision"] == sdk["revision"], "Hosted and SDK revision differ")
            hosted.update({k: v for k, v in sdk.items() if k.endswith(".libRustTierOneJNI.so")})
            hosted_identity(archive, hosted)
            receipt["rusttier"] = hosted
            receipt["rusttierKotlin"] = {abi: hosted_bridge_identity(abi) for abi in args.abis}
        receipt["nativeSha256"] = native_libraries(archive, args.edition, args.abis, manifest, hosted, args.profile)
    require(sha(apk.read_bytes()) == digest, "APK changed during verification")
    write_json(args.receipt, receipt)
    print(f"Verified {variant} {args.edition} {digest} -> {args.receipt}")


def stage(args):
    variant = variant_name(args.edition, args.profile)
    receipt = json.loads(args.receipt.read_text())
    package = APP + {"ksu": ".ksu", "lite": ".lite"}.get(args.edition, "")
    apk, item = select_apk(args.directory, variant, package)
    require(receipt["invocation"] == args.invocation and receipt["edition"] == args.edition and
            receipt["variant"] == variant and receipt["outputFile"] == apk.name and
            receipt["package"] == package and receipt["versionCode"] == item["versionCode"] and
            receipt["versionName"] == item["versionName"], "Stale or incorrect APK receipt")
    if args.edition != "ksu":
        require(receipt["targetAbis"] == ["arm64-v8a"] and receipt["cargoProfile"] == args.profile,
                "The requested arm64 Cargo build was not verified")
    require(sha(apk.read_bytes()) == receipt["sha256"], "APK changed after verification")
    brand = {"standard": "full-arm64-v8a", "lite": "lite-arm64-v8a",
             "ksu": "ksu"}[args.edition]
    suffix = "" if receipt["certificatesSha256"] else "-unsigned"
    args.output.mkdir(exist_ok=True, parents=True)
    target = args.output / f"meowz-android-{brand}-{args.profile}{suffix}.apk"
    with tempfile.TemporaryDirectory(dir=args.output) as directory:
        tmp = Path(directory) / target.name
        shutil.copyfile(apk, tmp)
        require(sha(tmp.read_bytes()) == receipt["sha256"], "APK changed during staging")
        os.replace(tmp, target)
    write_json(target.with_suffix(".json"), receipt)
    print(f"{receipt['sha256']}  {target}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("stage", "verify"))
    parser.add_argument("--edition", choices=("standard", "lite", "ksu"), required=True)
    parser.add_argument("--profile", choices=("debug", "release", "playRelease"), required=True)
    parser.add_argument("--receipt", type=Path, required=True)
    parser.add_argument("--directory", type=Path, required=True)
    parser.add_argument("--invocation", required=True)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--build-tools", type=Path)
    parser.add_argument("--package")
    parser.add_argument("--version-code", type=int)
    parser.add_argument("--version-name")
    parser.add_argument("--abis", nargs="+", default=[])
    parser.add_argument("--cargo-profile")
    parser.add_argument("--bundle-pin", default="meowz-android-bundle.properties")
    args = parser.parse_args()
    (verify if args.command == "verify" else stage)(args)


if __name__ == "__main__":
    main()
