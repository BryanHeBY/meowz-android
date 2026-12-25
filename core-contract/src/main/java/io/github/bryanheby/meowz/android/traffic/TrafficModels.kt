package io.github.bryanheby.meowz.android.traffic

import kotlinx.serialization.Serializable

/** How the engine's traffic ledger groups a report. */
enum class TrafficGroup(val wire: String) {
    Host("host"),
    App("app"),
    Policy("policy"),
    Interface("interface"),
}

/** One group of a [TrafficReport]: a host, an app, a policy or a network. */
@Serializable
data class TrafficRow(
    val name: String,
    val upload: Long = 0,
    val download: Long = 0,
    val requests: Long = 0,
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
) {
    val total: Long get() = upload + download
}

/** The labels recorded for the network the engine goes out on. */
object TrafficNetwork {
    const val WIFI = "Wi-Fi"
    const val CELLULAR = "Cellular"
    const val ETHERNET = "Ethernet"
    const val OTHER = "Other"
}
