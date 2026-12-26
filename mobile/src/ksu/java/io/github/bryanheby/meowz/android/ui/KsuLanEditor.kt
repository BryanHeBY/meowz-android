package io.github.bryanheby.meowz.android.ui

import androidx.annotation.StringRes
import io.github.bryanheby.meowz.android.R
import io.github.bryanheby.meowz.android.contract.KsuDaemonSnapshot
import io.github.bryanheby.meowz.android.contract.KsuLanInterface
import io.github.bryanheby.meowz.android.contract.KsuLanMode
import io.github.bryanheby.meowz.android.contract.KsuLanPolicy
import io.github.bryanheby.meowz.android.contract.KsuLanSelection
import io.github.bryanheby.meowz.android.contract.KsuProxyMode
import java.net.Inet6Address
import java.net.InetAddress

/** An editor holds the exact revision it opened with. Polls may update interface
 * addresses, but never overwrite drafts or turn an absent device into a wildcard. */
internal data class KsuLanEditor(
    val base: KsuDaemonSnapshot,
    val mode: KsuLanMode,
    val enable: Boolean,
    val selected: Map<String, String> = base.lan?.policy(mode)?.interfaces.orEmpty()
        .associate { it.name to it.sources.joinToString(", ") },
    private val unchecked: Map<String, String> = emptyMap(),
) {
    // Rechecking a box must not accidentally widen the saved source allowlist.
    fun edit(name: String, text: String?): KsuLanEditor {
        if (text == null) {
            val prior = selected[name] ?: return this
            return copy(selected = selected - name, unchecked = unchecked + (name to prior))
        }
        val input = if (name in selected) text else unchecked[name] ?: text
        return copy(selected = selected + (name to input), unchecked = unchecked - name)
    }

    fun candidate(): KsuLanPolicy? {
        if (enable && selected.isEmpty()) return null
        if (enable && mode == KsuLanMode.FORWARD && base.desiredMode != KsuProxyMode.TPROXY) return null
        return KsuLanPolicy(
            enabled = enable,
            interfaces = selected.map { (name, input) ->
                if (!ksuValidInterfaceName(name)) return null
                KsuLanSelection(name, ksuParseSources(input) ?: return null)
            },
        )
    }
}

private val interfaceName = Regex("[a-zA-Z0-9_.][a-zA-Z0-9_.-]{0,14}")

internal fun ksuValidInterfaceName(name: String) = name !in setOf(".", "..", "lo", "mz0") && interfaceName.matches(name)

internal fun ksuParseSources(input: String): List<String>? {
    if (input.isBlank()) return emptyList()
    // Never drop invalid members. An empty list has meaningful access semantics.
    val values = input.split(',', '，', '\n').map(String::trim)
    return values.map { sourceNetwork(it) ?: return null }.distinct()
}

// Mirror ipnet::IpNet.trunc(). The same network is previewed, sent and checked
// against the daemon response, including non-byte-aligned IPv6 prefixes.
private fun sourceNetwork(text: String): String? {
    val ip = text.substringBefore('/')
    val prefixText = text.substringAfter('/', "")
    val prefix = prefixText.toIntOrNull()?.takeIf { it.toString() == prefixText } ?: return null
    val address = if (':' in ip) {
        // Allow numeric IPv6 literals only. No scope or host lookup is permitted.
        if (ip.any { it !in "0123456789abcdefABCDEF:" }) return null
        (runCatching { InetAddress.getByName(ip) }.getOrNull() as? Inet6Address)?.address ?: return null
    } else {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        ByteArray(4) { index ->
            val part = parts[index]
            val n = part.toIntOrNull()?.takeIf { it.toString() == part && it in 0..255 } ?: return null
            n.toByte()
        }
    }
    if (prefix !in 1..address.size * 8) return null
    var changed = false
    for (index in address.indices) {
        val bits = (prefix - index * 8).coerceIn(0, 8)
        val masked = (address[index].toInt() and (0xff shl (8 - bits))).toByte()
        if (masked != address[index]) changed = true
        address[index] = masked
    }
    val network = InetAddress.getByAddress(address)
    if (network.isLoopbackAddress || network.isAnyLocalAddress || network.isMulticastAddress) return null
    return if (!changed) text else "${network.hostAddress}/$prefix"
}

internal fun KsuLanInterface.errorFor(mode: KsuLanMode): String =
    if (mode == KsuLanMode.FORWARD) forwardError else explicitError

@StringRes
internal fun ksuLanErrorRes(code: String): Int? = when (code) {
    "" -> null
    "unsupported_mode" -> R.string.ksu_lan_deny_mode
    "unsupported_interface" -> R.string.ksu_lan_bad_interface
    "waiting_interface" -> R.string.ksu_lan_unavailable
    "not_running" -> R.string.ksu_lan_no_engine
    "bind_failed" -> R.string.ksu_lan_bind_failed
    "firewall_failed" -> R.string.ksu_lan_no_firewall
    "waiting_address" -> R.string.ksu_lan_no_address
    "unsupported_family" -> R.string.ksu_lan_family
    "selection_required" -> R.string.ksu_lan_needs_selection
    else -> R.string.ksu_lan_missing_receipt
}

@StringRes
internal fun KsuLanInterface.kindLabel() = when (kind) {
    "lxc" -> R.string.ksu_lan_if_lxc
    "wifi" -> R.string.ksu_lan_if_wifi
    "hotspot" -> R.string.ksu_lan_if_hotspot
    "rt" -> R.string.ksu_lan_if_rt
    "mobile" -> R.string.ksu_lan_if_mobile
    else -> R.string.ksu_lan_if_other
}
