package io.github.bryanheby.meowz.android.contract

import io.github.bryanheby.meowz.android.subscription.AutoUpdateSchedule
import io.github.bryanheby.meowz.android.subscription.SubscriptionUserInfo

/** Last result for the stored body. Applied describes a past installation, not current VPN liveness. */
enum class ProfileActivation {
    Unknown, Downloaded, Validated, Applied,
    ValidationRejected, StartFailed, RestoredAfterRejection, RestoredAfterStartFailure,
}

/** Immutable transport-neutral profile representation shared across standard and KSU backends. */
data class ProfileRecord(
    val id: Long = 0,
    val name: String = "",
    val url: String = "",
    val yamlContent: String = "",
    val selected: Boolean = false,
    val lastUpdated: Long = 0,
    val tx: Long = 0,
    val rx: Long = 0,
    val selectedProxy: String = "",
    val yamlBackup: String = "",
    val userInfo: SubscriptionUserInfo = SubscriptionUserInfo.NONE,
    val autoUpdate: Boolean = true,
    val updateIntervalHours: Int = AutoUpdateSchedule.DEFAULT_INTERVAL_HOURS,
    val appliedYaml: String = "",
    val revision: Long = 0,
    val activation: ProfileActivation = ProfileActivation.Unknown,
    val appliedRevision: Long = 0,
    val rejectedRevision: Long = 0,
)
