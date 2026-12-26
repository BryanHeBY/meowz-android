package io.github.bryanheby.meowz.android.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhysicalNetworkEpochsTest {
    @Test
    fun recoveryCanRetryARefusedPublicationWithoutAnAdditionalNetworkEvent() {
        var accepted = false
        val observed = PhysicalNetworkEpochs<String>(onEgressChanged = { _, _ -> accepted })
        observed.select("wifi")
        observed.select("cell")
        assertNull(observed.current)
        accepted = true
        observed.retryPending()
        assertEquals("cell", observed.current?.network)
        val ready = observed.current
        observed.retryPending()
        assertEquals(ready, observed.current)
        observed.select(null)
        val offlineRevision = observed.dnsEpoch
        observed.retryPending()
        assertNull(observed.current)
        assertEquals(offlineRevision, observed.dnsEpoch)
        observed.retire()
        val retiredRevision = observed.dnsEpoch
        observed.retryPending()
        assertEquals(retiredRevision, observed.dnsEpoch)
    }

    private fun links(
        servers: List<String> = listOf("192.0.2.53"),
        gateway: String = "192.0.2.1",
        privateActive: Boolean = false,
    ) = UnderlayLinks(
        UnderlayLinks.Egress("test", setOf("192.0.2.4/24"), setOf("default via $gateway")),
        UnderlayLinks.Dns(servers, privateActive, null, null),
    )

    @Test
    fun onlyAcceptedEgressChangesDispatchTheCurrentRunReset() {
        val resets = mutableListOf<String>()
        var accepted = true
        val observed = PhysicalNetworkEpochs<String>(
            onEgressChanged = { network, _ ->
                resets += network
                true
            },
            publishRevision = { _, _ -> accepted },
        )
        observed.select("wifi")
        observed.update("wifi", links())
        observed.update("wifi", links(servers = emptyList()))
        observed.update("wifi", links())
        assertTrue(resets.isEmpty())

        observed.update("wifi", links(gateway = "192.0.2.254"))
        observed.update("wifi", links(gateway = "192.0.2.254"))
        assertEquals(listOf("wifi"), resets)

        observed.select(null)
        observed.select("wifi")
        assertEquals(listOf("wifi", "wifi"), resets)

        accepted = false
        observed.update("wifi", links())
        observed.update("wifi", links(gateway = "192.0.2.254"))
        observed.select("cell")
        assertEquals(listOf("wifi", "wifi"), resets)
        observed.retire()
        accepted = true
        observed.select("wifi")
        observed.update("wifi", links())
        assertEquals(listOf("wifi", "wifi"), resets)
    }

    @Test
    fun aPhysicalSwitchIsNotReadyUntilTheOutboundResetReturns() {
        lateinit var observed: PhysicalNetworkEpochs<String>
        var beforeReset = 0L
        val wakes = mutableListOf<String?>()
        observed = PhysicalNetworkEpochs(
            onEgressChanged = { network, revision ->
                assertNull("a queue must not start between the two native generation updates", observed.current)
                assertEquals("cell", network)
                assertEquals(observed.dnsEpoch, revision)
                beforeReset = revision
                true
            },
            onPathPublished = { wakes += observed.current?.network },
        )
        observed.select("wifi")
        observed.update("wifi", links())
        val wifi = requireNotNull(observed.current)
        observed.selecting("cell")
        assertNull(observed.current)
        observed.select("cell")
        assertEquals(beforeReset, requireNotNull(observed.current).dnsEpoch)
        assertFalse(observed.isCurrent(wifi))
        assertEquals(listOf("wifi", null, "cell"), wakes)
    }

    @Test
    fun rejectedEgressPublicationRetainsTheResetUntilAnAcceptedNotice() {
        var accept = true
        val resets = mutableListOf<String>()
        val observed = PhysicalNetworkEpochs<String>(
            onEgressChanged = { network, _ ->
                resets += network
                true
            },
            publishRevision = { _, _ -> accept },
        )
        observed.select("wifi")
        observed.update("wifi", links())
        accept = false
        observed.select("cell")
        assertNull(observed.current)
        assertTrue(resets.isEmpty())
        accept = true
        observed.update("cell", links())
        assertEquals(listOf("cell"), resets)
        assertEquals("cell", observed.current?.network)
    }

    @Test
    fun acceptedDnsRevisionWithRefusedOutboundResetDoesNotExposePath() {
        var resetAccepted = false
        val publications = mutableListOf<Pair<Long, Boolean>>()
        val resets = mutableListOf<Pair<String, Long>>()
        lateinit var observed: PhysicalNetworkEpochs<String>
        observed = PhysicalNetworkEpochs(
            onEgressChanged = { network, revision ->
                assertNull(observed.current)
                assertEquals(publications.last(), revision to true)
                resets += network to revision
                resetAccepted
            },
            publishRevision = { revision, available ->
                publications += revision to available
                true
            },
        )
        observed.select("wifi")
        observed.update("wifi", links())
        val original = requireNotNull(observed.current)
        observed.selecting("cell")
        observed.select("cell")
        assertNull(observed.current)
        assertFalse(observed.isCurrent(original))
        observed.update("cell", links())
        assertNull(observed.current)
        resetAccepted = true
        observed.select("cell")
        val recovered = requireNotNull(observed.current)
        assertEquals("cell", recovered.network)
        assertEquals(listOf("cell" to 3L, "cell" to 4L, "cell" to 5L), resets)
        assertEquals(5L, recovered.dnsEpoch)
        observed.update("cell", links())
        assertEquals(3, resets.size)
    }

    @Test
    fun aSupersededOrRetiredPathCannotRetryARefusedReset() {
        var resetAccepted = false
        val resets = mutableListOf<Pair<String, Long>>()
        val observed = PhysicalNetworkEpochs<String>(
            onEgressChanged = { network, revision ->
                resets += network to revision
                resetAccepted
            },
        )
        observed.select("wifi")
        observed.update("wifi", links())
        observed.select("cell")
        assertNull(observed.current)
        observed.select("next")
        assertNull(observed.current)
        resetAccepted = true
        observed.update("cell", links())
        assertNull(observed.current)
        assertEquals(listOf("cell" to 2L, "next" to 3L), resets)
        observed.update("next", links())
        assertEquals("next", observed.current?.network)

        resetAccepted = false
        observed.update("next", links(gateway = "192.0.2.2"))
        assertNull(observed.current)
        observed.retire()
        resetAccepted = true
        observed.update("next", links(gateway = "192.0.2.2"))
        observed.select("next")
        assertNull(observed.current)
        assertEquals(listOf("cell" to 2L, "next" to 3L, "next" to 4L, "next" to 5L), resets)
    }

    @Test
    fun dnsOnlyChangesRejectLateRepliesWithoutReplacingEgress() {
        val observed = PhysicalNetworkEpochs<String>()
        assertEquals(UnderlayChange.Initial, observed.select("wifi"))
        assertEquals(UnderlayChange.Unchanged, observed.update("wifi", links()))
        val before = requireNotNull(observed.current)

        assertEquals(UnderlayChange.DnsOnly, observed.update("wifi", links(servers = emptyList())))
        val empty = requireNotNull(observed.current)
        assertFalse(observed.isCurrent(before))
        assertEquals(before.egressEpoch, empty.egressEpoch)
        assertEquals(UnderlayChange.Unchanged, observed.update("wifi", links(servers = emptyList())))
        assertTrue(observed.isCurrent(empty))

        assertEquals(UnderlayChange.DnsOnly, observed.update("wifi", links(privateActive = true)))
        assertFalse(observed.isCurrent(empty))
        assertEquals(before.egressEpoch, requireNotNull(observed.current).egressEpoch)
    }

    @Test
    fun sameHandleRouteChangeAndLossInvalidateEgress() {
        val observed = PhysicalNetworkEpochs<String>()
        observed.select("wifi")
        observed.update("wifi", links())
        val before = requireNotNull(observed.current)
        assertEquals(UnderlayChange.Egress, observed.update("wifi", links(gateway = "192.0.2.2")))
        val changed = requireNotNull(observed.current)
        assertFalse(observed.isCurrent(before))
        assertTrue(changed.egressEpoch > before.egressEpoch)
        assertEquals(UnderlayChange.Lost, observed.select(null))
        assertNull(observed.current)
        assertEquals(UnderlayChange.Unchanged, observed.update("wifi", links()))
        assertEquals(UnderlayChange.Egress, observed.select("wifi"))
        assertFalse(observed.isCurrent(changed))
    }

    @Test
    fun scopeRejectionDoesNotPublishUntilTheNextNoticeIsAccepted() {
        var accept = false
        val revisions = mutableListOf<Long>()
        val observed = PhysicalNetworkEpochs<String> { revision, _ ->
            revisions += revision
            accept
        }
        assertEquals(UnderlayChange.Initial, observed.select("wifi"))
        assertEquals("wifi", observed.observedNetwork)
        assertNull(observed.current)
        accept = true
        observed.update("wifi", links())
        val ready = requireNotNull(observed.current)
        assertEquals(listOf(1L, 2L), revisions)
        accept = false
        observed.update("wifi", links(servers = emptyList()))
        assertNull(observed.current)
        assertFalse(observed.isCurrent(ready))
        assertEquals("wifi", observed.observedNetwork)
    }

    @Test
    fun pendingPublicationAlreadyFencesThePreviousDnsPath() {
        lateinit var observed: PhysicalNetworkEpochs<String>
        var previous: PhysicalNetworkEpochs.Path<String>? = null
        val notices = mutableListOf<Pair<Long, Boolean>>()
        observed = PhysicalNetworkEpochs { revision, available ->
            // This fake runs at the synchronous JNI boundary, before its ACK.
            // The VPN's late-reply check uses the same lock-free reads.
            assertNull(observed.current)
            previous?.let { assertFalse(observed.isCurrent(it)) }
            notices += revision to available
            true
        }
        observed.select("wifi")
        observed.update("wifi", links())
        previous = requireNotNull(observed.current)
        assertEquals(UnderlayChange.DnsOnly, observed.update("wifi", links(servers = emptyList())))
        val wifi = requireNotNull(observed.current)
        assertEquals(requireNotNull(previous).egressEpoch, wifi.egressEpoch)

        previous = wifi
        observed.selecting("cell")
        assertNull(observed.current)
        assertEquals(UnderlayChange.Egress, observed.select("cell"))
        previous = requireNotNull(observed.current)
        observed.retire()
        assertNull(observed.current)
        assertEquals(listOf(1L to true, 2L to true, 3L to false, 4L to true, 5L to false), notices)
    }

    @Test
    fun identicalLinksAfterSameHandleReconnectDoNotResurrectRetiredGeneration() {
        var accept = true
        val notices = mutableListOf<Pair<Long, Boolean>>()
        val observed = PhysicalNetworkEpochs<String> { revision, available ->
            notices += revision to available
            accept
        }
        val unchangedLinks = links()
        assertEquals(UnderlayChange.Initial, observed.select("wifi"))
        assertEquals(UnderlayChange.Unchanged, observed.update("wifi", unchangedLinks))
        val retired = requireNotNull(observed.current)
        assertEquals(UnderlayChange.Lost, observed.select(null))
        assertNull(observed.current)

        accept = false
        assertEquals(UnderlayChange.Egress, observed.select("wifi"))
        assertNull(observed.current)
        assertFalse(observed.isCurrent(retired))

        accept = true
        assertEquals(UnderlayChange.Unchanged, observed.update("wifi", unchangedLinks))
        val recovered = requireNotNull(observed.current)
        assertEquals(retired.egressEpoch + 2, recovered.egressEpoch)
        assertFalse(observed.isCurrent(retired))
        assertEquals(UnderlayChange.Unchanged, observed.update("wifi", unchangedLinks))
        assertTrue(observed.isCurrent(recovered))
        assertEquals(listOf(1L to true, 2L to false, 3L to true, 4L to true), notices)
    }

    @Test
    fun anotherHandleAndAnotherRunNeverAcceptStaleResults() {
        val oldRun = PhysicalNetworkEpochs<String>()
        oldRun.select("a")
        val first = requireNotNull(oldRun.current)
        oldRun.selecting("b")
        assertNull(oldRun.current)
        assertFalse(oldRun.isCurrent(first))
        assertEquals(UnderlayChange.Unchanged, oldRun.update("a", links()))
        oldRun.select("b")
        val next = requireNotNull(oldRun.current)
        assertEquals(UnderlayChange.Unchanged, oldRun.update("a", links()))
        assertTrue(oldRun.isCurrent(next))
        assertFalse(oldRun.isCurrent(first))
        oldRun.retire()
        assertEquals(UnderlayChange.Unchanged, oldRun.select("a"))
        assertNull(oldRun.current)

        val successor = PhysicalNetworkEpochs<String>()
        successor.select("a")
        assertFalse(successor.isCurrent(first))
    }

    @Test
    fun dnsOnlyUpdatePreservesProxyEgressEpochWithoutFlickerWhileFencingLossAndEgressChanges() {
        var accept = true
        var acceptReset = true
        var insideDnsOnlyPublish: Pair<Long, PhysicalNetworkEpochs.EgressPath<String>?>? = null
        var insideEgressChangePublish: Pair<Long, PhysicalNetworkEpochs.EgressPath<String>?>? = null
        var captureDnsOnly = false
        var captureEgress = false
        lateinit var observed: PhysicalNetworkEpochs<String>
        observed = PhysicalNetworkEpochs(
            onEgressChanged = { _, _ -> acceptReset },
            publishRevision = { _, _ ->
                if (captureDnsOnly) {
                    insideDnsOnlyPublish = observed.proxyEgressEpoch to observed.currentEgressPath()
                }
                if (captureEgress) {
                    insideEgressChangePublish = observed.proxyEgressEpoch to observed.currentEgressPath()
                }
                accept
            },
        )
        observed.select("wifi")
        observed.update("wifi", links())
        val initialEpoch = observed.proxyEgressEpoch
        val initialPath = requireNotNull(observed.currentEgressPath())
        assertTrue(initialEpoch > 0L)
        assertTrue(observed.isCurrentEgressPath(initialPath))

        captureDnsOnly = true
        assertEquals(UnderlayChange.DnsOnly, observed.update("wifi", links(servers = listOf("198.51.100.53"))))
        captureDnsOnly = false
        assertEquals(initialEpoch to initialPath, insideDnsOnlyPublish)
        assertEquals(initialEpoch, observed.proxyEgressEpoch)
        assertTrue(observed.isCurrentEgressPath(initialPath))

        // A rejected DNS-only publication must still fence the proxy egress path.
        accept = false
        assertEquals(UnderlayChange.DnsOnly, observed.update("wifi", links(privateActive = true)))
        assertEquals(0L, observed.proxyEgressEpoch)
        assertNull(observed.currentEgressPath())
        assertFalse(observed.isCurrentEgressPath(initialPath))

        accept = true
        observed.update("wifi", links(privateActive = true))
        val restoredPath = requireNotNull(observed.currentEgressPath())
        assertEquals(initialEpoch, observed.proxyEgressEpoch)
        assertTrue(observed.isCurrentEgressPath(restoredPath))

        // Egress change fences immediately before publishRevision runs.
        captureEgress = true
        acceptReset = false
        assertEquals(UnderlayChange.Egress, observed.update("wifi", links(gateway = "192.0.2.99", privateActive = true)))
        captureEgress = false
        assertEquals(0L to null, insideEgressChangePublish)
        assertEquals(0L, observed.proxyEgressEpoch)
        assertNull(observed.currentEgressPath())

        acceptReset = true
        observed.update("wifi", links(gateway = "192.0.2.99", privateActive = true))
        val newEgressPath = requireNotNull(observed.currentEgressPath())
        assertTrue(newEgressPath.egressEpoch > initialEpoch)
        assertFalse(observed.isCurrentEgressPath(initialPath))

        observed.selecting("cell")
        assertEquals(0L, observed.proxyEgressEpoch)
        assertNull(observed.currentEgressPath())

        observed.select("cell")
        val cellPath = requireNotNull(observed.currentEgressPath())
        assertEquals("cell", cellPath.network)
        observed.retire()
        assertEquals(0L, observed.proxyEgressEpoch)
        assertNull(observed.currentEgressPath())
    }

    @Test fun latePublicationCannotResurrectARetiredOrReplacedPath() {
        lateinit var paths: PhysicalNetworkEpochs<String>
        paths = PhysicalNetworkEpochs(publishRevision = { revision, _ ->
            if (revision == 1L) paths.select("cell")
            true
        })
        paths.select("wifi")
        assertEquals("cell", paths.current?.network)
        assertEquals("cell", paths.currentEgressPath()?.network)
        assertEquals(paths.dnsEpoch, paths.current?.dnsEpoch)
        paths.retire()
        assertNull(paths.current)
        assertNull(paths.currentEgressPath())
    }
}
