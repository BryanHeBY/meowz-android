"""Stage only the MeowZ companion. The verified SDK AAR owns the Hosted JNI."""
import argparse
from pathlib import Path
from tempfile import TemporaryDirectory

from android_artifact import ROOT, properties, require, sha


ABI = "arm64-v8a"
ORDINARY = "libmeowz_hosted_ordinary.so"


def prepare(ordinary, output):
    pins = properties(ROOT / "gradle/rusttier-trial.properties")
    upstream = properties(ROOT / "gradle/android-upstreams.properties")
    require(pins["revision"] == upstream["rusttierMain"], "RustTier JNI and SDK revisions differ")
    companion = ordinary.read_bytes()
    require(sha(companion) in {pins["ordinaryInputSha256"], pins[f"{ABI}.{ORDINARY}"]},
            "Unexpected MeowZ ordinary companion")

    libraries = {ORDINARY: companion}
    require(not output.is_symlink() and (not output.exists() or output.is_dir()), "Invalid JNI directory")
    if output.exists() and any(output.iterdir()):
        directory = output / ABI
        require(set(output.iterdir()) == {directory} and directory.is_dir() and not directory.is_symlink(),
                "Unexpected ABI in the existing JNI directory")
        require(set(directory.iterdir()) == {directory / lib for lib in libraries},
                "Unexpected files in the existing JNI directory")
        for lib, data in libraries.items():
            path = directory / lib
            require(path.is_file() and not path.is_symlink() and path.read_bytes() == data,
                    f"Existing {lib} differs from verified input. Choose a fresh output directory.")
        return

    output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output.parent) as tmp:
        staged = Path(tmp) / "jni"
        (staged / ABI).mkdir(parents=True)
        for lib, data in libraries.items():
            (staged / ABI / lib).write_bytes(data)
        staged.rename(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ordinary", type=Path, help=ORDINARY)
    parser.add_argument("output", type=Path, help="JNI root for -PRUSTTIER_HOSTED_JNI")
    args = parser.parse_args()
    prepare(args.ordinary, args.output)
    print(f"-PRUSTTIER_HOSTED_JNI={args.output.resolve()}")
