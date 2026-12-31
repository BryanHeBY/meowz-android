import importlib.util
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location(
    "migration", Path(__file__).with_name("prepare-meowz-du-state.py"))
migration = importlib.util.module_from_spec(spec)
spec.loader.exec_module(migration)


class MigrationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source = self.root / "legacy"
        self.dest = self.root / "staged"
        self.source.mkdir(mode=0o700)
        for path, content in {
            "config/daemon.toml": b"socket_path = '/dev/meowz/meowz.sock'\n",
            "profiles/1.yaml": b"mode: rule\n",
            "profiles/1.backup.yaml": b"old",
            "state/settings.json": b'{"start_on_boot":true}',
            "state/overrides/global.json": b"{}",
            "home/geosite.dat": b"dataset",
            "logs/daemon.pid": b"7",
            "daemon.lock": b"",
        }.items():
            child = self.source / path
            child.parent.mkdir(parents=True, exist_ok=True)
            child.write_bytes(content)
            child.chmod(0o600)

    def test_copy_persistent_only_and_preserve_source(self):
        result = migration.prepare(self.source, self.dest)
        self.assertEqual(result["files"], 6)
        self.assertEqual(result["target"], "/data/local/droidunit/state/meowz-managed")
        for name in result["inventory"]:
            self.assertEqual((self.dest / name).read_bytes(),
                             (self.source / name).read_bytes())
        self.assertFalse((self.dest / "logs").exists())
        self.assertFalse((self.dest / "daemon.lock").exists())
        self.assertTrue((self.source / "logs/daemon.pid").exists())
        with self.assertRaisesRegex(ValueError, "already exists"):
            migration.prepare(self.source, self.dest)

    def test_pending_network_lease_blocks(self):
        for name in ("owned_network.json", "lan-ingress-v1.json", "tproxy-a.journal"):
            with self.subTest(name=name):
                lease = self.source / "state" / name
                lease.write_text("{}")
                with self.assertRaisesRegex(ValueError, "network ownership"):
                    migration.prepare(self.source, self.dest)
                self.assertFalse(self.dest.exists())
                self.assertTrue(lease.exists())
                lease.unlink()

    def test_symlink_and_hardlink_rejected(self):
        target = self.source / "home/geosite.dat"
        link = self.source / "home/linked"
        link.symlink_to(target)
        with self.assertRaisesRegex(ValueError, "unexpected object|untrusted owner or writable mode"):
            migration.prepare(self.source, self.dest)
        link.unlink()
        link.hardlink_to(target)
        with self.assertRaisesRegex(ValueError, "unexpected object|untrusted owner or writable mode"):
            migration.prepare(self.source, self.dest)
        self.assertFalse(self.dest.exists())

    def test_existing_empty_dest_untouched(self):
        self.dest.mkdir()
        with self.assertRaisesRegex(ValueError, "already exists"):
            migration.prepare(self.source, self.dest)
        self.assertEqual(list(self.dest.iterdir()), [])

if __name__ == "__main__":
    unittest.main()
