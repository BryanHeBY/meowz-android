package org.rusttier.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HostedPortScopeMigrationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun selectionFactoryValidatesConfigurationAndEntrance() {
        assertEquals(7L, requireNotNull(HostedPortForwardingControl.Selection.create(7L)).configuration)
        assertEquals("10.244.4.1", requireNotNull(HostedPortForwardingControl.Selection.create(7L, "10.244.4.1")).entrance)
        assertNull(HostedPortForwardingControl.Selection.create(0L))
        assertNull(HostedPortForwardingControl.Selection.create(7L, "not-an-ip"))
    }

    @Test fun v1DraftStorePersistsBothEnabledAndLabel() {
        val file = temporary.root.resolve("new-port-rules")
        val store = RustTierPortDraftStore(file)
        val initial = store.load()
        assertEquals(PortSourceSubnets.AllAuthorized, initial.sources)
        val rule = requireNotNull(
            PortMappingDraft.validate(
                transport = MappedTransport.BOTH,
                entry = "39121-39122",
                service = "40121-40122",
                target = "127.0.0.1",
                enabled = false,
                label = "ssh",
            ),
        )
        val stored = (store.save(initial, listOf(rule), "10.244.4.0/24") as PortDraftSaveResult.Saved).snapshot
        assertTrue(file.readText().startsWith("v1\t1\t10.244.4.0/24\n"))
        assertEquals(stored, store.load())
        assertEquals(MappedTransport.BOTH, stored.rules.single().transport)
        assertFalse(stored.rules.single().enabled)
        assertEquals("ssh", stored.rules.single().label)
    }

    @Test fun bothTransportConflictsWithTcpAndUdpOnSameRange() {
        val both = requireNotNull(PortMappingDraft.validate(MappedTransport.BOTH, "39121", "40121", "127.0.0.1"))
        val tcp = requireNotNull(PortMappingDraft.validate(MappedTransport.TCP, "39121", "40121", "127.0.0.1"))
        val udp = requireNotNull(PortMappingDraft.validate(MappedTransport.UDP, "39121", "40121", "127.0.0.1"))
        assertTrue(both.conflictsWith(tcp))
        assertTrue(both.conflictsWith(udp))
        assertFalse(tcp.conflictsWith(udp))
    }
}
