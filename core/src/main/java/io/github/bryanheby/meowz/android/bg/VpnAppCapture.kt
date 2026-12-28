package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.repo.PerAppMode
import org.rusttier.android.perapp.PerAppMode as RustTierPerAppMode
import org.rusttier.android.perapp.PerAppPolicy

/** Android has one UID filter, while the TUN dispatcher has one policy per egress. */
internal data class VpnAppCapture(val mode: String, val packages: Set<String> = emptySet()) {
    val capturesNone get() = mode == "allow" && packages.isEmpty()

    fun permits(owner: () -> String?): Boolean = when (mode) {
        "all" -> true
        "allow" -> packages.isNotEmpty() && owner()?.let(packages::contains) == true
        "exclude" -> packages.isEmpty() || owner()?.let { it !in packages } == true
        else -> false
    }

    fun withPortalLoginBypass(enabled: Boolean, installedSystemApps: () -> Set<String>): VpnAppCapture {
        // A user's explicit allowlist wins, including an explicitly selected login app.
        if (!enabled || (mode != "all" && mode != "exclude")) return this
        val portals = installedSystemApps()
        if (portals.isEmpty()) return this
        return normalised("exclude", packages + portals)
    }

    fun union(other: VpnAppCapture): VpnAppCapture {
        if (mode == "all" || other.mode == "all") return All
        val combined = when {
            mode == "allow" && other.mode == "allow" -> VpnAppCapture("allow", packages + other.packages)
            mode == "exclude" && other.mode == "exclude" -> VpnAppCapture("exclude", packages intersect other.packages)
            mode == "exclude" -> VpnAppCapture("exclude", packages - other.packages)
            else -> VpnAppCapture("exclude", other.packages - packages)
        }
        return normalised(combined.mode, combined.packages)
    }

    companion object {
        private val All = VpnAppCapture("all")
        val None = VpnAppCapture("allow")

        fun normalised(mode: String, packages: Set<String>) = when {
            mode == "all" || (mode == "exclude" && packages.isEmpty()) -> All
            else -> VpnAppCapture(mode, packages)
        }

        fun fromClash(mode: PerAppMode, packages: Set<String>): VpnAppCapture = when {
            packages.isEmpty() -> All
            mode == PerAppMode.Proxy -> VpnAppCapture("allow", packages)
            else -> VpnAppCapture("exclude", packages)
        }

        fun fromPerAppPolicy(policy: PerAppPolicy): VpnAppCapture = when (policy.mode) {
            RustTierPerAppMode.All -> All
            RustTierPerAppMode.Allow -> VpnAppCapture("allow", policy.packages)
            RustTierPerAppMode.Exclude -> normalised("exclude", policy.packages)
        }
    }
}

/** The installed application policies and the one platform capture expression. */
internal class HostedAppPolicy(
    val configuredProxy: VpnAppCapture,
    val configuredRustTier: PerAppPolicy,
    proxyEnabled: Boolean,
    rustTierEnabled: Boolean,
) {
    val proxy = configuredProxy.takeIf { proxyEnabled }
    val rustTier = if (rustTierEnabled) VpnAppCapture.fromPerAppPolicy(configuredRustTier) else null
    val capture = (proxy ?: VpnAppCapture.None).union(rustTier ?: VpnAppCapture.None)

    // When the system default route is captured for the proxy, traffic from a
    // RustTier-only UID needs a separately protected ordinary egress.
    val needsOrdinaryDirect = proxy != null && capture != proxy

    companion object {
        /** Each surviving channel keeps its installed rules. Membership is
         * resolved again by the caller against the current UID inventory. */
        fun forTransition(
            savedProxy: VpnAppCapture,
            enableProxy: Boolean,
            enableRustTier: Boolean,
            retainedProxy: HostedAppPolicy?,
            retainedRustTier: HostedAppPolicy?,
            readRustTier: () -> PerAppPolicy,
        ): HostedAppPolicy {
            val proxy = retainedProxy?.configuredProxy ?: savedProxy
            val rustTier = when {
                !enableRustTier -> PerAppPolicy()
                retainedRustTier != null -> retainedRustTier.configuredRustTier
                else -> readRustTier()
            }
            return HostedAppPolicy(proxy, rustTier, enableProxy, enableRustTier)
        }
    }
}
