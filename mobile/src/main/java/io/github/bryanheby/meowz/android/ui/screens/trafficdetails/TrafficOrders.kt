package io.github.bryanheby.meowz.android.ui.screens.trafficdetails

import io.github.bryanheby.meowz.android.traffic.TrafficOrder
import io.github.bryanheby.meowz.android.traffic.TrafficSort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Home's bars use the first row as their denominator. Never apply a page preference there. */
enum class TrafficPage(val defaultOrder: TrafficOrder) {
    Home(TrafficOrder()),
    Overview(TrafficOrder()),
    Detail(TrafficOrder(TrafficSort.LastSeen)),
}

/**
 * One preference per page type, shared by entries on the navigation stack. No
 * host, app or other filter data goes to disk. Direction and key are one write.
 */
class TrafficOrders(
    load: (String) -> String? = { null },
    private val save: (String, String) -> Unit = { _, _ -> },
) {
    private val choices = TrafficPage.entries.associateWith { page ->
        val saved = if (page == TrafficPage.Home) null else load(page.name)?.let(::decode)
        MutableStateFlow(saved ?: page.defaultOrder)
    }

    fun observe(page: TrafficPage): StateFlow<TrafficOrder> = choices.getValue(page)

    fun select(page: TrafficPage, order: TrafficOrder) {
        if (page == TrafficPage.Home || observe(page).value == order) return
        save(page.name, "${order.sort.name}:${order.ascending}")
        choices.getValue(page).value = order
    }

    private fun decode(value: String): TrafficOrder? {
        val sort = TrafficSort.entries.firstOrNull { it.name == value.substringBefore(':') } ?: return null
        val ascending = value.substringAfter(':').toBooleanStrictOrNull() ?: return null
        return TrafficOrder(sort, ascending)
    }
}

/** Names read A–Z by default. All other keys start with the largest or newest. */
internal fun TrafficOrder.select(sort: TrafficSort): TrafficOrder =
    if (this.sort == sort) this else TrafficOrder(sort, ascending = sort == TrafficSort.Name)
