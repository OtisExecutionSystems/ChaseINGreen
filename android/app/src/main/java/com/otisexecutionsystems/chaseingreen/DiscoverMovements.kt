package com.otisexecutionsystems.chaseingreen

import java.time.Instant
import java.util.Locale

internal enum class Movement(val title: String, val arrow: String) {
    UP("Going Up", "↑"), FLAT("Neutral", "→"), DOWN("Going Down", "↓")
}

// Only signed change fields from the market response. Never use a trade bias or a rank.
internal fun ScanRow.movement(): Movement? {
    val change = momentum?.takeIf { it.isFinite() } ?: return null
    return when {
        change > 0 -> Movement.UP
        change < 0 -> Movement.DOWN
        else -> Movement.FLAT
    }
}

internal fun ScanRow.reference() = when {
    basis == "ibkr_prior_close" -> "From prior close"
    basis == "previous_observation" -> "From previous observation"
    provider == "kraken" && product == "spot" -> "From UTC open"
    basis == "24h" -> "24h"
    provider == "yahoo" && asset == "STOCK" -> "From last close"
    else -> "Provider change"
}

internal fun ScanRow.percentLabel(): String {
    val value = momentum?.takeIf { it.isFinite() } ?: return "—"
    if (value == 0.0) return "0.00%"
    val sign = if (value > 0) "+" else "−"
    val magnitude = kotlin.math.abs(value)
    return sign + if (magnitude < 0.01) "<0.01%" else String.format(Locale.US, "%.2f%%", magnitude)
}

// NumberFormat is mutable and expensive to construct on the first visible frame.
private val usdFormatter = ThreadLocal.withInitial { java.text.NumberFormat.getCurrencyInstance(Locale.US) }

internal fun ScanRow.usdLabel(): String = requireNotNull(usdFormatter.get()).apply {
    maximumFractionDigits = if (price >= 1) 2 else 10
}.format(price).let { if (it == "$0.00" && price > 0) "<$0.0000000001" else it }

internal fun ScanRow.category() = when (asset) {
    "STOCK" -> "Stocks"
    "FUTURE" -> "Futures"
    "CRYPTO" -> if (product == "perpetual") "Perpetuals" else "Crypto"
    "ETF" -> "ETFs"
    "FX" -> "FX"
    else -> asset?.lowercase()?.replaceFirstChar(Char::uppercase) ?: "Other"
}

internal fun movementRows(rows: List<ScanRow>, now: Instant) = rows.filter {
    it.current(now) && it.price.isFinite() && it.price > 0 && !it.provider.isNullOrBlank()
}

internal enum class DiscoverSort { Movement, Volume, Price, Ticker }

internal fun sortedGroups(rows: List<ScanRow>, sort: DiscoverSort): Map<Movement?, List<ScanRow>> {
    val groups = rows.groupByTo(linkedMapOf()) { it.movement() }
    groups.forEach { (group, values) ->
        values.sortWith { a, b ->
            val primary = when (sort) {
                DiscoverSort.Movement -> when (group) {
                    Movement.UP -> b.momentum!!.compareTo(a.momentum!!)
                    Movement.DOWN -> a.momentum!!.compareTo(b.momentum!!)
                    else -> 0
                }
                DiscoverSort.Volume -> compareValues(b.volume, a.volume)
                DiscoverSort.Price -> b.price.compareTo(a.price)
                DiscoverSort.Ticker -> 0
            }
            if (primary != 0) primary else {
                val ticker = a.symbol.compareTo(b.symbol, ignoreCase = true)
                if (ticker != 0) ticker else a.identity.compareTo(b.identity)
            }
        }
    }
    return groups
}

internal val DiscoverSort.label get() = if (this == DiscoverSort.Ticker) "Ticker A–Z" else name

// Keep the provider identifier intact. Aliases are for search only.
private val pairBoundary = Regex("[-_/:. ]")
private val compactQuotes = setOf("USD", "USDT", "USDC", "EUR", "GBP", "JPY", "CAD", "AUD", "BTC", "ETH", "PERP")
internal fun tickerRank(query: String, symbol: String, native: String): Int {
    if (query.isEmpty()) return 0
    fun rank(value: String): Int {
        if (value.equals(query, true)) return 0
        val bitcoin = query.equals("btc",true) && value.startsWith("XBT",true)
        if (!bitcoin && !value.contains(query,true)) return 3
        val base = value.substring(0, pairBoundary.find(value)?.range?.first ?: value.length)
        if (base.equals(query,true) || bitcoin && base.equals("XBT",true)) return 1
        if ((base.startsWith(query,true) || bitcoin) &&
            base.drop(query.length).uppercase(Locale.ROOT) in compactQuotes) return 1
        return 2
    }
    val display = rank(symbol)
    return if (display == 0 || symbol == native) display else minOf(display, rank(native))
}

internal fun tickerMatch(query: String, symbol: String, native: String) = tickerRank(query,symbol,native) < 3

// Search the entire snapshot before the ten-card preview. Preserve the warmed order within each rank.
internal fun <T> tickerBands(rows: List<T>, query: String, rank: (T) -> Int): Map<Int,List<T>> =
    if (query.isEmpty()) mapOf(0 to rows) else buildMap<Int,MutableList<T>> {
        for (row in rows) {
            val band = rank(row)
            if (band < 3) getOrPut(band) { mutableListOf() }.add(row)
        }
    }

// The server intentionally omits the binding when multiple accounts match.
internal fun MovementInstrument.boundDraft(account: String, connection: String?): Boolean =
    provider == "match_trader" && !connection.isNullOrBlank() && movementAccount == account &&
        movementConnection == connection && native.matches(Regex("[A-Za-z0-9._-]{1,32}"))


// Continuous spot only. Never bridge a session boundary by guessing exchange hours.
// Keep the previous authorized midpoint for at most the server's 300-second comparison window.
internal class SpotReferences {
    private var previous = emptyMap<String, ScanRow>()

    fun apply(catalog: MovementCatalog, now: Instant): List<ScanRow> {
        val next = mutableMapOf<String, ScanRow>()
        fun prior(item: MovementInstrument) = previous[item.identity]?.takeIf {
            it.instrument().sameBinding(item) && it.observed <= now && it.observed.plusSeconds(300) >= now
        }
        catalog.unpriced.forEach { item -> prior(item)?.let { next[item.identity] = it } }
        val result = catalog.prices.map { row ->
            if (row.provider != "robinhood" || row.product != "spot" || !row.midpoint ||
                row.movementAccount == null || row.movementConnection == null || !row.current(now)) return@map row
            val old = prior(row.instrument())?.takeIf { it.receiptOnly == row.receiptOnly }
            val updated = when {
                row.momentum != null || old == null -> row
                old.observed == row.observed && old.price == row.price ->
                    row.copy(momentum = old.momentum, basis = old.basis)
                old.observed < row.observed -> row.copy(
                    momentum = ((row.price / old.price - 1) * 100).takeIf { it.isFinite() },
                    basis = "previous_observation")
                else -> row
            }
            next[row.identity] = if (old != null && old.observed > row.observed) old else updated
            updated
        }
        previous = next
        return result
    }
}

// Immutable permutations of a single authorized snapshot. Expiration only removes
// prices from these groups. The listing remains in the unpriced strip.
internal class DiscoverIndex(private val snapshot: List<List<ScanRow>>, orders: List<DiscoverSort>) {
    private val groups = snapshot.flatten().let { rows ->
        orders.associateWith { sortedGroups(rows, it) }
    }

    fun select(current: List<List<ScanRow>>, sort: DiscoverSort): Map<Movement?, List<ScanRow>>? {
        if (current.size != snapshot.size || current.indices.any { current[it] !== snapshot[it] }) return null
        return groups[sort]
    }
}

internal val publicCatalogs = setOf("kraken","crypto_com","coinbase")
internal fun MovementInstrument.validListing(deadline: Instant, now: Instant) =
    now < deadline || (movementAccount == null && movementConnection == null &&
        (provider in publicCatalogs || (provider == "ibkr" && listingEvidence?.scope == "public" &&
            listingEvidence.availability == "market_only" && product == "STK" && currency == "USD")) &&
        now < deadline.plusSeconds(270))

// A changing price or volume must not invalidate a tap. Revalidate the exact listing,
// including provider, contract, product and owner binding. Never copy a quote to a ticket.
internal fun MovementInstrument.resolveTicket(
    deadline: Instant, now: Instant, prices: List<ScanRow>, unpriced: List<MovementInstrument>
): MovementInstrument? {
    if (!validListing(deadline,now)) return null
    val current = (prices.asSequence().filter { it.identity == identity }.map { it.instrument() } +
        unpriced.asSequence().filter { it.identity == identity }).singleOrNull() ?: return null
    if (!sameBinding(current) || current.listingEvidence?.restricted == true) return null
    return current.copy(volume = null)
}

private fun MovementInstrument.sameBinding(other: MovementInstrument) =
    identity == other.identity && symbol == other.symbol && movementAccount == other.movementAccount &&
        movementConnection == other.movementConnection && listingEvidence?.base == other.listingEvidence?.base &&
        listingEvidence?.surface == other.listingEvidence?.surface

internal fun MovementInstrument.catalogLabel(now: Instant, deadline: Instant): String? {
    val evidence = listingEvidence ?: return null
    if (evidence.surface == "crypto_com_exchange") return "Crypto.com Exchange"
    if (now >= deadline || (evidence.until ?: 0.0) <= now.seconds() || evidence.restricted ||
        movementAccount == null || movementConnection == null || product != "spot" || evidence.sides.isEmpty()) return null
    return "Catalog only · " + evidence.sides.joinToString(" / ") { if (it == "sell_owned") "sell owned" else "buy" }
}

internal enum class CatalogAccess(val label: String) {
    RESTRICTED("Restricted"), MARKET("Market data only"), ELIGIBLE("Account eligible"), UNKNOWN("Access unverified")
}

// Advisory only. No direction, risk approval or execution authority follows from catalog access.
internal fun MovementInstrument.accessAt(now: Instant, deadline: Instant?): CatalogAccess {
    val evidence = listingEvidence
    return when {
        evidence?.restricted == true -> CatalogAccess.RESTRICTED
        deadline == null || now >= deadline -> CatalogAccess.UNKNOWN
        evidence?.availability == "market_only" -> CatalogAccess.MARKET
        evidence?.availability == "account_eligible" && evidence.eligible == true &&
            evidence.scope != "public" && !movementAccount.isNullOrBlank() && !movementConnection.isNullOrBlank() &&
            (evidence.until ?: 0.0) > now.seconds() -> CatalogAccess.ELIGIBLE
        else -> CatalogAccess.UNKNOWN
    }
}
