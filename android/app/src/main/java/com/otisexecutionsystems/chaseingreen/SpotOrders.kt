package com.otisexecutionsystems.chaseingreen

import androidx.compose.runtime.*
import androidx.compose.material3.*
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

internal const val KRAKEN_REVIEW = "/crypto-brokers/kraken/manual/minimum"
internal class SpotConflict(val reason: String) : Exception()

// Exact, controlled messages only. Never display arbitrary error bodies.
internal fun spotReason(detail: String?): String {
    val safe = setOf(
        "The Kraken quote expired or crossed. Refresh the review.",
        "Kraken bid or ask age reached two seconds.", "Kraken book is crossed or invalid.",
        "Kraken quote time is ahead of the server.", "Kraken depth acquisition exceeded two seconds.",
        "Invalid Kraken quote timestamp.", "Stop must be on tick below the entry limit.",
        "Check the fee and limit price increment.", "Quantity is below the protected minimum or off increment.",
        "Account stopped or existing exposure needs review.",
        "No verified settled balance for this asset.", "Review the account loss limit and available capital.",
        "Insufficient settled capital or loss capacity.", "Insufficient depth at the displayed price.",
        "Only a managed lot with released protection can be sold.", "Kraken did not validate the complete ticket.",
        "Check outstanding orders before a new review.", "The stop must be below the current bid.",
        "Ticket unavailable. Reconcile orders before any new decision. Do not retry submission."
    )
    return "Kraken review blocked (HTTP 409) · " + (detail?.takeIf { it in safe }
        ?: "Check pair, tick size and quantity. Verify order results before another decision.")
}

internal class SpotChange(val connection: String, val transaction: String, val intent: String, val version: Int,
    val quantity: String?, private val observed: Instant) {
    private val used = AtomicBoolean()
    fun consume(now: Instant): JSONObject {
        check(now >= observed && now < observed.plusSeconds(30) && used.compareAndSet(false,true))
        return JSONObject().put("connection_id",connection).put("transaction_id",transaction)
            .put("intent_id",intent).put("version",version).put("confirm_live_execution",true).apply {
                quantity?.let { put("volume",it) }
            }
    }
}

internal fun spotChange(report: JSONObject, draft: SpotRequest, row: JSONObject, quantity: String?, now: Instant): SpotChange? {
    val link=report.getJSONObject("connection")
    if (link.opt("provider")!="kraken" || link.opt("is_active")!=true ||
        link.opt("connection_id")!=draft.connection || link.opt("ownership_type")!=draft.scope ||
        link.opt("status") !in listOf("connected","synced") || !report.isNull("reconciliation_error")) return null
    val at=instantOf(report.optString("received_at")) ?: return null
    if (now < at || now >= at.plusSeconds(30)) return null
    val caps=report.getJSONObject("capabilities")
    if (caps.opt("authority_verified")!=true || caps.opt("product_scope")!="spot" || caps.opt("provider")!="kraken" ||
        caps.opt("execution_feature_enabled")!=true || caps.opt("cancel_permitted")!=true ||
        (quantity!=null && caps.opt("trading_modification_permitted")!=true) ||
        report.getJSONObject("sections").opt("working")!="RETURNED") return null
    val ref=row.getString("reference")
    val orders=report.getJSONArray("records")
    if ((0 until orders.length()).map { orders.getJSONObject(it) }.singleOrNull {
            it.opt("section")=="working" && it.opt("reference")==ref
        } !== row) return null
    if (row.opt("order_id")!=ref || !ref.matches(Regex("[A-Z0-9-]{1,80}")) ||
        row.opt("order_type")!="limit" || row.opt("side")!="buy" || row.opt("status")!="open" ||
        !row.has("management_blocker") || !row.isNull("management_blocker") ||
        !validId(row.optString("intent_id")) || !validId(draft.connection)) return null
    val version=row.opt("version") as? Int ?: return null
    if (version<=0) return null
    if (quantity!=null) {
        if (!quantity.matches(Regex("[0-9]{1,32}([.][0-9]{1,18})?"))) return null
        val filled=row.optString("filled").toBigDecimalOrNull() ?: return null
        val total=row.optString("quantity").toBigDecimalOrNull() ?: return null
        if (filled.signum()<0 || quantity.toBigDecimal()<=filled || quantity.toBigDecimal()>=total) return null
    }
    return SpotChange(draft.connection,ref,row.getString("intent_id"),version,quantity,at)
}

// MACBOOK cee8cbcd. Offline review only. Older servers can ignore the query
// and reconcile, so no live caller may opt in before serving revision approval.
internal fun scopedFillPath(connection: String, pages: Int): String {
    require(validId(connection) && pages in 1..3)
    return "/crypto-brokers/kraken/connections/$connection/order-results?fill_pages=$pages"
}

// Inject the authenticated read transport only after the shared endpoint is
// qualified. Bind the callback to the originating owner and selection epoch.
internal suspend fun readScopedFills(
    draft: SpotRequest, pages: Int, stillSelected: () -> Boolean,
    post: suspend (String) -> JSONObject
): JSONObject {
    require(stillSelected() && draft.scope in setOf("personal", "business"))
    val result = post(scopedFillPath(draft.connection, pages))
    require(stillSelected())
    scopedFillSummary(result, draft, pages)
    return result
}

private fun JSONObject.requiredText(key: String): String =
    (get(key) as String).also { require(it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl)) }

private fun JSONObject.fillAmount(key: String) = requiredText(key).toBigDecimal().also {
    require(it.scale() in -100..200 && it.precision() <= 100)
}

// Only a native fill timestamp establishes execution time. Never substitute
// receipt time, a parent order close, or the device clock.
internal fun fillInstant(row: JSONObject): Instant {
    require(row.get("section") == "fills" && row.get("status") == "fill")
    val raw = row.fillAmount("time")
    require(raw.signum() > 0 && raw < 253402300800L.toBigDecimal())
    val seconds = raw.toLong()
    val native = Instant.ofEpochSecond(seconds, raw.remainder(java.math.BigDecimal.ONE).movePointRight(9).toLong())
    if (row.has("executed_at")) {
        val reported = Instant.parse(row.requiredText("executed_at"))
        // Python converts fractional epoch seconds to microsecond precision.
        require(java.time.Duration.between(native, reported).abs().toNanos() <= 1000L)
    }
    return native
}

internal fun fillDetails(row: JSONObject): String {
    val utc = runCatching { fillInstant(row).toString() }.getOrDefault("unavailable")
    val currency = (row.opt("fee_currency") as? String)?.takeIf { it.matches(Regex("[A-Z0-9]{2,12}")) }
    val fee = runCatching { row.fillAmount("fee").toPlainString() }.getOrNull()
    return "Executed UTC $utc" + "\nFee " + when {
        fee == null -> "unavailable"
        currency == null -> "$fee (currency unknown)"
        else -> "$fee $currency"
    }
}

internal fun scopedFillSummary(report: JSONObject, draft: SpotRequest, requested: Int): String {
    require(requested in 1..3 && validId(draft.connection) && draft.scope in setOf("business","personal"))
    val link = report.getJSONObject("connection")
    require(link.get("connection_id") == draft.connection && link.get("ownership_type") == draft.scope &&
        link.get("provider") == "kraken" && link.get("is_active") == true)
    val sections = report.getJSONObject("sections")
    require(sections.length() == 1)
    val state = sections.requiredText("fills")
    val pages = report.get("pages_read") as Int
    val rows = report.getJSONArray("records")
    require(pages in 0..requested && rows.length() <= pages * 50)
    require(report.get("complete") == (state == "RETURNED"))
    val more = report.get("more_available")
    val outcome = when (state) {
        "RETURNED" -> {
            require(more == false && pages > 0 && (pages == 1 || rows.length() >= pages))
            "Complete"
        }
        "PAGE_LIMIT" -> {
            require(more == true && pages == requested && rows.length() >= pages)
            "Partial · older fills remain"
        }
        "RATE_LIMITED", "INCOMPLETE_RESPONSE", "KEY_PERMISSION_MISSING", "PROVIDER_ERROR" -> {
            require(more === JSONObject.NULL)
            when (state) {
                "RATE_LIMITED" -> "Partial · rate limited"
                "KEY_PERMISSION_MISSING" -> "History permission missing"
                "PROVIDER_ERROR" -> "Partial · provider unavailable"
                else -> "Partial · incomplete response"
            }
        }
        else -> error("Unknown fill coverage")
    }
    val refs = mutableSetOf<String>()
    repeat(rows.length()) { i ->
        val row = rows.getJSONObject(i)
        require(refs.add(row.requiredText("reference")))
        row.requiredText("order_id")
        row.requiredText("symbol")
        row.requiredText("order_type")
        require(row.get("side") in setOf("buy","sell"))
        require(row.fillAmount("quantity").signum() > 0 && row.fillAmount("price").signum() > 0 &&
            row.fillAmount("quantity").compareTo(row.fillAmount("filled")) == 0)
        if (!row.isNull("fee")) row.fillAmount("fee")
        row.requiredText("executed_at")
        fillInstant(row)
    }
    return "$outcome · $pages ${if (pages == 1) "page" else "pages"} read · ${rows.length()} fills returned"
}

internal fun historyPage(page: Int, count: Int): IntRange {
    require(count >= 0 && page >= 0 && page <= count / 8)
    return page * 8 until minOf(count, page * 8 + 8)
}

@Composable
internal fun SpotOrders(report: JSONObject,draft: SpotRequest,send: ((SpotChange)->Unit)? = null) {
    val rows=report.getJSONArray("records")
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(report) {
        val received=instantOf(report.optString("received_at")) ?: return@LaunchedEffect
        while (now>=received && now<received.plusSeconds(30)) {
            kotlinx.coroutines.delay(500)
            now=Instant.now()
        }
    }
    var page by remember(report, draft.connection, draft.scope) { mutableIntStateOf(0) }
    for (index in historyPage(page, rows.length())) key(index) {
        SpotOrderLine(rows.getJSONObject(index),report,draft,now,send)
    }
    if (page>0) TextButton({page--}){Text("Previous records")}
    if ((page+1)*8<rows.length()) TextButton({page++}){Text("More records")}
}

@Composable
private fun SpotOrderLine(row: JSONObject, report: JSONObject, draft: SpotRequest, now: Instant, send: ((SpotChange)->Unit)?) {
    val section=row.optString("section")
    if (section !in listOf("working","closed","fills")) return
    val symbol=row.optString("symbol")
    val ref=row.optString("order_id")
    Text("$symbol · $section · ${row.optString("side")} · ${row.optString("order_type")} · ${row.optString("status")}")
    fun value(name:String)=row.optString(name).toBigDecimalOrNull()?.toString() ?: "—"
    val economics = "Order $ref\nFilled ${value("filled")} / ${value("quantity")} · price ${value("price")}"
    if (section == "fills") {
        Text(economics)
        Text(fillDetails(row))
        (row.opt("reference") as? String)?.takeIf { it.isNotBlank() }?.let { Text("Fill $it") }
    } else Text("$economics · fee ${value("fee")}")
    if (section!="working" || send==null) return
    fun change(qty:String?)=runCatching { spotChange(report,draft,row,qty,now) }.getOrNull()
    val cancel=change(null)
    if (cancel==null) { Text("Read only · no current management approval"); return }
    var volume by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<SpotChange?>(null) }
    OutlinedTextField(volume,{volume=it.take(32)},label={Text("Reduced total quantity")},singleLine=true)
    val reduction=change(volume)
    TextButton({pending=reduction},enabled=reduction!=null) { Text("Review reduction") }
    TextButton({pending=cancel}) { Text("Review entry cancellation") }
    pending?.let { action ->
        AlertDialog(onDismissRequest={pending=null},title={Text("Confirm live Kraken change")},
            text={Text("${draft.scope} · $symbol · $ref\n"+(action.quantity?.let { "Reduce total quantity to $it" }
                ?: "Cancel remaining entry quantity"))},
            confirmButton={TextButton({pending=null;send(action)}){Text("Confirm live change")}},
            dismissButton={TextButton({pending=null}){Text("Back")}})
    }
}
