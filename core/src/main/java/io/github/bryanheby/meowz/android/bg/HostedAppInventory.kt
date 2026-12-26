package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.repo.appPolicyFingerprint
import org.rusttier.android.perapp.PerAppPolicy

internal data class HostedPackageIdentity(val uid: Int, val sharedUserId: String?)

internal data class HostedUidGroup(val uid: Int, val packages: Set<String>) {
    val representative: String get() = packages.min()
}

/** Both directions of the package/UID lookup must agree for every group member. */
internal class HostedAppInventory(
    private val packageIdentity: (String) -> HostedPackageIdentity?,
    private val packagesForUid: (Int) -> Set<String>?,
    private val excludedPackages: Set<String> = emptySet(),
    private val missingReason: (String) -> HostedAppCaptureIssue = { HostedAppCaptureIssue.MissingOrInvisible },
    private val visibleInstalledPackages: () -> Map<String, Int> = { emptyMap() },
    val userUid: Int = 0,
) {
    fun packageRecord(name: String): HostedPackageIdentity? = packageIdentity(name)?.takeIf { it.uid >= 0 }

    fun selectionIssue(name: String, record: HostedPackageIdentity?): HostedAppCaptureIssue? = when {
        name in excludedPackages -> HostedAppCaptureIssue.SelfSelection
        record == null -> missingReason(name)
        else -> null
    }

    fun group(uid: Int): HostedUidGroup? {
        if (uid < 0) return null
        val names = packagesForUid(uid)?.takeIf { it.isNotEmpty() } ?: return null
        if (names.any { it in excludedPackages }) return null
        val identities = names.map { packageRecord(it)?.takeIf { record -> record.uid == uid } ?: return null }
        val sharedUserId = identities.first().sharedUserId
        if (identities.any { it.sharedUserId != sharedUserId } || (names.size > 1) != (sharedUserId != null)) return null
        return HostedUidGroup(uid, names.toSet())
    }

    /** A hidden exclusion might share a UID with a visible app. Only prove single-package UIDs. */
    fun verifiedInstalledPackages(): Map<String, Int> = visibleInstalledPackages().filter { (name, uid) ->
        group(uid)?.packages?.singleOrNull() == name
    }
}

internal enum class HostedAppVote { Allow, Deny, Undecidable }

/** A split or unverified UID is distinct from a unanimous denial for direct fallback. */
internal fun VpnAppCapture?.vote(group: HostedUidGroup?): HostedAppVote {
    if (this == null || capturesNone) return HostedAppVote.Deny
    if (mode == "all" || (mode == "exclude" && packages.isEmpty())) return HostedAppVote.Allow
    val owners = group?.packages ?: return HostedAppVote.Undecidable
    return when {
        owners.all { permits { it } } -> HostedAppVote.Allow
        owners.none { permits { it } } -> HostedAppVote.Deny
        else -> HostedAppVote.Undecidable
    }
}

internal data class HostedInventoryCapture(
    val proxy: VpnAppCapture?,
    val rustTier: VpnAppCapture?,
    val platform: VpnAppCapture,
    val proxyIssues: Map<String, HostedAppCaptureIssue>,
    val rustTierIssues: Map<String, HostedAppCaptureIssue>,
    private val userUid: Int,
    private val bindings: Map<String, HostedUidGroup?>,
) {
    /** Unknown platform bindings are never evidence of equivalent scopes. */
    fun sameBindings(other: HostedInventoryCapture): Boolean =
        this == other && bindings.values.none { it == null }

    fun emptyScope(): HostedModeCoordinator.Failure? = when {
        proxy?.capturesNone == true -> HostedModeCoordinator.Failure(
            HostedModeCoordinator.Channel.Proxy, "vpn_proxy_app_rules_empty",
        )
        rustTier?.capturesNone == true -> HostedModeCoordinator.Failure(
            HostedModeCoordinator.Channel.RustTier, "rusttier_app_rules_empty",
        )
        else -> null
    }

    val needsOrdinaryDirect: Boolean
        get() = proxy != null && proxy.union(rustTier ?: VpnAppCapture.None) != proxy

    fun installedProxyFingerprint(configured: VpnAppCapture): String? =
        if (proxy == null || proxyIssues.isNotEmpty()) null
        else appPolicyFingerprint(configured.mode, configured.packages)

    fun installedRustTierFingerprint(configured: PerAppPolicy): String? =
        if (rustTier == null || rustTierIssues.isNotEmpty()) null
        else appPolicyFingerprint(configured.mode.key, configured.packages)
}

/** Resolve the active scopes independently before asking Android to capture their UID union. */
internal fun hostedInventoryCapture(
    proxy: VpnAppCapture?,
    rustTier: VpnAppCapture?,
    inventory: HostedAppInventory,
): HostedInventoryCapture {
    val groups = mutableMapOf<Int, HostedUidGroup?>()
    fun group(uid: Int): HostedUidGroup? {
        if (uid !in groups) groups[uid] = inventory.group(uid)
        return groups[uid]
    }
    val verifiedInstalledPackages by lazy(LazyThreadSafetyMode.NONE, inventory::verifiedInstalledPackages)

    fun resolve(policy: VpnAppCapture?): Pair<VpnAppCapture?, Map<String, HostedAppCaptureIssue>> {
        if (policy == null || policy.mode == "all") return policy to emptyMap()
        val applicable = mutableSetOf<String>()
        val issues = mutableMapOf<String, HostedAppCaptureIssue>()
        val excludedUids = mutableSetOf<Int>()
        var exclusionUnbound = false
        for (name in policy.packages.sorted()) {
            val record = inventory.packageRecord(name)
            val owner = record?.let { group(it.uid) }?.takeIf { name in it.packages }
            val issue = inventory.selectionIssue(name, record) ?: when {
                owner == null -> HostedAppCaptureIssue.UnverifiedUid
                policy.vote(owner) == HostedAppVote.Undecidable -> HostedAppCaptureIssue.SharedPolicyConflict
                else -> null
            }
            if (issue != null) issues[name] = issue
            // A UID cannot be partially excluded in Android Builder. Preserve the
            // explicit exclusion whenever a named, installed member identifies it.
            if (policy.mode == "exclude") {
                if (record == null) exclusionUnbound = true
                else {
                    excludedUids.add(record.uid)
                    applicable.addAll(owner?.packages ?: setOf(name))
                }
            }
            if (policy.mode == "allow" && issue == null && owner != null) applicable.addAll(owner.packages)
        }
        if (exclusionUnbound) {
            // A missing name never turns a saved exclusion into an unrestricted platform filter.
            // Include only the proven snapshot even when the package is known to be uninstalled,
            // so reinstalling it while the VPN is up cannot implicitly add it to this scope.
            val permitted = verifiedInstalledPackages.filter { (name, uid) ->
                name !in policy.packages && uid !in excludedUids
            }.keys
            return VpnAppCapture("allow", permitted) to issues
        }
        return VpnAppCapture.normalised(policy.mode, applicable) to issues
    }

    val (installedProxy, proxyIssues) = resolve(proxy)
    val (installedRustTier, rustTierIssues) = resolve(rustTier)
    val union = (installedProxy ?: VpnAppCapture.None).union(installedRustTier ?: VpnAppCapture.None)
    // The union may be All even when each lane depends on a different UID.
    val bindings = (installedProxy?.packages.orEmpty() + installedRustTier?.packages.orEmpty()).associateWith { name ->
        inventory.packageRecord(name)?.let { group(it.uid) }?.takeIf { name in it.packages }
    }
    val platformNames = union.packages.mapTo(mutableSetOf()) { name -> bindings[name]?.representative ?: name }
    return HostedInventoryCapture(
        installedProxy, installedRustTier, VpnAppCapture.normalised(union.mode, platformNames), proxyIssues, rustTierIssues,
        inventory.userUid, bindings,
    )
}
