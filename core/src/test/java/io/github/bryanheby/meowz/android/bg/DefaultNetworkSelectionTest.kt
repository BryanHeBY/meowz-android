package io.github.bryanheby.meowz.android.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultNetworkSelectionTest {
    private data class Capabilities(val physical: Boolean, val kind: String)

    private class Callbacks {
        val events = mutableListOf<String>()
        val selection = DefaultNetworkSelection(
            isUsable = { capabilities: Capabilities -> capabilities.physical },
            onSelected = { network: String -> events += "selected:$network" },
            onNetwork = { network: String?, caps: Capabilities? ->
                events += if (network == null) "lost" else "ready:$network:${caps?.kind}"
            },
            onLinks = { network: String, links: String -> events += "links:$network:$links" },
        )

        fun ready(network: String, kind: String) {
            selection.available(network)
            selection.capabilities(network, Capabilities(true, kind))
        }
    }

    @Test
    fun pendingCandidateDoesNotPreventReturningToPreviousHandle() {
        val callbacks = Callbacks()
        with(callbacks.selection) {
            available("A")
            capabilities("A", Capabilities(true, "wifi"))
            linkProperties("A", "initial")
            available("B")
            available("A")
            capabilities("B", Capabilities(true, "cellular"))
            linkProperties("B", "stale")
            lost("B")
            capabilities("A", Capabilities(true, "wifi"))
            linkProperties("A", "restored")
        }
        assertEquals(
            listOf("selected:A", "ready:A:wifi", "links:A:initial", "selected:B",
                "selected:A", "ready:A:wifi", "links:A:restored"),
            callbacks.events,
        )
    }

    @Test
    fun lossBeforeCapabilitiesIsNotSilentlyIgnored() {
        val callbacks = Callbacks()
        callbacks.ready("A", "wifi")
        with(callbacks.selection) {
            available("B")
            linkProperties("B", "pending")
            lost("A")
            lost("B")
            capabilities("B", Capabilities(true, "cellular"))
            linkProperties("B", "late")
            lost("B")
            available("A")
            capabilities("A", Capabilities(true, "wifi"))
        }
        assertEquals(
            listOf("selected:A", "ready:A:wifi", "selected:B", "lost", "selected:A", "ready:A:wifi"),
            callbacks.events,
        )
    }

    @Test
    fun sameHandleCanBecomeIneligibleAndRecoverWithLatestLinks() {
        val callbacks = Callbacks()
        with(callbacks.selection) {
            available("A")
            linkProperties("A", "pending")
            capabilities("A", Capabilities(false, "vpn"))
            capabilities("A", Capabilities(true, "wifi"))
            capabilities("A", Capabilities(false, "vpn"))
            linkProperties("A", "changed")
            capabilities("A", Capabilities(true, "wifi"))
            capabilities("A", Capabilities(true, "wifi"))
            linkProperties("A", "dns-updated")
        }
        assertEquals(
            listOf("selected:A", "lost", "ready:A:wifi", "links:A:pending", "lost",
                "ready:A:wifi", "links:A:changed", "ready:A:wifi", "links:A:dns-updated"),
            callbacks.events,
        )
    }

    @Test
    fun linksCachedForOneSelectionNeverReachAnother() {
        val callbacks = Callbacks()
        with(callbacks.selection) {
            available("A")
            linkProperties("A", "pending")
            available("B")
            linkProperties("A", "late")
            linkProperties("B", "current")
            capabilities("B", Capabilities(true, "cellular"))
            available("A")
            capabilities("A", Capabilities(true, "wifi"))
        }
        assertEquals(
            listOf("selected:A", "selected:B", "ready:B:cellular", "links:B:current",
                "selected:A", "ready:A:wifi"),
            callbacks.events,
        )
    }

    @Test
    fun nullCapabilitiesCanBeFollowedByUsableSameHandle() {
        val callbacks = Callbacks()
        with(callbacks.selection) {
            available("A")
            capabilities("A", null)
            linkProperties("A", "pending")
            capabilities("A", Capabilities(true, "wifi"))
            capabilities("A", Capabilities(true, "cellular"))
        }
        assertEquals(
            listOf("selected:A", "lost", "ready:A:wifi", "links:A:pending", "ready:A:cellular"),
            callbacks.events,
        )
    }

    @Test
    fun returningToPreviousHandlePublishesAFreshPhysicalPath() {
        val paths = PhysicalNetworkEpochs<String>()
        val selection = DefaultNetworkSelection(
            isUsable = { capabilities: Capabilities -> capabilities.physical },
            onSelected = paths::selecting,
            onNetwork = { network: String?, _: Capabilities? -> paths.select(network) },
            onLinks = { network: String, links: UnderlayLinks -> paths.update(network, links) },
        )
        val links = UnderlayLinks(
            UnderlayLinks.Egress("synthetic", emptySet(), emptySet()),
            UnderlayLinks.Dns(emptyList(), false, null, null),
        )
        selection.available("A")
        selection.capabilities("A", Capabilities(true, "wifi"))
        selection.linkProperties("A", links)
        val original = requireNotNull(paths.current)

        selection.available("B")
        assertNull(paths.current)
        selection.available("A")
        selection.capabilities("B", Capabilities(true, "cellular"))
        selection.linkProperties("B", links)
        assertNull(paths.current)

        selection.capabilities("A", Capabilities(true, "wifi"))
        selection.linkProperties("A", links)
        val restored = requireNotNull(paths.current)
        assertEquals("A", restored.network)
        assertTrue(restored.egressEpoch > original.egressEpoch)
        assertFalse(paths.isCurrent(original))
    }
}
