#!/usr/bin/env python3
"""Prepare a byte-preserving thin KSU ZIP and operator-signed DU package.

Inputs are an explicitly approved existing native bundle, never a live module
directory. No APK is re-signed; no signing secrets are read or created here.
"""
import argparse
from contextlib import ExitStack
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import stat
import subprocess
import tarfile
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

DOMAIN = b"DroidUnit package v1\0"
MODULE = Path(__file__).resolve().parent
MAX = 512 << 20
SCRIPTS = ("common.sh", "customize.sh", "service.sh", "action.sh",
           "uninstall.sh", "du-substrate.sh", "du-readiness.sh")
INSTALLER = ("META-INF/com/google/android/update-binary",
             "META-INF/com/google/android/updater-script")
NATIVE_KEEP = ("apk/meowz-ksu.apk", "sepolicy.rule", "skip_mount", *INSTALLER)
NATIVE_REQUIRED = set(NATIVE_KEEP) | {"module.prop", "bin/meowz-daemon", "bin/meowz-cli"}
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def write_zip(path, files):
    with ZipFile(path, "x") as out:
        for name, (data, mode) in sorted(files.items()):
            info = ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.external_attr = (stat.S_IFREG | mode) << 16
            out.writestr(info, data, compress_type=ZIP_DEFLATED)


def prepare(args):
    source = args.source_zip
    require(source.is_file() and not source.is_symlink() and source.stat().st_size <= MAX,
            "source ZIP must be a bounded regular file")
    source_bytes = source.read_bytes()
    require(digest(source_bytes) == args.expected_sha256,
            "source ZIP hash mismatch")
    require(NAME.fullmatch(args.key_id) and ".." not in args.key_id and not args.key_id.endswith("."),
            "invalid DU key id")
    with ZipFile(io.BytesIO(source_bytes)) as z:
        entries = z.infolist()
        require(0 < len(entries) <= 4096, "invalid source ZIP entry count")
        names = [entry.filename for entry in entries]
        require(len(names) == len(set(names)) and NATIVE_REQUIRED <= set(names),
                "source lacks required native files or has duplicate names")
        require(sum(e.file_size for e in entries) <= MAX, "expanded source ZIP too large")
        for e in entries:
            mode = e.external_attr >> 16
            require(not e.is_dir() and stat.S_IFMT(mode) in (0, stat.S_IFREG)
                    and not (mode & 0o7000), "unsafe source ZIP object")
            require(e.filename in NATIVE_REQUIRED or e.filename in SCRIPTS
                    or (e.filename.startswith("geox/") and NAME.fullmatch(e.filename[5:])),
                    "unsupported source ZIP path")
        module_prop = z.read("module.prop").decode("utf-8")
        props = {}
        for line in module_prop.splitlines():
            if not line.strip():
                continue
            key, sep, value = line.partition("=")
            require(sep and key not in props, "invalid native module.prop")
            props[key] = value
        require(props.get("id") == "meowz-ksu" and "duManaged" not in props,
                "expected standalone MeowZ KSU bundle")
        require(not any(k in props for k in ("oneshot", "metamodule")),
                "special native module unsupported")
        code = int(props["versionCode"])
        require(0 < code < 10**18 and str(code) == props["versionCode"],
                "invalid native versionCode")
        require(z.read("skip_mount") == b"", "native source must be zero-mount")
        daemon = z.read("bin/meowz-daemon")
        require(daemon[:4] == b"\x7fELF" and daemon[4] == 2 and daemon[5] == 1
                and int.from_bytes(daemon[18:20], "little") == 183,
                "expected ARM64 ELF daemon")
        apk = z.read("apk/meowz-ksu.apk")
        native = {name: (z.read(name), 0o755 if name.endswith("update-binary") else 0o644)
                  for name in NATIVE_KEEP}
        native["bin/meowz-cli"] = ((MODULE / "du-cli-shim.sh").read_bytes(), 0o755)
        thin_props = [
            "name=MeowZ KSU (DroidUnit substrate)" if line.startswith("name=")
            else "description=Thin MeowZ KSU substrate; daemon lifecycle is owned by DroidUnit." if line.startswith("description=")
            else line
            for line in module_prop.rstrip("\n").splitlines()
        ]
        native["module.prop"] = (("\n".join(thin_props) + "\nduManaged=1\n").encode(), 0o644)
        for script in SCRIPTS:
            native[script] = ((MODULE / script).read_bytes(), 0o755)
        payload = {"bin/meowz-daemon": (daemon, True),
                   "bin/meowz-cli": (z.read("bin/meowz-cli"), True)}
        for script in ("common.sh", "du-readiness.sh", "du-runner.sh", "run-du.sh"):
            payload["bin/" + script] = ((MODULE / script).read_bytes(), True)
        for name in names:
            if name.startswith("geox/"):
                payload[name] = (z.read(name), False)

    args.out.mkdir(mode=0o700)
    write_zip(args.out / "meowz-ksu-du-substrate.zip", native)
    files = []
    for name, (data, executable) in sorted(payload.items()):
        path = args.out / "payload" / name
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        path.write_bytes(data)
        path.chmod(0o500 if executable else 0o400)
        files.append({"path": "payload/" + name, "sha256": digest(data),
                      "size": len(data), "executable": executable})
    manifest = {
        "schema_version": 1, "id": "meowz-managed",
        "version": props["version"].lstrip("v") + "-du." + str(code),
        "key_id": args.key_id, "files": files,
        "services": [{"id": "meowz-daemon", "argv": ["bin/run-du.sh"],
                      # Boot the control daemon just as native KSU does. The
                      # daemon's existing persisted startOnBoot independently
                      # governs whether the proxy engine starts.
                      "autostart": True,
                      "inherit_android_runtime": True,
                      "readiness": {"kind": "unix_socket", "path": "/data/local/meowz/du-ready.sock", "timeout_ms": 120000},
                      "restart": "on_failure", "stop_grace_ms": 30000, "require_graceful_stop": True}],
        "requires_ksu": [{"id": "meowz-ksu", "min_version_code": code}],
    }
    encoded = (json.dumps(manifest, sort_keys=True, separators=(",", ":")) + "\n").encode()
    (args.out / "manifest.json").write_bytes(encoded)
    (args.out / "manifest.signing.bin").write_bytes(DOMAIN + encoded)
    receipt = {"sourceZipSha256": args.expected_sha256, "sourceVersionCode": code,
               "embeddedApkSha256": digest(apk), "payloadDaemonSha256": digest(daemon),
               "thinZipSha256": digest((args.out / "meowz-ksu-du-substrate.zip").read_bytes()),
               "manifestSha256": digest(encoded), "operatorSignatureRequired": True,
               "status": "temporary preparation; no device install or trust enrollment"}
    (args.out / "DU_PREPARE_RECEIPT.json").write_text(json.dumps(receipt, indent=2) + "\n")
    print(json.dumps(receipt, indent=2))


def finalize(args):
    root = args.prepared
    manifest_bytes = (root / "manifest.json").read_bytes()
    message = DOMAIN + manifest_bytes
    require((root / "manifest.signing.bin").read_bytes() == message, "signing input changed")
    signature = args.signature.read_bytes()
    require(len(signature) == 64, "DU signature must be raw Ed25519 64 bytes")
    # Verification consumes a public key only. The operator signs externally.
    subprocess.run(["openssl", "pkeyutl", "-verify", "-rawin", "-pubin",
                    "-inkey", str(args.public_key), "-sigfile", str(args.signature),
                    "-in", str(root / "manifest.signing.bin")], check=True)
    manifest = json.loads(manifest_bytes)
    require(manifest["id"] == "meowz-managed", "unexpected manifest identity")
    declared = set()
    contents = []
    for entry in manifest["files"]:
        name = entry["path"]
        parts = name.split("/")
        require(parts[0] == "payload" and len(parts) >= 3 and all(NAME.fullmatch(s) for s in parts),
                "unsafe signed file path")
        require(name not in declared, "duplicate signed file")
        declared.add(name)
        path = root / name
        require(path.is_file() and not path.is_symlink()
                and not any(parent.is_symlink() for parent in path.parents if parent != root),
                "unsafe prepared payload")
        data = path.read_bytes()
        require(len(data) == entry["size"] and digest(data) == entry["sha256"],
                "prepared payload changed")
        contents.append((name, data, 0o755 if entry["executable"] else 0o644))
    actual = {p.relative_to(root).as_posix() for p in (root / "payload").rglob("*")
              if not p.is_dir() or p.is_symlink()}
    require(actual == declared, "undeclared prepared payload objects")
    # Formal distribution is deterministic gzip; uncompressed TAR remains
    # available for internal fixtures and byte-for-byte archive comparison.
    require(args.out.name.endswith((".du.tar", ".du.tar.gz")), "expected .du.tar or .du.tar.gz")
    with ExitStack() as stack:
        output = stack.enter_context(args.out.open("xb"))
        if args.out.name.endswith(".du.tar.gz"):
            output = stack.enter_context(gzip.GzipFile(filename="", fileobj=output, mode="wb", mtime=0))
        tar = stack.enter_context(tarfile.open(fileobj=output, mode="w", format=tarfile.USTAR_FORMAT))
        for name, data, mode in [("manifest.json", manifest_bytes, 0o644),
                                 ("manifest.sig", signature, 0o644), *contents]:
            info = tarfile.TarInfo(name)
            info.size, info.mode, info.mtime = len(data), mode, 0
            tar.addfile(info, io.BytesIO(data))
    print("DU archive SHA256", digest(args.out.read_bytes()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prep = commands.add_parser("prepare")
    prep.add_argument("--source-zip", type=Path, required=True)
    prep.add_argument("--expected-sha256", required=True)
    prep.add_argument("--key-id", required=True)
    prep.add_argument("--out", type=Path, required=True)
    fin = commands.add_parser("finalize")
    fin.add_argument("--prepared", type=Path, required=True)
    fin.add_argument("--signature", type=Path, required=True)
    fin.add_argument("--public-key", type=Path, required=True)
    fin.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    (prepare if args.command == "prepare" else finalize)(args)


if __name__ == "__main__":
    main()
