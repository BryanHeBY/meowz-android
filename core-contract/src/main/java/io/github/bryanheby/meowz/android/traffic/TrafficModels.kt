package io.github.bryanheby.meowz.android.traffic

import kotlinx.serialization.Serializable

/** How the engine's traffic ledger groups a report. */
enum class TrafficGroup(val wire: String) {
    Host("host"),
    App("app"),
    Policy("policy"),
    Interface("interface"),
}

/** The wire values are shared by REST, the offline ledger and KernelSU. */
enum class TrafficSort(val wire: String) {
    Bytes("bytes"), Requests("requests"), Name("name"), LastSeen("lastSeen"),
}

data class TrafficOrder(
    val sort: TrafficSort = TrafficSort.Bytes,
    val ascending: Boolean = false,
) {
    val direction: String get() = if (ascending) "asc" else "desc"
}

/** One group of a [TrafficReport]: a host, an app, a policy or a network. */
@Serializable
data class TrafficRow(
    val name: String,
    val upload: Long = 0,
    val download: Long = 0,
    val requests: Long = 0,
    /** UTC Unix milliseconds of the last event. No surrogate for legacy rows. */
    val lastSeen: Long? = null,
) {
    val total: Long get() = upload + download

    companion object {
        const val OTHER_IPS = "*"
        const val MAX_IP_HOSTS = 8192
    }
}

/** The traffic of a span of days, as `meow_common::traffic_ledger::Report`. */
@Serializable
data class TrafficReport(
    val from: String = "",
    val to: String = "",
    val upload: Long = 0,
    val download: Long = 0,
    val requests: Long = 0,
    val rows: List<TrafficRow> = emptyList(),
    val error: String? = null,
    val sort: String? = null,
    val order: String? = null,
    val totalRows: Long? = null,
    val offset: Long = 0,
    val enabled: Boolean? = null,
) {
    val total: Long get() = upload + download
    // An empty report still advertises this capability. Legacy engines have
    // neither the ordering echo nor activity timestamps.
    val supportsLastSeen: Boolean get() = sort != null && order != null

    /** Old controllers and the original offline JNI reader return the full set.
     * Never re-order a slice from a differently ordered paginated result. */
    fun ordered(request: TrafficOrder, limit: Int? = null, start: Int = 0): TrafficReport {
        require(start >= 0 && (limit == null || limit > 0))
        if (supportsLastSeen) {
            // A new producer must prove this exact page. A successful HTTP
            // status alone must not let an old query replace a new one.
            if (TrafficSort.entries.none { it.wire == sort } || (order != "asc" && order != "desc")) {
                throw java.io.IOException("Unknown traffic ledger ordering")
            }
            val count = totalRows ?: throw java.io.IOException("Missing traffic ledger count")
            val expected = (count - start).coerceAtLeast(0L).coerceAtMost(limit?.toLong() ?: Long.MAX_VALUE)
            if (count < 0 || offset != start.toLong() || expected != rows.size.toLong()) {
                throw java.io.IOException("Incomplete traffic ledger response")
            }
            if (sort == request.sort.wire && order == request.direction) return this
        } else if (sort != null || order != null || totalRows != null || rows.any { it.lastSeen != null }) {
            // A legacy full response has none of the new fields. A partial
            // echo cannot prove that it is safe to sort and page locally.
            throw java.io.IOException("Incomplete traffic ledger response")
        }
        val effective = if (request.sort == TrafficSort.LastSeen && !supportsLastSeen) TrafficOrder() else request
        if (offset != 0L || (totalRows != null && totalRows != rows.size.toLong())) {
            throw java.io.IOException("Incomplete traffic ledger response")
        }
        val sign = if (effective.ascending) 1 else -1
        val sorted = rows.sortedWith { a, b ->
            val primary = when (effective.sort) {
                TrafficSort.LastSeen -> {
                    if (a.lastSeen == null && b.lastSeen != null) return@sortedWith 1
                    if (b.lastSeen == null && a.lastSeen != null) return@sortedWith -1
                    compareValues(a.lastSeen, b.lastSeen)
                }
                TrafficSort.Bytes -> a.total.compareTo(b.total)
                TrafficSort.Requests -> a.requests.compareTo(b.requests)
                TrafficSort.Name -> sqliteName(a.name, b.name, noCase = true)
            }
            val secondary = when (effective.sort) {
                TrafficSort.Bytes -> b.requests.compareTo(a.requests)
                TrafficSort.Requests -> b.total.compareTo(a.total)
                else -> 0
            }
            when {
                primary != 0 -> sign * primary
                secondary != 0 -> secondary
                effective.sort == TrafficSort.Name -> sign * sqliteName(a.name, b.name)
                else -> sqliteName(a.name, b.name)
            }
        }
        val first = start.coerceAtMost(sorted.size)
        val length = minOf(limit ?: sorted.size, sorted.size - first)
        return copy(
            rows = sorted.subList(first, first + length).toList(),
            totalRows = sorted.size.toLong(),
            offset = start.toLong(),
            sort = if (supportsLastSeen) effective.sort.wire else null,
            order = if (supportsLastSeen) effective.direction else null,
        )
    }
}

// SQLite compares UTF-8 bytes, including the final BINARY tie-breaker.
// Code point order matches valid UTF-8 without allocating byte arrays on
// every comparison. NOCASE folds ASCII only, preserving each UTF-16 width.
private fun sqliteName(a: String, b: String, noCase: Boolean = false): Int {
    fun fold(c: Int) = if (noCase && c in 'A'.code..'Z'.code) c + ('a' - 'A') else c
    var i = 0
    while (i < a.length && i < b.length) {
        val left = Character.codePointAt(a, i)
        val diff = fold(left).compareTo(fold(Character.codePointAt(b, i)))
        if (diff != 0) return diff
        i += Character.charCount(left)
    }
    return a.length.compareTo(b.length)
}

/** The labels recorded for the network the engine goes out on. */
object TrafficNetwork {
    const val WIFI = "Wi-Fi"
    const val CELLULAR = "Cellular"
    const val ETHERNET = "Ethernet"
    const val OTHER = "Other"
}
