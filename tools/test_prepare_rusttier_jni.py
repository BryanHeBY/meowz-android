import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import prepare_rusttier_jni as jni


class PrepareRustTierJniTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.companion = root / jni.ORDINARY
        self.output = root / "jni"
        self.companion.write_bytes(b"ordinary")
        self.pins = {
            "revision": "main-sha",
            "rusttierMain": "main-sha",
            "ordinaryInputSha256": jni.sha(b"ordinary"),
            f"{jni.ABI}.{jni.ORDINARY}": jni.sha(b"stripped"),
        }

    def prepare(self):
        with patch.object(jni, "properties", return_value=self.pins):
            jni.prepare(self.companion, self.output)

    def test_stages_exact_bytes_and_refuses_to_overwrite_changed_files(self):
        self.prepare()
        self.prepare()
        path = self.output / jni.ABI / jni.ORDINARY
        self.assertEqual(path.read_bytes(), b"ordinary")
        self.assertEqual((path.parent / jni.ORDINARY).read_bytes(), b"ordinary")
        path.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "differs"):
            self.prepare()
        self.assertEqual(path.read_bytes(), b"changed")

    def test_accepts_existing_apk_companion_and_rejects_extra_abi(self):
        self.companion.write_bytes(b"stripped")
        self.output.mkdir()
        self.prepare()
        (self.output / "x86_64").mkdir()
        with self.assertRaisesRegex(ValueError, "Unexpected ABI"):
            self.prepare()

    def test_rejects_mismatched_commit_or_hash_before_writing(self):
        for key in ("revision", "ordinaryInputSha256"):
            with self.subTest(key=key), patch.dict(self.pins, {key: "wrong"}):
                with self.assertRaises(ValueError):
                    self.prepare()
                self.assertFalse(self.output.exists())

    def test_rejects_a_second_copy_of_the_sdk_library(self):
        self.prepare()
        (self.output / jni.ABI / "libRustTierOneJNI.so").write_bytes(b"unexpected")
        with self.assertRaisesRegex(ValueError, "Unexpected files"):
            self.prepare()


if __name__ == "__main__":
    unittest.main()
