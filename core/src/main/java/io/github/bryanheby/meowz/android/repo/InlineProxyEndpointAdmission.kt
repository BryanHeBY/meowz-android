package io.github.bryanheby.meowz.android.repo

import okhttp3.HttpUrl
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.exceptions.YamlEngineException

/** Checks inline endpoints without resolving or dialing them. Providers stay lazy. */
internal object InlineProxyEndpointAdmission {
    private val requiredEndpointTypes = setOf("socks5", "http")
    private val settings = LoadSettings.builder()
        .setLabel("MeowZ configuration")
        .setUseMarks(false)
        .setCodePointLimit(8 * 1024 * 1024)
        .build()

    fun error(yaml: String): String? {
        val root = try {
            Load(settings).loadFromString(yaml) as? Map<*, *>
        } catch (_: YamlEngineException) {
            return "The endpoint configuration could not be read."
        } ?: return "The configuration must be a YAML mapping."
        val proxies = root["proxies"] as? List<*> ?: return null
        proxies.forEachIndexed { index, row ->
            val proxy = row as? Map<*, *> ?: return@forEachIndexed
            // The core's YAML loader owns merge semantics. A locally declared
            // endpoint still needs checking when inherited keys are also present.
            val requiresEndpoint = !proxy.containsKey("<<") &&
                (proxy["type"] as? String)?.let(requiredEndpointTypes::contains) == true
            if (requiresEndpoint || proxy.containsKey("server")) {
                val host = proxy["server"] as? String
                if (host == null || !dialableHost(host)) {
                    return "Proxy ${index + 1}: enter a host name or IP address."
                }
            }
            if (requiresEndpoint || proxy.containsKey("port")) {
                val port = proxy["port"]?.toString()?.toIntOrNull() ?: 0
                if (port !in 1..65535) {
                    return "Proxy ${index + 1}: enter a port from 1 to 65535."
                }
            }
        }
        return null
    }

    private fun dialableHost(host: String): Boolean {
        if (host.isEmpty() || host.any { it.isWhitespace() || it.isISOControl() || it in "/\\?#@%" }) {
            return false
        }
        if (host.contains('.') && host.all { it == '.' || it in '0'..'9' }) {
            val octets = host.split('.')
            return octets.size == 4 && octets.all { (it.toIntOrNull() ?: -1) in 0..255 }
        }
        // HttpUrl's host parser canonicalizes names and IPv6 literals locally.
        return try {
            HttpUrl.Builder().scheme("http").host(host)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
