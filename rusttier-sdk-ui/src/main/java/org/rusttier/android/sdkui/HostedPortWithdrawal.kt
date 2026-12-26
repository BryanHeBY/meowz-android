package org.rusttier.android.sdkui

import org.rusttier.android.HostedPortControlState
import org.rusttier.android.HostedPortPreferenceStore
import java.io.File
import java.io.IOException

/** A default Disabled read is also returned for an unrelated draft or a lost reader. */
private fun HostedPortForwardingRuntimeSnapshot.installationKey(): String? {
    val network = activeNetworkId?.toULongOrNull(16) ?: return null
    if (runId.isNullOrBlank() || runId.length > 128 || (ownerAttachment ?: 0) <= 0 ||
        (installation ?: 0) <= 0 || (activeConfigurationGeneration ?: 0) <= 0 ||
        (readback.authorizationGeneration ?: 0) <= 0
    ) return null
    return listOf(network, ownerAttachment, installation, activeConfigurationGeneration,
        readback.authorizationGeneration, runId).joinToString(":")
}

internal fun HostedPortForwardingRuntimeSnapshot.matches(preference: HostedPortPreferenceStore.Snapshot): Boolean {
    val desired = preference.desired ?: return false
    return preference.issue == null && preferenceRevision == preference.revision &&
        desired.network.toULong() == activeNetworkId?.toULongOrNull(16) &&
        desired.configurationGeneration == activeConfigurationGeneration && installationKey() != null
}

/**
 * Keep evidence of the last installation even across a disconnect before an Off command.
 * Only the host process writes this file. The lock also covers overlapping page lifetimes.
 * A pending marker is written before calling Binder. It takes effect only when the exact
 * successor revision has actually been saved as Off, including if the command reply is lost.
 */
internal class HostedPortWithdrawal(private val file: File?) {
    private data class Record(val revision: Long, val pending: Boolean, val installation: String?)
    private var memory: Record? = null

    fun observe(
        preference: HostedPortPreferenceStore.Snapshot,
        runtime: HostedPortForwardingRuntimeSnapshot,
        disabling: Boolean = false,
    ): Boolean = synchronized(lock) {
        val revision = preference.revision
        if (preference.issue != null) return@synchronized true
        try {
            val previous = read()
            if (preference.desired != null) {
                if (previous != null && previous.revision > revision) return@synchronized false
                val same = previous?.takeIf { it.revision == revision }
                val observed = runtime.takeIf { it.matches(preference) }?.installationKey()
                // A late poll cannot transfer an in-flight command to a different installation.
                if (same?.pending == true && !disabling) return@synchronized false
                val next = Record(revision, disabling, observed ?: same?.installation)
                if ((next.pending || observed != null) && next != previous) write(next)
                return@synchronized false
            }
            if (previous?.pending != true || previous.revision != revision - 1) return@synchronized false
            val withdrawn = runtime.readback.state == HostedPortControlState.Withdrawn ||
                runtime.readback.state == HostedPortControlState.Disabled
            if (!withdrawn || runtime.preferenceRevision != revision || previous.installation == null ||
                runtime.installationKey() != previous.installation
            ) return@synchronized true
            write(Record(revision, false, null))
            false
        } catch (_: IOException) {
            // A receipt failure must never stop the user from revoking the actual preference.
            true
        } catch (_: SecurityException) {
            true
        }
    }

    private fun read(): Record? {
        val source = file ?: return memory
        if (!source.exists()) return memory
        if (source.length() !in 1..1024) throw IOException()
        val parts = source.readText().split('\t', limit = 4)
        if (parts.size != 4 || parts[0] != "v1") throw IOException()
        val revision = parts[1].toLongOrNull()?.takeIf { it > 0 } ?: throw IOException()
        val pending = parts[2].toBooleanStrictOrNull() ?: throw IOException()
        val disk = Record(revision, pending, parts[3].ifEmpty { null })
        return memory?.takeIf { it.pending && it.revision >= revision } ?: disk
    }

    private fun write(record: Record) {
        val target = file ?: run { memory = record; return }
        // Keep displaying a pending withdrawal even if storage fills during the revocation.
        if (record.pending) memory = record
        val temp = File.createTempFile("port-withdrawal-", ".tmp", target.absoluteFile.parentFile)
        try {
            temp.outputStream().use { out ->
                val value = listOf("v1", record.revision, record.pending, record.installation.orEmpty())
                out.write(value.joinToString("\t").toByteArray())
                out.fd.sync()
            }
            if (!temp.renameTo(target)) throw IOException()
            memory = null
        } finally {
            temp.delete()
        }
    }

    private companion object {
        val lock = Any()
    }
}
