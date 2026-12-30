package com.otisexecutionsystems.chaseingreen

import java.util.zip.GZIPInputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

// Synthetic TESTUSD receipts generated offline by MACBOOK cee8cbcd
// bounded_fills using test_scoped_fills.Client. No user or production data.
class ScopedFillHistoryTest {
    private val draft = SpotRequest("", "00000000-0000-4000-8000-000000000001",
        "personal","",true,"","","")
    private fun receipt(name: String = "complete"): JSONObject {
        val file = requireNotNull(javaClass.getResourceAsStream("/kraken-receipts-offline.json.gz"))
        return GZIPInputStream(file).bufferedReader().use { JSONObject(it.readText()).getJSONObject(name) }
    }
    private fun reject(block: () -> Unit) = assertTrue(runCatching(block).isFailure)

    @Test fun olderPartialFillsRemainSeparateAndExact() {
        val response = runBlocking {
            readScopedFills(draft,3,{true}) { path ->
                assertEquals("/crypto-brokers/kraken/connections/${draft.connection}/order-results?fill_pages=3",path)
                receipt()
            }
        }
        val records = response.getJSONArray("records")
        assertEquals(103, records.length())
        assertTrue(spotResults(response,draft).startsWith("Complete"))
        val a=records.getJSONObject(50)
        val b=records.getJSONObject(51)
        assertEquals(a.getString("order_id"),b.getString("order_id"))
        assertNotEquals(a.getString("reference"),b.getString("reference"))
        assertEquals("0.01000001",a.getString("quantity"))
        assertEquals("12.345678901",a.getString("price"))
        assertEquals("Executed UTC 2023-11-14T22:13:20.050Z\nFee 0.0001234567 (currency unknown)",fillDetails(a))
        assertTrue(fillDetails(b).endsWith("Fee unavailable"))
        assertEquals("fixture-102",records.getJSONObject(102).getString("reference"))
    }

    @Test fun pageLimitsRateLimitsAndOverlapCannotProveAbsence() {
        for (name in listOf("limit","throttle","overlap")) {
            val report = receipt(name)
            assertTrue(spotResults(report,draft).startsWith("Partial"))
            reject { scopedFillSummary(report.put("complete",true),draft,3) }
        }
        reject { scopedFillSummary(receipt("limit"),draft,2) }
        for (pages in listOf(0,4)) reject { scopedFillPath(draft.connection,pages) }
    }

    @Test fun pagingCoversEveryFillExactlyOnce() {
        for (n in listOf(0,1,8,50,51,100,103,150)) {
            val indices = (0 until (n+7)/8).flatMap { historyPage(it,n) }
            assertEquals((0 until n).toList(),indices)
        }
        for (pages in 1..3) {
            val r=receipt("limit").put("pages_read",pages)
            val rows=r.getJSONArray("records")
            while (rows.length()>pages*50) rows.remove(rows.length()-1)
            assertTrue(spotResults(r,draft).startsWith("Partial"))
        }
    }

    @Test fun noRecordsRequiresExplicitCoverage() {
        val r=receipt().put("pages_read",1).put("records",org.json.JSONArray())
        assertTrue(spotResults(r,draft).startsWith("Complete"))
        reject { scopedFillSummary(r.put("more_available",true),draft,1) }
        val missing=receipt()
        missing.getJSONArray("records").getJSONObject(0).remove("executed_at")
        reject { scopedFillSummary(missing,draft,3) }
        val invalid=receipt()
        invalid.getJSONObject("connection").put("is_active",false)
        reject { scopedFillSummary(invalid,draft,3) }
    }

    @Test fun rejectScopeChangeAndLegacyResponse() {
        reject { scopedFillSummary(receipt(),draft.copy(scope="business"),3) }
        reject { scopedFillSummary(receipt(),draft.copy(connection="00000000-0000-4000-8000-000000000002"),3) }
        var current=true
        reject { runBlocking { readScopedFills(draft,3,{current}) { current=false;receipt() } } }
        reject { runBlocking { readScopedFills(draft,3,{true}) { receipt().apply { remove("pages_read") } } } }
    }

    @Test fun rejectBadLinkageOrWrongTimeAndPreserveLegacyNativeTime() {
        for ((key,value) in listOf("reference" to "fixture-0", "order_id" to "",
            "executed_at" to "2024-01-01T00:00:00Z","time" to "0","fee" to "NaN","filled" to "1")) {
            val report=receipt()
            report.getJSONArray("records").getJSONObject(50).put(key,value)
            reject { scopedFillSummary(report,draft,3) }
        }
        val row=receipt().getJSONArray("records").getJSONObject(0)
        row.remove("executed_at")
        assertEquals("2023-11-14T22:13:20.050Z",fillInstant(row).toString())
        row.remove("time")
        assertTrue(fillDetails(row).startsWith("Executed UTC unavailable"))
    }
}
