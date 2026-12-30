package com.otisexecutionsystems.chaseingreen

import org.junit.Assert.*
import org.junit.Test

class DiscoverClockTest {
    @Test fun onlyWaitForPublicReceiptWithinOneSecond() {
        val body=org.json.JSONObject("""{"instruments":[{"price":12,"received":1000.75},
            {"price":2,"received":1002},{"price":1,"observed":1000.88,"received":1000.99}]}""")
        assertEquals(750L, movementWaitMs(body,"kraken",1000.0))
        assertEquals(750L, movementWaitMs(body,"coinbase",1000.0))
        assertEquals(0L, movementWaitMs(body,"ibkr",1000.0))
        assertEquals(0L, movementWaitMs(body,"kraken",1001.99+1))
    }
    @Test fun boundedWaitUsesRealTimeAndOriginalDeadline() {
        assertEquals(463L, receiptWaitMs(1000.4629, 1000.0))
        assertEquals(1000L, receiptWaitMs(1001, 1000.0))
        for (invalid in listOf(null, 999, 1000, 1001.001, Double.NaN, Double.POSITIVE_INFINITY))
            assertEquals(0L, receiptWaitMs(invalid, 1000.0))
        assertFalse(validWindow(999.0, 1000.4629, 1001.0, 1000.0, 15))
        assertTrue(validWindow(999.0, 1000.4629, 1001.0, 1000.463, 15))
        assertFalse(validWindow(999.0, 1000.4629, 1001.0, 1001.0, 15))
    }
}
