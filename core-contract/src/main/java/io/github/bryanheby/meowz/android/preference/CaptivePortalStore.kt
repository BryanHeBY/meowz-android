package io.github.bryanheby.meowz.android.preference

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * Settings' captive-portal bypass configuration, replayed into every engine
 * start and VPN establish.
 *
 * Rules are opt-in. Missing or unreadable settings leave existing VPN behavior intact.
 *
 * Same constraint as [RouteModeStore] and [PerAppConfigStore]: the UI process
 * writes and `:vpn` reads fresh on every start, so it lives in a small file
 * under the app's no-backup directory rather than SharedPreferences.
 *
 * Wire layout:
 * - Line 1: `"on"` or `"off"` (only an explicit on token enables the feature).
 * - Remaining lines: normalized custom rules (`example.com` or `+.example.com`),
 *   one per line.
 */
data class CaptivePortalConfig(
    val enabled: Boolean = false,
    val customDomains: List<String> = emptyList(),
) {
    /** An empty value leaves the native config and its hot DNS updates unchanged. */
    fun runtimeRules(): String =
        if (enabled) (BUILTIN_CAPTIVE_PORTAL_DOMAINS + customDomains).distinct().joinToString("\n") else ""
}

/**
 * Built-in captive-portal and China-reachable OEM connectivity-check domains
 * sent with the next engine start.
 */
val BUILTIN_CAPTIVE_PORTAL_DOMAINS: List<String> = listOf(
    "+.wiwide.com",
    "+.wiwide.net",
    "auth.wis.ruijie.com.cn",
    "wifi.vivo.com.cn",
    "wifi.vivo.com",
    "connectivitycheck.vivo.com.cn",
    "conn1.oppomobile.com",
    "conn2.oppomobile.com",
    "conn1.coloros.com",
    "conn2.coloros.com",
    "conn3.coloros.com",
    "conn4.coloros.com",
    "conn5.coloros.com",
    "connect.rom.miui.com",
    "connectivitycheck.platform.hicloud.com",
    "connectivitycheck.platform.hihonorcloud.com",
    "connectivity.samsung.com.cn",
    "captive.apple.com",
)

/**
 * Normalizes a user-supplied captive-portal bypass rule into canonical syntax:
 * - Exact host (`auth.wis.ruijie.com.cn`)
 * - Subdomain suffix (`+.wiwide.com`)
 *
 * Accepts exact hosts, wildcard suffixes (`+.host`, `*.host`, `.host`),
 * HTTP(S) URLs (`http://auth.wis.ruijie.com.cn/login`), and Clash rules
 * (`DOMAIN,host[,DIRECT]` / `DOMAIN-SUFFIX,host[,DIRECT]`). Returns `null`
 * for invalid hosts, IP literals, or unsupported rule kinds.
 */
fun normalizeCaptivePortalRule(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    val comma = trimmed.indexOf(',')
    val (candidate, includeSubdomains) = if (comma >= 0) {
        val kind = trimmed.substring(0, comma).trim()
        val rest = trimmed.substring(comma + 1)
        val payload = rest.substringBefore(',').trim()
        when {
            kind.equals("DOMAIN", ignoreCase = true) -> payload to false
            kind.equals("DOMAIN-SUFFIX", ignoreCase = true) -> payload to true
            else -> return null
        }
    } else if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        val afterScheme = trimmed.substringAfter("://")
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        val host = hostPort.substringBefore(':')
        host to false
    } else if (trimmed.startsWith("+.")) {
        trimmed.substring(2) to true
    } else if (trimmed.startsWith("*.")) {
        trimmed.substring(2) to true
    } else if (trimmed.startsWith(".")) {
        trimmed.substring(1) to true
    } else {
        trimmed to false
    }

    val host = normalizeDomainHost(candidate) ?: return null
    return if (includeSubdomains) "+.$host" else host
}

private fun normalizeDomainHost(raw: String): String? {
    val host = raw.trim().trimEnd('.')
    if (host.isEmpty() || host.length > 253 || '.' !in host) return null
    val labels = host.split('.')
    for (label in labels) {
        if (label.isEmpty() || label.length > 63) return null
        if (label.startsWith('-') || label.endsWith('-')) return null
        if (!label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }) {
            return null
        }
    }
    val tld = labels.last()
    if (!tld.any { it in 'a'..'z' || it in 'A'..'Z' }) return null
    return host.lowercase()
}

class CaptivePortalStore(private val file: File) {

    fun load(): CaptivePortalConfig = try {
        val lines = file.readLines()
        if (lines.isEmpty()) {
            CaptivePortalConfig()
        } else {
            val enabled = lines[0] == ENABLED
            val custom = lines.drop(1).mapNotNull(::normalizeCaptivePortalRule).distinct()
            CaptivePortalConfig(enabled = enabled, customDomains = custom)
        }
    } catch (_: IOException) {
        CaptivePortalConfig()
    }

    fun save(config: CaptivePortalConfig) {
        val normalized = config.customDomains.mapNotNull(::normalizeCaptivePortalRule).distinct()
        val lines = listOf(if (config.enabled) ENABLED else DISABLED) + normalized
        val tmpFile = File.createTempFile("captive-portal-", ".tmp", file.absoluteFile.parentFile)
        try {
            tmpFile.outputStream().use { output ->
                output.write(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            if (!tmpFile.renameTo(file)) throw IOException("cannot replace $file")
        } finally {
            tmpFile.delete()
        }
    }

    companion object {
        private const val ENABLED = "on"
        private const val DISABLED = "off"

        fun forContext(context: Context) =
            CaptivePortalStore(File(context.noBackupFilesDir, "captive_portal"))
    }
}
