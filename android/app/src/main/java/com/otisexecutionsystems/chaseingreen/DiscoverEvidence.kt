package com.otisexecutionsystems.chaseingreen

import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

internal const val DISCOVER_MARKET = "/opportunity-screener/market"
internal const val DISCOVER_PAGE_SIZE = 100
internal fun Instant.seconds() = epochSecond + nano / 1e9
internal fun epochLabel(seconds: Double) = Instant.ofEpochMilli((seconds * 1000).toLong()).toString()
// Only the server receipt clock may lead slightly. Never promote a future provider price.
internal fun receiptWaitMs(stamp: Number?, arrival: Double): Long {
    val lead = (stamp?.toDouble() ?: return 0L) - arrival
    return if (lead > 0 && lead <= 1.0) kotlin.math.ceil(lead * 1000).toLong() else 0L
}

internal fun validWindow(observed: Double, received: Double, expiry: Double, now: Double, ttl: Int) =
    observed > 0 && observed <= received && received <= now && now < expiry && expiry <= observed + ttl
private fun JSONObject.time(key: String) = (get(key) as Number).toDouble().also { require(it.isFinite() && it > 0) }
private fun JSONObject.count(key: String): Int? {
    if (isNull(key)) return null
    val value = (get(key) as Number).toDouble()
    require(value >= 0 && value == value.toInt().toDouble())
    return value.toInt()
}
private fun JSONObject.word(key: String) = (get(key) as String).also { require(it.isNotBlank() && it.length <= 128) }
private val decimalPrice = Regex("[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]{1,3})?")
internal fun JSONObject.price(key: String): Double {
    val raw = get(key)
    require(raw is Number || raw is String)
    val text = raw.toString()
    require(text.length <= 48 && decimalPrice.matches(text))
    return text.toDouble().also { require(it > 0 && it < 1e16) }
}

internal data class VenueSummary(val provider: String, val count: Int, val received: Double,
    val expires: Double, val freshAtScan: Int?) {
    fun current(now: Double) = validWindow(received, received, expires, now, 300)
    fun path(offset: Int): String {
        require(provider in setOf("crypto_com", "kraken") && offset in 0 until count)
        return DISCOVER_MARKET + "/exchange?provider=$provider&offset=$offset&limit=$DISCOVER_PAGE_SIZE"
    }
}

private fun JSONObject.summary(provider: String): VenueSummary {
    require(get("provider") == provider && get("execution_authority") == false)
    require(get("scope") == if (provider == "kraken") "public_usd_spot" else "public_exchange")
    val count = requireNotNull(count("count"))
    val fresh = count("fresh_tickers")
    require(count > 0 && (fresh == null || fresh <= count))
    return VenueSummary(provider, count, time("received_at"), time("expires"), fresh)
}

internal data class DiscoverBatch(val rows: List<ScanRow>, val catalogs: List<VenueSummary>, val expires: Instant)
internal fun decodeVenues(batch: JSONObject, broad: List<ScanRow>, now: Instant, arrived: Instant = now): DiscoverBatch {
    val expiry = if (batch.isNull("expires_at")) null else Instant.parse(batch.getString("expires_at"))
    val evaluated = if (batch.isNull("evaluated_at")) null else Instant.parse(batch.getString("evaluated_at"))
    require(evaluated == null || (evaluated <= now && (expiry == null || evaluated < expiry)))
    require(broad.isEmpty() || (expiry != null && evaluated != null))
    val catalogs = listOf("kraken_catalog" to "kraken", "venue_catalog" to "crypto_com").mapNotNull { (key, provider) ->
        runCatching { batch.getJSONObject(key).summary(provider) }.getOrNull()?.takeIf { it.current(now.seconds()) }
    }
    val venues = batch.optJSONArray("venue_observations") ?: JSONArray()
    require(venues.length() <= 16)
    val cache = batch.optJSONObject("venue_cache")
    val received = if (cache != null && cache.has("checked_at")) cache.time("checked_at") else now.seconds()
    val observations = (0 until venues.length()).mapNotNull { index ->
        runCatching {
            val v = venues.getJSONObject(index)
            val native = v.word("native")
            val id = v.word("id")
            require(id == "kraken:$native:spot" && v.get("broker") == "kraken" && v.get("venue") == "kraken")
            require(v.get("product") == "spot" && v.get("currency") == "USD" && v.get("asset") == "CRYPTO")
            require(v.get("quote") == "informational" && v.get("session") == "24h" &&
                v.get("execution_authority") == false && v.get("action") == "NO_TRADE")
            val at = v.time("observed")
            val end = v.time("expires")
            require(at <= arrived.seconds() && validWindow(at, received, end, now.seconds(), 300))
            ScanRow(v.word("symbol"), v.price("price"), Instant.parse(epochLabel(at)), Instant.parse(epochLabel(end)),
                true, "informational", null, null, null, null, null,
                (v.opt("change_pct") as? Number)?.toDouble()?.takeIf { it.isFinite() },
                venue = "kraken", evaluated = evaluated ?: Instant.parse(epochLabel(received)), batchExpiry = Instant.parse(epochLabel(end)),
                provider = "kraken", session = "24h", identity = id, product = "spot", asset = "CRYPTO",
                native = native, direction = (v.opt("direction") as? String), received = Instant.parse(epochLabel(received)))
        }.getOrNull()
    }
    val rows = (broad + observations).groupBy { it.identity }.values.mapNotNull { it.singleOrNull() }
    require(rows.isNotEmpty() || catalogs.isNotEmpty())
    // Venue-only payloads have independent deadlines. Never extend a quote to the catalog deadline.
    val refresh = listOfNotNull(expiry, rows.minOfOrNull { it.expires },
        catalogs.minOfOrNull { Instant.parse(epochLabel(it.expires)) }).min()
    return DiscoverBatch(rows, catalogs, refresh)
}

internal data class IndicativeQuote(val bid: Double, val ask: Double, val at: Double, val received: Double, val expires: Double) {
    fun current(now: Double) = validWindow(at, received, expires, now, 15)
}
private fun JSONObject.indicative(receipt: Double, now: Double): IndicativeQuote {
    require(get("executable") == false)
    val q = IndicativeQuote(price("bid"), price("ask"), time("observed"), receipt, time("expires"))
    require(q.bid < q.ask && q.current(now))
    return q
}
internal data class DiscoverInstrument(val native: String, val product: String, val quote: IndicativeQuote?, val reason: String)
internal data class InstrumentPage(val source: VenueSummary, val offset: Int, val received: Double?, val rows: List<DiscoverInstrument>)

internal fun decodePage(data: JSONObject, source: VenueSummary, offset: Int, previous: InstrumentPage?, now: Double): InstrumentPage {
    val meta = data.summary(source.provider)
    require(meta.current(now) && meta.received == source.received && meta.expires == source.expires &&
        meta.count == source.count && data.count("offset") == offset && offset in 0 until meta.count)
    val received = if (data.isNull("quotes_received_at")) null else data.time("quotes_received_at")
    if (received != null) require(received in meta.received..now)
    if (previous != null) require(previous.source == source && previous.received == received)
    val items = data.getJSONArray("instruments")
    require(items.length() == minOf(DISCOVER_PAGE_SIZE, meta.count - offset))
    val seen = mutableSetOf<String>()
    val rows = List(items.length()) { index ->
        val item = items.getJSONObject(index)
        val native = item.word("native")
        require(seen.add(native))
        if (source.provider == "kraken") {
            require(item.get("executable") == false)
            DiscoverInstrument(native, item.word("symbol") + " · spot", null, "Catalog only")
        } else {
            val ticker = item.optJSONObject("ticker")
            val q = if (ticker == null || item.opt("quote_status") != "verified") null else runCatching {
                require(received != null && ticker.time("received") == received && item.time("quotes_received_at") == received)
                ticker.indicative(received, now)
            }.getOrNull()
            DiscoverInstrument(native, item.word("product") + " · " + item.word("currency"), q,
                (item.opt("quote_reason") as? String)?.replace('_', ' ') ?: "Unverified quote")
        }
    }
    return InstrumentPage(source, offset, received, rows)
}

internal data class DiscoverBinding(val owner: String, val key: AccountKey) {
    val path: String get() {
        require(validId(key.id) && validId(key.connection) && owner.isNotBlank() &&
            key.broker in setOf("kraken", "ibkr", "robinhood"))
        return DISCOVER_MARKET + "/account?account_id=" + key.id + "&connection_id=" + key.connection
    }
}
internal fun discoverBinding(rows: List<BrokerAccount>, selected: AccountKey?, owner: String?): DiscoverBinding? {
    val row = resolveSelection(accountPages(rows, false), selected) ?: return null
    if (owner.isNullOrBlank() || owner != row.owner || !validId(row.id) || !validId(row.connectionId) ||
        row.broker !in setOf("kraken", "ibkr", "robinhood") || row.sourceMode.equals("manual", true) ||
        (row.canonicalId != null && !row.id.equals(row.canonicalId, true))) return null
    return DiscoverBinding(owner, row.key())
}
internal data class AccountEvidence(val binding: DiscoverBinding, val received: Double, val expires: Double,
    val holdings: Int?, val instruments: Int?, val quotes: Map<String, IndicativeQuote>, val contracts: Map<String, Double>) {
    fun current(now: Double) = validWindow(received, received, expires, now, 60)
}
internal class IncompleteAccountSnapshot : IllegalStateException()

internal fun decodeAccount(data: JSONObject, binding: DiscoverBinding, now: Double, arrival: Double = now): AccountEvidence {
    val key = binding.key
    require(data.get("account_id") == key.id && data.get("connection_id") == key.connection &&
        data.get("provider") == key.broker &&
        data.get("execution_eligible") == false && data.get("execution_authority") == false && data.get("action") == "NO_TRADE")
    if (data.opt("available") == false && data.opt("reason") == "stale_or_incomplete")
        throw IncompleteAccountSnapshot()
    require(data.get("available") == true)
    val received = data.time("received_at")
    val expires = data.time("expires")
    require(validWindow(received, received, expires, now, 60))
    val count = data.count("instrument_count")
    val catalog = data.optJSONArray("catalog") ?: JSONArray()
    require(catalog.length() <= 1024 && (count == null || catalog.length() == count))
    val symbols = List(catalog.length()) { catalog.getJSONObject(it).word("native") }.toSet()
    require(symbols.size == catalog.length())
    val items = data.optJSONArray("market_data") ?: JSONArray()
    require(items.length() <= 1024)
    val quotes = mutableMapOf<String, IndicativeQuote>()
    val contracts = mutableMapOf<String, Double>()
    // Selected-account evidence includes discovery-only conids as well as holdings.
    if (key.broker == "ibkr") repeat(catalog.length()) { i ->
        val row = catalog.getJSONObject(i)
        runCatching {
            val id = row.word("native")
            require(id.all { it in '0'..'9' } && row.get("provider") == "ibkr")
            require(row.get("executable") == false && row.get("execution_authority") == false)
            require(row.opt("delivery") in setOf("snapshot", "delayed"))
            row.price("price")
            val stamp = row.time(if (row.isNull("observed")) "received" else "observed")
            val end = row.time("expires")
            if (stamp <= arrival && validWindow(stamp, received, end, now, 15))
                contracts[id] = end
        }
    }
    List(items.length()) { items.getJSONObject(it) }.groupBy { it.word("native") }.forEach { (id, group) ->
        val row = group.singleOrNull() ?: return@forEach
        runCatching {
            require(row.get("executable") == false && row.time("observed") <= arrival)
            when (key.broker) {
                "robinhood" -> if (id in symbols) quotes[id] = row.indicative(received, now)
                "ibkr" -> if (validWindow(row.time("observed"), received, row.time("expires"), now, 15) &&
                    row.word("availability") != "unavailable") contracts[id] = row.time("expires")
            }
        }
    }
    return AccountEvidence(binding, received, expires, data.count("holdings_count"), count, quotes, contracts)
}

// Market access is independent of enrollment. RoomBroker.AQUA is Match-Trader only.
internal val movementProviders = listOf("ibkr", "robinhood", "crypto_com", "match_trader",
    "kraken", "coinbase", "aqua_perps")

internal val foregroundProviders = setOf("match_trader", "robinhood")

internal fun ScanRow.priceLabel() = if (provider == "aqua_perps" && delivery == "mark" && currency == "USD")
    "Mark " + usdLabel()
    else if (currency == "USD") usdLabel()
    else java.math.BigDecimal.valueOf(price).stripTrailingZeros().toPlainString() + " " + currency

internal fun ScanRow.matchesSide(side: String) = when (side) {
    "Long" -> movement() == Movement.UP
    "Short" -> movement() == Movement.DOWN
    else -> true
}

// Optional metadata from the shared movement projection. Public constraints
// can narrow a market observation but never grant an account a trading right.
internal data class ListingEvidence(
    val base: String?, val scope: String?, val tradable: Boolean?, val limitOnly: Boolean?,
    val cancelOnly: Boolean?, val postOnly: Boolean?,
    val availability: String? = null, val eligible: Boolean? = null, val until: Double? = null,
    val surface: String? = null, val sides: List<String> = emptyList()
) {
    val restricted = tradable == false || cancelOnly == true || eligible == false || availability == "restricted"
    val restriction: String? = listOfNotNull(
        "Restricted".takeIf { restricted && tradable != false && cancelOnly != true },
        "Trading unavailable".takeIf { tradable == false },
        "Cancel only".takeIf { cancelOnly == true },
        "Limit only".takeIf { limitOnly == true },
        "Post only".takeIf { postOnly == true }
    ).takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

private fun JSONObject.listingEvidence(now: Double): ListingEvidence? {
    val base = (opt("base") as? String)?.takeIf {
        it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl)
    }
    val scope = (opt("listing_scope") as? String)?.takeIf { it == "public" }
    val sides = optJSONArray("catalog_sides")?.takeIf { it.length() in 1..2 }?.let { a ->
        List(a.length()) { a.optString(it) }.takeIf { it == listOf("sell_owned") || it == listOf("buy","sell_owned") }
    }.orEmpty()
    val evidence = ListingEvidence(base, scope, opt("tradable_flag") as? Boolean,
        opt("limit_only") as? Boolean, opt("cancel_only") as? Boolean, opt("post_only") as? Boolean,
        opt("availability") as? String, opt("account_eligible") as? Boolean,
        (opt("eligibility_expires") as? Number)?.toDouble()?.takeIf { it > now && it <= now + 60 },
        opt("account_surface") as? String, sides)
    return evidence.takeUnless { base == null && scope == null && it.tradable == null &&
        it.limitOnly == null && it.cancelOnly == null && it.postOnly == null && it.availability == null && it.eligible == null && it.surface == null && sides.isEmpty() }
}

internal data class MovementInstrument(
    val provider: String, val native: String, val symbol: String, val product: String,
    val currency: String, val movementAccount: String?, val movementConnection: String?,
    val volume: Double? = null, val listingEvidence: ListingEvidence? = null,
    val exchange: String? = null
) {
    val identity = listOf(provider, native, product, currency).joinToString("\u001f")
}

internal fun MovementInstrument.matchesPerpsAccount(broker: String, account: String, connection: String?) =
    provider == "aqua_perps" && product.equals("perpetual", true) &&
        (broker.equals("aquaperps", true) || broker.equals("aqua_perps", true)) &&
        (movementAccount == null || (movementAccount == account && movementConnection == connection))

internal fun ScanRow.instrument() = MovementInstrument(requireNotNull(provider), native, symbol,
    requireNotNull(product), currency, movementAccount, movementConnection, listingEvidence = listingEvidence)

internal data class MovementCatalog(val prices: List<ScanRow>, val unpriced: List<MovementInstrument> = emptyList(),
    val supplied: Int = prices.size + unpriced.size, val historical: Int = 0, val expired: Int = 0,
    val quoteStates: Map<String, String> = emptyMap())

// Only wait for a slightly leading server receipt. Never shift a venue timestamp,
// extend a deadline or count a future observation as current.
internal fun movementWaitMs(body: JSONObject, provider: String, arrival: Double): Long {
    if (provider != "coinbase" && provider != "kraken") return 0
    val rows = body.optJSONArray("instruments") ?: return 0
    if (rows.length() > 8192) return 0
    var wait = 0L
    for (i in 0 until rows.length()) {
        val item = rows.optJSONObject(i) ?: continue
        if (item.isNull("observed") && !item.isNull("price"))
            wait = maxOf(wait, receiptWaitMs(item.opt("received") as? Number, arrival))
    }
    return wait
}

internal fun decodeMovements(body: org.json.JSONObject, provider: String, now: Instant): MovementCatalog {
    require(provider in movementProviders && body.get("provider") == provider &&
        body.get("execution_authority") == false)
    val rows = body.getJSONArray("instruments")
    require(rows.length() <= 8192)
    val prices = mutableListOf<ScanRow>()
    val unpriced = mutableListOf<MovementInstrument>()
    val seen = mutableSetOf<String>()
    val duplicates = mutableSetOf<String>()
    val quoteStates = mutableMapOf<String, String>()
    var historical = 0
    var expired = 0
    repeat(rows.length()) { index ->
        runCatching {
            val item = rows.getJSONObject(index)
            require(item.get("provider") == provider && item.get("execution_authority") == false)
            fun field(key: String) = (item.get(key) as String).also {
                require(it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl))
            }
            val native = field("native")
            val product = field("product")
            val currency = field("currency")
            require(provider != "aqua_perps" || product.equals("perpetual", true))
            val receiptOnly = item.isNull("observed")
            val account = if (item.isNull("account_id")) null else field("account_id")
            val connection = if (item.isNull("connection_id")) null else field("connection_id")
            require((account == null) == (connection == null))
            if (provider == "ibkr") require(native.all { it in '0'..'9' })
            if (provider == "coinbase" || provider == "robinhood") require(product == "spot")
            if (provider == "kraken") require(product == "spot" && currency == "USD")
            val volume = item.optString("volume").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
            val listing = MovementInstrument(provider, native, field("symbol"), product, currency, account, connection, volume, item.listingEvidence(now.seconds()),
                exchange = (item.opt("exchange") as? String)?.takeIf {
                    provider == "ibkr" && it in setOf("NASDAQ", "NYSE", "ARCA")
                })
            if (!seen.add(listing.identity)) duplicates.add(listing.identity)
            // A valid listing survives a missing, malformed, future or stale quote.
            unpriced.add(listing)
            if (item.opt("delivery") == "historical") {
                quoteStates[listing.identity] = "Historical"
                historical++
                return@runCatching
            }
            if (item.isNull("price")) return@runCatching
            val at = item.time(if (receiptOnly) "received" else "observed")
            val end = item.time("expires")
            if (end <= now.seconds()) {
                expired++
                quoteStates[listing.identity] = "Stale"
            }
            val received = if (item.isNull("received")) at else item.time("received")
            val ttl = when (provider) {
                "kraken", "coinbase" -> 30
                else -> 15
            }
            require(validWindow(at, received, end, now.seconds(), ttl))
            val change = (item.opt("change_pct") as? Number)?.toDouble()?.takeIf {
                it.isFinite() && !(provider == "ibkr" && it == 0.0 &&
                    (item.opt("basis") != "ibkr_prior_close" || item.opt("delivery") != "snapshot"))
            }
            prices += ScanRow(listing.symbol, item.price("price"), Instant.ofEpochMilli((at * 1000).toLong()), Instant.ofEpochMilli((end * 1000).toLong()),
                true, when {
                    provider == "aqua_perps" && item.opt("delivery") == "mark" -> "mark"
                    item.opt("delivery") == "delayed" -> "delayed"
                    item.opt("delivery") == "live" && !receiptOnly -> "live"
                    provider == "ibkr" && item.opt("delivery") == "snapshot" -> "snapshot"
                    else -> "informational"
                },
                null, null, null, null, null, change,
                provider = provider, native = native, product = product, currency = currency,
                movementAccount = account, movementConnection = connection,
                basis = item.opt("basis") as? String,
                midpoint = item.opt("delivery") == "midpoint",
                identity = listing.identity,
                volume = volume, listingEvidence = listing.listingEvidence,
                receiptOnly = receiptOnly, received = Instant.ofEpochMilli((received * 1000).toLong()))
            unpriced.removeAt(unpriced.lastIndex)
        }
    }
    return MovementCatalog(prices.filterNot { it.identity in duplicates }, unpriced.filterNot { it.identity in duplicates }, rows.length(), historical, expired, quoteStates)
}

internal fun MovementCatalog.availabilityIssue(source: String): String? = when {
    supplied == 0 -> when (source) {
        "aqua_perps" -> "No Aqua Perps markets are available right now."
        "ibkr" -> "IBKR listings are temporarily unavailable. Try refreshing."
        "match_trader" -> "No symbols returned. Check Match-Trader account access and sync."
        "robinhood" -> "No pairs returned. Check Robinhood access and sync."
        else -> "No listings returned. Refresh to retry."
    }
    prices.size + unpriced.size < supplied -> "Some listings failed validation."
    prices.isEmpty() && historical > 0 -> "Historical data only or awaiting fresh quotes."
    prices.isEmpty() && expired > 0 -> "Quotes expired. Waiting for updates."
    else -> null
}

internal fun movementProblem(error: Exception) = when (error) {
    is AccessDenied -> "Access denied. Check provider permissions."
    is ApiStatus -> when {
        error.code == 429 -> "Rate limited. Waiting to retry."
        error.failure == "auth_verification" -> "Sign-in verification temporarily unavailable."
        error.failure == "db_capacity" -> "Service busy. Waiting to retry."
        error.failure == "public_cache" -> "Market feed temporarily unavailable."
        else -> "Prices are temporarily unavailable. Waiting to retry."
    }
    is java.io.IOException -> "Network unavailable. Waiting to retry."
    else -> "Cannot read the latest catalog. Waiting to retry."
}

internal fun movementCooldown(provider: String, retryMs: Long): Long =
    maxOf(retryMs, if (provider == "match_trader" || provider == "aqua_perps") 120_000L else 30_000L)
