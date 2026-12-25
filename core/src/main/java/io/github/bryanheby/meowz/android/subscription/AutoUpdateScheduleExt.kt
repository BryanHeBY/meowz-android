package io.github.bryanheby.meowz.android.subscription

import io.github.bryanheby.meowz.android.database.ClashProfile
import io.github.bryanheby.meowz.android.database.toRecord

/** `:core` convenience overloads delegating to `:core-contract`'s [AutoUpdateSchedule]. */
fun AutoUpdateSchedule.isDue(profile: ClashProfile, now: Long): Boolean =
    isDue(profile.toRecord(), now)

fun AutoUpdateSchedule.hasLocalEdits(profile: ClashProfile): Boolean =
    hasLocalEdits(profile.toRecord())
