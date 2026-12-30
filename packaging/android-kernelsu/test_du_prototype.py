"""Host-only DU hybrid lifecycle fixtures; never run actual Android/KSU commands."""
import hashlib
import gzip
import json
import os
from pathlib import Path
import signal
import subprocess
import tarfile
import tempfile
import time
import unittest
from zipfile import ZipFile

MODULE = Path(__file__).resolve().parent


class DuPrototypeTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.data = self.root / "data"
        self.data.mkdir(mode=0o700)
        (self.data / "logs").mkdir(mode=0o700)
        (self.data / "home").mkdir(mode=0o700)
        self.mod = self.root / "module"
        self.mod.mkdir(mode=0o700)
        self.prop = self.mod / "module.prop"
        self.prop.write_text("id=meowz-ksu\nversion=v1.0.0\nversionCode=1000122\nduManaged=1\n")
        self.prop.chmod(0o600)
        self.du = self.root / "du"
        self.du.mkdir(mode=0o700)
        self.boot = self.root / "boot_id"
        self.boot.write_text("11111111-2222-3333-4444-555555555555\n")

    def readiness(self, method):
        return subprocess.run(
            ["sh", "-c", '. "$1"; "$2" "$3" "$4" "$5" "$6"', "fixture",
             MODULE / "du-readiness.sh", method, self.mod, self.du,
             self.boot, str(os.getuid())],
            capture_output=True, text=True, timeout=5)

    def test_attestation_matches_exact_native_metadata_and_boot(self):
        self.assertEqual(self.readiness("du_publish_readiness").returncode, 0)
        record = self.du / "ksu-readiness/meowz-ksu.json"
        value = json.loads(record.read_text())
        self.assertEqual(value, {
            "schema_version": 1, "id": "meowz-ksu", "version_code": 1000122,
            "module_prop_sha256": hashlib.sha256(self.prop.read_bytes()).hexdigest(),
            "boot_id": self.boot.read_text().strip(), "daemon_owner": "droidunit",
            "substrate_ready": True})
        self.assertEqual(record.stat().st_mode & 0o777, 0o600)
        self.assertEqual(self.readiness("du_verify_readiness").returncode, 0)
        self.boot.write_text("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\n")
        self.assertNotEqual(self.readiness("du_verify_readiness").returncode, 0)
        self.boot.write_text("11111111-2222-3333-4444-555555555555\n")
        self.prop.write_text(self.prop.read_text() + "duManaged=0\n")
        self.assertNotEqual(self.readiness("du_publish_readiness").returncode, 0)
        self.assertFalse(record.exists())  # invalidation before new claim

    def test_attestation_refuses_pending_and_symlink(self):
        (self.mod / "update").symlink_to("missing")
        self.assertNotEqual(self.readiness("du_publish_readiness").returncode, 0)
        (self.mod / "update").unlink()
        self.assertEqual(self.readiness("du_publish_readiness").returncode, 0)
        record = self.du / "ksu-readiness/meowz-ksu.json"
        record.unlink()
        sentinel = self.root / "private"
        sentinel.write_text("keep")
        record.symlink_to(sentinel)
        self.assertNotEqual(self.readiness("du_publish_readiness").returncode, 0)
        self.assertEqual(sentinel.read_text(), "keep")

    def test_invalid_du_mode_never_falls_through_to_native_supervisor(self):
        self.prop.write_text(self.prop.read_text() + "duManaged=0\n")
        for name in ("service.sh", "common.sh", "action.sh", "uninstall.sh"):
            (self.mod / name).write_bytes((MODULE / name).read_bytes())
        for name in ("service.sh", "action.sh", "uninstall.sh"):
            proc = subprocess.run(["sh", self.mod / name], capture_output=True, text=True,
                                  env=dict(os.environ, DATA_DIR=str(self.data)), timeout=3)
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("Invalid MeowZ duManaged marker", proc.stderr)
        self.assertFalse((self.data / "logs/supervisor.pid").exists())

    def test_thin_marker_missing_or_case_ambiguous_fails_closed(self):
        for name in ("service.sh", "common.sh", "action.sh", "uninstall.sh", "du-substrate.sh"):
            (self.mod / name).write_bytes((MODULE / name).read_bytes())
        for marker in ("", "duManaged =1\n", "duManaged=1\nDUMANAGED=0\n"):
            self.prop.write_text("id=meowz-ksu\nversion=v1.0.0\nversionCode=1000122\n" + marker)
            for name in ("service.sh", "action.sh", "uninstall.sh"):
                proc = subprocess.run(["sh", self.mod / name], capture_output=True, text=True,
                                      env=dict(os.environ, DATA_DIR=str(self.data)), timeout=3)
                self.assertNotEqual(proc.returncode, 0)
                self.assertIn("Invalid MeowZ duManaged marker", proc.stderr)
        self.assertFalse((self.data / "logs/supervisor.pid").exists())

    def runner(self, cleanup_fail=False, serve_fail=False):
        commands = self.root / "commands"
        commands.mkdir(exist_ok=True)
        daemon = commands / "daemon"
        daemon.write_text("""#!/usr/bin/env python3
import os, signal, socket, sys, time
from pathlib import Path
data=Path(os.environ["DATA_DIR"])
if sys.argv[1]=="cli":
    with (data/"history").open("a") as f: f.write("cleanup\\n")
    sys.exit(8 if os.environ.get("CLEANUP_FAIL") == "1" else 0)
with (data/"history").open("a") as f: f.write("serve\\n")
if os.environ.get("SERVE_FAIL") == "1": sys.exit(7)
sockdir=Path(os.environ["SOCK_DIR"]); sockdir.mkdir(exist_ok=True)
sock=sockdir/"meowz.sock"
s=socket.socket(socket.AF_UNIX)
ready=None
ready_path=data/"du-ready.sock"
def publish(*args):
    global ready
    if ready is None:
        ready=socket.socket(socket.AF_UNIX); ready.bind(str(ready_path)); ready.listen(1)
        os.chmod(ready_path,0o600)
def done(*args):
    s.close()
    if sock.exists(): sock.unlink()
    if ready is not None:
        ready.close(); ready_path.unlink()
    sys.exit(0)
signal.signal(signal.SIGUSR1,publish)
signal.signal(signal.SIGTERM,done); signal.signal(signal.SIGINT,done)
s.bind(str(sock)); s.listen(1)
while True: time.sleep(.05)
""")
        daemon.chmod(0o700)
        cli = commands / "cli"
        cli.write_text('#!/bin/sh\nread -r pid start < "$DATA_DIR/logs/daemon.pid" || exit 1\nprintf \'{"ok":true,"pid":%s}\\n\' "$pid"\n')
        cli.chmod(0o700)
        for name in ("chown", "chcon"):
            path = commands / name
            path.write_text("#!/bin/sh\nexit 0\n")
            path.chmod(0o700)
        (self.root / "packages.list").write_text("io.github.bryanheby.meowz.ksu 10123 fixture\n")
        env = dict(os.environ, PATH=f"{commands}:{os.environ['PATH']}", DATA_DIR=str(self.data),
                   SOCK_DIR=str(self.root / "sock"), DAEMON_BIN=str(daemon), CLI_BIN=str(cli),
                   PACKAGES_LIST=str(self.root / "packages.list"),
                   CLEANUP_FAIL=str(int(cleanup_fail)), SERVE_FAIL=str(int(serve_fail)))
        return subprocess.Popen(
            ["sh", "-c", 'umask 077; . "$1"; . "$2"; . "$3"; du_run_once "$4" ""',
             "fixture", MODULE / "common.sh", MODULE / "du-readiness.sh",
             MODULE / "du-runner.sh", str(os.getuid())],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True,
        )

    def wait_socket(self, proc):
        for _ in range(150):
            if (self.data / "du-ready.sock").exists():
                self.assertTrue((self.root / "sock/meowz.sock").exists())
                self.assertEqual((self.data / "du-ready.sock").stat().st_mode & 0o777, 0o600)
                return
            if proc.poll() is not None:
                break
            time.sleep(.05)
        self.fail(f"runner failed: {proc.communicate(timeout=2)}")

    def test_runner_single_owner_and_graceful_cleanup(self):
        first = self.runner()
        try:
            self.wait_socket(first)
            second = self.runner()
            second.communicate(timeout=5)
            self.assertNotEqual(second.returncode, 0)
            self.assertEqual((self.data / "history").read_text(), "serve\n")
            os.killpg(first.pid, signal.SIGTERM)
            _, err = first.communicate(timeout=10)
            self.assertEqual(first.returncode, 0, err)
            self.assertEqual((self.data / "history").read_text(), "serve\ncleanup\n")
            self.assertFalse((self.data / "logs/daemon.pid").exists())
            self.assertFalse((self.data / "du-ready.sock").exists())
            self.assertTrue((self.data / "home").is_dir())
        finally:
            if first.poll() is None:
                os.killpg(first.pid, signal.SIGKILL)
                first.wait()

    def test_runner_failure_preserves_records_never_restarts(self):
        sentinel = self.data / "owned-route-record"
        sentinel.write_text("keep")
        proc = self.runner(cleanup_fail=True)
        try:
            self.wait_socket(proc)
            os.killpg(proc.pid, signal.SIGTERM)
            _, err = proc.communicate(timeout=10)
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn(b"cleanup pending", err)
            self.assertEqual(sentinel.read_text(), "keep")
            self.assertEqual((self.data / "history").read_text(), "serve\ncleanup\n")
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait()
        proc = self.runner(serve_fail=True)
        proc.communicate(timeout=10)
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual((self.data / "history").read_text(), "serve\ncleanup\nserve\ncleanup\n")

    def test_packaging_uses_same_apk_and_daemon_and_operator_signature(self):
        source = self.root / "standalone.zip"
        fake_elf = b"\x7fELF\x02\x01" + b"\0" * 12 + b"\xb7\x00" + b"fixture"
        apk = b"fixture bytes"
        with ZipFile(source, "w") as z:
            for name, data in {
                "module.prop": b"id=meowz-ksu\nversion=v1.0.0\nversionCode=1000122\n",
                "skip_mount": b"", "sepolicy.rule": b"fixture", "apk/meowz-ksu.apk": apk,
                "bin/meowz-daemon": fake_elf, "bin/meowz-cli": b"fixture",
                "META-INF/com/google/android/update-binary": b"fixture",
                "META-INF/com/google/android/updater-script": b"fixture",
            }.items():
                z.writestr(name, data)
        prepared = self.root / "prepared"
        subprocess.run(["python3", MODULE / "build-du-bundle.py", "prepare",
                        "--source-zip", source, "--expected-sha256", hashlib.sha256(source.read_bytes()).hexdigest(),
                        "--key-id", "fixture", "--out", prepared], check=True, capture_output=True)
        with ZipFile(prepared / "meowz-ksu-du-substrate.zip") as z:
            self.assertEqual(z.read("apk/meowz-ksu.apk"), apk)
            self.assertNotIn("bin/meowz-daemon", z.namelist())
            self.assertIn(b"duManaged=1", z.read("module.prop"))
            self.assertIn(b"resolve-executable", z.read("bin/meowz-cli"))
        self.assertEqual((prepared / "payload/bin/meowz-daemon").read_bytes(), fake_elf)
        manifest = json.loads((prepared / "manifest.json").read_bytes())
        self.assertFalse(manifest["services"][0]["autostart"])
        self.assertTrue(manifest["services"][0]["inherit_android_runtime"])
        self.assertTrue(manifest["services"][0]["require_graceful_stop"])
        self.assertEqual(manifest["services"][0]["readiness"]["path"], "/data/local/meowz/du-ready.sock")
        self.assertEqual(manifest["requires_ksu"], [{"id":"meowz-ksu","min_version_code":1000122}])
        # Disposable fixture key only, never used on a device or enrolled.
        key, pub, sig = (self.root / name for name in ("fixture-key.pem", "fixture-pub.pem", "fixture.sig"))
        subprocess.run(["openssl", "genpkey", "-algorithm", "Ed25519", "-out", key], check=True, capture_output=True)
        subprocess.run(["openssl", "pkey", "-in", key, "-pubout", "-out", pub], check=True, capture_output=True)
        subprocess.run(["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", key, "-in",
                        prepared / "manifest.signing.bin", "-out", sig], check=True, capture_output=True)
        archive = self.root / "fixture.du.tar"
        subprocess.run(["python3", MODULE / "build-du-bundle.py", "finalize",
                        "--prepared", prepared, "--signature", sig, "--public-key", pub,
                        "--out", archive], check=True, capture_output=True)
        compressed = self.root / "fixture.du.tar.gz"
        repeated = self.root / "second.du.tar.gz"
        for output in (compressed, repeated):
            subprocess.run(["python3", MODULE / "build-du-bundle.py", "finalize",
                            "--prepared", prepared, "--signature", sig, "--public-key", pub,
                            "--out", output], check=True, capture_output=True)
        self.assertEqual(compressed.read_bytes(), repeated.read_bytes())
        self.assertEqual(gzip.decompress(compressed.read_bytes()), archive.read_bytes())
        with tarfile.open(archive) as tar:
            self.assertEqual(tar.extractfile("manifest.sig").read(), sig.read_bytes())
            self.assertEqual(tar.extractfile("payload/bin/meowz-daemon").read(), fake_elf)


if __name__ == "__main__":
    unittest.main()
