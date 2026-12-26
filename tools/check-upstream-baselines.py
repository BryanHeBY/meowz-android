"""Check local comparison checkouts without changing them or the release pins."""
import argparse
import subprocess
from pathlib import Path

root = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--meowz", type=Path, default=root.parent / "MeowZ")
parser.add_argument("--rusttier", type=Path, default=root.parents[1] / "rusttier/src")
args = parser.parse_args()


def revision(repo, ref):
    return subprocess.check_output(["git", "-C", repo, "rev-parse", "--verify", ref],
                                   text=True).strip()


pins = dict(line.split("=", 1) for line in
            (root / "gradle/android-upstreams.properties").read_text().splitlines()
            if line and not line.startswith("#"))
actual = {
    "meowzDev": revision(args.meowz, "HEAD"),
    "rusttierMain": revision(args.rusttier, "HEAD"),
    "rusttierAndroidSdkTree": revision(args.rusttier, "HEAD:apps/android/sdk"),
}
for name, sha in actual.items():
    print(name, sha, "OK" if sha == pins[name] else "review required")
if actual != pins:
    raise SystemExit("Review the updated paths before changing comparison heads.")
# Keep the Android native bridge in sync with the SDK API used for comparison.
# A source match alone does not admit a new JNI artifact.
bridge = Path("src/main/java/org/rusttier/android/RustTierHostedSession.kt")
if (args.rusttier / "apps/android/sdk" / bridge).read_bytes() != (root / "core" / bridge).read_bytes():
    raise SystemExit("RustTierHostedSession.kt differs from the comparison SDK")
print("RustTier hosted session bridge matches")
