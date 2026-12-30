import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

setupApp()

// Standard is always the RT-hosted Full product. Lite is the explicit
// overlay-free edition; KSU has its own separate backend flavor.
val litePackage = meowzLitePackage
val rustTierHosted = !litePackage

// google-services.json is a CI secret that is not exposed to fork PRs. Apply the
// Firebase plugins only when it exists so fork/CI builds still configure; the
// Firebase SDKs no-op at runtime without a google_app_id.
if (!litePackage && file("google-services.json").exists()) {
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
            buildConfigField("boolean", "ZEROTIER", "false")
            buildConfigField("boolean", "RUSTTIER_HOSTED", rustTierHosted.toString())
            if (litePackage) {
                applicationIdSuffix = ".lite"
                versionNameSuffix = "-lite"
            }
            manifestPlaceholders["appLabel"] = if (litePackage) "@string/app_name_lite" else "@string/app_name"
            manifestPlaceholders["allowBackup"] = litePackage.toString()
            manifestPlaceholders["subscriptionClashScheme"] = "clash"
            manifestPlaceholders["subscriptionClashMetaScheme"] = "clashmeta"
            manifestPlaceholders["analyticsEnabled"] = "false"
            targetAndroidAbi?.let {
                require(!rustTierHosted || it in setOf("arm64-v8a", "x86_64")) { "Full RT supports arm64-v8a and x86_64 SDK ABIs" }
                ndk.abiFilters += it
            } ?: if (rustTierHosted) ndk.abiFilters.addAll(listOf("arm64-v8a", "x86_64")) else Unit
        }
        create("ksu") {
            dimension = "backend"
            applicationIdSuffix = ".ksu"
            versionNameSuffix = "-ksu"
            buildConfigField("boolean", "KSU_DAEMON", "true")
            buildConfigField("boolean", "ZEROTIER", "false")
            buildConfigField("boolean", "RUSTTIER_HOSTED", "false")
            manifestPlaceholders["appLabel"] = "@string/app_name_ksu"
            manifestPlaceholders["allowBackup"] = "false"
            manifestPlaceholders["subscriptionClashScheme"] = "clash"
            manifestPlaceholders["subscriptionClashMetaScheme"] = "clashmeta"
            manifestPlaceholders["analyticsEnabled"] = "false"
        }
    }

    // The historical in-house overlay UI is no longer linked.
    sourceSets.named("standard") { java.srcDir("src/withoutZeroTier/java") }

    defaultConfig {
        buildConfigField("String", "INSTALL_CONFIG_SCHEME_SUFFIX", "\"\"")
        applicationId = "io.github.bryanheby.meowz"
        manifestPlaceholders["appLabel"] = "@string/app_name"
        manifestPlaceholders["allowBackup"] = "true"
        manifestPlaceholders["subscriptionClashScheme"] = "clash"
        manifestPlaceholders["subscriptionClashMetaScheme"] = "clashmeta"
        manifestPlaceholders["analyticsEnabled"] = "false"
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

    val keystorePath = prop("KEYSTORE_PATH")
    val keystoreFile = keystorePath?.let { File(it) }

    if (keystoreFile != null && keystoreFile.exists()) {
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
    if (variant.flavorName == "ksu" && variant.buildType == "playRelease") {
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
    if (rustTierHosted) {
        val hostedAbis = targetAndroidAbi?.let(::listOf) ?: listOf("arm64-v8a", "x86_64")
        for (abi in hostedAbis) {
            require(abi in setOf("arm64-v8a", "x86_64")) { "Unsupported Full RT ABI $abi" }
            "standardRuntimeOnly"("org.rusttier:rusttier-android-jni-$abi:$rustTierVersion")
        }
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
        litePackage -> "lite"
        else -> "standard"
    }
    val suffix = variant.name.replaceFirstChar { it.uppercaseChar() }
    val apk = variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.APK)
    val output = variant.outputs.single()
    val report = layout.buildDirectory.file("reports/apk/${variant.name}.json")
    val tools = androidComponents.sdkComponents.sdkDirectory.map { it.dir("build-tools/36.0.0") }
    val invocation = providers.gradleProperty("MEOWZ_APK_INVOCATION").orElse("gradle")
    val cargoProfile = providers.gradleProperty("CARGO_PROFILE").orElse(currentFlavor)
    val abis = targetAndroidAbi?.let { listOf(it) } ?: if (rustTierHosted) listOf("arm64-v8a", "x86_64") else listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
    val pin = providers.gradleProperty("MEOWZ_SOURCE_BUNDLE_PIN").orNull ?: if (providers.gradleProperty("MEOWZ_LOCAL_ARM64_BUNDLE").orNull == "true")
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
