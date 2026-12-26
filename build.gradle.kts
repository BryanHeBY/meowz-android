plugins {
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

buildscript {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }

    dependencies {
        classpath(libs.android.gradle)
        classpath(libs.kotlin.gradle)
        classpath(libs.rust.android)
        classpath(libs.google.services)
        classpath(libs.firebase.crashlytics.gradle)
    }
}

// Both architecture archives contain the same Kotlin modules. Standard builds
// without a target consume only these modules, never the ARM64 JNI by default.
val rtAbi = if (targetAndroidAbi == "x86_64") "x86_64" else "arm64-v8a"
val rtPin = java.util.Properties().apply {
    rootProject.file("gradle/rusttier-sdk.properties").inputStream().use { load(it) }
}
val rtRevision = rtPin.getProperty("revision")
val rtRepo = rootProject.file("build/rusttier-sdk/$rtAbi/$rtRevision/maven")
val optionalZip = providers.gradleProperty("RUSTTIER_SDK_ZIP").orNull
// Check before Gradle can resolve even a cached copy of the same Maven version.
// Defer this for projects such as the KSU client that never consume the SDK.
val verifiedRtRepo by lazy {
    val verification = providers.exec {
        isIgnoreExitValue = true
        commandLine("python3", "-B", "tools/prepare_rusttier_sdk.py", "--abi", rtAbi)
        optionalZip?.let { args("--zip", it) }
    }
    check(verification.result.get().exitValue == 0) {
        "RustTier SDK verification failed for $rtAbi: " + verification.standardError.asText.get().trim()
    }
    val output = verification.standardOutput.asText.get().trim()
    check(file(output) == rtRepo) { "Unexpected RustTier SDK repository" }
}

allprojects {
    extra["rustTierVersion"] = rtPin.getProperty("sdkVersion")
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    url = rtRepo.toURI()
                    metadataSources { gradleMetadata() }
                }
            }
            filter { includeGroup("org.rusttier") }
        }
        google()
        mavenCentral()
    }
    configurations.configureEach {
        val configuration = this
        incoming.beforeResolve {
            if (configuration.allDependencies.any { it.group == "org.rusttier" }) verifiedRtRepo
        }
    }
}
