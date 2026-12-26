import hashlib
import tempfile
import unittest
import zipfile
from pathlib import Path

from prepare_meowz_headers import ARM64_HEADERS, HEADERS, read_pin, verify_and_extract


class PrepareMeowzHeadersTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.archive = self.root / "bundle.zip"
        self.output = self.root / "output"

    def package(self, names=HEADERS):
        with zipfile.ZipFile(self.archive, "w") as bundle:
            for name in names:
                bundle.writestr("include/" + name, name)
            bundle.writestr("../unrelated", "must not be extracted")
        return hashlib.sha256(self.archive.read_bytes()).hexdigest()

    def test_verified_bundle_extracts_only_the_two_headers(self):
        verify_and_extract(self.archive, self.package(), self.output)
        self.assertEqual(sorted(p.name for p in (self.output / "include").iterdir()), sorted(HEADERS))
        self.assertFalse((self.output / "unrelated").exists())
        self.assertFalse((self.root / "unrelated").exists())

    def test_bad_digest_fails_before_writing(self):
        self.package()
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            verify_and_extract(self.archive, "0" * 64, self.output)
        self.assertFalse(self.output.exists())

    def test_missing_header_fails_before_writing(self):
        actual = self.package(HEADERS[:1])
        with self.assertRaisesRegex(ValueError, "exactly one"):
            verify_and_extract(self.archive, actual, self.output)
        self.assertFalse(self.output.exists())

    def test_arm64_preview_requires_the_scoped_dns_header(self):
        with self.assertRaisesRegex(ValueError, "meowz_scoped_dns_ffi.h"):
            verify_and_extract(self.archive, self.package(), self.output, arm64_preview=True)
        self.assertFalse(self.output.exists())
        verify_and_extract(self.archive, self.package(ARM64_HEADERS), self.output, arm64_preview=True)
        self.assertEqual(sorted(p.name for p in (self.output / "include").iterdir()), sorted(ARM64_HEADERS))
        self.assertFalse((self.output / "unrelated").exists())

    def test_preview_and_release_pins_are_not_interchangeable(self):
        pin = self.root / "pins"
        digest = "c" * 64
        release = f"releaseTag=v1.4.2\narchiveSha256={digest}\n"
        pin.write_text(release, encoding="ascii")
        self.assertEqual(read_pin(pin), ("v1.4.2", digest))
        with self.assertRaisesRegex(ValueError, "Invalid"):
            read_pin(pin, arm64_preview=True)
        pin.write_text(release + "kernelCommit=" + "d" * 40 + "\n", encoding="ascii")
        self.assertEqual(read_pin(pin, arm64_preview=True), ("v1.4.2", digest))
        with self.assertRaisesRegex(ValueError, "Invalid"):
            read_pin(pin)
        pin.write_text(release + "kernelCommit=abcdefg\n", encoding="ascii")
        with self.assertRaisesRegex(ValueError, "Invalid"):
            read_pin(pin, arm64_preview=True)

    def test_invalid_pin_does_not_accept_a_url_component(self):
        pin = self.root / "pins"
        pin.write_text("releaseTag=v1.4.0/other\narchiveSha256=" + "c" * 64 + "\n", encoding="ascii")
        with self.assertRaisesRegex(ValueError, "Invalid"):
            read_pin(pin)


if __name__ == "__main__":
    unittest.main()
