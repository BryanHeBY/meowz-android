import com.android.build.api.variant.LibraryAndroidComponentsExtension
import java.io.File
import java.net.URI
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.file.FileSystemOperations
import javax.inject.Inject
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.library")
    id("com.google.devtools.ksp")
    id("org.mozilla.rust-android-gradle.rust-android")
    kotlin("android")
    id("kotlin-parcelize")
    alias(libs.plugins.kotlin.serialization)
}

setupCore()

val privateRustTierTrial = providers.gradleProperty("RUSTTIER_PRIVATE_TRIAL").orElse("false").get().toBooleanStrict()
val arm64CorePreview = providers.gradleProperty("MEOWZ_LOCAL_ARM64_BUNDLE").orElse("false").get().toBooleanStrict()
require(!arm64CorePreview || (privateRustTierTrial && targetAndroidAbi == "arm64-v8a")) {
    "The local Core preview requires the private ARM64 RustTier variant"
}

val pinFile = if (arm64CorePreview) "meowz-android-arm64-preview.properties" else "meowz-android-bundle.properties"
val meowzBundlePin = providers.fileContents(
    rootProject.layout.projectDirectory.file("gradle/$pinFile"),
).asText.map { raw -> Properties().apply { raw.reader().use { load(it) } } }

val prepareMeowz = tasks.register<PrepareMeowzAndroidBundle>("prepareMeowzAndroidBundle") {
    group = "build setup"
    description = "Verify and unpack the pinned MeowZ Android Full release"
    releaseTag.set(meowzBundlePin.map { it.getProperty("releaseTag") })
    archiveSha256.set(meowzBundlePin.map { it.getProperty("archiveSha256") })
    arm64Preview.set(arm64CorePreview)
    localArchive.set(layout.file(providers.gradleProperty("MEOWZ_ANDROID_ZIP").map { rootProject.file(it) }))
    bundleDirectory.set(layout.buildDirectory.dir("meowz/android-bundle"))
}

val targetAbi = findProperty("TARGET_ABI")?.toString()

// GeoX databases bundled as APK assets. Seeded into the engine home dir
// by MeowzAndroidInstance.copyGeoxAssets() on each start so the engine never
// needs to reach the network for these — MeowZ's pre-VPN auto-fetch is
// flaky on censored / metered links (github.com:443 can take 15s+ to
// TCP-connect from CN cellular, with no timeout in the library path).
//
// Only the two MeowZ consumes are bundled: country.mmdb (the
// GEOIP DB, required when any GEOIP rule fires) and GeoLite2-ASN.mmdb
// (GEOIP-ASN rules). MeowZ requires geosite in `.mrs` format which
// MetaCubeX does not publish as a release asset, so geosite is omitted —
// any user config with GEOSITE rules will need to ship its own .mrs file.
//
// Downloaded at build time via jsdelivr CDN (more reliable than
// github.com from CN) and cached under build/ to keep multi-MB binaries
// out of git. Wired via AGP's `addGeneratedSourceDirectory` so every
// assets consumer (merge, lint, package) picks up the dependency.
abstract class DownloadGeoxAssets : DefaultTask() {
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val base = "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release"
        val files = mapOf(
            "country.mmdb" to "$base/country.mmdb",
            "GeoLite2-ASN.mmdb" to "$base/GeoLite2-ASN.mmdb",
        )
        val dir = outputDir.get().asFile.resolve("geox")
        dir.mkdirs()
        // Prune stale files from a previous task run with a different
        // `files` map, so they don't sneak into the APK as dead weight.
        dir.listFiles()?.forEach { existing ->
            if (existing.isFile && existing.name !in files) {
                logger.lifecycle("downloadGeoxAssets: pruning stale ${existing.name}")
                existing.delete()
            }
        }
        files.forEach { (name, url) ->
            val target = dir.resolve(name)
            if (target.exists() && target.length() > 0) return@forEach
            logger.lifecycle("downloadGeoxAssets: $url -> $target")
            URI(url).toURL().openStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }
    }
}

val downloadGeoxAssets = tasks.register<DownloadGeoxAssets>("downloadGeoxAssets")

abstract class StageMeowzNotices : DefaultTask() {
    @get:InputDirectory
    abstract val licenses: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    protected abstract val files: FileSystemOperations

    @TaskAction
    fun stage() {
        files.sync {
            from(licenses) { into("licenses/meowz") }
            into(outputDir)
        }
    }
}

val stageMeowzNotices = tasks.register<StageMeowzNotices>("stageMeowzNotices") {
    licenses.set(prepareMeowz.flatMap { it.bundleDirectory.dir("licenses") })
    outputDir.set(layout.buildDirectory.dir("generated/meowz-notices"))
}

val withZeroTier = zerotierEnabled

android {
    namespace = "io.github.bryanheby.meowz.android.core"

    sourceSets.named("main") {
        java.srcDir(if (withZeroTier) "src/withZeroTier/java" else "src/withoutZeroTier/java")
        jniLibs.srcDir(prepareMeowz.flatMap { it.bundleDirectory.dir("jniLibs") })
        if (privateRustTierTrial) {
            providers.gradleProperty("RTO_TRIAL_JNI").orNull?.let { jniLibs.srcDir(it) }
        }
    }
    if (withZeroTier) {
        sourceSets.named("test") { java.srcDir("src/testWithZeroTier/java") }
    }

    defaultConfig {
        targetAndroidAbi?.let { ndk.abiFilters += it }
        buildConfigField("boolean", "ZEROTIER", withZeroTier.toString())
        buildConfigField("boolean", "RUSTTIER_PRIVATE_TRIAL", privateRustTierTrial.toString())
        consumerProguardFiles("proguard-rules.pro")

        ksp {
            arg("room.incremental", "true")
            arg("room.schemaLocation", "$projectDir/schemas")
        }
    }

    sourceSets.getByName("androidTest") {
        assets.setSrcDirs(assets.srcDirs + files("$projectDir/schemas"))
    }

    buildFeatures.aidl = true
}

// Register the download output as a generated assets source for every
// variant. AGP wires up the task dependency for merge / lint / package
// consumers so we don't need a separate `whenTaskAdded` hook.
extensions.getByType(LibraryAndroidComponentsExtension::class.java).onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(
        downloadGeoxAssets,
        DownloadGeoxAssets::outputDir,
    )
    variant.sources.assets?.addGeneratedSourceDirectory(stageMeowzNotices, StageMeowzNotices::outputDir)
}

cargo {
    module = "src/main/rust/meowz-android-ffi"
    libname = "meowz_android_ffi"
    extraCargoBuildArguments = if (withZeroTier) listOf("--locked", "--features", "zerotier")
        else listOf("--locked", "--no-default-features")
    targets = if (targetAbi != null) listOf(targetAbi) else listOf("arm", "arm64", "x86", "x86_64")
    profile = findProperty("CARGO_PROFILE")?.toString() ?: currentFlavor
    exec = { spec, _ ->
        run {
            try {
                Runtime.getRuntime().exec(arrayOf("python3", "-V"))
                spec.environment("RUST_ANDROID_GRADLE_PYTHON_COMMAND", "python3")
            } catch (e: java.io.IOException) {
                try {
                    Runtime.getRuntime().exec(arrayOf("python", "-V"))
                    spec.environment("RUST_ANDROID_GRADLE_PYTHON_COMMAND", "python")
                } catch (e: java.io.IOException) {
                    throw GradleException("Python not found. Install Python to compile this project.")
                }
            }
            spec.environment("RUST_ANDROID_GRADLE_CC_LINK_ARG", "-Wl,-z,max-page-size=16384")
            val ndk = android.ndkDirectory
            spec.environment("ANDROID_NDK_HOME", ndk.absolutePath)
            val llvm = android.sdkDirectory.resolve("ndk/28.2.13676358/toolchains/llvm/prebuilt")
                .listFiles()?.firstOrNull { dir ->
                    dir.resolve("lib").listFiles()?.any { it.name.startsWith("libclang.") } == true
                    || dir.resolve("bin/libclang.dll").isFile
                }
            if (System.getenv("LIBCLANG_PATH").isNullOrBlank() && llvm != null) {
                val libraryDir = if (llvm.resolve("bin/libclang.dll").isFile) "bin" else "lib"
                spec.environment("LIBCLANG_PATH", llvm.resolve(libraryDir).absolutePath)
            }
            spec.environment("MEOWZ_FFI_BUNDLE", prepareMeowz.get().bundleDirectory.get().asFile.absolutePath)
        }
    }
}

tasks.matching { it.name.startsWith("cargoBuild") }.configureEach {
    dependsOn(prepareMeowz)
    inputs.dir(prepareMeowz.flatMap { it.bundleDirectory })
    inputs.property("withZeroTier", withZeroTier)
    doFirst {
        check(withZeroTier || privateRustTierTrial) { "MeowZ provides an Android Full native archive only." }
    }
}

tasks.whenTaskAdded {
    when (name) {
        "mergeDebugJniLibFolders", "mergeReleaseJniLibFolders" -> {
            dependsOn("cargoBuild", prepareMeowz)
            inputs.dir(layout.buildDirectory.dir("rustJniLibs/android"))
        }
    }
}

tasks.register<Exec>("cargoClean") {
    executable("cargo")
    args("clean")
    workingDir("$projectDir/${cargo.module}")
}
tasks.named("clean").configure { dependsOn("cargoClean") }

dependencies {
    api(project(":core-contract"))
    api(project(":rusttier-perapp"))
    api(libs.androidx.core.ktx)
    api(libs.androidx.lifecycle.livedata.core.ktx)
    api(libs.androidx.preference)
    api(libs.androidx.room.runtime)
    api(libs.androidx.work.multiprocess)
    api(libs.androidx.work.runtime.ktx)
    api(libs.kotlinx.coroutines.android)
    api(libs.material)
    api(libs.timber)
    // The engine's Clash-compatible API client lives here (see api/MeowApi.kt).
    // `api` rather than `implementation` because :mobile consumes the DTOs directly.
    api(libs.okhttp)
    api(libs.kotlinx.serialization.json)
    implementation("org.snakeyaml:snakeyaml-engine:2.9")
    coreLibraryDesugaring(libs.desugar)
    ksp(libs.androidx.room.compiler)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit.ktx)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.androidx.test.runner)
}
