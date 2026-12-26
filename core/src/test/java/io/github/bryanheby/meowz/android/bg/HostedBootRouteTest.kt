package io.github.bryanheby.meowz.android.bg

import io.github.bryanheby.meowz.android.preference.forgetNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.rusttier.android.HostedBootAutoConnectStore
import org.rusttier.android.HostedRouteOffer

class HostedBootRouteTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun managedRoutesCanChangeInANewerSignedRevisionForTheSameNetwork() {
        val approved = approval(revision = 8UL)
        assertEquals(approved, HostedBootRoute.decode(approved.encode()))
        assertTrue(approved.permits(approval(revision = 9UL)))
        assertFalse(approved.permits(approval(revision = 7UL)))
        assertFalse(approved.permits(approval(network = 2UL, revision = 9UL)))
        assertTrue(approved.permits(approval(revision = 9UL, via = "10.20.0.3")))
        assertFalse(approved.permits(approval(revision = 8UL, via = "10.20.0.3")))
    }

    @Test fun missingAndMalformedApprovalsDoNotRestoreARoute() {
        for (invalid in listOf(null, "", "1:0:8:" + "a".repeat(64), "1:1:0:" + "a".repeat(64),
            "2:1:8:" + "a".repeat(64), "1:1:8:bad")) {
            assertNull(HostedBootRoute.decode(invalid))
        }
    }

    @Test fun hostedBootRoutesUsesSdkAutoConnectStoreAndStaysDisabledUntilEnabled() {
        val store = HostedBootAutoConnectStore.inStorage(temp.root)
        val routes = HostedBootRoutes(store)
        val approved = approval(network = 0x1122334455667788UL, revision = 8UL)

        assertNull(routes.lastConfirmed())
        assertFalse(routes.isAutoConnectReady())

        routes.save(approved)
        assertEquals(approved, routes.lastConfirmed())
        assertFalse(routes.isAutoConnectReady())

        val saved = store.load()
        assertTrue(store.setEnabled(saved, true) is HostedBootAutoConnectStore.WriteResult.Saved)
        assertTrue(routes.isAutoConnectReady())

        routes.forget(0x1122334455667788UL)
        assertNull(routes.lastConfirmed())
        assertFalse(routes.isAutoConnectReady())
    }

    @Test fun staleRemovalCannotClearAnotherNetworkOrASameIdRejoin() {
        val store = HostedBootAutoConnectStore.inStorage(temp.root)
        val routes = HostedBootRoutes(store)
        val a = approval(1UL, 8UL)
        val b = approval(2UL, 8UL)
        assertTrue(routes.save(a))
        val expected = store.load()
        assertTrue(routes.save(b))
        assertTrue(store.forgetNetwork(1, expected))
        assertEquals(b, routes.lastConfirmed())
        assertFalse(routes.save(a, refreshOnly = true))
        assertTrue(routes.save(a))
        assertFalse(store.forgetNetwork(1, expected))
        assertEquals(a, routes.lastConfirmed())
        assertTrue(routes.forget(1UL))
        assertFalse(routes.save(a, refreshOnly = true))
        assertNull(routes.lastConfirmed())
    }

    @Test fun onlyPositiveSignedRevisionsCanBePersisted() {
        val routes = HostedBootRoutes(HostedBootAutoConnectStore.inStorage(temp.root))
        val largest = approval(revision = 8UL).copy(revision = 0x7fff_ffff_ffff_ffffUL)
        assertTrue(routes.save(largest))
        assertFalse(routes.save(largest.copy(revision = 0UL)))
        assertFalse(routes.save(largest.copy(revision = 0x8000_0000_0000_0000UL)))
        assertFalse(routes.save(largest.copy(revision = ULong.MAX_VALUE)))
        assertEquals(largest, routes.lastConfirmed())
    }

    @Test fun failedForgetLeavesTheTargetVisibleForRetry() {
        val store = HostedBootAutoConnectStore.inStorage(temp.root)
        val routes = HostedBootRoutes(store)
        val a = approval(1UL, 8UL)
        assertTrue(routes.save(a))
        assertTrue(store.setEnabled(store.load(), true) is HostedBootAutoConnectStore.WriteResult.Saved)
        val lock = temp.root.resolve("rusttier-boot-autoconnect.lock")
        assertTrue(lock.delete())
        assertTrue(lock.mkdir())
        assertFalse(routes.forget(1UL))
        assertEquals(a, routes.autoConnectTarget())
        assertTrue(lock.delete())
        assertTrue(routes.forget(1UL))
        assertNull(routes.autoConnectTarget())
        temp.root.resolve("rusttier-boot-autoconnect").writeText("damaged")
        assertFalse(routes.forget(1UL))
        assertNull(routes.autoConnectTarget())
    }

    private fun approval(network: ULong = 1UL, revision: ULong, via: String = "10.20.0.2"): HostedBootRoute {
        val wire = """
            {
                "routeHandle": 1, "selection": 1, "physicalNetwork": 1,
                "plan": {
                    "mtu": 1500, "addresses": ["10.20.0.1/24"],
                    "routes": ["10.20.0.0/24", "10.21.0.0/24"],
                    "signedNetworks": [{
                        "network": "${network.toString(16)}", "revision": "$revision",
                        "assigned": ["10.20.0.1/24"],
                        "managed": [{"destination": "10.21.0.0/24", "via": "$via"}]
                    }]
                }
            }
        """.trimIndent()
        val offer = requireNotNull(HostedRouteOffer.decode(wire, Any()))
        return requireNotNull(HostedBootRoute.read(network, offer))
    }
}
