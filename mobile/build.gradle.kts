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

// google-services.json is a CI secret that is not exposed to fork PRs. Apply the
// Firebase plugins only when it exists so fork/CI builds still configure; the
// Firebase SDKs no-op at runtime without a google_app_id.
if (!coexistTest && withZeroTier && file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
} else {
    logger.info("Skipping Firebase Gradle plugins for Lite or a missing google-services.json")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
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
                val trialCode = providers.gradleProperty("MEOWZ_TRIAL_VERSION_CODE").orNull?.toIntOrNull()
                require(trialCode != null && trialCode > maxOf(requireNotNull(defaultConfig.versionCode), 1000029) &&
                    trialCode <= 2_100_000_000) { "Set -PMEOWZ_TRIAL_VERSION_CODE to a new code above the stock build" }
                versionCode = trialCode
                versionName = "1.0.0"
            } else if (!withZeroTier) {
                applicationIdSuffix = ".lite"
                versionNameSuffix = "-lite"
            }
            manifestPlaceholders["appLabel"] =
                if (withZeroTier || privateRustTierTrial) "@string/app_name" else "@string/app_name_lite"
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
    "standardImplementation"(project(":rusttier-ui"))
    "standardImplementation"(project(":rusttier-sdk-ui"))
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
