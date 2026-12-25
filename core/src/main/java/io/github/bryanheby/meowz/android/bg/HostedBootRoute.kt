package io.github.bryanheby.meowz.android.bg

import android.content.Context
import io.github.bryanheby.meowz.android.preference.MeowzRustTierPortSettings
import java.security.MessageDigest
import org.rusttier.android.HostedBootAutoConnectStore
import org.rusttier.android.HostedRouteOffer
import org.rusttier.android.MeowzHostedRouteReview

/** An approved configuration, never credentials, a route token, or an installation receipt. */
internal data class HostedBootRoute(val network: ULong, val revision: ULong, val digest: String) {
    fun permits(fresh: HostedBootRoute): Boolean =
        network == fresh.network && (fresh.revision > revision ||
            (fresh.revision == revision && digest == fresh.digest))

    fun encode(): String = "1:${network.toString(16)}:$revision:$digest"

    companion object {
        fun decode(value: String?): HostedBootRoute? {
            if (value == null || value.length > 104) return null
            val parts = value.split(':')
            if (parts.size != 4 || parts[0] != "1") return null
            val network = parts[1].toULongOrNull(16)?.takeIf { it != 0UL } ?: return null
            val revision = parts[2].toULongOrNull()?.takeIf { it != 0UL } ?: return null
            val digest = parts[3].takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                ?: return null
            return HostedBootRoute(network, revision, digest)
        }

        fun read(network: ULong, offer: HostedRouteOffer): HostedBootRoute? {
            val review = MeowzHostedRouteReview.read(network, offer) ?: return null
            // Every address, route and next hop is validated before any scope is remembered.
            val config = buildString {
                appendLine(offer.plan.mtu)
                appendLine(review.assigned.joinToString(","))
                appendLine(review.managed.joinToString(",") { "${it.destination}>${it.via.orEmpty()}" })
                appendLine(offer.advertisedRoutes.sorted().joinToString(","))
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(config.toByteArray()).toHexString()
            return HostedBootRoute(network, review.revision, digest)
        }
    }
}

/** Backed by the SDK's atomic file-locked auto-connect store in no-backup storage. */
internal class HostedBootRoutes(private val store: HostedBootAutoConnectStore) {
    constructor(context: Context) : this(
        if (context.noBackupFilesDir != null) {
            HostedBootAutoConnectStore.inStorage(context.noBackupFilesDir)
        } else {
            MeowzRustTierPortSettings.bootAutoConnect
        },
    )

    fun lastConfirmed(): HostedBootRoute? {
        val snapshot = store.load()
        if (snapshot.issue != null) return null
        val target = snapshot.target ?: return null
        val network = target.networkId.toULongOrNull(16)?.takeIf { it != 0UL } ?: return null
        val revision = target.confirmedRouteRevision.takeIf { it > 0L }?.toULong() ?: return null
        val digest = target.confirmedRouteDigest.takeIf {
            it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' }
        } ?: return null
        return HostedBootRoute(network, revision, digest)
    }

    fun isAutoConnectReady(): Boolean {
        val snapshot = store.load()
        return snapshot.issue == null && snapshot.enabled && snapshot.target != null
    }

    fun save(approval: HostedBootRoute) {
        val networkHex = approval.network.toString(16).padStart(16, '0')
        val revision = approval.revision.takeIf { it > 0UL && it <= 0x7fff_ffff_ffff_ffffUL }?.toLong() ?: return
        repeat(3) {
            val current = store.load()
            if (current.issue != null) return
            when (store.recordConfirmedTarget(current, networkHex, revision, approval.digest)) {
                is HostedBootAutoConnectStore.WriteResult.Saved -> return
                is HostedBootAutoConnectStore.WriteResult.Changed -> Unit
                else -> return
            }
        }
    }

    fun forget(network: ULong) {
        val networkHex = network.toString(16).padStart(16, '0')
        repeat(3) {
            val current = store.load()
            if (current.issue != null || current.target?.networkId != networkHex) return
            when (store.clearTarget(current)) {
                is HostedBootAutoConnectStore.WriteResult.Saved -> return
                is HostedBootAutoConnectStore.WriteResult.Changed -> Unit
                else -> return
            }
        }
    }
}
