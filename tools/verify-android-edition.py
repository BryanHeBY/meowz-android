"""Check the compiled ABI and class sets, not just the Gradle option values."""
import argparse
import hashlib
import json
import re
import shutil
import struct
import subprocess
import tempfile
from pathlib import Path
from zipfile import ZipFile


def dex_classes(data):
    if not data.startswith(b"dex\n"):
        raise ValueError("Invalid DEX header")
    _, strings, _, types, *_ = struct.unpack_from("<12I", data, 56)
    count, classes = struct.unpack_from("<II", data, 96)
    for index in range(count):
        kind = struct.unpack_from("<I", data, classes + index * 32)[0]
        name = struct.unpack_from("<I", data, types + kind * 4)[0]
        start = struct.unpack_from("<I", data, strings + name * 4)[0]
        while data[start] & 0x80:  # ULEB128 UTF-16 size
            start += 1
        end = data.index(0, start + 1)
        yield data[start + 1:end]


def require(condition, explanation):
    if not condition:
        raise SystemExit(explanation)


def parse_xmltree(text):
    """Parse `aapt dump xmltree` output into nested element dicts."""
    root = {"tag": "__root__", "attrs": {}, "text": "", "children": []}
    stack = [(-1, root)]
    for raw_line in text.splitlines():
        if not raw_line.strip():
            continue
        indent = len(raw_line) - len(raw_line.lstrip(" "))
        line = raw_line.strip()
        if line.startswith("N:"):
            continue
        while len(stack) > 1 and stack[-1][0] >= indent:
            stack.pop()
        parent = stack[-1][1]
        if line.startswith("E:"):
            match = re.match(r"E:\s+([^\s(]+)", line)
            if not match:
                continue
            node = {"tag": match.group(1), "attrs": {}, "text": "", "children": []}
            parent["children"].append(node)
            stack.append((indent, node))
        elif line.startswith("A:"):
            # e.g. A: android:networkSecurityConfig(0x01010527)=@0x7f110002
            # or   A: cleartextTrafficPermitted=(type 0x12)0x0
            match = re.match(r"A:\s+([^(=]+)(?:\([^)]*\))?=(.*)", line)
            if match:
                parent["attrs"][match.group(1).strip()] = match.group(2).strip()
        elif line.startswith("C:") or line.startswith("T:"):
            # `aapt dump xmltree` prints `C: "meowz.local"`; `aapt2` prints `T: 'meowz.local'`.
            match = re.match(r"""[CT]:\s+(?:"([^"]*)"|'([^']*)')""", line)
            if match:
                parent["text"] += match.group(1) if match.group(1) is not None else match.group(2)
    return root["children"]


def _parse_xml_bool(raw):
    if raw is None:
        return None
    if re.search(r"\b0x0+\b", raw) or raw.lower() == "false":
        return False
    if re.search(r"\b0x(?:f+|0*1)\b", raw, re.IGNORECASE) or raw.lower() == "true":
        return True
    return None


def verify_ksu_manifest_network_security(manifest_xmltree):
    """Return the @0x... resource ID referenced by <application> android:networkSecurityConfig."""
    roots = parse_xmltree(manifest_xmltree)
    manifests = [n for n in roots if n["tag"] == "manifest"]
    require(len(manifests) == 1, "Expected a single <manifest> element in KSU AndroidManifest.xml")
    apps = [c for c in manifests[0]["children"] if c["tag"] == "application"]
    require(len(apps) == 1, "Expected a single <application> element in KSU AndroidManifest.xml")
    app = apps[0]
    uses_cleartext = _parse_xml_bool(app["attrs"].get("android:usesCleartextTraffic"))
    require(uses_cleartext is not True, "KSU APK must not enable android:usesCleartextTraffic")
    ref = app["attrs"].get("android:networkSecurityConfig")
    require(ref is not None, "KSU APK <application> must declare android:networkSecurityConfig")
    match = re.search(r"@(0x[0-9a-fA-F]+)", ref)
    require(match is not None, f"Unexpected android:networkSecurityConfig value: {ref}")
    return match.group(1).lower()


def extract_resource_xml_paths(resources_dump, res_id):
    """Resolve every compiled XML path matching a resource ID in `aapt dump resources`."""
    target = res_id.lower()
    in_resource = False
    paths = []
    for line in resources_dump.splitlines():
        if re.match(r"^\s*resource\s+0x[0-9a-fA-F]+", line):
            in_resource = f"resource {target} " in line.lower() or line.lower().strip().startswith(f"resource {target}:")
            continue
        if in_resource:
            match = re.search(r'"(res/[^"]+\.xml)"', line)
            if match:
                paths.append(match.group(1))
    return sorted(set(paths))


def verify_ksu_network_security_xml(xmltree_text, expected_host="meowz.local"):
    """Verify compiled networkSecurityConfig allows cleartext ONLY for exact expected_host."""
    roots = parse_xmltree(xmltree_text)
    require(
        len(roots) == 1 and roots[0]["tag"] == "network-security-config",
        f"Expected <network-security-config> root, got {[n['tag'] for n in roots]}",
    )
    root = roots[0]
    base_configs = [c for c in root["children"] if c["tag"] == "base-config"]
    require(base_configs, "KSU networkSecurityConfig must declare <base-config cleartextTrafficPermitted=\"false\" />")
    for base in base_configs:
        require(
            _parse_xml_bool(base["attrs"].get("cleartextTrafficPermitted")) is False,
            "KSU networkSecurityConfig <base-config> must set cleartextTrafficPermitted=\"false\"",
        )
    permitted_domains = set()
    for child in root["children"]:
        if child["tag"] == "domain-config":
            cleartext = _parse_xml_bool(child["attrs"].get("cleartextTrafficPermitted"))
            require(cleartext is not None, "KSU <domain-config> must specify cleartextTrafficPermitted")
            if cleartext:
                domains = [d for d in child["children"] if d["tag"] == "domain"]
                require(domains, "Cleartext <domain-config> must contain at least one <domain>")
                for domain in domains:
                    include_sub = _parse_xml_bool(domain["attrs"].get("includeSubdomains"))
                    require(
                        include_sub is False,
                        f"KSU <domain> must explicitly set includeSubdomains=\"false\" (got {domain['attrs']})",
                    )
                    host = domain["text"].strip().lower()
                    require(host, "KSU <domain> entry must not be empty")
                    permitted_domains.add(host)
        elif child["tag"] != "base-config":
            require(False, f"Unexpected element in KSU networkSecurityConfig: <{child['tag']}>")
    require(
        permitted_domains == {expected_host.lower()},
        f"KSU networkSecurityConfig must allow cleartext ONLY for '{expected_host}', got {sorted(permitted_domains)}",
    )


def verify_ksu(args):
    package = "io.github.bryanheby.meowz.ksu"
    label = "MeowZ KSU"
    prefix = b"Lio/github/bryanheby/meowz/android/"
    with ZipFile(args.apk) as apk:
        forbidden_libs = sorted(
            name for name in apk.namelist()
            if re.fullmatch(r"lib/[^/]+/(?:libmeowz[^/]*|libRustTier[^/]*)\.so", name)
        )
        require(not forbidden_libs, f"KSU APK must not bundle native engine libraries: {forbidden_libs}")
        geox_entries = sorted(name for name in apk.namelist() if name.startswith("assets/geox/"))
        require(not geox_entries, f"KSU APK must not bundle GeoX assets: {geox_entries}")
        classes = {
            name
            for file in apk.namelist()
            if file.startswith("classes") and file.endswith(".dex")
            for name in dex_classes(apk.read(file))
            if name.startswith(prefix)
        }
        for name in (b"MainActivity;", b"tile/KsuTileService;"):
            require(prefix + name in classes, f"Missing KSU DEX class: {name.decode()}")
        for name in (b"core/ZeroTierNative;", b"ui/nav/ZeroTierDestination;"):
            require(prefix + name not in classes, f"Unexpected standard-only DEX class in KSU APK: {name.decode()}")
    manifest = subprocess.check_output(
        [args.aapt, "dump", "xmltree", args.apk, "AndroidManifest.xml"], text=True)
    badging = subprocess.check_output([args.aapt, "dump", "badging", args.apk], text=True)
    require(f"package: name='{package}'" in badging, "Incorrect KSU package ID")
    require(f"application-label:'{label}'" in badging, "Incorrect KSU application label")
    require(re.search(r"versionName='[^']*-ksu'", badging), "Missing KSU version suffix")
    authorities = re.findall(r'android:authorities[^\n]*?="([^"]+)"', manifest)
    require(f"{package}.files" in authorities, "Incorrect KSU FileProvider authority")
    require(all(authority.startswith(f"{package}.") for value in authorities for authority in value.split(";")),
            f"Unscoped KSU provider authority: {authorities}")
    require(manifest.count('Raw: "android.permission.BIND_VPN_SERVICE"') == 0,
            "KSU APK must not declare BIND_VPN_SERVICE")
    require("io.github.bryanheby.meowz.android.tile.KsuTileService" in manifest,
            "Missing KsuTileService in KSU manifest")
    require(re.search(r"android:allowBackup[^\n]*0x0\b", manifest), "KSU APK must disable backup")
    require("launchable-activity: name='io.github.bryanheby.meowz.android.MainActivity'" in badging,
            "Missing KSU launcher activity")
    for value in ('"clash"', '"clashmeta"', '"install-config"'):
        require(value in manifest, f"Missing shared subscription deep link: {value}")
    resources = subprocess.check_output([args.aapt, "dump", "--values", "resources", args.apk], text=True)
    nsc_res_id = verify_ksu_manifest_network_security(manifest)
    nsc_paths = extract_resource_xml_paths(resources, nsc_res_id)
    require(nsc_paths, f"Could not resolve compiled XML path for networkSecurityConfig {nsc_res_id}")
    for nsc_path in nsc_paths:
        nsc_xml = subprocess.check_output(
            [args.aapt, "dump", "xmltree", args.apk, nsc_path], text=True)
        verify_ksu_network_security_xml(nsc_xml)
    for shared in ("perapp_show_system", "perapp_hide_system", "perapp_invert_visible"):
        require(f":string/{shared}:" in resources,
                f"Missing shared per-app menu string: {shared}")
    require(":string/tab_zerotier:" not in resources, "KSU APK must not include tab_zerotier resource")
    print(f"{args.edition}: DEX, manifest, networkSecurityConfig, resources, application ID, launcher, deep link and exclusion of MeowZ/RustTier native engines verified")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("edition", choices=["full", "ksu"])
    parser.add_argument("apk", type=Path)
    parser.add_argument("--aapt", required=True)
    parser.add_argument("--readelf", default="readelf")
    identity = parser.add_mutually_exclusive_group()
    identity.add_argument("--coexist-test", action="store_true",
                          help="Verify the private, side-by-side test application ID")
    identity.add_argument("--parallel-trial", action="store_true",
                          help="Verify the independent speed reasons trial application ID")
    parser.add_argument("--release", action="store_true",
                        help="Check stable class names in an R8-minified release APK")
    parser.add_argument("--bundle", type=Path, default=Path("core/build/meowz/android-bundle"))
    parser.add_argument("--abis", nargs="+", default=["arm64-v8a"])
    args = parser.parse_args()
    if args.edition == "ksu":
        require(not args.coexist_test and not args.parallel_trial,
                "Test identity flags are only supported for the full edition")
        verify_ksu(args)
        return
    if args.parallel_trial:
        package_suffix, label, version_suffix, scheme_suffix = ".speedreasons", "MeowZ Speed Reasons", "-speed-reasons", "-reasons"
    elif args.coexist_test:
        package_suffix, label, version_suffix, scheme_suffix = ".testbuild", "MeowZ Test", "-test", "-test"
    else:
        package_suffix, label, version_suffix, scheme_suffix = "", "MeowZ", "", ""
    package = "io.github.bryanheby.meowz" + package_suffix
    manifest = json.loads((args.bundle / "manifest.json").read_text())
    prefix = b"Lio/github/bryanheby/meowz/android/"
    with ZipFile(args.apk) as apk, tempfile.TemporaryDirectory() as directory:
        libraries = {
            name for name in apk.namelist()
            if name.endswith(("/libmeowz_android_ffi.so", "/libmeowz_ffi.so"))
        }
        expected = {
            f"lib/{abi}/{name}" for abi in args.abis
            for name in ("libmeowz_android_ffi.so", "libmeowz_ffi.so")
        }
        require(libraries == expected, f"Unexpected APK native libraries: {libraries}")
        require("assets/licenses/meowz/MeowZ.txt" in apk.namelist(), "Missing MeowZ notices")
        for abi in args.abis:
            adapter = Path(directory, f"adapter-{abi}.so")
            with apk.open(f"lib/{abi}/libmeowz_android_ffi.so") as source, adapter.open("wb") as target:
                shutil.copyfileobj(source, target)
            core = apk.read(f"lib/{abi}/libmeowz_ffi.so")
            require(hashlib.sha256(core).hexdigest() == manifest["libraries"][abi],
                    f"The APK has the wrong MeowZ release library for {abi}")
            elf = subprocess.check_output([args.readelf, "-W", "--dyn-syms", "-d", adapter], text=True)
            require("(NEEDED)" in elf and "[libmeowz_ffi.so]" in elf,
                    f"The Android adapter does not link the bundled engine core for {abi}")
            for name in ("MeowzAndroidCore_nativeStartTun2Socks", "ZeroTierNative_nativeApplyZeroTier",
                         "ZeroTierNative_nativeSetProxyForwarding", "ZeroTierNative_nativeInspectMoon",
                         "meowz_engine_create", "meowz_zerotier_api_v1"):
                require(name in elf, f"Missing Android adapter entry point for {abi}: {name}")
        classes = {
            name
            for file in apk.namelist()
            if file.startswith("classes") and file.endswith(".dex")
            for name in dex_classes(apk.read(file))
            if name.startswith(prefix)
        }
        for name in (b"core/ZeroTierNative;", b"repo/OverlaySettingsRepository;",
                     b"ui/nav/ZeroTierDestination;", b"ui/screens/zerotier/ZeroTierScreenKt;"):
            # R8 may inline or rename implementation classes. Full release still
            # has to expose JNI and the navigation destination. Lite must contain
            # none of the named ZeroTier classes in either build type.
            stable = {b"core/ZeroTierNative;", b"ui/nav/ZeroTierDestination;"}
            if not args.release or name in stable:
                require(prefix + name in classes, f"Missing Full DEX class: {name.decode()}")
    manifest = subprocess.check_output(
        [args.aapt, "dump", "xmltree", args.apk, "AndroidManifest.xml"], text=True)
    badging = subprocess.check_output([args.aapt, "dump", "badging", args.apk], text=True)
    require(f"package: name='{package}'" in badging, "Incorrect package ID")
    require(f"application-label:'{label}'" in badging, "Incorrect application label")
    authorities = re.findall(r'android:authorities[^\n]*?="([^"]+)"', manifest)
    require(f"{package}.files" in authorities, "Incorrect FileProvider authority")
    require(all(authority.startswith(f"{package}.") for value in authorities for authority in value.split(";")),
            f"Unscoped provider authority: {authorities}")
    require(manifest.count('Raw: "android.permission.BIND_VPN_SERVICE"') == 1,
            "Expected a single Android VPN service")
    require("launchable-activity: name='io.github.bryanheby.meowz.android.MainActivity'" in badging,
            "Missing launcher activity")
    schemes = {f'"{kind}{scheme_suffix}"' for kind in ("clash", "clashmeta")}
    if package_suffix:
        require(re.search(rf"versionName='[^']*{re.escape(version_suffix)}'", badging), "Missing test version suffix")
        other_schemes = {f'"{kind}{suffix}"' for kind in ("clash", "clashmeta")
                         for suffix in ("", "-test", "-reasons")} - schemes
        for scheme in other_schemes:
            require(scheme not in manifest, f"Private test build claims another edition's scheme: {scheme}")
        require(re.search(r"android:allowBackup[^\n]*0x0\b", manifest), "Private test build enables backup")
    for value in (*schemes, '"install-config"'):
        require(value in manifest, f"Missing shared subscription deep link: {value}")
    resources = subprocess.check_output([args.aapt, "dump", "--values", "resources", args.apk], text=True)
    for shared in ("perapp_show_system", "perapp_hide_system", "perapp_invert_visible"):
        require(f":string/{shared}:" in resources,
                f"Missing shared per-app menu string: {shared}")
    overlay_strings = set(re.findall(
        r":string/((?:zt_apps_|home_proxy_forwarding)[a-z_]*|tab_zerotier):", resources,
    ))
    expected = {
        "tab_zerotier", "zt_apps_title", "zt_apps_mode_all", "zt_apps_mode_allow",
        "zt_apps_mode_exclude", "zt_apps_scope",
        "zt_apps_none_allowed", "home_proxy_forwarding", "home_proxy_forwarding_scope",
        "home_proxy_forwarding_requires_zt", "home_proxy_forwarding_failed",
    }
    require(overlay_strings == expected, f"Incorrect ZeroTier string set: {overlay_strings}")
    print(f"{args.edition}: JNI, DEX, resources, release core, application ID, launcher and deep link verified")


if __name__ == "__main__":
    main()
