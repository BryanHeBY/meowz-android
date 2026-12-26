package io.github.bryanheby.meowz.android.contract

import java.net.InetAddress
import kotlinx.serialization.Serializable

/** Persist names, never transient addresses or kernel interface indices. */
@Serializable
data class KsuLanSelection(
    val name: String,
    val sources: List<String> = emptyList(),
)

/** One runtime observation. A selected interface need not be present or active. */
@Serializable
data class KsuLanInterface(
    val name: String,
    val kind: String = "other",
    val index: Int = 0,
    val addresses: List<String> = emptyList(),
    val listening: List<String> = emptyList(),
    val forwarding: Boolean = false,
    val explicitError: String = "",
    val forwardError: String = "",
)

enum class KsuLanMode { EXPLICIT, FORWARD }

data class KsuLanPolicy(
    val enabled: Boolean,
    val interfaces: List<KsuLanSelection>,
) {
    /** The daemon sorts interface and source lists and compresses IPv6 literals. */
    fun matches(other: KsuLanPolicy): Boolean =
        enabled == other.enabled && selectionKeys() == other.selectionKeys()

    private fun selectionKeys() = interfaces.sortedBy { it.name }.map { selection ->
        selection.name to selection.sources.map { raw ->
            val ip = raw.substringBefore('/')
            if (':' in ip && ip.all { it in "0123456789abcdefABCDEF:" }) {
                val address = runCatching { InetAddress.getByName(ip).hostAddress }.getOrNull()
                if (address != null) "$address/${raw.substringAfter('/')}" else raw
            } else raw
        }.toSet()
    }
}

data class KsuLanSnapshot(
    val explicit: KsuLanPolicy,
    val forward: KsuLanPolicy,
    val interfaces: List<KsuLanInterface>,
    val configuredMixedPort: Int,
    val binding: Long,
) {
    fun policy(mode: KsuLanMode): KsuLanPolicy = when (mode) {
        KsuLanMode.EXPLICIT -> explicit
        KsuLanMode.FORWARD -> forward
    }
}
