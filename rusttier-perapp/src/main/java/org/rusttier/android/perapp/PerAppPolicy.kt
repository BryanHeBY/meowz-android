// Pure-Kotlin per-app routing policy model shared by RustTier clients and external hosts.
package org.rusttier.android.perapp

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

class PerAppPolicyException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Canonical routing mode persisted by clients and enforced by the KSU daemon. */
enum class PerAppMode(val key: String) {
    /** Route all UIDs/apps through RustTier. */
    All("all"),

    /** Route only selected packages through RustTier. */
    Allow("allow"),

    /** Route all apps except selected packages through RustTier. */
    Exclude("exclude");

    companion object {
        fun fromKey(raw: String?): PerAppMode? =
            entries.firstOrNull { it.key == raw?.trim()?.lowercase() }
    }
}

/** Two-way UI selection mode for the per-app proxy picker. */
enum class PerAppSelectionMode {
    Proxy,
    Bypass,
}

/** Validated per-app routing configuration using package names as the durable source of truth. */
data class PerAppPolicy(
    val mode: PerAppMode = PerAppMode.All,
    val packages: Set<String> = emptySet(),
    val includeRoot: Boolean = false,
    val allUsers: Boolean = true,
) {
    fun normalized(): PerAppPolicy {
        require(packages.size <= MAX_PACKAGES) { "At most $MAX_PACKAGES packages are supported" }
        val clean = packages.asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .onEach { require(isValidPackageName(it)) { "Invalid package name: $it" } }
            .toSortedSet()
        return if (mode == PerAppMode.All) {
            copy(packages = emptySet())
        } else {
            copy(packages = clean)
        }
    }

    /** Convert a canonical policy into the two-way UI toggle (empty All defaults to Proxy). */
    fun toUiSelectionMode(): PerAppSelectionMode = when (mode) {
        PerAppMode.Exclude -> PerAppSelectionMode.Bypass
        PerAppMode.All, PerAppMode.Allow -> PerAppSelectionMode.Proxy
    }

    fun toJson(): JSONObject {
        val canonical = normalized()
        val array = JSONArray()
        canonical.packages.forEach(array::put)
        return JSONObject()
            .put("mode", canonical.mode.key)
            .put("packages", array)
            .put("includeRoot", canonical.includeRoot)
            .put("allUsers", canonical.allUsers)
    }

    companion object {
        const val MAX_PACKAGES = 4096
        const val MAX_PACKAGE_NAME_LEN = 255

        fun isValidPackageName(value: String): Boolean =
            value.isNotEmpty() &&
                value.length <= MAX_PACKAGE_NAME_LEN &&
                value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '.' }

        /**
         * Build a canonical policy from the two-way UI controls.
         *
         * An empty package selection always disables per-app filtering (`PerAppMode.All`)
         * so all apps continue to use RustTier.
         */
        fun fromUiSelection(
            selectionMode: PerAppSelectionMode,
            packages: Set<String>,
            includeRoot: Boolean = false,
            allUsers: Boolean = true,
        ): PerAppPolicy {
            if (packages.isEmpty()) {
                return PerAppPolicy(
                    mode = PerAppMode.All,
                    packages = emptySet(),
                    includeRoot = includeRoot,
                    allUsers = allUsers,
                )
            }
            val mode = when (selectionMode) {
                PerAppSelectionMode.Proxy -> PerAppMode.Allow
                PerAppSelectionMode.Bypass -> PerAppMode.Exclude
            }
            return PerAppPolicy(mode, packages, includeRoot, allUsers).normalized()
        }

        fun fromJsonStrict(json: JSONObject): PerAppPolicy {
            if (!json.has("mode") || json.isNull("mode")) {
                throw PerAppPolicyException("Missing per-app routing mode")
            }
            val rawMode = json.opt("mode") as? String
                ?: throw PerAppPolicyException("Per-app routing mode must be a string")
            val mode = PerAppMode.fromKey(rawMode)
                ?: throw PerAppPolicyException("Unknown per-app routing mode: $rawMode")

            val parsed = LinkedHashSet<String>()
            // Missing All is compatible with old writers. Restricted modes always wrote an array.
            if (mode != PerAppMode.All || json.has("packages")) {
                val rawPackages = json.opt("packages") as? JSONArray
                    ?: throw PerAppPolicyException("Per-app packages must be a JSON array")
                if (rawPackages.length() > MAX_PACKAGES) {
                    throw PerAppPolicyException("Per-app package list exceeds limit of $MAX_PACKAGES")
                }
                for (index in 0 until rawPackages.length()) {
                    val entry = rawPackages.opt(index) as? String
                        ?: throw PerAppPolicyException("Per-app package entry at index $index must be a string")
                    val pkg = entry.trim()
                    if (!isValidPackageName(pkg)) {
                        throw PerAppPolicyException("Invalid per-app package name: $pkg")
                    }
                    parsed.add(pkg)
                }
            }

            val includeRoot = if (json.has("includeRoot") && !json.isNull("includeRoot")) {
                json.opt("includeRoot") as? Boolean
                    ?: throw PerAppPolicyException("Per-app includeRoot must be a boolean")
            } else {
                false
            }
            val allUsers = if (json.has("allUsers") && !json.isNull("allUsers")) {
                json.opt("allUsers") as? Boolean
                    ?: throw PerAppPolicyException("Per-app allUsers must be a boolean")
            } else {
                true
            }
            return PerAppPolicy(
                mode = mode,
                packages = parsed,
                includeRoot = includeRoot,
                allUsers = allUsers,
            ).normalized()
        }

        fun fromJson(json: JSONObject): PerAppPolicy {
            val mode = PerAppMode.fromKey(json.optString("mode")) ?: PerAppMode.All
            val rawPackages = json.optJSONArray("packages")
            val parsed = LinkedHashSet<String>()
            if (rawPackages != null) {
                for (index in 0 until rawPackages.length()) {
                    val pkg = rawPackages.optString(index).trim()
                    if (isValidPackageName(pkg)) {
                        parsed.add(pkg)
                    }
                }
            }
            return PerAppPolicy(
                mode = mode,
                packages = parsed,
                includeRoot = json.optBoolean("includeRoot", false),
                allUsers = json.optBoolean("allUsers", true),
            ).normalized()
        }
    }
}
