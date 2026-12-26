package io.github.bryanheby.meowz.android.bg

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.rusttier.android.HostedPortForwardingControl
import org.rusttier.android.MappedTransport
import org.rusttier.android.PortDraftSaveResult
import org.rusttier.android.PortMappingDraft
import org.rusttier.android.RustTierPortDraftStore

class HostedPortDraftHandoffTest {
    @get:Rule val storage = TemporaryFolder()

    @Test fun selectionRequiresAPersistedRevisionAndAnOptionalNumericEntrance() {
        assertNotNull(HostedPortForwardingControl.Selection.create(7L))
        assertNotNull(HostedPortForwardingControl.Selection.create(7L, "192.0.2.11"))
        assertNull(HostedPortForwardingControl.Selection.create(0L))
        assertNull(HostedPortForwardingControl.Selection.create(7L, "not-an-ip"))
    }

    // Settings and the VPN open independent handles to the same private directory.
    @Test fun concurrentEditorsMustNotBothPublishTheSameRevision() {
        val stores = List(2) { RustTierPortDraftStore.inStorage(storage.root) }
        val initial = stores.first().load()
        val writers = Executors.newFixedThreadPool(2)
        val start = CyclicBarrier(2)
        try {
            val calls = stores.mapIndexed { index, store ->
                writers.submit<PortDraftSaveResult> {
                    val rule = requireNotNull(PortMappingDraft.validate(
                        MappedTransport.TCP, (30000 + index).toString(), "2222", "127.0.0.1",
                    ))
                    start.await(10, TimeUnit.SECONDS)
                    store.save(initial, listOf(rule))
                }
            }
            val results = calls.map { it.get(20, TimeUnit.SECONDS) }
            val saved = results.filterIsInstance<PortDraftSaveResult.Saved>().single()
            assertEquals(1, results.count { it == PortDraftSaveResult.Changed })
            stores.forEach { assertEquals(saved.snapshot, it.load()) }
        } finally {
            writers.shutdownNow()
        }
    }
}
