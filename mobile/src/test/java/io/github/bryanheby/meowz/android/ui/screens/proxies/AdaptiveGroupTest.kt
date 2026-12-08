package io.github.bryanheby.meowz.android.ui.screens.proxies

import io.github.bryanheby.meowz.android.api.AdaptiveMember
import io.github.bryanheby.meowz.android.ui.screens.providers.adaptiveGroupNamesFromYaml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveGroupTest {
    @Test fun classifiesOnlyAdaptiveLoadBalanceGroupsInBlockAndFlowYaml() {
        val yaml = """
            proxies:
              - {name: unrelated, type: load-balance, strategy: adaptive}
            proxy-groups:
              - name: "smart automatic"
                type: load-balance
                strategy: adaptive
                proxies: [A, B]
              - {name: fast, type: load-balance, strategy: adaptive, proxies: [A, B]}
              - {name: plain, type: load-balance, strategy: round-robin}
              - {name: selector, type: select, strategy: adaptive}
        """.trimIndent()
        assertEquals(setOf("smart automatic", "fast"), adaptiveGroupNamesFromYaml(yaml))
    }

    @Test fun rejectsInvalidSharesWithoutMisrepresentingZero() {
        val item = AdaptiveMember("test", 0.0, 1.0)
        assertEquals(0.0f, item.tcpFraction)
        assertEquals(1.0f, item.udpFraction)
        assertNull(item.copy(share = -0.01).tcpFraction)
        assertNull(item.copy(udpShare = 1.01).udpFraction)
        assertNull(item.copy(udpShare = Double.NaN).udpFraction)
    }

    @Test fun onlySelectableGroupsAllowSelection() {
        assertFalse(ProxyGroupUi("automatic", "LoadBalance", "", emptyList()).selectable)
        assertTrue(ProxyGroupUi("manual", "Selector", "", emptyList()).selectable)
    }
}
