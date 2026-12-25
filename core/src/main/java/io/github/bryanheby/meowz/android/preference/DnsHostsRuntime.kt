package io.github.bryanheby.meowz.android.preference

import io.github.bryanheby.meowz.android.core.MeowzAndroidCore

object DnsHostsRuntime {
    fun apply(yaml: String, override: DnsHostsOverride, builtinDns: Boolean = false): String =
        if (override == DnsHostsOverride()) yaml
        else MeowzAndroidCore.nativeOverrideDnsHosts(yaml, override.toJson().toString(), builtinDns)

    /** Editable rows are exact DNS names and literal addresses, one pair per line. */
    fun parseRows(text: String): Map<String, String>? = DnsHostsParser.parseRows(text)
}
