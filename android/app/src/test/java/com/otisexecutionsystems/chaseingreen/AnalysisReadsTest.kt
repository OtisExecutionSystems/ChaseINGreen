package com.otisexecutionsystems.chaseingreen

import org.junit.Assert.*
import org.junit.Test

class AnalysisReadsTest {
    private val reads = AnalysisReads()

    @Test fun missingCandlesAndPriceStayDistinct() {
        val reasons = marketEvidenceWarnings(listOf("INSUFFICIENT_MARKET_EVIDENCE",
            "QUOTE_STALE", "H4_UNAVAILABLE", "H4_UNAVAILABLE"))
        assertEquals(2, reasons.size)
        assertTrue(reasons.first().contains("stale"))
        assertTrue(reasons.last().contains("four-hour"))
        assertEquals("No quote is available for this symbol.",
            marketEvidenceWarnings(listOf("QUOTE_UNAVAILABLE")).single())
        assertTrue(marketEvidenceWarnings(listOf("INSUFFICIENT_MARKET_EVIDENCE")).isEmpty())
    }

    @Test fun partialReadCanRetryImmediately() {
        val request = reads.begin("QQQ")
        reads.receivedOpportunity(request, 10)
        assertFalse(reads.fresh("QQQ", 11))
        reads.receivedContext(request, 30)
        assertTrue(reads.fresh("QQQ", 31))
        assertFalse(reads.fresh("TQQQ", 31))
        assertFalse(reads.fresh("QQQ", 180010))
    }

    @Test fun returningToSymbolCannotReviveOldRead() {
        val old = reads.begin("QQQ")
        reads.begin("TQQQ")
        val current = reads.begin("QQQ")
        assertFalse(reads.current(old, "QQQ"))
        reads.receivedContext(old, 100)
        reads.receivedOpportunity(current, 101)
        assertFalse(reads.fresh("QQQ", 102))
        reads.invalidate()
        assertFalse(reads.current(current, "QQQ"))
        reads.receivedContext(current, 103)
        assertFalse(reads.fresh("QQQ", 104))
    }
}
