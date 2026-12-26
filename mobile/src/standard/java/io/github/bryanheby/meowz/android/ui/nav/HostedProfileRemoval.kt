package io.github.bryanheby.meowz.android.ui.nav

import org.rusttier.android.ui.Profile

/** Keep the exact confirmation across Binder suspension. A profile re-added
 * under the same ID and with the same title has a different opaque revision.
 * The SDK performs the final compare-and-remove under its store lock. */
internal suspend fun removeConfirmedProfile(
    confirmed: Profile,
    find: (String) -> Profile?,
    retire: suspend () -> Boolean,
    remove: suspend (Profile) -> Boolean,
): Boolean {
    if (confirmed.revision.isNullOrBlank() || find(confirmed.id) != confirmed) return false
    if (!retire() || find(confirmed.id) != confirmed) return false
    return remove(confirmed)
}
