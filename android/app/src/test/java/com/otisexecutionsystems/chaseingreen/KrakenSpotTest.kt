package com.otisexecutionsystems.chaseingreen

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class KrakenSpotTest {
    private val now=Instant.parse("2026-12-28T00:00:00Z")
    private val request=SpotRequest("a","c","personal","XBTUSD",true,"1","10","8")
    private fun preview()=JSONObject("""{"intent":"b1849a85-b338-4cab-9c4a-adcb13cdbf23",
        "manual_enabled":true,"expires":"2026-12-28T00:00:45Z","digest":"${"a".repeat(64)}",
        "ticket":{"connection":"c","account":"a","scope":"personal","pair":"XXBTZUSD","alternate":"XBTUSD",
        "quote":"ZUSD","side":"buy","price":"10","quantity":"1","stop":"8","available":"15","bid":"9",
        "ask":"10","required":"10.04","fee":"0.04","exit_fee":"0.032","planned_loss":"2.072","pct":"0.4"}}""")
    @Test fun onceOnly() {
        val review=request.review(preview(),now)
        assertThrows(IllegalStateException::class.java){review.consume(request.copy(limit="11"),now)}
        val body=review.consume(request,now)
        assertTrue(body.getBoolean("confirm_live_execution"))
        assertEquals(5,body.length())
        assertThrows(IllegalStateException::class.java){review.consume(request,now)}
    }
    @Test fun disabledAndExpired() {
        val disabled=request.review(preview().put("manual_enabled",false),now)
        assertThrows(IllegalStateException::class.java){disabled.consume(request,now)}
        assertThrows(IllegalStateException::class.java){request.review(preview(),now).consume(request,now.plusSeconds(45))}
    }
    @Test fun exactBinding() {
        for (field in listOf("account","connection","scope","side","quote","stop","price","quantity","alternate","available")) {
            val j=preview()
            j.getJSONObject("ticket").put(field,"2")
            assertThrows(IllegalArgumentException::class.java){request.review(j,now)}
        }
    }
    @Test fun managedExitOnly() {
        val sell=request.copy(buy=false,stop="",limit="9")
        val j=preview()
        j.getJSONObject("ticket").put("side","sell").put("stop",JSONObject.NULL).put("price","9")
        assertFalse(sell.body().has("stop"))
        assertTrue(sell.review(j,now).display.contains("Exit entire"))
        assertThrows(IllegalArgumentException::class.java){request.copy(buy=false).body()}
    }
    @Test fun uncertainIsNotAccepted() {
        val j=JSONObject().put("state","broker_acknowledged").put("automatic_retry",false)
        assertThrows(IllegalArgumentException::class.java){spotAcknowledgement(j)}
        assertTrue(spotAcknowledgement(j.put("broker_order_id","ABC-123")).contains("unverified"))
        assertThrows(IllegalArgumentException::class.java){spotAcknowledgement(j.put("state","unknown_broker_state"))}
    }
    @Test fun verifiedOutcomesOnly() {
        val j=JSONObject("""{"spot_evidence":{"execution_authorized":false,"training_eligible":false,"outcomes":[{"provider":"kraken","product":"spot","source":"broker_readback","instrument":"XXBTZUSD","quote":"ZUSD","net":"-1.2","observed_at":"$now"}]}}""")
        assertTrue(spotEvidence(j).last().contains("-1.2"))
        j.getJSONObject("spot_evidence").put("training_eligible",true)
        assertTrue(spotEvidence(j).single().contains("unavailable"))
    }
    @Test fun errorLinkForDiagnosticsOnly() {
        val j=JSONObject("""{"connection_id":"b1849a85-b338-4cab-9c4a-adcb13cdbf23","provider":"kraken","ownership_type":"personal","is_active":true,"status":"error","binding_verified":true}""")
        val items=org.json.JSONArray().put(j)
        assertEquals("error",spotLinks(items).getValue(0).state)
        assertTrue(spotLinks(items.put(j)).isEmpty())
        for (field in listOf("binding_verified","is_active")) {
            val bad=JSONObject(j.toString()).put(field,false)
            assertTrue(spotLinks(org.json.JSONArray().put(bad)).isEmpty())
        }
    }
    @Test fun resultChecksConnectionAndSeparatesHistory() {
        val j=JSONObject("""{"connection":{"connection_id":"c","provider":"kraken","ownership_type":"personal","is_active":true},"sections":{"working":"RETURNED","closed":"FIRST_PAGE","fills":"BROKER_DENIED"},"records":[]}""")
        assertThrows(IllegalArgumentException::class.java){spotResults(j,request.copy(connection="other"))}
        val result=spotResults(j,request)
        assertTrue("partial" in result && "fills unavailable" in result && "No verified session" in result)
    }
}
