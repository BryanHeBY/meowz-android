package io.github.bryanheby.meowz.android.ui.nav

import io.github.bryanheby.meowz.android.traffic.TrafficGroup
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficFilter
import io.github.bryanheby.meowz.android.ui.screens.trafficdetails.TrafficPeriod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrafficNavigationTest {
    @Test
    fun appRankingOpensOnlyThatAppGroupedByHost() {
        assertEquals(
            Dest.TrafficDetails(app = "org.example.browser", opened = "App", by = "Host"),
            trafficDrillDown(TrafficFilter(), TrafficPeriod.Today, TrafficGroup.App, "org.example.browser"),
        )
        assertNull(trafficDrillDown(TrafficFilter(), TrafficPeriod.Today, TrafficGroup.App, ""))
        assertNull(trafficDrillDown(TrafficFilter(app = "one"), TrafficPeriod.Today, TrafficGroup.App, "two"))
    }

    @Test
    fun opensFirstRemainingGroupInTheSamePeriod() {
        assertEquals(
            Dest.TrafficDetails(period = "LastMonth", by = "App", host = "example.test", opened = "Host"),
            trafficDrillDown(TrafficFilter(), TrafficPeriod.LastMonth, TrafficGroup.Host, "example.test"),
        )
    }

    @Test
    fun preservesPreviousNetworkHostAndAppSelections() {
        val filter = TrafficFilter(host = "example.test", network = "Wi-Fi")
        assertEquals(
            Dest.TrafficDetails(
                period = "ThisMonth",
                by = "Policy",
                host = "example.test",
                app = "org.example.browser",
                network = "Wi-Fi",
                opened = "App",
            ),
            trafficDrillDown(filter, TrafficPeriod.ThisMonth, TrafficGroup.App, "org.example.browser"),
        )
    }

    @Test
    fun doesNotOpenAnotherPageWhenTheLastGroupIsSelected() {
        val filter = TrafficFilter(host = "example.test", app = "org.example.browser", policy = "DIRECT")
        assertNull(trafficDrillDown(filter, TrafficPeriod.Today, TrafficGroup.Interface, "Wi-Fi"))
    }
}
