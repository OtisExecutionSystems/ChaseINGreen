package com.otisexecutionsystems.chaseingreen

import org.json.JSONObject
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class KrakenSpotTest {
    @Test fun readbackKeepsExactAssetsAndSeparatesReservedFunds() {
        val balance=JSONObject("""{"observed_at":"2026-12-29T12:01:00Z","assets":[
            {"asset":"ZUSD","total":"2","available":"1","reserved":"1"},
            {"asset":"ETH.S","total":"0.5","available":"0","reserved":"0"},
            {"asset":"ETH","total":"0","available":"0","reserved":"0"}]}""")
        val lines=krakenBalanceReadback(balance)
        assertEquals(4,lines.size)
        assertTrue(lines[2].contains("available 1 · reserved 1"))
        assertTrue(lines[3].startsWith("ETH.S"))
        balance.getJSONArray("assets").getJSONObject(2).put("asset","ZUSD")
        assertThrows(IllegalArgumentException::class.java){krakenBalanceReadback(balance)}
    }
    @Test fun syncFailuresUseSafeCategories() {
        assertTrue(krakenFailure(ApiStatus(503,0,"SNAPSHOT database permission denied")).contains("SNAPSHOT"))
        assertTrue(krakenFailure(KrakenReadbackChanged()).contains("changed"))
        assertTrue(krakenFailure(Unauthorized()).contains("Session"))
        for(e in listOf(java.io.IOException("private"),IllegalArgumentException("private"),Exception("private")))
            assertFalse(krakenFailure(e).contains("private"))
    }
    private val now=Instant.parse("2026-12-28T00:00:00Z")
    private val request=SpotRequest("a","c","personal","XBTUSD",true,"1","10","8")
    private fun preview()=JSONObject("""{"intent":"b1849a85-b338-4cab-9c4a-adcb13cdbf23",
        "manual_enabled":true,"expires":"2026-12-28T00:00:45Z","digest":"${"a".repeat(64)}",
        "ticket":{"connection":"c","account":"a","scope":"personal","pair":"XXBTZUSD","alternate":"XBTUSD",
        "quote":"ZUSD","side":"buy","price":"10","quantity":"1","stop":"8","available":"15","bid":"9",
        "ask":"10","required":"10.04","fee":"0.04","exit_fee":"0.032","planned_loss":"2.072","pct":"0.4"}}""")
    @Test fun quoteCostsStayBoundToTheTicket() {
        val j=preview()
        val costs=JSONObject("""{"source":"TradeVolume","estimated":true,"execution_authority":false,
          "pair":"XXBTZUSD","taker_pct":"0.4","spread":"1","break_even_bid":"10.09",
          "bid_depth_sufficient":true,"estimated_unwind_net":"-1.076"}""")
        val ticket=j.getJSONObject("ticket").put("cost_review",costs).put("bid_size","1")
        assertTrue(request.review(j,now).display.contains("-1.076"))
        for ((key,bad) in listOf("break_even_bid" to "10.01","estimated_unwind_net" to "-0.001")) {
            val original=costs.getString(key)
            costs.put(key,bad)
            assertThrows(IllegalArgumentException::class.java){request.review(j,now)}
            costs.put(key,original)
        }
        ticket.put("bid_size","0.5")
        assertThrows(IllegalArgumentException::class.java){request.review(j,now)}
        costs.put("bid_depth_sufficient",false).remove("estimated_unwind_net")
        assertTrue(request.review(j,now).display.contains("Insufficient bid size"))
        costs.put("pair","AIOUSD")
        assertThrows(IllegalArgumentException::class.java){request.review(j,now)}
    }
    @Test fun closedLotRequiresBothFeeLegsAndMatchingNet() {
        val j=JSONObject("""{"spot_evidence":{"training_eligible":false,"execution_authorized":false,
            "outcomes":[{"provider":"kraken","source":"broker_readback","product":"spot","instrument":"AIOUSD",
            "quote":"ZUSD","net":"-0.20","observed_at":"2026-12-28T00:00:00Z",
            "broker_costs":{"gross":"0.8","entry_fee":"0.49","exit_fee":"0.51","total_fees":"1"}}]}}""")
        assertTrue("fees USD 1" in spotEvidence(j).last())
        j.getJSONObject("spot_evidence").getJSONArray("outcomes").getJSONObject(0).put("net","1")
        assertTrue("unavailable" in spotEvidence(j).single())
    }
    @Test fun refreshCoalescesOnlyExactOwnerAndBinding() = runBlocking {
        var clock=100L
        val gate=KrakenRefresh { clock }
        val key=AccountKey("id","kraken","c","id","c")
        var calls=0
        val paused=CompletableDeferred<Unit>()
        val expected=KrakenReceipt(now,false,true)
        val pending=List(2) {
            async(start=CoroutineStart.UNDISPATCHED) {
                gate.run("owner",key,"personal"){calls++; paused.await();expected}
            }
        }
        assertEquals(1,calls)
        gate.run("owner",key.copy(connection="b"),"business"){calls++;expected}
        gate.run("second",key,"personal"){calls++;expected}
        assertEquals(3,calls)
        paused.complete(Unit)
        assertEquals(listOf(expected,expected),pending.awaitAll())
        try {gate.run("owner",key,"personal"){throw ApiStatus(429,90000)};fail()}
        catch (_:ApiStatus) {}
        clock+=89000
        try {gate.run("owner",key,"personal"){error("sent too early")};fail()}
        catch (e:KrakenRetry) {assertTrue(e.seconds>=1)}
        assertEquals(expected,gate.run("owner",key.copy(connection="b"),"business"){expected})
        clock+=2100
        assertEquals(expected,gate.run("owner",key,"personal"){expected})
    }
    @Test fun syncReceiptChecksExactCaptureAndSafeFailureFields() {
        val receipt=JSONObject().put("verified",true).put("captured_at",now.toString())
        val result=JSONObject().put("snapshot_readback",receipt)
        checkKrakenReadback(result,now)
        assertThrows(IllegalArgumentException::class.java){checkKrakenReadback(result,now.plusMillis(1))}
        receipt.put("verified",false)
        assertThrows(IllegalArgumentException::class.java){checkKrakenReadback(result,now)}
        val error=JSONObject().put("stage","SNAPSHOT").put("operation","UPDATE_SNAPSHOT").put("sqlstate","42501")
        assertEquals("SNAPSHOT � update database permission denied",krakenSyncFailure(error))
        error.put("operation","private").put("stage","READBACK")
        assertEquals("READBACK database permission denied",krakenSyncFailure(error))
    }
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
        val t=j.getJSONObject("ticket").put("estimated_close_net","-1.040").put("entry_cost","10")
        assertTrue("after fees · ZUSD -1.040" in sell.review(j,now).display)
        t.remove("entry_cost")
        assertFalse("after fees" in sell.review(j,now).display)
        val buy=preview()
        buy.getJSONObject("ticket").put("estimated_close_net","999").put("entry_cost","10")
        assertFalse("999" in request.review(buy,now).display)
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
        val row=j.getJSONObject("spot_evidence").getJSONArray("outcomes").getJSONObject(0)
        val context=JSONObject("""{"identity":["kraken","spot","XXBTZUSD","USD"],"receipt_only":true,"execution_authority":false,"direction":-1,"noise":false}""")
        row.put("entry_observation",context).put("exit_kind","protective_stop")
        assertTrue("Protective stop · historical entry review · falling" in spotEvidence(j).last())
        row.put("exit_kind","owned_exit")
        assertTrue("Owned position exit" in spotEvidence(j).last())
        context.put("execution_authority",true)
        assertFalse("historical" in spotEvidence(j).last())
        context.put("execution_authority",false).getJSONArray("identity").put(2,"ETHUSD")
        assertFalse("historical" in spotEvidence(j).last())
        assertFalse(spotEvidence(j).any { "drawdown" in it })
        j.getJSONObject("spot_evidence").put("single_scope",true)
        assertTrue(spotEvidence(j).any { "net USD -1.2 · realized drawdown USD 1.2" in it })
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
    @Test fun reconciliationErrorOverridesPreviouslyVerifiedProtectionAndNet() {
        val j=JSONObject("""{"connection":{"connection_id":"c","provider":"kraken","ownership_type":"personal","is_active":true},"sections":{"working":"RETURNED","closed":"RETURNED","fills":"RETURNED"},"records":[],"performance":{"currency":"ZUSD","realized_net":"-12.34","protection":"verified","stopped":true}}""")
        assertFalse("Stop verified" in spotResults(j,request))
        val performance=j.getJSONObject("performance")
        performance.put("realized_drawdown","14.13")
        assertFalse("drawdown" in spotResults(j,request))
        performance.put("closed_count",3)
        assertTrue("drawdown · ZUSD 14.13 · 3 closed" in spotResults(j,request))
        assertTrue("Managed position" !in spotResults(j,request))
        performance.put("managed_pair","XXBTZUSD").put("managed_quantity","0.010").put("last_closed_net","2.05")
        performance.put("entry_cost","712.5300").put("verified_trigger","69000.125")
        performance.put("protection","confirmed_absent")
        assertTrue("69000.125" !in spotResults(j,request))
        performance.put("protection","verified")
        performance.put("verified_trigger","-1")
        assertThrows(IllegalArgumentException::class.java){spotResults(j,request)}
        performance.put("verified_trigger","69000.125")
        val result=spotResults(j,request)
        assertTrue("Total entry cost including fee · USD 712.5300" in result)
        assertTrue("Verified stop trigger · USD 69000.125" in result)
        assertTrue("XXBTZUSD · quantity 0.010" in result && "Last closed net USD 2.05" in result)
        assertTrue("Stop verified" in result && "USD -12.34" in result && "entry stopped" in result)
        j.put("reconciliation_error","unresolved")
        val uncertain=spotResults(j,request)
        assertFalse("14.13" in uncertain)
        assertTrue("712.5300" !in uncertain && "69000.125" !in uncertain)
        assertTrue("XXBTZUSD" !in uncertain && "2.05" !in uncertain)
        assertTrue("No verified session" in uncertain && "Stop verified" !in uncertain && "-12.34" !in uncertain)
    }
    @Test fun nullableClosedAndManagedFieldsAreIndependent() {
        val j=JSONObject("""{"connection":{"connection_id":"c","provider":"kraken","ownership_type":"personal","is_active":true},"sections":{},"records":[],"performance":{"currency":"USD","realized_net":"0","managed_pair":null,"managed_quantity":null,"last_closed_net":"-0.25"}}""")
        val closed=spotResults(j,request)
        assertTrue("Managed position" !in closed && "Last closed net USD -0.25" in closed)
        val p=j.getJSONObject("performance").put("last_closed_net",JSONObject.NULL).put("managed_pair","ETHUSD")
        assertThrows(Exception::class.java){spotResults(j,request)}
        p.put("managed_quantity","0")
        assertThrows(IllegalArgumentException::class.java){spotResults(j,request)}
        p.put("managed_quantity","1")
        val open=spotResults(j,request)
        assertTrue("ETHUSD" in open && "Last closed" !in open)
    }
    @Test fun mixedOutcomeSourcesNeverProduceAReconciledTotal() {
        val row=JSONObject("""{"provider":"kraken","product":"spot","source":"broker_readback","instrument":"XXBTZUSD","quote":"ZUSD","net":"1.23","observed_at":"$now"}""")
        val rows=org.json.JSONArray().put(row).put(JSONObject(row.toString()).put("source","simulation"))
        val evidence=JSONObject().put("training_eligible",false).put("execution_authorized",false).put("outcomes",rows)
        val payload=JSONObject().put("spot_evidence",evidence)
        assertTrue(spotEvidence(payload).single().contains("unavailable"))
        evidence.put("outcomes",org.json.JSONArray().put(row)).put("execution_authorized",true)
        assertTrue(spotEvidence(payload).single().contains("unavailable"))
    }
    @Test fun resultChecksConnectionAndSeparatesHistory() {
        val j=JSONObject("""{"connection":{"connection_id":"c","provider":"kraken","ownership_type":"personal","is_active":true},"sections":{"working":"RETURNED","closed":"FIRST_PAGE","fills":"BROKER_DENIED"},"records":[]}""")
        assertThrows(IllegalArgumentException::class.java){spotResults(j,request.copy(connection="other"))}
        val result=spotResults(j,request)
        assertTrue("partial" in result && "fills unavailable" in result && "No verified session" in result)
    }
}
