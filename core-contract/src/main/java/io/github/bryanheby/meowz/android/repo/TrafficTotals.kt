package io.github.bryanheby.meowz.android.repo

data class TrafficTotals(val tx: Long, val rx: Long) {
    val total: Long get() = tx + rx

    companion object {
        val Zero = TrafficTotals(0, 0)
    }
}
