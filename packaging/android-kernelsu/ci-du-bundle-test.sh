#!/usr/bin/env bash
# Test-only DU signing for CI. Do not enroll the generated fixture key.
set -euo pipefail
[[ $# == 2 ]]
src=$(realpath -e "$1")
out=$2
[[ ! -e "$out" && ! -L "$out" ]]
mkdir -m700 "$out"
out=$(realpath "$out")
module=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
keydir=$(mktemp -d "${TMPDIR:-/tmp}/meowz-du-ci-key.XXXXXXXX")
trap 'rm -f -- "$keydir/fixture.pem" "$keydir/signature"; rmdir -- "$keydir"' EXIT
umask 077
digest=$(sha256sum "$src"); digest=${digest%% *}
python3 "$module/build-du-bundle.py" prepare --source-zip "$src" --expected-sha256 "$digest"     --key-id meowz-ci-fixture --out "$out/prepared"
openssl genpkey -algorithm Ed25519 -out "$keydir/fixture.pem"
openssl pkey -in "$keydir/fixture.pem" -pubout -out "$out/fixture-public.pem"
openssl pkeyutl -sign -rawin -inkey "$keydir/fixture.pem"     -in "$out/prepared/manifest.signing.bin" -out "$keydir/signature"
python3 "$module/build-du-bundle.py" finalize --prepared "$out/prepared"     --signature "$keydir/signature" --public-key "$out/fixture-public.pem"     --out "$out/meowz-managed-QA-ONLY.du.tar"
python3 "$module/build-du-bundle.py" finalize --prepared "$out/prepared" \
    --signature "$keydir/signature" --public-key "$out/fixture-public.pem" \
    --out "$out/meowz-managed-QA-ONLY.du.tar.gz"
gzip -dc "$out/meowz-managed-QA-ONLY.du.tar.gz" | cmp - "$out/meowz-managed-QA-ONLY.du.tar"
zstd -q -f -o "$out/meowz-managed-QA-ONLY.du.tar.zst" -- "$out/meowz-managed-QA-ONLY.du.tar"
zstd -q -dc "$out/meowz-managed-QA-ONLY.du.tar.zst" | cmp - "$out/meowz-managed-QA-ONLY.du.tar"
cp "$out/prepared/meowz-ksu-du-substrate.zip" "$out/meowz-ksu-du-substrate-QA-ONLY.zip"
# Validate exact bytes and release split properties before upload.
python3 - "$src" "$out" <<'PY'
import hashlib,json, pathlib,sys,tarfile
from zipfile import ZipFile
source,out=map(pathlib.Path,sys.argv[1:])
with ZipFile(source) as native, ZipFile(out/"meowz-ksu-du-substrate-QA-ONLY.zip") as thin, tarfile.open(out/"meowz-managed-QA-ONLY.du.tar") as managed:
    assert native.read("apk/meowz-ksu.apk")==thin.read("apk/meowz-ksu.apk")
    assert native.read("bin/meowz-daemon")==managed.extractfile("payload/bin/meowz-daemon").read()
    assert "bin/meowz-daemon" not in thin.namelist()
    assert "duManaged=1" in thin.read("module.prop").decode()
    manifest=json.load(managed.extractfile("manifest.json"))
    code=int(dict(line.split("=",1) for line in native.read("module.prop").decode().splitlines() if "=" in line)["versionCode"])
    assert manifest["requires_ksu"]==[{"id":"meowz-ksu","min_version_code":code}]
    assert manifest["services"][0]["require_graceful_stop"] is True
    assert manifest["services"][0]["readiness"]["path"]=="/data/local/meowz/du-ready.sock"
    assert manifest["services"][0]["autostart"] is False
    assert manifest["services"][0]["inherit_android_runtime"] is True
    assert hashlib.sha256(native.read("apk/meowz-ksu.apk")).hexdigest()==json.loads((out/"prepared/DU_PREPARE_RECEIPT.json").read_text())["embeddedApkSha256"]
print("PASS: byte-identical APK/daemon, split ownership, signed prerequisite and strict readiness")
PY
cp "$out/prepared/DU_PREPARE_RECEIPT.json" "$out/DU_PREPARE_RECEIPT.json"
(
    cd "$out"
    sha256sum *.zip *.tar *.gz *.zst fixture-public.pem DU_PREPARE_RECEIPT.json > SHA256SUMS
    sha256sum -c SHA256SUMS
)
