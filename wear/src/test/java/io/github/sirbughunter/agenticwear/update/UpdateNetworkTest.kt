package io.github.sirbughunter.agenticwear.update

import org.junit.Assert.*
import org.junit.Test

class UpdateNetworkTest {
    @Test fun wifiWinsEvenWhenCellularArrivesFirst() {
        val routes = UpdateNetworkRoute<String>()
        routes.available("cell", UpdateTransport.CELLULAR)
        assertTrue(routes.available("wifi", UpdateTransport.WIFI))
        assertEquals("wifi", routes.current())
        assertFalse(routes.available("cell2", UpdateTransport.CELLULAR))
        assertEquals("wifi", routes.current())
    }
    @Test fun lateWifiCanReplaceTheDefaultFallbackDuringTheTransfer() {
        val routes = UpdateNetworkRoute<String>()
        assertNull(routes.current())
        assertTrue(routes.available("late-wifi", UpdateTransport.WIFI))
        assertEquals("late-wifi", routes.current())
    }
    @Test fun wifiLossUsesCellularBeforeTheDefaultFallback() {
        val routes = UpdateNetworkRoute<String>()
        routes.available("cell", UpdateTransport.CELLULAR); routes.available("wifi", UpdateTransport.WIFI)
        assertTrue(routes.lost("wifi")); assertEquals("cell", routes.current())
        assertTrue(routes.lost("cell")); assertNull(routes.current())
    }
    @Test fun staleLossCallbacksCannotRemoveTheNewWifiNetwork() {
        val routes = UpdateNetworkRoute<String>()
        routes.available("wifi1", UpdateTransport.WIFI); routes.available("wifi2", UpdateTransport.WIFI)
        assertFalse(routes.lost("wifi1")); assertEquals("wifi2", routes.current())
    }
    @Test fun unchangedCallbacksDoNotInterruptTheCurrentDownloadAgain() {
        val routes = UpdateNetworkRoute<String>()
        assertTrue(routes.available("wifi", UpdateTransport.WIFI))
        assertFalse(routes.available("wifi", UpdateTransport.WIFI))
        assertFalse(routes.lost("unknown"))
    }
    @Test fun releaseClearsBothHeldNetworks() {
        val routes = UpdateNetworkRoute<String>()
        routes.available("wifi", UpdateTransport.WIFI); routes.available("cell", UpdateTransport.CELLULAR)
        routes.clear(); assertNull(routes.current())
    }
}
