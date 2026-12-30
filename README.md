# meowz-android

![meowz-android feature graphic](docs/feature.png)

meowz-android is a Clash-compatible Android VPN and proxy client powered by [MeowZ](https://github.com/BryanHeBY/MeowZ). It is a fork of [meow-android](https://github.com/meow-rs/meow-android) with a native Jetpack Compose interface, profile overrides, and RustTier networking through the public RustTier Android SDK in the Full edition.

## Download

- [Download the latest release](https://github.com/BryanHeBY/meowz-android/releases/latest). The Full production package is ARM64 (`meowz-android-<tag>-full-arm64-v8a.apk`); the Lite VPN and KSU controller retain separate package IDs and artifacts. x86_64 is used for SDK-backed CI emulator tests; unsupported ABIs are not labelled universal. The release includes `SHA256SUMS` and `build-info.json`.
- The [APK workflow](https://github.com/BryanHeBY/meowz-android/actions/workflows/apk.yml) builds `meowz-android-<commit>-full-arm64-v8a-test.apk` with a temporary test certificate.

## What the app does

- Import Clash-compatible YAML from a file, subscription URL, or QR code. Edit a local profile or make a copy of a subscription.
- Route traffic by rules and proxy groups. Select or test proxy nodes, switch rule, global, and direct modes, and choose which apps use or bypass the VPN.
- Configure DNS upstreams, per-profile overrides, and DNS interception. Inspect live connections, DNS, logs, and per-app or per-host traffic.
- Connect from the app, a Quick Settings tile, or after boot. The Full edition's RustTier screen manages saved RustTier networks, peers, Moon orbits, forwarding, and diagnostics.
- Use the app in English, Simplified Chinese, Russian, Persian, Arabic, Vietnamese, Turkish, or Burmese.

## Architecture

```
:mobile  Jetpack Compose, settings, subscriptions and Android app entry points
    ↓
:core    Kotlin repositories, Room, Android VpnService and AIDL
    ↓ JNI in the :vpn process
libmeowz_android_ffi.so  Android callbacks and MeowZ C ABI adapter
    ↓
libmeowz_ffi.so  MeowZ engine, TUN forwarding, DNS and controllers
libRustTierOneJNI.so  public hosted RustTier SDK networking
```

The app process receives service state and traffic callbacks through AIDL. It uses the authenticated loopback controller for live kernel operations. The VPN process creates the TUN interface and protects outbound sockets through `VpnService.protect(fd)`.

Full packages the Android JNI adapter, Core FFI, and public RustTier SDK AARs/JNI. Lite packages the VPN engine/adapter only; KSU is a controller without those native runtimes. Legacy Android ZeroTier screens, navigation and JNI are not linked by any edition. The Core's upstream C ABI can retain compatibility symbols, but Full uses RustTier hosted networking rather than the legacy ZeroTier Android backend.

RustTier and MeowZ app policies remain independently configurable; the default RustTier policy is All apps. Each channel can run with its own permitted app scope, and both can run together when the proxy capture already covers the RustTier scope. Until the public SDK adds the protected ordinary-direct lane, a mixed capture that would require direct forwarding outside the proxy scope is rejected explicitly. Saved policies are retained rather than silently broadening capture or bypassing traffic. The Full APK deliberately contains no private ordinary companion library.

A hosted route installation must first pass the SDK route acknowledgement and then acknowledge the transport on the same current offer. Failure or staleness in either phase prevents publishing the packet reader. Diagnostics expose only fixed failure labels and channel booleans; effective capture logs report modes and counts, not package names or subscription data.

Hosted CI's actual APK builds compile the pinned public Core commit from gradle/android-upstreams.properties using the upstream locked Android build, NDK28.2 and pinned CMake. The one-ABI archive includes exact Core headers, native library, license notices and manifest; its generated source pin records release version, commit, ABI and SHA-256. Gradle verifies that receipt and archive, and the APK check compares actual native bytes to the verified bundle. Host-only/legacy published bundle validation may use the immutable published release pin; local previously approved ARM64 development archives continue to be independently hash-pinned.

## Build

Install JDK 17, Android SDK Platform 36, Build Tools 36, NDK `27.0.12077973`, and the Rust targets for your Android ABIs. Install NDK `28.2.13676358` for its libclang or set `LIBCLANG_PATH` to a compatible libclang directory for the JNI bindings.

Standard builds use the four Kotlin AARs from the [RustTier Android SDK](https://github.com/BryanHeBY/RustTierOne/tree/main/docs/android-sdk). Local builds and CI use the same [release pin](gradle/rusttier-sdk.properties), which records the release tag, source commit, SDK ZIP and Hosted JNI SHA-256 for each ABI. Prepare the matching Maven repository before the first build or after deleting the root `build/` directory. A standalone KernelSU client build does not need the SDK.

Prepare the SDK for your admitted ABI, then run one edition target:

~~~sh
rustup target add aarch64-linux-android x86_64-linux-android
python3 -B tools/prepare_rusttier_sdk.py --abi arm64-v8a --download
./tools/build-editions.sh release standard
./tools/build-editions.sh release lite
./tools/build-editions.sh release ksu
~~~

Supply an exact verified Core archive for the requested build; CI generates the source-built archive with tools/prepare_meowz_source_bundle.sh arm64-v8a. For local source builds, use the generated source-pin.properties and ZIP as MEOWZ_SOURCE_BUNDLE_PIN and MEOWZ_ANDROID_ZIP Gradle artifact-provenance inputs, not edition selectors. A previously approved ARM64 preview archive can still be used with the existing local preview pin and MEOWZ_LOCAL_ARM64_BUNDLE; it must match the checked digest.

For offline SDK input, use --zip /path/to/sdk.zip or RUSTTIER_SDK_ZIP. The SDK verifier checks release ZIP SHA-256, manifest, Kotlin bridge source and JNI, then stages verified Maven modules. Use x86_64 for CI/emulator builds. No private SDK trial, companion injection, legacy ZeroTier switch or universal package is built.

tools/build-editions.sh stages only the APK and invocation-specific JSON receipt from AGP's single verified output. The normal Full is the standard flavor, Lite remains the explicit MEOWZ_LITE_PACKAGE edition, and KSU has its own flavor. Production signing remains the protected Release workflow.

To compare two existing upstream checkouts, run the following from this repository.

```sh
python3 tools/check-upstream-baselines.py --meowz ../MeowZ --rusttier ../../rusttier/src
```

The check reads local commits and verifies the hosted Kotlin bridge against the SDK source. Use `--meowz-ref <commit>` or `--rusttier-ref <commit>` to inspect a fetched revision without checking it out. `gradle/android-upstreams.properties` pins the MeowZ commit for the KSU daemon build and records the RustTier SDK comparison revision. Advancing the comparison alone does not authorize a new JNI binary or change the checked Core source input.

Android releases and kernel releases use separate version numbers. The shared Kotlin namespace is `io.github.bryanheby.meowz.android`. Existing application IDs let same-signer releases update installed builds and keep their profiles. Compatibility entry points retain the Android component names for existing Quick Settings tiles and start-on-boot preferences, and the WorkManager class name used by scheduled subscription updates.

### Test

Pushes to dev and main run Debug unit tests and the fixed hosted Full/KSU Release JVM suites. The hosted job uses the public ARM64 SDK and runs JVM tests without signing material. Its loopback fixture checks controller scenarios including TLS failure and interrupted transfers:

~~~sh
python3 -B tools/with_bounded_https.py bash tools/gradle-ci.sh --continue \
  -PTARGET_ABI=arm64 -PCARGO_PROFILE=release \
  :core:testReleaseUnitTest :mobile:testStandardReleaseUnitTest --rerun
~~~

The API 35 CI emulator runs core, Standard and KSU instrumentation. Standard discovery excludes only the VPN cases listed in `tools/ci-android-instrumentation.sh`. The same job runs those separately on the disposable guest with Wi-Fi and mobile data off, test VPN consent and fresh app data for each class. These cover custom TUN addresses, the profile's loopback listener, adaptive group latency and the public hosted Full UI. Deleted legacy overlay tests are not selected; named listener and traffic acceptance remains independently required in both editions. Skips, missing results and incomplete instrumentation sessions fail CI.

The E2E emulator verifies both Shadowsocks and HTTP CONNECT on one TUN using separate fixtures and server receipts. The KSU UI test checks a missing daemon socket. A running KSU daemon, real RT peers, port forwarding between devices and on-device upgrades require separate validation. SDK-internal tests run upstream.

```sh
python3 -B -m unittest discover -s tools -p 'test_*.py'
python3 -B tools/prepare_rusttier_sdk.py --abi x86_64 --download
./gradlew :core-contract:testDebugUnitTest :core:testDebugUnitTest :ksu-client:testDebugUnitTest \
  :mobile:testStandardDebugUnitTest :mobile:testKsuDebugUnitTest \
  -PTARGET_ABI=x86_64 -PCARGO_PROFILE=debug
./test-e2e.sh
./test-e2e-http.sh
```

The E2E scripts require `adb`, an Android device or emulator, and local test servers. The Shadowsocks harness uses `ssserver`. The HTTP harness uses Python.

### Branches and releases

Use `dev` for day-to-day development. CI runs on both `dev` and `main`. Periodically fast-forward `main` to a verified commit from `dev`. If the branches have diverged, merge `main` into `dev` and verify the result before promoting it.

CI downloads the pinned RustTier SDK ZIP from the public release without a cross-repository credential. Keep a verified copy for offline builds.

For a signing preview, run `gh workflow run release.yml --ref main -f ref=main`. To release a version, wait for the release checks on `main`, then push the matching `vX.Y.Z` tag for that commit. GitHub Pages also uses `main`.

## Project links

- [Source and issues](https://github.com/BryanHeBY/meowz-android)
- [Privacy policy](https://bryanheby.github.io/meowz-android/privacy-policy.html)
- [Android store release tooling](fastlane/README.md)

## License

[MIT](LICENSE). See the original [meow-android repository](https://github.com/meow-rs/meow-android) for upstream history.
