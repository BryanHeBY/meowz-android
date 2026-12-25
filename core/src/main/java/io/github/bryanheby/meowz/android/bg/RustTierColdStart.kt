package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.preference.RustTierPrivateConsentStore.Saved

/** App-owned claim for one exact service run/physical path; never itself permission to start JNI. */
internal object RustTierColdStart {
    data class Gate(
        val profileId: Long,
        val selectionDigest: String,
        val runId: String,
        val physicalEpoch: Long,
        val nonVpnUnderlay: Boolean,
    )

    data class Prepared(val grant: Saved.Granted, val path: Gate) {
        val wireEpoch: Long get() = path.physicalEpoch * 2 + 1

        /** Re-check private-store state and transport immediately before publication. */
        fun isCurrent(current: Saved, currentPath: Gate?): Boolean =
            current == grant && currentPath == path
    }

    fun prepare(saved: Saved, path: Gate?, productionAvailable: Boolean): Prepared? {
        val grant = when (saved) {
            Saved.Absent -> return null
            is Saved.Revoked -> error("RustTier consent was revoked; restart selection explicitly")
            Saved.Invalid -> error("RustTier consent could not be verified")
            is Saved.Granted -> saved
        }
        check(productionAvailable) { "RustTier private networking is unavailable in this build" }
        checkNotNull(path) { "RustTier physical path is unavailable" }
        check(grant.selectedProfile == path.profileId && grant.selectionDigest == path.selectionDigest) {
            "RustTier consent no longer matches the selected profile"
        }
        check(path.runId.isNotBlank() && path.nonVpnUnderlay && path.physicalEpoch in 1L until (1L shl 61)) {
            "RustTier physical path is unavailable or no longer current"
        }
        return Prepared(grant, path)
    }
}
