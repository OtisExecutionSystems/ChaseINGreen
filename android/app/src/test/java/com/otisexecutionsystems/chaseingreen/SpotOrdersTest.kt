package com.otisexecutionsystems.chaseingreen
import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import org.json.JSONObject

class SpotOrdersTest {
    val now=Instant.parse("2026-12-28T23:00:00Z")
    private val draft=SpotRequest("a","55b87f70-bf4b-432c-8bb5-d99c0bcc84eb","personal","XBTUSD",true,"","","")
    val report=JSONObject("""{"connection":{"provider":"kraken","connection_id":"${draft.connection}","is_active":true,"ownership_type":"personal","status":"connected"},
    "received_at":"$now","sections":{"working":"RETURNED"},
    "capabilities":{"authority_verified":true,"provider":"kraken","product_scope":"spot","execution_feature_enabled":true,"cancel_permitted":true,"trading_modification_permitted":true},
    "records":[{"section":"working","order_id":"ABC","symbol":"XBTUSD","side":"buy","order_type":"limit","status":"open","reference":"ABC","version":2,
    "management_blocker":null,"intent_id":"fd7d60df-ba03-4209-979f-ac76be94fd77","filled":"1","quantity":"3"}]}""")
    val row=report.getJSONArray("records").getJSONObject(0)
    @Test fun reductionAndCancel() {
        val action=spotChange(report,draft,row,"2",now)!!
        assertEquals("2",action.consume(now).get("volume"))
        assertTrue(runCatching { action.consume(now) }.isFailure)
        assertFalse(spotChange(report,draft,row,null,now)!!.consume(now).has("volume"))
        for(q in listOf("1","0","3","4","NaN")) assertNull(spotChange(report,draft,row,q,now))
    }
    @Test fun scopeAndProtection() {
        assertNull(spotChange(report,draft.copy(connection="other"),row,null,now))
        assertNull(spotChange(report,draft,row,null,now.plusSeconds(30)))
        assertNull(spotChange(report,draft,row.put("order_type","stop-loss"),null,now))
        row.put("order_type","limit").put("management_blocker","DENIED")
        assertNull(spotChange(report,draft,row,null,now))
        row.put("management_blocker",JSONObject.NULL)
        report.getJSONArray("records").put(row)
        assertNull(spotChange(report,draft,row,null,now))
    }
    @Test fun safeConflicts() {
        assertFalse(spotReason("private").contains("private"))
        assertTrue(spotReason("The Kraken quote expired or crossed. Refresh the review.").contains("expired"))
    }
}
