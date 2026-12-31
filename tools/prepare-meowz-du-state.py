#!/usr/bin/env python3
"""Stage persistent MeowZ data from an offline, quiescent backup for DU.

This host-only tool never installs, stops a daemon, or touches an Android
device directly. Retain the original snapshot for rollback.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import tempfile

PERSISTENT = ("config", "profiles", "home", "state")
LEDGERS = {"owned_network.json", "lan-ingress-v1.json"}
DU_STATE = "/data/local/droidunit/state/meowz-managed"

def require(condition, message):
    if not condition:
        raise ValueError(message)

def safe_entry(path, directory=False):
    st = path.lstat()
    require(st.st_uid == os.getuid() and not st.st_mode & 0o022,
            f"untrusted owner or writable mode: {path}")
    require(stat.S_ISDIR(st.st_mode) if directory else
            stat.S_ISREG(st.st_mode) and st.st_nlink == 1,
            f"unexpected object: {path}")
    return st

def hash_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()

def inventory(source):
    files = {}
    directories = []
    safe_entry(source, True)
    for name in PERSISTENT:
        root = source / name
        if not root.exists() and not root.is_symlink():
            continue
        safe_entry(root, True)
        for base, dirs, names in os.walk(root, followlinks=False):
            base = Path(base)
            directories.append(base.relative_to(source))
            for item in dirs:
                safe_entry(base / item, True)
            for item in names:
                path = base / item
                st = safe_entry(path)
                rel = path.relative_to(source)
                if rel.parts[0] == "state":
                    require(item not in LEDGERS and not
                            (item.startswith("tproxy-") and item.endswith(".journal")),
                            f"network ownership cleanup required before snapshot: {rel}")
                files[rel] = (st.st_size, hash_file(path))
    return sorted(directories), files

def prepare(source, dest):
    source, dest = source.absolute(), dest.absolute()
    require(source.resolve(strict=True) == source, "source is not canonical")
    require(dest.parent.resolve(strict=True) == dest.parent, "destination parent is not canonical")
    require(not dest.exists() and not dest.is_symlink(),
            "destination already exists")
    require(source != dest and source not in dest.parents,
            "destination cannot be inside source")
    # Snapshot only: a daemon.lock is deliberately not copied. The operator
    # must take the backup after exclusive old-daemon shutdown and cleanup.
    dirs, files = inventory(source)
    require(Path("config/daemon.toml") in files, "missing legacy daemon config")
    temporary = Path(tempfile.mkdtemp(prefix=".meowz-state-", dir=dest.parent))
    try:
        for directory in dirs:
            (temporary / directory).mkdir(mode=0o700, parents=True, exist_ok=True)
        for rel, (length, expected) in sorted(files.items()):
            with (source / rel).open("rb") as inp, (temporary / rel).open("xb") as out:
                shutil.copyfileobj(inp, out)
            (temporary / rel).chmod(0o600)
            require((temporary / rel).stat().st_size == length and
                    hash_file(temporary / rel) == expected, f"copy mismatch: {rel}")
        require(inventory(source) == (dirs, files), "source snapshot changed during copy")
        require(not dest.exists() and not dest.is_symlink(), "destination appeared during copy")
        temporary.rename(dest)
    finally:
        if temporary.exists():
            shutil.rmtree(temporary)
    return {"target": DU_STATE, "files": len(files),
            "bytes": sum(size for size, _ in files.values()),
            "inventory": {rel.as_posix(): {"bytes": size, "sha256": digest}
                          for rel, (size, digest) in sorted(files.items())},
            "source_retained": True}

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline-snapshot", required=True, type=Path)
    parser.add_argument("--staging-output", required=True, type=Path)
    args = parser.parse_args()
    print(json.dumps(prepare(args.offline_snapshot, args.staging_output), indent=2))

if __name__ == "__main__":
    main()
