import groovy.json.JsonSlurper
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

abstract class PrepareMeowzAndroidBundle : DefaultTask() {
    @get:Input abstract val releaseTag: Property<String>
    @get:Input abstract val archiveSha256: Property<String>
    @get:Input abstract val arm64Preview: Property<Boolean>
    @get:Input @get:Optional abstract val kernelCommit: Property<String>
    @get:Input @get:Optional abstract val sourceBundleAbi: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val localArchive: RegularFileProperty

    @get:OutputDirectory abstract val bundleDirectory: DirectoryProperty

    @get:Inject protected abstract val fileSystem: FileSystemOperations
    @get:Inject protected abstract val processes: ExecOperations

    @TaskAction
    fun prepare() {
        val tag = releaseTag.get()
        val preview = arm64Preview.get()
        val sourceAbi = sourceBundleAbi.orNull
        val singleAbi = preview || sourceAbi != null
        val suffix = if (preview) "full-arm64.zip" else "full.zip"
        val asset = "meowz-android-ffi-$tag-$suffix"
        val local = localArchive.asFile.orNull
        require(!singleAbi || local != null) { "An exact local Core single-ABI archive is required" }
        val libraries = if (singleAbi) listOf(sourceAbi ?: "arm64-v8a") else listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        val required = bundleFiles + libraries.map { "jniLibs/$it/libmeowz_ffi.so" } +
            if (singleAbi) listOf("include/meowz_scoped_dns_ffi.h") else emptyList()
        val work = Files.createTempDirectory(temporaryDir.toPath(), "bundle-").toFile()
        try {
            val archive = when {
                local == null -> work.resolve(asset).also { download(tag, asset, it) }
                preview -> local.copyTo(work.resolve(asset))
                else -> local
            }
            val actual = sha256(archive)
            check(actual == archiveSha256.get()) {
                "$asset failed SHA-256 verification. Expected ${archiveSha256.get()}, got $actual."
            }

            val extracted = work.resolve("extracted")
            ZipFile(archive).use { zip ->
                if (singleAbi) {
                    val entries = zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toList()
                    check(entries.sorted() == required.sorted()) { "Unexpected MeowZ single-ABI source bundle entries" }
                }
                for (path in required) {
                    val entry = zip.getEntry(path)?.takeUnless { it.isDirectory }
                        ?: throw GradleException("$asset is missing $path")
                    val destination = extracted.resolve(path)
                    destination.parentFile.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        destination.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
            if (singleAbi) {
                val commit = kernelCommit.get()
                val manifest = JsonSlurper().parse(extracted.resolve("manifest.json")) as Map<*, *>
                check(commit.matches(Regex("[0-9a-f]{40}")) && manifest["kernel_commit"] == commit &&
                    manifest["kernel_version"] == tag.removePrefix("v") && manifest["variant"] == "full" &&
                    manifest["abis"] == libraries && manifest["libraries"] == mapOf(
                        libraries.single() to sha256(extracted.resolve("jniLibs/${libraries.single()}/libmeowz_ffi.so")),
                    )
                ) { "MeowZ single-ABI bundle identity or library digest does not match the pin" }
            }
            fileSystem.sync {
                from(extracted)
                into(bundleDirectory)
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream(), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun download(tag: String, asset: String, destination: File) {
        processes.exec {
            commandLine(
                "curl", "--fail", "--silent", "--show-error", "--location",
                "--proto", "=https", "--connect-timeout", "15", "--max-time", "120",
                "--output", destination.absolutePath,
                "https://github.com/BryanHeBY/MeowZ/releases/download/$tag/$asset",
            )
        }
    }

    private companion object {
        val bundleFiles = listOf(
            "manifest.json",
            "include/meowz_ffi.h",
            "include/meowz_zerotier.h",
            "licenses/MeowZ.txt",
            "licenses/Android-adapter.txt",
            "licenses/LICENSE-MPL.txt",
            "licenses/LICENSE.http-client.txt",
            "licenses/LICENSE.prometheus.txt",
        )
    }
}
