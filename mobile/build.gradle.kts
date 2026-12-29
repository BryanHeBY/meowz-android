import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

setupApp()

val withZeroTier = zerotierEnabled
val privateRustTierTrial = providers.gradleProperty("RUSTTIER_PRIVATE_TRIAL").orElse("false").get().toBooleanStrict()
require(!privateRustTierTrial || !withZeroTier) { "The private RustTier trial requires -PZEROTIER=false" }
val coexistTest = providers.gradleProperty("MEOWZ_COEXIST_TEST").orElse("false").map {
    it.toBooleanStrictOrNull() ?: throw GradleException("MEOWZ_COEXIST_TEST must be true or false")
}.get()
check(!coexistTest || withZeroTier) { "MEOWZ_COEXIST_TEST requires the Full edition" }
val parallelTrial = providers.gradleProperty("MEOWZ_PARALLEL_TRIAL").orElse("false").map {
    it.toBooleanStrictOrNull() ?: throw GradleException("MEOWZ_PARALLEL_TRIAL must be true or false")
}.get()
check(!parallelTrial || coexistTest) { "MEOWZ_PARALLEL_TRIAL requires MEOWZ_COEXIST_TEST" }
val litePackage = providers.gradleProperty("MEOWZ_LITE_PACKAGE").orElse("false").get().toBooleanStrict()
require(!litePackage || (!withZeroTier && !privateRustTierTrial && !coexistTest)) {
    "MEOWZ_LITE_PACKAGE requires ZEROTIER=false and RUSTTIER_PRIVATE_TRIAL=false"
}

// google-services.json is a CI secret that is not exposed to fork PRs. Apply the
// Firebase plugins only when it exists so fork/CI builds still configure; the
// Firebase SDKs no-op at runtime without a google_app_id.
if (!litePackage && !coexistTest && withZeroTier && file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
} else {
    logger.info("Skipping Firebase Gradle plugins for Lite or a missing google-services.json")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// The shared sources still compile against the SDK. Lite packages only the
// stock VPN path, and its Release DEX gate rejects any accidental use of RT.
if (litePackage) {
    configurations.configureEach {
        if (name == "standardReleaseRuntimeClasspath" || name == "standardPlayReleaseRuntimeClasspath") {
            exclude(group = "org.rusttier")
        }
    }
}

fun prop(key: String): String? =
    localProps.getProperty(key) ?: System.getenv(key)

android {
    namespace = "io.github.bryanheby.meowz.android"

    buildFeatures {
        compose = true
    }

    flavorDimensions += "backend"
    productFlavors {
        create("standard") {
            dimension = "backend"
            buildConfigField("boolean", "KSU_DAEMON", "false")
            buildConfigField("boolean", "ZEROTIER", withZeroTier.toString())
            buildConfigField("boolean", "RUSTTIER_PRIVATE_TRIAL", privateRustTierTrial.toString())
            if (privateRustTierTrial) {
                providers.gradleProperty("MEOWZ_TRIAL_VERSION_CODE").orNull?.let { expected ->
                    require(expected.toIntOrNull() == defaultConfig.versionCode) {
                        "MEOWZ_TRIAL_VERSION_CODE must match the shared Android versionCode (${defaultConfig.versionCode})"
                    }
                }
            } else if (litePackage || !withZeroTier) {
                applicationIdSuffix = ".lite"
                versionNameSuffix = "-lite"
            }
            manifestPlaceholders["appLabel"] =
                if (litePackage || (!withZeroTier && !privateRustTierTrial)) "@string/app_name_lite" else "@string/app_name"
            manifestPlaceholders["allowBackup"] = (!privateRustTierTrial).toString()
            manifestPlaceholders["subscriptionClashScheme"] = "clash"
            manifestPlaceholders["subscriptionClashMetaScheme"] = "clashmeta"
            manifestPlaceholders["analyticsEnabled"] = "false"
            targetAndroidAbi?.let { ndk.abiFilters += it }
        }
        create("ksu") {
            dimension = "backend"
            applicationIdSuffix = ".ksu"
            versionNameSuffix = "-ksu"
            buildConfigField("boolean", "KSU_DAEMON", "true")
            buildConfigField("boolean", "ZEROTIER", "false")
            buildConfigField("boolean", "RUSTTIER_PRIVATE_TRIAL", "false")
            manifestPlaceholders["appLabel"] = "@string/app_name_ksu"
            manifestPlaceholders["allowBackup"] = "false"
            manifestPlaceholders["subscriptionClashScheme"] = "clash"
            manifestPlaceholders["subscriptionClashMetaScheme"] = "clashmeta"
            manifestPlaceholders["analyticsEnabled"] = "false"
        }
    }

    sourceSets.named("standard") {
        java.srcDir(if (withZeroTier) "src/withZeroTier/java" else "src/withoutZeroTier/java")
        if (withZeroTier) res.srcDir("src/withZeroTier/res")
    }
    if (withZeroTier) {
        sourceSets.named("testStandard") { java.srcDir("src/testWithZeroTier/java") }
        // The legacy preview exercises ZeroTier storage and UI, absent from the private RT trial.
        sourceSets.named("androidTestStandard") { java.srcDir("src/androidTestWithZeroTier/java") }
    }

    defaultConfig {
        buildConfigField("String", "INSTALL_CONFIG_SCHEME_SUFFIX", "\"\"")
        applicationId = "io.github.bryanheby.meowz"
        manifestPlaceholders["appLabel"] = "@string/app_name"
        manifestPlaceholders["allowBackup"] = "true"
        manifestPlaceholders["subscriptionClashScheme"] = "clash"
        manifestPlaceholders["subscriptionClashMetaScheme"] = "clashmeta"
        manifestPlaceholders["analyticsEnabled"] = "false"
    }

    if (coexistTest) {
        buildTypes.named("debug") {
            val schemeSuffix = if (parallelTrial) "-reasons" else "-test"
            applicationIdSuffix = if (parallelTrial) ".speedreasons" else ".testbuild"
            versionNameSuffix = if (parallelTrial) "-speed-reasons" else "-test"
            buildConfigField("String", "INSTALL_CONFIG_SCHEME_SUFFIX", "\"$schemeSuffix\"")
            manifestPlaceholders["appLabel"] = if (parallelTrial) "MeowZ Speed Reasons" else "MeowZ Test"
            manifestPlaceholders["allowBackup"] = "false"
            manifestPlaceholders["subscriptionClashScheme"] = "clash$schemeSuffix"
            manifestPlaceholders["subscriptionClashMetaScheme"] = "clashmeta$schemeSuffix"
        }
    }

    if (privateRustTierTrial) {
        signingConfigs.getByName("debug").storeFile =
            File(providers.gradleProperty("MEOWZ_TRIAL_KEYSTORE").get())
    }

    buildTypes.configureEach {
        if (name == "release" || name == "playRelease") {
            proguardFile(if (litePackage) "proguard-lite.pro" else "proguard-full-navigation.pro")
        }
    }

    packaging.jniLibs.keepDebugSymbols +=
        setOf("**/libmeowz_ffi.so", "**/libmeowz_android_ffi.so", "**/libRustTierOneJNI.so")

    androidResources {
        localeFilters += listOf("en", "zh-rCN", "ru", "fa", "vi", "ar", "tr", "my")
        generateLocaleConfig = true
    }

    val keystorePath = if (privateRustTierTrial) null else prop("KEYSTORE_PATH")
    val keystoreFile = keystorePath?.let { File(it) }

    if (!coexistTest && keystoreFile != null && keystoreFile.exists()) {
        signingConfigs {
            create("release") {
                storeFile = keystoreFile
                storePassword = prop("KEYSTORE_PASSWORD")
                keyAlias = prop("KEY_ALIAS")
                keyPassword = prop("KEY_PASSWORD")
            }
        }
        buildTypes {
            getByName("release") {
                signingConfig = signingConfigs.getByName("release")
            }
            getByName("playRelease") {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

androidComponents.beforeVariants { variant ->
    val isKsu = variant.flavorName == "ksu"
    if (isKsu && (variant.buildType == "playRelease" || coexistTest || privateRustTierTrial)) {
        variant.enable = false
    }
    if (coexistTest && variant.buildType != "debug") {
        variant.enable = false
    }
}

dependencies {
    constraints {
        implementation("androidx.concurrent:concurrent-futures-ktx:1.2.0") {
            because("Match standard flavor's concurrent-futures-ktx version when :core is omitted")
        }
    }
    implementation(project(":core-contract"))
    "standardImplementation"(project(":core"))
    val rustTierVersion: String by project.extra
    "standardImplementation"("org.rusttier:rusttier-android-sdk-ui:$rustTierVersion")
    // Unit tests exercise the shared host adapters in every Standard-derived
    // variant. The APK's Lite runtime exclusion must not strip their test SDK.
    "testStandardRuntimeOnly"("org.rusttier:rusttier-android-sdk-ui:$rustTierVersion")
    if (privateRustTierTrial) {
        require(targetAndroidAbi == "arm64-v8a") { "The private trial requires -PTARGET_ABI=arm64" }
        "standardRuntimeOnly"("org.rusttier:rusttier-android-jni-arm64-v8a:$rustTierVersion")
    }
    "standardImplementation"(platform(libs.firebase.bom))
    "standardImplementation"(libs.firebase.analytics)
    "standardImplementation"(libs.firebase.crashlytics)
    "ksuImplementation"(project(":ksu-client"))

    coreLibraryDesugaring(libs.desugar)

    implementation(platform(libs.compose.bom))
    androidTestImplementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    implementation(libs.sora.editor)
    implementation(libs.sora.editor.textmate)

    implementation(libs.zxing.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.compose)
    implementation(libs.camera.lifecycle)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.okhttp.mockwebserver)
}

// Consume the exact AGP output. Compilation and JVM tests do not package an APK.
androidComponents.onVariants { variant ->
    val type = requireNotNull(variant.buildType)
    val edition = when {
        variant.flavorName == "ksu" -> "ksu"
        privateRustTierTrial -> "rusttier"
        litePackage -> "lite"
        withZeroTier -> "standard"
        else -> return@onVariants
    }
    val suffix = variant.name.replaceFirstChar { it.uppercaseChar() }
    val apk = variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.APK)
    val output = variant.outputs.single()
    val report = layout.buildDirectory.file("reports/apk/${variant.name}.json")
    val tools = androidComponents.sdkComponents.sdkDirectory.map { it.dir("build-tools/36.0.0") }
    val invocation = providers.gradleProperty("MEOWZ_APK_INVOCATION").orElse("gradle")
    val cargoProfile = providers.gradleProperty("CARGO_PROFILE").orElse(currentFlavor)
    val abis = targetAndroidAbi?.let { listOf(it) } ?: listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
    val pin = if (providers.gradleProperty("MEOWZ_LOCAL_ARM64_BUNDLE").orNull == "true")
        "meowz-android-arm64-preview.properties" else "meowz-android-bundle.properties"
    val applicationId = variant.applicationId
    val code = output.versionCode
    val version = output.versionName
    val verify = tasks.register<Exec>("verify${suffix}Apk") {
        group = "verification"
        description = "Verify the packaged $edition libraries, identity and signing status."
        inputs.dir(apk)
        workingDir(rootProject.projectDir)
        doFirst {
            commandLine(
                listOf(
                    "python3", "tools/android_artifact.py", "verify",
                    "--directory", apk.get().asFile.absolutePath,
                    "--receipt", report.get().asFile.absolutePath,
                    "--edition", edition, "--profile", type,
                    "--build-tools", tools.get().asFile.absolutePath,
                    "--invocation", invocation.get(), "--package", applicationId.get(),
                    "--version-code", code.get().toString(), "--version-name", version.get(),
                    "--cargo-profile", cargoProfile.get(), "--bundle-pin", pin, "--abis",
                ) + abis,
            )
        }
    }
    tasks.matching { it.name == "assemble$suffix" }.configureEach { dependsOn(verify) }
}
