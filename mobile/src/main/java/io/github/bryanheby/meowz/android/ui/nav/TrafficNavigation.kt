package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficFilter
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficPeriod

/** Open the same period narrowed to this row, grouped by the first remaining group. */
internal fun trafficDrillDown(
    filter: TrafficFilter,
    period: TrafficPeriod,
    group: TrafficGroup,
    rowName: String,
): Dest.TrafficDetails? {
    if (rowName.isEmpty() || group !in filter.groups) return null
    val narrowed = filter.with(group, rowName)
    val next = narrowed.groups.firstOrNull() ?: return null
    return Dest.TrafficDetails(
        period = period.name,
        by = next.name,
        host = narrowed.host,
        app = narrowed.app,
        policy = narrowed.policy,
        network = narrowed.network,
        opened = group.name,
    )
}
