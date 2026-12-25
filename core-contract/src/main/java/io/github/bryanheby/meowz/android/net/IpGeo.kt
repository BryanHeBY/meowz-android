package io.github.bryanheby.meowz.android.net

import kotlinx.serialization.Serializable

/** Where an IP is registered, as far as the GeoX databases know. */
@Serializable
data class IpGeo(
    val country: String? = null,
    val asn: Long? = null,
    val org: String? = null,
)
