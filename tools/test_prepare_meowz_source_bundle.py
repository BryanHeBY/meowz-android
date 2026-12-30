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


    def run_toolchain_case(self, abi, has_libcore):
        with tempfile.TemporaryDirectory() as name:
            root = Path(name)
            (root / "tools").mkdir()
            (root / "gradle").mkdir()
            (root / "bin").mkdir()
            shutil.copy2(Path(__file__).with_name("prepare_meowz_source_bundle.sh"), root / "tools")
            (root / "gradle/android-upstreams.properties").write_text(
                "meowzDev=" + "1" * 40 + "\n"
            )
            ndk = root / "sdk/ndk/28.2.13676358"
            ndk.mkdir(parents=True)
            (ndk / "source.properties").write_text("Pkg.Revision = 28.2.13676358\n")
            libdir = root / "target-libdir"
            libdir.mkdir()
            if has_libcore:
                (libdir / "libcore-fixture.rlib").touch()
            scripts = {
                "curl": "#!/bin/bash\nexit 0\n",
                "sha256sum": "#!/bin/bash\ncat >/dev/null\nexit 0\n",
                "tar": "#!/bin/bash\nexit 0\n",
                "git": "#!/bin/bash\n"
                       "if [[ $1 == init ]]; then mkdir -p \"$3\"; exit 0; fi\n"
                       "if [[ $3 == checkout ]]; then\n"
                       "  mkdir -p \"$2/scripts/release\"\n"
                       "  printf '#!/bin/bash\\necho native build reached\\nexit 42\\n' > \"$2/scripts/release/build-android-ffi.sh\"\n"
                       "elif [[ $3 == rev-parse ]]; then printf '%040d\\n' 0 | tr 0 1; fi\n",
                "rustup": "#!/bin/bash\n"
                          "[[ $PWD == */mz-core-source.*/core ]] || exit 99\n"
                          "printf 'rustup from Core: %s\\n' \"$*\"\n",
                "rustc": "#!/bin/bash\n"
                         "[[ $PWD == */mz-core-source.*/core ]] || exit 99\n"
                         "if [[ $1 == --version ]]; then echo 'rustc pinned-fixture';"
                         " else printf '%s\\n' \"$MOCK_LIBDIR\"; fi\n",
            }
            for command, script in scripts.items():
                file = root / "bin" / command
                file.write_text(script)
                file.chmod(0o700)
            env = os.environ | {
                "ANDROID_HOME": str(root / "sdk"),
                "RUNNER_TEMP": str(root),
                "MOCK_LIBDIR": str(libdir),
                "PATH": str(root / "bin") + os.pathsep + os.environ["PATH"],
            }
            return subprocess.run(
                ["bash", str(root / "tools/prepare_meowz_source_bundle.sh"), abi],
                env=env, capture_output=True, text=True, check=False, timeout=10,
            )

    def test_target_install_uses_core_checkout_for_both_abis(self):
        for abi, target in (("arm64-v8a", "aarch64-linux-android"), ("x86_64", "x86_64-linux-android")):
            with self.subTest(abi=abi):
                result = self.run_toolchain_case(abi, True)
                self.assertEqual(result.returncode, 42, result.stderr)
                self.assertIn("rustup from Core: target add " + target, result.stdout)
                self.assertIn("rustc pinned-fixture", result.stdout)
                self.assertIn("native build reached", result.stdout)

    def test_target_std_absence_rejected_before_native_build(self):
        result = self.run_toolchain_case("x86_64", False)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("Pinned Core toolchain has no libcore", result.stderr)
        self.assertNotIn("native build reached", result.stdout)


if __name__ == "__main__":
    unittest.main()
