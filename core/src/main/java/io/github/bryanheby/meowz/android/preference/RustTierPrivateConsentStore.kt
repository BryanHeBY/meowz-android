package io.github.bryanheby.meowz.android.preference

import io.github.bryanheby.meowz.android.Core
import io.github.bryanheby.meowz.android.bg.RustTierPrivateNamespace
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/** App-private, no-backup selection. Only the UI process writes; :vpn always reads afresh. */
internal class RustTierPrivateConsentStore(private val file: File) {
    sealed interface Saved {
        data object Absent : Saved
        data object Invalid : Saved
        data class Revoked(val generation: Long) : Saved
        data class Granted(
            val generation: Long,
            val nonce: UUID,
            val selectedProfile: Long,
            val selectionDigest: String,
            val network: String,
            val scopes: List<String>,
        ) : Saved
    }

    fun load(): Saved = try {
        val bytes = file.inputStream().use { input ->
            val buffer = ByteArray(MAX_RECORD + 1)
            var count = 0
            while (count < buffer.size) {
                val size = input.read(buffer, count, buffer.size - count)
                if (size < 0) break
                count += size
            }
            buffer.copyOf(count)
        }
        if (bytes.size > MAX_RECORD) Saved.Invalid else parse(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: FileNotFoundException) {
        // Distinguish genuine absence from a directory or inaccessible path.
        if (file.exists() || file.parentFile?.isDirectory != true) Saved.Invalid else Saved.Absent
    } catch (_: IOException) {
        Saved.Invalid
    } catch (_: IllegalArgumentException) {
        Saved.Invalid
    }

    /** Called only after a deliberate user choice for the exact local selection and scope. */
    @Synchronized
    fun approve(selectedProfile: Long, selectionDigest: String, network: String, scopes: List<String>): Saved.Granted {
        val grant = Saved.Granted(
            nextGeneration(), UUID.randomUUID(), selectedProfile, selectionDigest,
            network.lowercase(), scopes.distinct().sorted(),
        )
        require(valid(grant))
        write(listOf("v1", "grant", grant.generation, grant.nonce, grant.selectedProfile, grant.selectionDigest, grant.network)
            .plus(grant.scopes).joinToString("\n", postfix = "\n"))
        return grant
    }

    /** A tombstone invalidates a persisted grant even after a process restart. */
    @Synchronized
    fun revoke(): Saved.Revoked {
        val revoked = Saved.Revoked(nextGeneration())
        write("v1\nrevoked\n${revoked.generation}\n")
        return revoked
    }

    private fun nextGeneration(): Long = when (val old = load()) {
        is Saved.Granted -> Math.addExact(old.generation, 1)
        is Saved.Revoked -> Math.addExact(old.generation, 1)
        Saved.Absent, Saved.Invalid -> 1
    }

    private fun write(value: String) {
        val parent = checkNotNull(file.parentFile)
        val tmp = File.createTempFile("rt-consent-", ".tmp", parent)
        try {
            tmp.outputStream().use { stream ->
                stream.write(value.encodeToByteArray())
                stream.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("Could not save RustTier consent")
        } finally {
            tmp.delete()
        }
    }

    private fun parse(value: String): Saved {
        if (!value.endsWith('\n')) return Saved.Invalid
        val fields = value.dropLast(1).split('\n')
        if (fields.size < 3 || fields[0] != "v1") return Saved.Invalid
        val generation = fields[2].toLongOrNull()?.takeIf { it > 0 } ?: return Saved.Invalid
        return when {
            fields[1] == "revoked" && fields.size == 3 -> Saved.Revoked(generation)
            fields[1] == "grant" && fields.size in 8..(7 + MAX_SCOPES) -> {
                val uuid = try { UUID.fromString(fields[3]) } catch (_: IllegalArgumentException) { return Saved.Invalid }
                if (fields[3] != uuid.toString()) return Saved.Invalid
                val profile = fields[4].toLongOrNull() ?: return Saved.Invalid
                Saved.Granted(generation, uuid, profile, fields[5], fields[6], fields.drop(7))
                    .takeIf(::valid) ?: Saved.Invalid
            }
            else -> Saved.Invalid
        }
    }

    private fun valid(grant: Saved.Granted): Boolean =
        grant.selectedProfile > 0 && digestRegex.matches(grant.selectionDigest) &&
            grant.network.matches(networkRegex) && grant.network.any { it != '0' } &&
            grant.scopes.size in 1..MAX_SCOPES && grant.scopes == grant.scopes.distinct().sorted() &&
            grant.scopes.all(::restrictedIpv4Scope)

    companion object {
        private const val MAX_RECORD = 4096
        private const val MAX_SCOPES = 16
        private val networkRegex = Regex("[0-9a-f]{16}")
        private val digestRegex = Regex("[0-9a-f]{64}")
        private val octet = Regex("0|[1-9][0-9]{0,2}")

        val default by lazy {
            val owner = Core.deviceStorage.createDeviceProtectedStorageContext()
            val authority = RustTierPrivateNamespace.authorityDirectory(owner.noBackupFilesDir)
            RustTierPrivateConsentStore(File(authority, "rusttier-private-consent"))
        }

        fun selectionDigest(yaml: String): String =
            MessageDigest.getInstance("SHA-256").digest(yaml.encodeToByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }

        internal fun reviewableScope(networkId: String, cidrs: List<String>): Pair<String, List<String>> {
            val network = networkId.trim().lowercase(java.util.Locale.ROOT)
            val scope = cidrs.map(String::trim).sorted()
            require(network.matches(networkRegex) && network.any { it != '0' }) {
                "RustTier needs a nonzero 16-digit network ID"
            }
            require(scope.size in 1..MAX_SCOPES && scope.size == scope.distinct().size &&
                scope.all(::restrictedIpv4Scope)
            ) { "RustTier needs explicit, unique private IPv4 network prefixes" }
            return network to java.util.Collections.unmodifiableList(scope)
        }

        /** First production slice: RFC1918 only; no resolver or route conflicts implied. */
        private fun restrictedIpv4Scope(cidr: String): Boolean {
            val split = cidr.split('/')
            if (split.size != 2 || !octet.matches(split[1])) return false
            val prefix = split[1].toIntOrNull()?.takeIf { it in 8..32 } ?: return false
            val parts = split[0].split('.')
            if (parts.size != 4 || parts.any { !octet.matches(it) || it.toInt() > 255 }) return false
            val address = parts.fold(0L) { result, part -> (result shl 8) + part.toInt() }
            val hostMask = (1L shl (32 - prefix)) - 1
            if (address and hostMask != 0L) return false
            val start = address
            val end = address or hostMask
            fun inRange(first: Long, last: Long) = start >= first && end <= last
            val allowed = inRange(0x0a000000L, 0x0affffffL) ||
                inRange(0xac100000L, 0xac1fffffL) ||
                inRange(0xc0a80000L, 0xc0a8ffffL)
            return allowed && (end < 0xac130000L || start > 0xac130003L) // app's fixed TUN gateway
        }
    }
}
