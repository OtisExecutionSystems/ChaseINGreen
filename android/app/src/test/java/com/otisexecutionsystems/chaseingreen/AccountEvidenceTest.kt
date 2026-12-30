package com.otisexecutionsystems.chaseingreen

import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AccountEvidenceTest {
    private val now = Instant.ofEpochSecond(1000)
    private val end = now.plusSeconds(30)
    private fun row(state: String = "account_eligible", flag: Any = true, expiry: Double = 1020.0,
                    account: String? = "a"): MovementInstrument {
        val item = JSONObject("""{"provider":"robinhood","product":"spot","symbol":"BTC-USD",
            "currency":"USD","native":"BTC-USD","execution_authority":false}""")
            .put("availability",state).put("account_eligible",flag).put("eligibility_expires",expiry)
        if (account != null) item.put("account_id",account).put("connection_id","c")
        val body = JSONObject().put("provider","robinhood").put("execution_authority",false)
            .put("instruments",org.json.JSONArray().put(item))
        return decodeMovements(body,"robinhood",now).unpriced.single()
    }

    @Test fun positiveEvidenceIsBoundAndShortLived() {
        assertEquals(CatalogAccess.ELIGIBLE,row().accessAt(now,end))
        for (item in listOf(row(account=null),row(flag="true"),row(expiry=1061.0),row("other")))
            assertEquals(CatalogAccess.UNKNOWN,item.accessAt(now,end))
        assertEquals(CatalogAccess.UNKNOWN,row().accessAt(now.plusSeconds(20),end))
        assertEquals(CatalogAccess.UNKNOWN,row(expiry=1050.0).accessAt(end,end))
        assertEquals(CatalogAccess.MARKET,row("market_only",JSONObject.NULL).accessAt(now,end))
    }

    @Test fun rotatingExpiryCannotTransferEligibilityOrOverrideDenial() {
        fun select(vararg items: MovementInstrument) = row().resolveTicket(end,now,emptyList(),items.toList())
        val refreshed = row(expiry=1040.0)
        assertEquals(refreshed,select(refreshed))
        assertNull(select(row(account="b")))
        assertNull(select(row(),refreshed))
        assertNull(select(row("restricted")))
        assertNull(select(row(flag=false)))
        assertEquals(CatalogAccess.MARKET,select(row("market_only",JSONObject.NULL))?.accessAt(now,end))
    }

    @Test fun publicScopeAndMissingOwnerCannotConferRights() {
        val item = row()
        val public = item.copy(listingEvidence=item.listingEvidence!!.copy(scope="public"))
        assertEquals(CatalogAccess.UNKNOWN,public.accessAt(now,end))
        assertEquals(CatalogAccess.UNKNOWN,item.copy(movementConnection=null).accessAt(now,end))
        assertEquals(CatalogAccess.RESTRICTED,item.copy(listingEvidence=item.listingEvidence.copy(cancelOnly=true)).accessAt(now,end))
    }

    @Test fun ledgerFailureAndPassiveInputsRemainDistinct() {
        val payload = JSONObject("""{"ledger_unavailable":"ACCESS_EVENT","market_evidence":{
            "identity_match":true,"observation_match":true,"action":"NO_TRADE","training_eligible":false,"execution_authorized":false,
            "as_of":1000,"groups":[{"provider":"kraken","product":"spot","currency":"USD","basis":"24h",
            "up":1,"neutral":0,"down":2,"receipt_only":1,"account_eligible":0,"catalog_buy":0,"catalog_sell_owned":0,"unverified":0}]}}""")
        fun lines() = marketInputs(payload)
        assertTrue(lines().first().contains("temporarily unavailable"))
        assertTrue(lines().last().contains("3 observations"))
        val evidence = payload.getJSONObject("market_evidence")
        val paths = JSONObject("""{"samples":3,"bullish":1,"bearish":1,"noise":1,"continuation":1,"reversal":0,
            "failed_breakout":0,"exhaustion_candidate":1,"accelerating":1,"book_samples":2,"buying_pressure":1,"selling_pressure":0}""")
        evidence.getJSONArray("groups").getJSONObject(0).put("paths",paths)
        assertTrue(lines().any { "1 bullish · 1 bearish" in it })
        assertTrue(lines().last().contains("1 bid"))
        paths.put("selling_pressure",2)
        assertTrue(runCatching { lines() }.isFailure)
        paths.put("selling_pressure",0)
        for (key in listOf("identity_match","observation_match","training_eligible","execution_authorized")) {
            evidence.put(key,!evidence.getBoolean(key))
            assertTrue(runCatching { lines() }.isFailure)
            evidence.put(key,!evidence.getBoolean(key))
        }
        payload.remove("market_evidence")
        assertEquals("Market inputs unavailable",lines().last())
    }

    @Test fun exactEntryScopeAndNoSubmission() {
        for (side in listOf("BUY","SELL")) {
            val check = BrokerReview("EURUSD",side,"MARKET","0.010","1.1","1.2","","0","5","50")
            val body = check.body("a","c")
            assertEquals("0.010",body.get("quantity"))
            assertEquals("QUALIFIED_RISK",body.get("execution_policy"))
            assertTrue(runCatching { check.copy(stop="").body("a","c") }.isFailure)
            val receipt = JSONObject(body.toString()).put("native_account_id","n").put("state","PREVIEW_ONLY")
                .put("observed_at",now.toString()).put("can_submit",false).put("blockers",org.json.JSONArray())
                .put("account_protection",JSONObject().put("result","NOT_CALCULATED"))
            assertTrue(check.receipt(receipt,body,"n").contains("unconfirmed"))
            assertTrue(runCatching { check.receipt(receipt,body,"other") }.isFailure)
            assertTrue(runCatching { check.receipt(receipt.put("can_submit",true),body,"n") }.isFailure)
        }
    }

    @Test fun exactManagementTargetAndReadOnlyScope() {
        for (action in listOf("STOP_LOSS","TAKE_PROFIT","BREAK_EVEN","PARTIAL_CLOSE","CLOSE_POSITION","CANCEL_PENDING")) {
            val target = BrokerTarget("target","EURUSD",action == "CANCEL_PENDING")
            val check = BrokerReview(target.symbol,target=target,action=action,value="0.1")
            val body = check.body("a","c")
            val response = JSONObject(body.toString()).put("qualified",true).put("execution_authorized",false)
                .put("qualification_scope","read_and_compile_only").put("observed_at",now.toString())
                .put("native_account_id","n").put("blockers",org.json.JSONArray())
            assertTrue(check.receipt(response,body,"n").contains("no order sent"))
            assertTrue(runCatching { check.receipt(response.put("target_id","other"),body,"n") }.isFailure)
            assertTrue(runCatching { check.copy(symbol="other").body("a","c") }.isFailure)
        }
    }

    @Test fun savedOrderAndChangeStatusStayBoundToOriginalEvidence() {
        val id="1b27abd0-cc25-4992-be83-dc2a09afce14"
        val row=JSONObject("""{"intent_id":"$id","account_id":"a","connection_id":"c","native_account_id":"n",
            "evidence_hash":"${"a".repeat(64)}","automatic_retry":false,"verified":false,"state":"unknown_broker_state"}""")
        val data=JSONObject("""{"canonical_account":"a","native_account":"n","connection":"c",
            "observed_at":"2026-12-28T20:00:00Z","positions_complete":true,"pending_complete":true,
            "positions":[],"pending":[]}""")
        val saved=JSONObject().put("intent",row).put("submission_attempted",true)
        for (ticket in listOf(true,false)) {
            val rows=org.json.JSONArray().put(row)
            val empty=org.json.JSONArray()
            data.put("unresolved",if (ticket) empty else rows)
            val item=decodeReadback(data,if (ticket) rows else empty,"a","c","n").unresolved.single()
            assertEquals("/match-trader/manual-management/${if(ticket) "tickets" else "intents"}/$id/status",item.path)
            fun checkStatus()=item.status(saved,"a","c","n")
            assertTrue(checkStatus().contains("unknown broker state"))
            for (field in listOf("intent_id","account_id","connection_id","native_account_id","evidence_hash","automatic_retry","verified")) {
                val original=row.get(field)
                row.put(field,if (original is Boolean) true else "other")
                assertThrows(IllegalArgumentException::class.java){checkStatus()}
                row.put(field,original)
            }
            row.put("verified",true).put("state","filled")
            assertTrue(checkStatus().contains("filled"))
            row.put("verified",false).put("state","unknown_broker_state")
        }
    }

    @Test fun incompleteSnapshotNeverMeansEmpty() {
        val data = JSONObject("""{"canonical_account":"a","native_account":"n","connection":"c",
            "observed_at":"2026-12-28T20:00:00Z","positions_complete":true,"pending_complete":true,
            "positions":[],"pending":[],"unresolved":[]}""")
        fun read() = decodeReadback(data,org.json.JSONArray(),"a","c","n")
        assertTrue(read().targets.isEmpty())
        data.put("pending_complete",false)
        assertTrue(runCatching { read() }.isFailure)
    }

    @Test fun catalogSidesExpireWithoutCreatingRights() {
        val item = row("unverified",JSONObject.NULL)
        val tagged = item.copy(listingEvidence=item.listingEvidence!!.copy(sides=listOf("sell_owned")))
        assertEquals(CatalogAccess.UNKNOWN,tagged.accessAt(now,end))
        assertEquals("Catalog only · sell owned",tagged.catalogLabel(now,end))
        assertNull(tagged.catalogLabel(now.plusSeconds(20),end))
        val exchange = item.copy(listingEvidence=item.listingEvidence.copy(surface="crypto_com_exchange"))
        assertNull(item.resolveTicket(end,now,emptyList(),listOf(exchange)))
    }

    @Test fun conflictsAreClassifiedWithoutDisplayingPrivateDetail() {
        assertTrue(brokerConflict("Current risk or margin exceeds owner confirmation limit").contains("exceeds"))
        assertTrue(brokerConflict("Qualified economics required for confirmation limits").contains("economics"))
        assertTrue(brokerConflict("Fresh provider evidence unavailable: RATE_LIMITED (private)").contains("limit"))
        assertFalse(brokerConflict("Fresh provider evidence unavailable: private").contains("private"))
        assertEquals(brokerConflict(null),brokerConflict("private"))
    }
}
