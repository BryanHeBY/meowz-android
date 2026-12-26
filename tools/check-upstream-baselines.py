"""Check local comparison checkouts without changing them or the release pins."""
import argparse
import hashlib
import subprocess
from pathlib import Path

root = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--meowz", type=Path, default=root.parent / "MeowZ")
parser.add_argument("--rusttier", type=Path, default=root.parents[1] / "rusttier/src")
parser.add_argument("--rusttier-ref", default="HEAD", help="Local comparison revision, e.g. a fetched commit")
args = parser.parse_args()


def revision(repo, ref):
    return subprocess.check_output(["git", "-C", repo, "rev-parse", "--verify", ref],
                                   text=True).strip()


pins = dict(line.split("=", 1) for line in
            (root / "gradle/android-upstreams.properties").read_text().splitlines()
            if line and not line.startswith("#"))
bridge = Path("src/main/java/org/rusttier/android/RustTierHostedSession.kt")
ref = revision(args.rusttier, args.rusttier_ref + "^{commit}")
reference = subprocess.check_output(["git", "-C", args.rusttier, "show", f"{ref}:apps/android/sdk/{bridge}"])
actual = {
    "meowzDev": revision(args.meowz, "HEAD"),
    "rusttierMain": ref,
    "rusttierAndroidSdkTree": revision(args.rusttier, f"{ref}:apps/android/sdk"),
    "rusttierReferenceBridge": hashlib.sha256(reference).hexdigest(),
    "rusttierAppBridge": hashlib.sha256((root / "core" / bridge).read_bytes()).hexdigest(),
}
for name, sha in actual.items():
    print(name, sha, "OK" if sha == pins[name] else "review required")
if actual != pins:
    raise SystemExit("Review the updated paths before changing comparison heads.")
if actual["rusttierReferenceBridge"] != actual["rusttierAppBridge"]:
    print("Bridge delta reviewed separately. The installed JNI does not acquire new commands.")
