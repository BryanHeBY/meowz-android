package io.github.bryanheby.meowz.android.contract

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable

/** Socket receipt from the active VPN attachment or daemon run. Null means no readback. */
@Serializable
@Parcelize
data class MixedListenerStatus(
    val state: String,
    val address: String? = null,
    val port: Int? = null,
    val stage: String? = null,
    val errno: Int? = null,
) : Parcelable {
    val endpoint: String?
        get() {
            val ip = address?.takeIf { it.isNotBlank() } ?: return null
            val number = port?.takeIf { it in 1..65535 } ?: return null
            return if (':' in ip) "[$ip]:$number" else "$ip:$number"
        }
}
