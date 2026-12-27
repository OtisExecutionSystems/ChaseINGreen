package com.otisexecutionsystems.chaseingreen

import org.junit.Assert.*
import org.junit.Test
import com.otisexecutionsystems.chaseingreen.ChaseDestination.*

class FunctionalParityTest {
    @Test fun nestedRoutesRetainParents() {
        for ((parent,child) in listOf(ADMIN to AUTOMATION, ACCOUNT to GOLD, BATCAVE to CALENDAR, TRADER_OS to CALENDAR)) {
            val prior = arrayListOf(HOME,parent)
            assertEquals(prior,pushDestination(prior,child).dropLast(1))
        }
        assertEquals(listOf(ACCOUNT),pushDestination(listOf(ACCOUNT),GOLD).dropLast(1))
    }
    @Test fun homeTabDoesNotLoop() {
        assertEquals(listOf(HOME),pushDestination(listOf(HOME,DISCOVER),HOME))
    }
    @Test fun customerPatchOnlyIncludesEdits() {
        val payload = customerPatch(mapOf("notes" to " ", "is_secret" to "false"))
        assertTrue(payload.isNull("notes"))
        assertEquals(false,payload.get("is_secret"))
        assertEquals(2,payload.length())
        for (key in listOf("is_admin","is_gold","id","trading_enabled"))
            assertThrows(IllegalStateException::class.java) { customerPatch(mapOf(key to "true")) }
        assertThrows(IllegalArgumentException::class.java) { customerPatch(mapOf("plan" to "unknown")) }
    }
    @Test fun watchListOnlyWritesObservationFields() {
        val items = List(11) { WatchPreference("id$it","symbol",false,it) }
        val body = watchPatch(4,items)
        assertEquals(2,body.length())
        assertEquals(4,body.getInt("revision"))
        assertEquals(3,body.getJSONArray("instruments").getJSONObject(0).length())
        assertThrows(IllegalArgumentException::class.java) { watchPatch(-1,items) }
        assertThrows(IllegalArgumentException::class.java) { watchPatch(4,List(11){items.first()}) }
    }

    @Test fun missingMetricIsUnknownAndPartialCoverageVisible() {
        val data = org.json.JSONObject("""{"sample_truncated":true,"overview":{"dau":null,"wau":0}}""")
        val result = metricSections(data)
        assertTrue(result.getValue("Coverage").contains("Partial sample: true"))
        assertEquals(listOf("Dau: unknown","Wau: 0"),result["Overview"])
    }
}
