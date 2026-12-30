package com.otisexecutionsystems.chaseingreen

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class DiscoverMovementsTest {
    @Test fun cooldownRespectsProviderAndLongerRetryHeader() {
        assertEquals(120000L, movementCooldown("match_trader", 2000L))
        assertEquals(180000L, movementCooldown("aqua_perps", 180000L))
        assertEquals(30000L, movementCooldown("ibkr", 0L))
    }

    @Test fun publicIbkrListingIsSearchableAndCannotGrantAccountAccess() {
        assertEquals("aqua_perps", movementProviders.last())
        val body = org.json.JSONObject("""{"provider":"ibkr","execution_authority":false,"instruments":[
          {"provider":"ibkr","native":"320227571","symbol":"QQQ","product":"STK","currency":"USD",
           "listing_scope":"public","availability":"market_only","price":null,"execution_authority":false}]}""")
        val now = Instant.ofEpochSecond(100)
        System.getenv("CIG_IBKR_FIXTURE")?.let { file ->
            val data = org.json.JSONObject(java.io.File(file).readText())
            val all = decodeMovements(data, "ibkr", now)
            assertEquals(56, all.unpriced.size)
            println("Verified 56 account-independent IBKR listings from the API fixture")
            assertTrue(all.prices.isEmpty())
            val raw = data.getJSONArray("instruments")
            repeat(raw.length()) { i ->
                val row = raw.getJSONObject(i)
                val query = row.getString("symbol")
                val item = tickerBands(all.unpriced,query) { tickerRank(query,it.symbol,it.native) }[0]!!.single()
                assertEquals(row.getString("native"),item.native)
                assertEquals(row.getString("exchange"),item.exchange)
                assertNull(item.movementAccount)
                assertNotNull(item.resolveTicket(now.plusSeconds(30),now,emptyList(),all.unpriced))
            }
        }
        val catalog = decodeMovements(body, "ibkr", now)
        assertTrue(catalog.prices.isEmpty())
        val listing = catalog.unpriced.single()
        val deadline = now.plusSeconds(30)
        assertEquals("QQQ", listing.symbol)
        assertEquals(CatalogAccess.MARKET, listing.accessAt(now, deadline))
        assertEquals(listing, listing.resolveTicket(deadline, now, emptyList(), catalog.unpriced))
        assertTrue(listing.validListing(deadline, deadline.plusSeconds(1)))
        assertFalse(listing.validListing(deadline, deadline.plusSeconds(270)))
        assertFalse(listing.copy(movementAccount="a", movementConnection="b").validListing(deadline, deadline))
        assertFalse(listing.copy(listingEvidence=null).validListing(deadline, deadline))
        assertNull(listing.resolveTicket(deadline, now, emptyList(), listOf(listing.copy(movementAccount="a", movementConnection="b"))))
    }

    @Test fun freshBrokerBasisIsRequiredForNeutral() {
        fun catalog(delivery: String, basis: String, value: String, now: Long = 101) =
            decodeMovements(org.json.JSONObject("""{"provider":"ibkr","execution_authority":false,"instruments":[
              {"provider":"ibkr","native":"42","symbol":"XYZ","product":"STK","currency":"USD",
               "execution_authority":false,"price":13,"received":100,"expires":115,"delivery":"$delivery",
               "basis":"$basis","change_pct":$value}]}"""), "ibkr", Instant.ofEpochSecond(now))
        assertEquals(Movement.FLAT,catalog("snapshot","ibkr_prior_close","0").prices.single().movement())
        assertNull(catalog("snapshot","ibkr_prior_close","null").prices.single().movement())
        assertNull(catalog("delayed","ibkr_prior_close","0").prices.single().movement())
        assertNull(catalog("snapshot","previous_observation","0").prices.single().movement())
        assertEquals(Movement.DOWN,catalog("delayed","ibkr_prior_close","-1").prices.single().movement())
        for (old in listOf(catalog("historical","prior_session_close","0"),
            catalog("snapshot","ibkr_prior_close","0",115))) {
            assertTrue(old.prices.isEmpty())
            assertEquals("42",old.unpriced.single().native)
            assertNotNull(old.availabilityIssue("ibkr"))
        }
    }

    @Test fun distinguishNoFeedFromRejectedRowsAndAuthorization() {
        assertTrue(MovementCatalog(emptyList()).availabilityIssue("aqua_perps")!!.contains("Aqua Perps"))
        assertTrue(MovementCatalog(emptyList(),supplied=1).availabilityIssue("ibkr")!!.contains("validation"))
        assertTrue(movementProblem(AccessDenied()).contains("denied"))
        assertTrue(movementProblem(ApiStatus(429)).contains("limited"))
        assertTrue(movementProblem(ApiStatus(503,0,"db_capacity")).contains("busy"))
    }

    @Test fun sharedRestrictionsSurvivePriceExpiryAndRevalidateAtSelection() {
        val body = org.json.JSONObject("""{"provider":"coinbase","execution_authority":false,"instruments":[
            {"provider":"coinbase","native":"AAA-USD","symbol":"AAA-USD","product":"spot",
            "currency":"USD","base":"AAA","listing_scope":"public","limit_only":true,
            "execution_authority":false,"price":3,"received":1000,"expires":1030}]}""")
        fun catalog(at: Long) = decodeMovements(body,"coinbase",Instant.ofEpochSecond(at))
        val instrument = catalog(1001).prices.single().instrument()
        assertEquals("Limit only",instrument.listingEvidence?.restriction)
        assertEquals("AAA",instrument.listingEvidence?.base)
        assertEquals(instrument,catalog(1031).unpriced.single())
        val raw = body.getJSONArray("instruments").getJSONObject(0)
        raw.put("cancel_only",true).put("limit_only",false)
        val changed = catalog(1002).prices
        assertEquals("Cancel only",changed.single().listingEvidence?.restriction)
        assertNull(instrument.resolveTicket(Instant.ofEpochSecond(1030),Instant.ofEpochSecond(1002),changed,emptyList()))
        raw.put("cancel_only",false).put("tradable_flag",false)
        assertEquals("Trading unavailable",catalog(1002).prices.single().listingEvidence?.restriction)
    }

    @Test fun marketCatalogRequiresExplicitNoExecutionAndKeepsNativeVenueSuffix() {
        val body = org.json.JSONObject("""{"provider":"crypto_com","execution_authority":false,"instruments":[
            {"provider":"crypto_com","native":"AAA_BTC@VENUE","symbol":"AAA_BTC@VENUE","product":"CCY_PAIR",
            "currency":"BTC","execution_authority":false}]}""")
        fun catalog() = decodeMovements(body,"crypto_com",Instant.ofEpochSecond(1001))
        val item = catalog().unpriced.single()
        assertEquals("AAA_BTC@VENUE",item.native)
        assertEquals("BTC",item.currency)
        val raw = body.getJSONArray("instruments").getJSONObject(0)
        raw.put("execution_authority",true)
        assertTrue(catalog().unpriced.isEmpty())
        raw.remove("execution_authority")
        assertTrue(catalog().unpriced.isEmpty())
        body.put("execution_authority",true)
        assertTrue(runCatching { catalog() }.isFailure)
    }

    @Test fun shadowEvidenceRequiresExplicitLinkageAndMatchingEpisode() {
        val id = java.util.UUID.randomUUID()
        val data = org.json.JSONObject("""{"episode":"$id","mode":"SHADOW","auto_trader":false,"markers":[],"incomplete":false}""")
        assertEquals("Scanner link unavailable", shadowTimeline(data,id).lines.single())
        assertTrue(runCatching { shadowTimeline(data,java.util.UUID.randomUUID()) }.isFailure)
        data.put("source_linkage","LINKED")
        assertEquals("Linked scanner evidence", shadowTimeline(data,id).lines.single())
        data.put("auto_trader",true)
        assertTrue(runCatching { shadowTimeline(data,id) }.isFailure)
    }

    @Test fun classifyOnlyKnownServiceFailures() {
        assertEquals("db_capacity", movementFailure("""{"detail":"Service busy. Check transaction status before resubmitting."}"""))
        assertEquals("public_cache", movementFailure("""{"detail":"Market source unavailable"}"""))
        assertEquals("auth_verification", movementFailure("""{"detail":"Authentication verification is temporarily unavailable."}"""))
        assertEquals("unclassified", movementFailure("""{"detail":"other"}"""))
        assertEquals("unclassified", movementFailure("<html>"))
    }

    @Test fun scopedReviewNeverGuessesAnAccountOrContract() {
        val ticket = MovementInstrument("match_trader","XAUUSD.a","XAUUSD","CFD","USD","a","c")
        assertTrue(ticket.boundDraft("a","c"))
        assertFalse(ticket.boundDraft("other","c"))
        assertFalse(ticket.boundDraft("a","other"))
        assertFalse(ticket.copy(provider="aqua_perps").boundDraft("a","c"))
        assertFalse(ticket.copy(movementAccount=null,movementConnection=null).boundDraft("a",null))
        assertFalse(ticket.copy(native=" XAUUSD.a").boundDraft("a","c"))
    }

    @Test fun searchKeepsLateExactMatchesWithoutCollectingMisses() {
        val rows = List(8189) { "OTHER" } + listOf("XRP_BTC","BTC-USD","BTC")
        val result = tickerBands(rows,"BTC") { tickerRank("BTC",it,it) }
        assertEquals(mapOf(0 to listOf("BTC"),1 to listOf("BTC-USD"),2 to listOf("XRP_BTC")), result)
    }

    private val now = Instant.parse("2026-12-21T12:00:00Z")
    private val row = ScanRow("TEST", 0.000013, now, now.plusSeconds(15), true, "informational",
        null, null, null, null, null, 1.0, provider="kraken", product="spot", direction="SHORT", source="Founder")
    @Test fun signOnlyAndMissingIsNotFlat() {
        assertEquals(Movement.UP, row.movement())
        assertEquals(Movement.FLAT, row.copy(momentum=-0.0).movement())
        assertEquals(Movement.DOWN, row.copy(momentum=-0.0004).movement())
        assertNull(row.copy(momentum=null).movement())
        assertNull(row.copy(momentum=Double.NaN).movement())
        assertEquals("$0.000013", row.usdLabel())
    }
    @Test fun keepOrderWithoutResearchOrAccountRequirements() {
        val second = row.copy(symbol="TEST2", momentum=22.0, delivery="delayed")
        val expired = row.copy(expires=now)
        assertEquals(listOf(row,second),movementRows(listOf(row,expired,second,row.copy(observed=now.plusSeconds(1))),now))
        assertTrue(movementRows(listOf(row), now.plusSeconds(15)).isEmpty())
    }

    @Test fun exactIdentityExpiryAndMissingChange() {
        val raw = org.json.JSONObject("""{"provider":"kraken","execution_authority":false,"instruments":[
            {"provider":"kraken","native":"XXBTZUSD","symbol":"BTC/USD","product":"spot","currency":"USD",
             "received":1000,"expires":1030,"price":20,"change_pct":null,"execution_authority":false}]}""")
        fun decode(at: Long = 1001) = decodeMovements(raw,"kraken",Instant.ofEpochSecond(at)).prices
        val row = decode().single()
        assertTrue(row.receiptOnly)
        assertEquals("XXBTZUSD",row.native)
        assertNull(row.movement())
        assertTrue(decode(999).isEmpty())
        assertTrue(decode(1030).isEmpty())
        val item = raw.getJSONArray("instruments").getJSONObject(0)
        item.put("provider","yahoo")
        assertTrue(decode().isEmpty())
        item.put("provider","kraken").put("product","perpetual")
        assertTrue(decode().isEmpty())
        item.put("product","spot")
        raw.getJSONArray("instruments").put(item)
        assertTrue(decode().isEmpty())
    }

    @Test fun exchangePercentIsAlreadySignedAndCurrencyIsNative() {
        val raw = org.json.JSONObject("""{"provider":"crypto_com","execution_authority":false,"instruments":[
            {"provider":"crypto_com","native":"BTC_USDT","symbol":"BTC_USDT","product":"CCY_PAIR","currency":"USDT",
             "observed":1000,"expires":1015,"price":20,"change_pct":-0.23,"execution_authority":false}]}""")
        val row = decodeMovements(raw,"crypto_com",Instant.ofEpochSecond(1001)).prices.single()
        assertEquals("20 USDT",row.priceLabel())
        assertEquals("−0.23%",row.percentLabel())
        assertTrue(row.matchesSide("Short"))
        assertFalse(row.matchesSide("Long"))
        assertTrue(row.copy(momentum=0.0).matchesSide("Both"))
        assertFalse(row.copy(momentum=0.0).matchesSide("Short"))
        assertEquals(7,movementProviders.map(::marketSource).distinct().size)
    }

    @Test fun expiredIbkrKeepsOnlyTheExactContractAndBinding() {
        val raw = org.json.JSONObject("""{"provider":"ibkr","execution_authority":false,"instruments":[
            {"provider":"ibkr","native":"123","symbol":"TEST","product":"OPT","currency":"USD",
             "account_id":"one","connection_id":"two","observed":1000,"expires":1015,
             "price":5,"change_pct":1.2,"execution_authority":false}]}""")
        val catalog = decodeMovements(raw,"ibkr",Instant.ofEpochSecond(1015))
        assertTrue(catalog.prices.isEmpty())
        assertEquals(MovementInstrument("ibkr","123","TEST","OPT","USD","one","two"), catalog.unpriced.single())
        raw.getJSONArray("instruments").getJSONObject(0).remove("connection_id")
        assertTrue(decodeMovements(raw,"ibkr",Instant.ofEpochSecond(1015)).unpriced.isEmpty())
    }

    @Test fun missingPriceCannotBecomeANeutralQuote() {
        val body = org.json.JSONObject("""{"provider":"robinhood","execution_authority":false,"instruments":[
            {"provider":"robinhood","native":"TEST-USD","symbol":"TEST-USD","product":"spot","currency":"USD",
             "price":null,"observed":null,"expires":null,"change_pct":0,"execution_authority":false}]}""")
        val catalog = decodeMovements(body,"robinhood",now)
        assertEquals("TEST-USD",catalog.unpriced.single().native)
        assertTrue(catalog.prices.isEmpty())
    }

    @Test fun sortingNeverQualifies() {
        fun item(name: String, move: Double?, price: Double, volume: Double?) =
            row.copy(symbol=name, identity=name, momentum=move, price=price, volume=volume)
        val rows = listOf(item("A",1.0,8.0,null), item("B",4.0,2.0,0.0), item("C",2.0,3.0,8.0),
            item("D",-1.0,2.0,null), item("E",-4.0,1.0,null), item("F",null,3.0,null))
        fun names(sort: DiscoverSort, group: Movement? = Movement.UP) =
            sortedGroups(rows, sort).getValue(group).joinToString("") { it.symbol }
        assertEquals("BCA", names(DiscoverSort.Movement))
        assertEquals("ED", names(DiscoverSort.Movement, Movement.DOWN))
        assertEquals("CBA", names(DiscoverSort.Volume))
        assertEquals("ACB", names(DiscoverSort.Price))
        assertEquals("ABC", names(DiscoverSort.Ticker))
        DiscoverSort.entries.forEach {
            assertEquals("F", names(it, null))
            assertEquals(rows.toSet(), sortedGroups(rows, it).values.flatten().toSet())
        }
        assertTrue(tickerMatch("xbt", "BTC/USD", "XXBTZUSD"))
        assertEquals("—", rows.last().percentLabel())
    }

    @Test fun spotComparisonRequiresAnExactRecentBinding() {
        val sample = row.copy(provider="robinhood", midpoint=true, momentum=null, price=10.0,
            movementAccount="a", movementConnection="c")
        val first = sample.copy(identity=sample.instrument().identity)
        val later = first.copy(price=11.0, observed=now.plusSeconds(5))
        fun compare(second: ScanRow): ScanRow {
            val refs = SpotReferences()
            refs.apply(MovementCatalog(listOf(first)), now)
            refs.apply(MovementCatalog(emptyList(),listOf(first.instrument())),now.plusSeconds(2))
            return refs.apply(MovementCatalog(listOf(second)), second.observed).single()
        }
        assertEquals(10.0, compare(later).momentum!!, 0.0001)
        assertEquals("previous_observation", compare(later).basis)
        assertNull(compare(later.copy(movementAccount="b")).momentum)
        assertNull(compare(later.copy(receiptOnly=true)).momentum)
        assertNull(compare(later.copy(midpoint=false)).momentum)
        assertNull(compare(later.copy(observed=now)).momentum)
        assertNull(compare(later.copy(observed=now.plusSeconds(301),expires=now.plusSeconds(310),
            batchExpiry=now.plusSeconds(310))).momentum)
        assertEquals(-2.0, compare(later.copy(momentum=-2.0)).momentum!!, 0.0)
    }

    @Test fun indexedOrdersMatchFallbackAndNeverCrossSnapshots() {
        val rows = listOf(row.copy(symbol="ABC", momentum=null), row.copy(momentum=-2.0),
            row.copy(symbol="ZZZ", momentum=3.0, volume=44.0))
        val index = DiscoverIndex(listOf(rows), DiscoverSort.entries)
        for (order in DiscoverSort.entries) {
            assertEquals(sortedGroups(rows, order), index.select(listOf(rows), order))
            assertNull(index.select(listOf(rows.toList()), order))
            assertNull(index.select(emptyList(), order))
        }
        val limited = DiscoverIndex(listOf(rows), listOf(DiscoverSort.Movement))
        assertNull(limited.select(listOf(rows), DiscoverSort.Volume))
        assertEquals("$1.25", row.copy(price=1.25).usdLabel())
        assertEquals("$0.000013", row.usdLabel())
    }

    @Test fun perpsMarkIsReceiptBoundAndCannotSelectMatchTrader() {
        val raw = org.json.JSONObject("""{"provider":"aqua_perps","execution_authority":false,"instruments":[
            {"provider":"aqua_perps","native":"TEST","symbol":"TEST","product":"perpetual","currency":"USD",
             "account_id":"a","connection_id":"c","received":1000,"expires":1015,"price":25,
             "delivery":"mark","execution_authority":false}]}""")
        val mark = decodeMovements(raw, "aqua_perps", Instant.ofEpochSecond(1001)).prices.single()
        assertTrue(mark.receiptOnly)
        assertEquals("Mark $25.00", mark.priceLabel())
        assertNull(mark.movement())
        val ticket = mark.instrument()
        assertTrue(ticket.matchesPerpsAccount("aquaperps","a","c"))
        assertFalse(ticket.matchesPerpsAccount("aquaperps","a","other"))
        assertFalse(ticket.matchesPerpsAccount("match_trader","a","c"))
        assertFalse(ticket.matchesPerpsAccount("aqua","a","c"))
        assertEquals(ticket, decodeMovements(raw, "aqua_perps", Instant.ofEpochSecond(1015)).unpriced.single())
    }
    @Test fun exactAndBaseAssetLeadAcrossCompleteCatalog() {
        for (asset in listOf("BTC","ETH","XRP","SOL")) {
            val rows = (1..400).map { "COIN${it}_$asset" } + listOf("${asset}USD","${asset}-USD",asset,"${asset}_USDT","OTHER")
            val bands = tickerBands(rows,asset) { tickerRank(asset.lowercase(),it,it) }
            assertEquals(listOf(asset), bands[0])
            assertEquals(listOf("${asset}USD","${asset}-USD","${asset}_USDT"), bands[1])
            assertEquals(400,bands[2]?.size)
            assertFalse(bands.containsKey(3))
        }
        assertEquals(1,tickerRank("BTC","XBT/USD","XXBTZUSD"))
        assertEquals(2,tickerRank("BTC","WBTC-USD","WBTCUSD"))
        assertEquals(0,tickerRank("btc-usd","Bitcoin","BTC-USD"))
    }
    @Test fun expiredListingGraceExcludesAccountEvidenceAndExpiredPublicCatalogs() {
        val item = MovementInstrument("kraken","XBTUSD","BTC/USD","spot","USD",null,null)
        assertTrue(item.validListing(now,now.plusSeconds(1)))
        assertFalse(item.validListing(now,now.plusSeconds(270)))
        assertFalse(item.copy(provider="ibkr").validListing(now,now))
        assertFalse(item.copy(movementAccount="a",movementConnection="b").validListing(now,now))
    }
    @Test fun changingQuoteCannotChangeInstrumentOrAccountOnTap() {
        val item = row.instrument().copy(movementAccount="a",movementConnection="b")
        val fresh = row.copy(identity=item.identity, movementAccount="a", movementConnection="b",price=5.0)
        val end=now.plusSeconds(10)
        assertEquals(item,item.resolveTicket(end,now,listOf(fresh),emptyList()))
        assertEquals(item,item.resolveTicket(end,now,emptyList(),listOf(item.copy(volume=42.0))))
        assertNull(item.resolveTicket(end,now,listOf(fresh.copy(movementAccount="other")),emptyList()))
        assertNull(item.resolveTicket(end,now,emptyList(),listOf(item.copy(native="other"))))
        assertNull(item.resolveTicket(end,now,emptyList(),emptyList()))
        assertNull(item.resolveTicket(end,end,listOf(fresh),emptyList()))
    }
}
