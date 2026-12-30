import io
import json
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile

import android_artifact as artifact


class AndroidArtifactTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.directory = self.root / "standard/release"
        self.directory.mkdir(parents=True)
        # The obsolete, single-variant directory must never be consulted.
        (self.root / "release").mkdir()
        (self.root / "release/mobile-release.apk").write_bytes(b"old")
        self.apk = self.directory / "mobile-standard-release-unsigned.apk"
        self.apk.write_bytes(b"new")
        self.item = dict(type="SINGLE", filters=[], versionCode=1000029,
                         versionName="1.0.0", outputFile=self.apk.name)
        self.metadata = dict(artifactType={"type": "APK"}, applicationId=artifact.APP,
                             variantName="standardRelease", elements=[self.item])
        self.receipt = dict(invocation="current", edition="standard", variant="standardRelease",
                            package=artifact.APP, certificatesSha256=[], cargoProfile="release",
                            targetAbis=["arm64-v8a"], sha256=artifact.sha(b"new"), **self.item)
        self.args = Namespace(edition="standard", profile="release", directory=self.directory,
                              receipt=self.root / "receipt.json", output=self.root / "out", invocation="current")

    def stage(self, **overrides):
        artifact.write_json(self.directory / "output-metadata.json", self.metadata)
        artifact.write_json(self.args.receipt, self.receipt | overrides)
        artifact.stage(self.args)

    def test_uses_the_single_verified_output(self):
        self.stage()
        self.assertEqual(next(self.args.output.glob("*.apk")).read_bytes(), b"new")
        self.assertEqual(json.loads(next(self.args.output.glob("*.json")).read_text())["sha256"], artifact.sha(b"new"))

    def test_lite_requires_its_own_package_and_receipt(self):
        self.args.edition = "lite"
        with self.assertRaises(ValueError):
            self.stage()
        self.metadata["applicationId"] = artifact.APP + ".lite"
        self.item["versionName"] = "1.0.0-lite"
        with self.assertRaises(ValueError):
            self.stage()
        self.stage(edition="lite", package=artifact.APP + ".lite", versionName="1.0.0-lite")
        self.assertEqual(next(self.args.output.glob("*-lite-*.apk")).read_bytes(), b"new")

    def test_lite_rejects_overlay_references_in_secondary_dex(self):
        for marker in (
            b"Lorg/rusttier/android/RustTierHostedNative;",
            b"Lio/github/bryanheby/meowz/android/ui/nav/RustTierUiDestination;",
            b"Lio/github/bryanheby/meowz/android/ui/nav/ZeroTierDestination;",
        ):
            with self.subTest(marker=marker), ZipFile(io.BytesIO(), "w") as apk:
                apk.writestr("classes.dex", b"Lsample/app/Activity;")
                artifact.verify_lite_dex(apk)
                apk.writestr("classes2.dex", marker)
                with self.assertRaisesRegex(ValueError, "classes2.dex"):
                    artifact.verify_lite_dex(apk)

    def test_full_requires_public_sdk_navigation_and_rejects_old_companion(self):
        modern = b"Lorg/rusttier/android/RustTierHostedNative; Lio/github/bryanheby/meowz/android/ui/nav/RustTierUiDestination;"
        for bad in (b"/bg/HostedOrdinaryLane;", b"/core/ZeroTierNative;",
                    b"/ui/screens/zerotier/ZeroTierScreenKt;"):
            with self.subTest(bad=bad), ZipFile(io.BytesIO(), "w") as apk:
                apk.writestr("classes.dex", modern)
                artifact.verify_edition_dex(apk, "standard")
                apk.writestr("classes2.dex", bad)
                with self.assertRaises(ValueError):
                    artifact.verify_edition_dex(apk, "standard")
        with ZipFile(io.BytesIO(), "w") as apk:
            apk.writestr("classes.dex", b"Lexample/Activity;")
            with self.assertRaises(ValueError):
                artifact.verify_edition_dex(apk, "standard")

    def test_refuses_ambiguous_metadata_stale_receipt_and_modified_output(self):
        with self.assertRaises(ValueError):
            self.stage(invocation="old")
        with self.assertRaises(ValueError):
            self.stage(sha256=artifact.sha(b"old"))
        with self.assertRaises(ValueError):
            self.stage(targetAbis=["x86"])
        self.metadata["elements"] *= 2
        with self.assertRaises(ValueError):
            self.stage()
        self.metadata["elements"] = [self.item | {"outputFile": "../../release/mobile-release.apk"}]
        with self.assertRaises(ValueError):
            self.stage()
        self.assertFalse(self.args.output.exists())

    @patch("prepare_rusttier_sdk.prepare")
    def test_trial_bridge_and_native_runtime_have_separate_identities(self, prepare):
        sdk = artifact.properties(artifact.ROOT / "gradle/rusttier-sdk.properties")
        source = b"example source from the SDK sources jar"
        version = sdk["sdkVersion"]
        with tempfile.TemporaryDirectory() as directory:
            prepare.return_value = Path(directory)
            jar = Path(directory) / "org/rusttier/rusttier-android-sdk" / version / f"rusttier-android-sdk-{version}-sources.jar"
            jar.parent.mkdir(parents=True)
            with ZipFile(jar, "w") as archive:
                archive.writestr("org/rusttier/android/RustTierHostedSession.kt", source)
            refs = artifact.properties(artifact.ROOT / "gradle/android-upstreams.properties")
            refs["rusttierReferenceBridge"] = artifact.sha(source)
            with patch.object(artifact, "properties", return_value=refs | sdk):
                self.check_bridge(refs | sdk)

    def check_bridge(self, refs):
        bridge = artifact.hosted_bridge_identity()
        self.assertEqual(bridge["comparisonCommit"], refs["rusttierMain"])
        self.assertEqual(bridge["comparisonSdkTree"], refs["rusttierAndroidSdkTree"])
        self.assertEqual(bridge["hostedSessionSha256"], refs["rusttierReferenceBridge"])
        with patch.object(artifact, "properties", return_value=refs | {"rusttierReferenceBridge": "0" * 64}):
            with self.assertRaisesRegex(ValueError, "Unreviewed"):
                artifact.hosted_bridge_identity()

    def test_missing_wrong_abi_or_replaced_jni_is_rejected(self):
        elf = b"\x7fELF\x02\x01" + bytes(12) + b"\xb7\x00"
        records = {name: elf + name.encode() for name in {"libRustTierOneJNI.so"} | artifact.CORE_LIBS}
        trial = {"arm64-v8a.libRustTierOneJNI.so": artifact.sha(records["libRustTierOneJNI.so"])}
        manifest = {"libraries": {"arm64-v8a": artifact.sha(records["libmeowz_ffi.so"])}}

        def check(values):
            with ZipFile(io.BytesIO(), "w") as apk:
                for name, binary in values.items():
                    apk.writestr(f"lib/arm64-v8a/{name}", binary)
                return artifact.native_libraries(apk, "standard", ["arm64-v8a"], manifest, trial)

        self.assertEqual(len(check(records)), 3)
        with self.assertRaises(ValueError):
            check(records | {"libmeowz_hosted_ordinary.so": elf+b"private"})
        for name in {"libRustTierOneJNI.so"}:
            with self.assertRaises(ValueError):
                check({k: v for k, v in records.items() if k != name})
            with self.assertRaises(ValueError):
                check(records | {name: elf + b"replacement"})
            with self.assertRaises(ValueError):
                check(records | {name: elf[:18] + b"\x3e\x00"})


if __name__ == "__main__":
    unittest.main()
