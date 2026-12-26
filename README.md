# meowz-android

![meowz-android feature graphic](docs/feature.png)

meowz-android is a Clash-compatible Android VPN and proxy client powered by [MeowZ](https://github.com/BryanHeBY/MeowZ). It is a fork of [meow-android](https://github.com/meow-rs/meow-android) with a native Jetpack Compose interface, profile overrides, and optional ZeroTier networking through its RustTier screen.

## Download

- [Download the latest release](https://github.com/BryanHeBY/meowz-android/releases/latest). Choose the smaller `meowz-android-<tag>-full-arm64-v8a.apk` for ARM64 devices or `meowz-android-<tag>-full-universal.apk` if you need ARMv7, x86, or x86_64, or are unsure which ABI your device uses. Both are signed Full APKs. The release includes `SHA256SUMS` and `build-info.json`.
- The [APK workflow](https://github.com/BryanHeBY/meowz-android/actions/workflows/apk.yml) builds `meowz-android-<commit>-full-arm64-v8a-test.apk` with a temporary test certificate.

## What the app does

- Import Clash-compatible YAML from a file, subscription URL, or QR code. Edit a local profile or make a copy of a subscription.
- Route traffic by rules and proxy groups. Select or test proxy nodes, switch rule, global, and direct modes, and choose which apps use or bypass the VPN.
- Configure DNS upstreams, per-profile overrides, and DNS interception. Inspect live connections, DNS, logs, and per-app or per-host traffic.
- Connect from the app, a Quick Settings tile, or after boot. The Full edition's RustTier screen manages saved ZeroTier networks, peers, Moon orbits, forwarding, and diagnostics.
- Use the app in English, Simplified Chinese, Russian, Persian, Arabic, Vietnamese, Turkish, or Burmese.

## Architecture

```
:mobile  Jetpack Compose, settings, subscriptions and Android app entry points
    ↓
:core    Kotlin repositories, Room, Android VpnService and AIDL
    ↓ JNI in the :vpn process
libmeowz_android_ffi.so  Android callbacks and MeowZ C ABI adapter
    ↓
libmeowz_ffi.so  MeowZ engine, TUN forwarding, DNS, controllers and ZeroTier
```

The app process receives service state and traffic callbacks through AIDL. It uses the authenticated loopback controller for live kernel operations. The VPN process creates the TUN interface and protects outbound sockets through `VpnService.protect(fd)`.

The APK packages the Android JNI adapter and the pinned MeowZ v1.4.2 Full kernel. Gradle verifies the ZIP SHA-256, generates Rust bindings from its C headers, and links the Android adapter against the selected ABI's published library. MeowZ owns the proxy and ZeroTier runtimes. The Android adapter implements VPN callbacks, system DNS, app identity and protected direct egress. [MeowZ v1.4.2 release](https://github.com/BryanHeBY/MeowZ/releases/tag/v1.4.2)

Run `./gradlew :core:prepareMeowzAndroidBundle` to extract the verified bundle to `core/build/meowz/android-bundle/`. CI and local builds read the stable pin from `gradle/meowz-android-bundle.properties`. For an offline build, pass `-PMEOWZ_ANDROID_ZIP=/path/to/meowz-android-ffi-v1.4.2-full.zip` to Gradle. The archive is verified against the same digest in either case.

## Build

Install JDK 17, Android SDK Platform 36, Build Tools 36, NDK `27.0.12077973`, and the Rust targets for your Android ABIs. Install NDK `28.2.13676358` for its libclang or set `LIBCLANG_PATH` to a compatible libclang directory for the JNI bindings.

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android
./gradlew :mobile:assembleStandardDebug -PTARGET_ABI=arm64 -PCARGO_PROFILE=release
```

Use `./tools/build-editions.sh debug standard` or `./tools/build-editions.sh release standard` for an arm64 Full APK with ZeroTier. Use `./tools/build-editions.sh debug ksu` for the KernelSU client. The script reads the single output named by `mobile/build/outputs/apk/<standard|ksu>/<debug|release>/output-metadata.json` and stages it alongside a JSON receipt in `build/editions/<build-type>/`. An unsigned release keeps the `-unsigned` suffix. Verify its certificate again after external signing.

Gradle runs `:mobile:verifyStandardDebugApk` or its matching variant task on assembly. The task needs Python 3.9+, Git and Build Tools 36.0.0. The receipt at `mobile/build/reports/apk/<variant>.json` records the Android source, build options, package, version, signing certificate when present, APK SHA-256 and every packaged native library by ABI. Standard uses `io.github.bryanheby.meowz` and KSU uses `io.github.bryanheby.meowz.ksu`. For a universal Full APK omit `-PTARGET_ABI` from the Gradle command.

The private arm64 build uses `./tools/build-editions.sh release rusttier` with the existing `-PMEOWZ_TRIAL_VERSION_CODE`, `-PMEOWZ_TRIAL_KEYSTORE` and `-PRTO_TRIAL_JNI` Gradle options. Supply an absolute JNI root containing `arm64-v8a/libRustTierOneJNI.so` and `arm64-v8a/libmeowz_hosted_ordinary.so`. The final entries must match the reviewed trial inputs in `gradle/rusttier-trial.properties`. Missing libraries, undeclared ABIs and SDK identity mismatches stop assembly. The separate KSU daemon workflow records the actual companion kernel commit.

To compare two existing upstream checkouts, run the following from this repository.

```sh
python3 tools/check-upstream-baselines.py --meowz ../MeowZ --rusttier ../../rusttier/src
```

The check reads local commits and verifies the hosted Kotlin bridge against the SDK source. Use `--rusttier-ref <commit>` to inspect a fetched revision without checking it out. `gradle/android-upstreams.properties` pins the MeowZ commit for the KSU daemon build and records the RustTier SDK comparison revision. A private trial receipt reports the Kotlin comparison under `rusttierKotlin` and the separately verified native inputs under `rusttier`. Advancing the comparison does not authorize a new JNI binary or change the Standard kernel bundle.

Android releases and kernel releases use separate version numbers. The shared Kotlin namespace is `io.github.bryanheby.meowz.android`. Existing application IDs let same-signer releases update installed builds and keep their profiles. Compatibility entry points retain the Android component names for existing Quick Settings tiles and start-on-boot preferences, and the WorkManager class name used by scheduled subscription updates.

### Test

```sh
./gradlew :core-contract:testDebugUnitTest :core:testDebugUnitTest :ksu-client:testDebugUnitTest \
  :mobile:testStandardDebugUnitTest :mobile:testKsuDebugUnitTest \
  :rusttier-perapp:testDebugUnitTest :rusttier-sdk-ui:testDebugUnitTest :rusttier-ui:testDebugUnitTest \
  -PTARGET_ABI=x86_64 -PCARGO_PROFILE=debug
python3 -B tools/test_android_artifact.py
./test-e2e.sh
./test-e2e-http.sh
```

The E2E scripts require `adb`, an Android device or emulator, and local test servers. The Shadowsocks harness uses `ssserver`. The HTTP harness uses Python.

### Branches and releases

Use `dev` for day-to-day development. CI runs on both `dev` and `main`. Periodically fast-forward `main` to a verified commit from `dev`. If the branches have diverged, merge `main` into `dev` and verify the result before promoting it.

For a signing preview, run `gh workflow run release.yml --ref main -f ref=main`. To release a version, wait for the release checks on `main`, then push the matching `vX.Y.Z` tag for that commit. GitHub Pages also uses `main`.

## Project links

- [Source and issues](https://github.com/BryanHeBY/meowz-android)
- [Privacy policy](https://bryanheby.github.io/meowz-android/privacy-policy.html)
- [Android store release tooling](fastlane/README.md)

## License

[MIT](LICENSE). See the original [meow-android repository](https://github.com/meow-rs/meow-android) for upstream history.
