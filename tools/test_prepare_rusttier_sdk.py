import json
import tempfile
import unittest
from io import BytesIO
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile

import prepare_rusttier_sdk as sdk


def zipped(files):
    stream = BytesIO()
    with ZipFile(stream, "w") as archive:
        for name, blob in files.items():
            archive.writestr(name, blob)
    return stream.getvalue()


class PrepareRustTierSdkTest(unittest.TestCase):
    abi = "arm64-v8a"

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        root = patch.object(sdk, "ROOT", self.root)
        root.start()
        self.addCleanup(root.stop)
        self.binary = b"\x7fELF\x02\x01" + bytes(12) + b"\xb7\x00"
        self.bridge = b"source"
        self.rev = "a" * 40
        self.files = {}
        for name in ("sdk", "perapp", "ui", "sdk-ui", "jni-arm64-v8a"):
            artifact = f"rusttier-android-{name}"
            base = f"maven/org/rusttier/{artifact}/0.1.0/{artifact}-0.1.0"
            component = {"module": artifact, "group": "org.rusttier", "version": "0.1.0"}
            self.files[base + ".module"] = json.dumps({"component": component}).encode()
            self.files[base + ".pom"] = b"pom"
            if name.startswith("jni-"):
                self.files[base + ".aar"] = zipped({f"jni/{self.abi}/{sdk.JNI}": self.binary})
            else:
                self.files[base + ".aar"] = zipped({"classes.jar": b"classes"})
                self.files[base + "-sources.jar"] = zipped({sdk.BRIDGE: self.bridge})
        self.input = self.root / "release.zip"
        self.pins = {
            "revision": self.rev,
            "rusttierMain": self.rev,
            "rusttierReferenceBridge": sdk.sha(self.bridge),
            "sdkVersion": "0.1.0",
            "releaseTag": "v0.1.0",
            f"{self.abi}.{sdk.JNI}": sdk.sha(self.binary),
        }
        pins = patch.object(sdk, "properties", return_value=self.pins)
        pins.start()
        self.addCleanup(pins.stop)
        self.make_archive()

    def make_archive(self, **changes):
        manifest = dict(version="0.1.0", source_commit=self.rev, source_state="clean",
                        abi=self.abi, target="android-kotlin", jni_sha256=sdk.sha(self.binary),
                        sha256={k: sdk.sha(v) for k, v in self.files.items()})
        manifest.update(changes)
        data = dict(self.files)
        data["manifest.json"] = json.dumps(manifest).encode()
        data["SHA256SUMS"] = "".join(f"{sdk.sha(v)}  {k}\n" for k, v in data.items())
        self.inner = zipped(data)
        self.input.write_bytes(self.inner)
        self.pins[f"{self.abi}.zipSha256"] = sdk.sha(self.inner)

    def test_offline_release_zip_stages_and_rechecks_the_immutable_repository(self):
        repo = sdk.prepare(self.abi, self.input)
        self.assertEqual(repo, self.root / "build/rusttier-sdk" / self.abi / self.rev / "maven")
        self.assertEqual(repo, sdk.prepare(self.abi))
        self.assertEqual(len(list(repo.rglob("*.aar"))), 5)
        extra = repo / "other.module"
        extra.write_bytes(b"stale")
        with self.assertRaisesRegex(ValueError, "cache differs"):
            sdk.prepare(self.abi)
        extra.unlink()
        aar = next(repo.rglob("*.aar"))
        aar.write_bytes(b"another commit using the same version")
        with self.assertRaisesRegex(ValueError, "cache differs"):
            sdk.prepare(self.abi, self.input)
        self.assertEqual(aar.read_bytes(), b"another commit using the same version")

    def test_download_is_explicit_pinned_and_cached(self):
        with patch.object(sdk.subprocess, "check_output", return_value=self.inner) as download:
            with self.assertRaisesRegex(ValueError, "Missing RustTier SDK"):
                sdk.prepare(self.abi)
            with patch.dict(self.pins, {"releaseTag": "v0.2.0"}):
                with self.assertRaisesRegex(ValueError, "Invalid SDK release pin"):
                    sdk.prepare(self.abi, download=True)
            download.assert_not_called()
            repo = sdk.prepare(self.abi, download=True)
            self.assertEqual(repo, sdk.prepare(self.abi, download=True))
            download.assert_called_once_with([
                "curl", "--fail", "--silent", "--show-error", "--location",
                "--proto", "=https", "--proto-redir", "=https",
                "--connect-timeout", "15", "--max-time", "120",
                f"https://github.com/BryanHeBY/RustTierOne/releases/download/v0.1.0/"
                f"rusttier-one-android-sdk-{self.abi}-v0.1.0.zip",
            ])

    def test_byte_commit_bridge_and_native_substitution_rejected_before_staging(self):
        for key in (f"{self.abi}.zipSha256", "rusttierMain",
                    "rusttierReferenceBridge", f"{self.abi}.{sdk.JNI}"):
            with self.subTest(key=key), patch.dict(self.pins, {key: "other"}):
                with self.assertRaises(ValueError):
                    sdk.prepare(self.abi, self.input)
        self.assertFalse((self.root / "build").exists())

    def test_rejects_inconsistent_inner_metadata_even_when_zip_hash_matches(self):
        for change in (dict(source_state="dirty"), dict(source_commit="b" * 40), dict(abi="x86_64"),
                       dict(version="0.2.0"), dict(sha256={}), dict(jni_sha256="other")):
            with self.subTest(change=change):
                self.make_archive(**change)
                with self.assertRaises(ValueError):
                    sdk.prepare(self.abi, self.input)

    def test_extra_jni_in_ui_aar_is_not_an_abi_fallback(self):
        ui = next(k for k in self.files if k.endswith("/rusttier-android-ui-0.1.0.aar"))
        self.files[ui] = zipped({f"jni/x86_64/{sdk.JNI}": b"other"})
        self.make_archive()
        with self.assertRaisesRegex(ValueError, "native library set"):
            sdk.prepare(self.abi, self.input)


if __name__ == "__main__":
    unittest.main()
