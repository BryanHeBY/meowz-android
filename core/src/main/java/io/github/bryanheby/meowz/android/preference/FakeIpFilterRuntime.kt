package io.github.bryanheby.meowz.android.preference

import io.github.bryanheby.meowz.android.core.MeowzAndroidCore

object FakeIpFilterRuntime {
    fun apply(yaml: String, override: FakeIpFilterOverride, builtinDns: Boolean = false): String =
        if (override == FakeIpFilterOverride()) yaml
        else MeowzAndroidCore.nativeOverrideFakeIpFilter(yaml, override.toJson().toString(), builtinDns)

    /** Exact DNS names, and +. suffix patterns including the base name. */
    fun parsePatterns(text: String): List<String>? = FakeIpFilterParser.parsePatterns(text)
}
