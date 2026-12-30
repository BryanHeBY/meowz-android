"""Verify source bundle NDK selection without network or a compiler."""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


class SourceBundleNdkTest(unittest.TestCase):
    def run_case(self, sdk_revision, inherited_revision):
        with tempfile.TemporaryDirectory() as name:
            root = Path(name)
            (root / "tools").mkdir()
            (root / "gradle").mkdir()
            (root / "bin").mkdir()
            shutil.copy2(Path(__file__).with_name("prepare_meowz_source_bundle.sh"), root / "tools")
            (root / "gradle/android-upstreams.properties").write_text(
                "meowzDev=" + "1" * 40 + "\n"
            )
            sdk_ndk = root / "sdk/ndk/28.2.13676358"
            inherited_ndk = root / "inherited"
            for ndk, revision in ((sdk_ndk, sdk_revision), (inherited_ndk, inherited_revision)):
                ndk.mkdir(parents=True)
                (ndk / "source.properties").write_text(f"Pkg.Revision = {revision}\n")
            curl = root / "bin/curl"
            curl.write_text("#!/bin/bash\nprintf 'mock curl reached\\n'\nexit 42\n")
            curl.chmod(0o700)
            env = os.environ | {
                "ANDROID_HOME": str(root / "sdk"),
                "ANDROID_NDK_HOME": str(inherited_ndk),
                "RUNNER_TEMP": str(root),
                "PATH": str(root / "bin") + os.pathsep + os.environ["PATH"],
            }
            return subprocess.run(
                ["bash", str(root / "tools/prepare_meowz_source_bundle.sh"), "arm64-v8a"],
                env=env, capture_output=True, text=True, check=False, timeout=10,
            )

    def test_installed_pinned_sdk_overrides_runner_default(self):
        result = self.run_case("28.2.13676358", "99.0.0")
        self.assertEqual(result.returncode, 42)
        self.assertIn("Verified NDK 28.2.13676358", result.stdout)
        self.assertIn("mock curl reached", result.stdout)

    def test_reject_invalid_sdk_package_without_fallback_or_network(self):
        result = self.run_case("99.0.0", "28.2.13676358")
        self.assertEqual(result.returncode, 1)
        self.assertIn("Expected NDK 28.2.13676358", result.stderr)
        self.assertNotIn("mock curl reached", result.stdout)


if __name__ == "__main__":
    unittest.main()
