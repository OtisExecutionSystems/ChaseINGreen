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
            "identity_match":true,"action":"NO_TRADE","training_eligible":false,"execution_authorized":false,
            "as_of":1000,"groups":[{"provider":"kraken","product":"spot","currency":"USD","basis":"24h",
            "up":1,"neutral":0,"down":2,"receipt_only":1,"account_eligible":0}]}}""")
        fun lines() = marketInputs(payload)
        assertTrue(lines().first().contains("database access"))
        assertTrue(lines().last().contains("3 observations"))
        val evidence = payload.getJSONObject("market_evidence")
        for (key in listOf("identity_match","training_eligible","execution_authorized")) {
            evidence.put(key,!evidence.getBoolean(key))
            assertTrue(runCatching { lines() }.isFailure)
            evidence.put(key,!evidence.getBoolean(key))
        }
        payload.remove("market_evidence")
        assertEquals("Market inputs unavailable",lines().last())
    }
}
