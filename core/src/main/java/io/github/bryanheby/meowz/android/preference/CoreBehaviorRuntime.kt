package io.github.bryanheby.meowz.android.preference

import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Adapter for the runtime copy, to be called after scope merging and before loading. */
object CoreBehaviorRuntime {
    fun apply(yaml: String, override: CoreBehaviorOverride): String {
        if (override == CoreBehaviorOverride()) return yaml
        val options = JsonObject(buildMap {
            override.unifiedDelay?.let { put("unifiedDelay", JsonPrimitive(it)) }
            override.tcpConcurrent?.let { put("tcpConcurrent", JsonPrimitive(it)) }
            override.findProcessMode?.let { put("findProcessMode", JsonPrimitive(it.wire)) }
            override.logLevel?.let { put("logLevel", JsonPrimitive(it.wire)) }
        })
        return MeowzAndroidCore.nativeOverrideCoreBehavior(yaml, options.toString())
    }

    /** The profile's startup values before saved overrides. Performs no provider or DNS I/O. */
    fun preview(yaml: String): ProfileOverrideValues? {
        val result = MeowzAndroidCore.nativePreviewProfileOverrides(yaml) ?: return null
        return ProfileOverrideValues.parseJson(result)
    }
}
