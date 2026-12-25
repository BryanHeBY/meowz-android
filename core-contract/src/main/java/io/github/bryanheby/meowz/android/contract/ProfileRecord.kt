package io.github.bryanheby.meowz.android.contract

import io.github.bryanheby.meowz.android.subscription.AutoUpdateSchedule
import io.github.bryanheby.meowz.android.subscription.SubscriptionUserInfo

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
)
