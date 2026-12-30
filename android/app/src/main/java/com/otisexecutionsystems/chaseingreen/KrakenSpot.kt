package com.otisexecutionsystems.chaseingreen

import androidx.compose.runtime.*
import androidx.compose.material3.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.json.JSONObject

private fun decimal(value: String) = value.also {
    require(it.matches(Regex("[0-9]{1,32}(\\.[0-9]{1,18})?")) && it.toBigDecimal().signum() > 0)
}
private fun JSONObject.signedAmount(name: String): java.math.BigDecimal {
    val s = get(name) as String
    require(s.length <= 64)
    val n = s.toBigDecimal()
    require(n.scale() in -32..48)
    return n
}
private fun JSONObject.numberString(name: String, positive: Boolean = false): String {
    val n = signedAmount(name)
    require(n.signum() >= if (positive) 1 else 0)
    return n.toPlainString()
}
internal data class SpotRequest(val account: String, val connection: String, val scope: String,
    val pair: String, val buy: Boolean, val qty: String, val limit: String, val stop: String) {
    fun body() = JSONObject().apply {
        require(pair.matches(Regex("[A-Z0-9.]{1,37}USD")) && scope in setOf("business","personal"))
        put("connection_id",connection)
        put("provider_pair",pair)
        put("side",if (buy) "buy" else "sell")
        if (qty.isNotEmpty()) put("quantity",decimal(qty))
        if (limit.isNotEmpty()) put("limit_price",decimal(limit))
        if (buy) put("stop",decimal(stop)) else require(stop.isEmpty())
    }
    fun review(json: JSONObject, now: Instant): SpotReview {
        body()
        val t = json.getJSONObject("ticket")
        require(t.get("connection")==connection && t.get("account")==account && t.get("scope")==scope)
        require(pair==t.opt("pair") || pair==t.opt("alternate"))
        require(t.opt("quote") in listOf("USD","ZUSD") && t.opt("side")==if (buy) "buy" else "sell")
        val price=t.numberString("price",true)
        val q=t.numberString("quantity",true)
        val cash=t.numberString("available",true)
        val bid=t.numberString("bid",true)
        val ask=t.numberString("ask",true)
        require(bid.toBigDecimal()<ask.toBigDecimal())
        if (limit.isEmpty()) require(price.toBigDecimal().compareTo((if (buy) ask else bid).toBigDecimal())==0)
        require(qty.isEmpty() || q.toBigDecimal().compareTo(qty.toBigDecimal())==0)
        require(limit.isEmpty() || price.toBigDecimal().compareTo(limit.toBigDecimal())==0)
        val cost = if (buy) {
            require(t.numberString("stop",true).toBigDecimal().compareTo(stop.toBigDecimal())==0)
            require(stop.toBigDecimal()<bid.toBigDecimal() && price.toBigDecimal()>=ask.toBigDecimal())
            val required=t.numberString("required",true)
            require(required.toBigDecimal()<=cash.toBigDecimal())
            "Required USD $required · stop $stop\nEstimated exit fee USD ${t.numberString("exit_fee")} · planned loss USD ${t.numberString("planned_loss")}. A stop can slip."
        } else {
            require(t.isNull("stop") && q.toBigDecimal()<=cash.toBigDecimal() && price.toBigDecimal()<=bid.toBigDecimal())
            val estimate = if (!t.isNull("estimated_close_net") && !t.isNull("entry_cost")) {
                t.numberString("entry_cost", positive=true)
                "\nEstimated net at limit after fees · ${t.getString("quote")} ${t.signedAmount("estimated_close_net").toPlainString()}"
            } else ""
            "Exit entire released lot$estimate"
        }
        val expires=Instant.parse(json.getString("expires"))
        require(now<expires && expires<=now.plusSeconds(46))
        val intent=UUID.fromString(json.getString("intent"))
        val hash=json.getString("digest")
        require(hash.matches(Regex("[a-f0-9]{64}")))
        val display="${if(buy) "Buy" else "Sell owned"} $q · $pair · limit USD $price · fill or kill\nBid $bid · ask $ask · available $cash ${if(buy) "USD" else "base units"}\nFee ${t.numberString("pct")}% · estimated USD ${t.numberString("fee")}\n$cost"
        val estimate = if (buy && !t.isNull("cost_review")) {
            val c=t.getJSONObject("cost_review")
            require(c.opt("source")=="TradeVolume" && c.opt("pair")==t.opt("pair") &&
                c.opt("estimated")==true && c.opt("execution_authority")==false &&
                c.numberString("taker_pct").toBigDecimal().compareTo(t.numberString("pct").toBigDecimal())==0)
            val spread=c.numberString("spread",true)
            require(spread.toBigDecimal().compareTo(ask.toBigDecimal()-bid.toBigDecimal())==0)
            val breakEven=c.numberString("break_even_bid",true)
            val rate=c.numberString("taker_pct").toBigDecimal().movePointLeft(2)
            val one=java.math.BigDecimal.ONE
            val basis=price.toBigDecimal()*(one+rate)
            require(rate<one && breakEven.toBigDecimal()*(one-rate)>=basis)
            val enough=c.get("bid_depth_sufficient") as Boolean
            require(enough==(t.numberString("bid_size").toBigDecimal()>=q.toBigDecimal()))
            val unwind=if (enough) {
                val net=c.signedAmount("estimated_unwind_net")
                val expected=q.toBigDecimal()*(bid.toBigDecimal()*(one-rate)-basis)
                require(net.compareTo(expected)==0 && net.signum()<=0)
                "Estimated net at current bid USD ${net.toPlainString()}"
            } else {
                require(c.isNull("estimated_unwind_net"))
                "Insufficient bid size for a full exit estimate"
            }
            "\nSpread USD $spread · estimated break-even bid USD $breakEven\n$unwind\nAssumes the same taker fee at exit. Prices and fees can change."
        } else ""
        return SpotReview(this,intent,hash,expires,json.get("manual_enabled") as Boolean,display+estimate)
    }
}
internal class SpotReview(val draft: SpotRequest, private val intent: UUID, private val hash: String,
    val expires: Instant, val enabled: Boolean, val display: String) {
    private val used=AtomicBoolean()
    fun consume(current: SpotRequest, now: Instant): JSONObject {
        check(enabled && current==draft && now<expires && used.compareAndSet(false,true))
        return JSONObject().put("connection_id",draft.connection).put("intent",intent.toString())
            .put("digest",hash).put("approval",UUID.randomUUID().toString()).put("confirm_live_execution",true)
    }
}
internal fun spotAcknowledgement(j: JSONObject): String {
    require(j.opt("state")=="broker_acknowledged" && j.opt("automatic_retry")==false &&
        (j.opt("broker_order_id") as? String)?.matches(Regex("[A-Z0-9-]{1,80}"))==true)
    return "Kraken acknowledged ${j.getString("broker_order_id")}. Fill and protection unverified. Check order results."
}
internal fun spotResults(j: JSONObject, draft: SpotRequest, diagnostic: (String)->Unit = {}): String {
    if (j.has("pages_read")) {
        // The request reader already enforces its exact budget. A limited
        // receipt may come from a one-, two- or three-page request.
        val limited = j.getJSONObject("sections").opt("fills") == "PAGE_LIMIT"
        return scopedFillSummary(j, draft, if (limited) j.getInt("pages_read") else 3)
    }
    val c=j.getJSONObject("connection")
    require(c.opt("is_active")==true && c.opt("connection_id")==draft.connection && c.opt("ownership_type")==draft.scope && c.opt("provider")=="kraken")
    val sections=j.getJSONObject("sections")
    val rows=j.getJSONArray("records")
    val summary=listOf("working","closed","fills").joinToString(" · ") { key ->
        val count=(0 until rows.length()).count { rows.getJSONObject(it).opt("section")==key }
        when(sections.opt(key)) { "RETURNED" -> "$count $key"; "FIRST_PAGE" -> "$count $key (partial)"; else -> "$key unavailable" }
    }
    diagnostic("spotRead=$summary reconciliationError=${!j.isNull("reconciliation_error")} session=${!j.isNull("performance")}")
    val p=j.optJSONObject("performance")
    if (!j.isNull("reconciliation_error") || p==null) return "$summary\nNo verified session result. Check Kraken before any new order."
    val protection=when(p.opt("protection")) {
        "verified" -> if (!p.isNull("managed_pair") && !p.isNull("managed_quantity") &&
            !p.isNull("verified_trigger") && sections.opt("working")=="RETURNED") "Stop verified"
            else "Stop coverage unconfirmed. Check Kraken."
        "confirmed_absent" -> "Protection released"
        else -> "No verified active protection"
    }
    require(p.opt("currency") in listOf("USD","ZUSD"))
    fun signedAmount(key: String) = p.signedAmount(key).toPlainString()
    return buildString {
        append(summary)
        if (!p.isNull("managed_pair") || !p.isNull("managed_quantity")) {
            val pair=p.get("managed_pair") as String
            require(pair.matches(Regex("[A-Z0-9.]{1,37}USD")))
            val quantity=p.numberString("managed_quantity",positive=true)
            append("\nManaged position · $pair · quantity $quantity")
            if (!p.isNull("entry_cost")) {
                append("\nTotal entry cost including fee · USD ${p.numberString("entry_cost", positive=true)}")
            }
            if (protection=="Stop verified") {
                append("\nVerified stop trigger · USD ${p.numberString("verified_trigger", positive=true)}")
            }
        }
        append("\n$protection · session realized USD ${signedAmount("realized_net")}")
        if (p.opt("stopped")!=false) append(" · entry stopped")
        if (!p.isNull("last_closed_net")) append("\nLast closed net USD ${signedAmount("last_closed_net")}")
        val closes=p.opt("closed_count")
        if ((closes is Int || closes is Long) && (closes as Number).toLong()>0 && !p.isNull("realized_drawdown")) {
            append("\nMaximum realized session drawdown · ${p.getString("currency")} ${p.numberString("realized_drawdown")} · $closes closed")
        }
    }
}

@Composable
internal fun KrakenSpot(model: ChaseModel, account: BrokerAccount, initial: String, fixed: Boolean, close: ()->Unit) {
    var pair by remember { mutableStateOf(initial.takeIf { fixed }.orEmpty()) }
    var buy by remember { mutableStateOf(true) }
    var quantity by remember { mutableStateOf("") }
    var price by remember { mutableStateOf("") }
    var stop by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var review by remember { mutableStateOf<SpotReview?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var now by remember { mutableStateOf(Instant.now()) }
    val scope=rememberCoroutineScope()
    val draft=SpotRequest(account.id,requireNotNull(account.connectionId),requireNotNull(account.accountType),pair,buy,quantity,price,stop)
    var results by remember { mutableStateOf<JSONObject?>(null) }
    fun reset() { review=null; confirm=false; message=""; results=null }
    LaunchedEffect(review) {
        while (review!=null) {
            now=Instant.now()
            if (review?.expires?.let { now>=it }==true) { reset(); message="Review expired. Request a new quote." }
            delay(250)
        }
    }
    fun send(read: Boolean=false, approved: SpotReview?=null) {
        if (busy) return
        busy=true
        reset()
        if (approved!=null) message="Check Kraken before any further action. Do not resend."
        scope.launch {
            try {
                val result=model.adminEvidence { api,token ->
                    check(account.krakenEligible(model.customer?.userId) && model.selectedBroker==account.key() &&
                        model.brokers.orEmpty().singleOrNull { it.key()==account.key() }==account)
                    ensureActive()
                    when {
                        read -> api.krakenResults(token,draft.connection)
                        approved!=null -> api.krakenConfirm(token,approved.consume(draft,Instant.now()))
                        else -> api.krakenReview(token,draft.body())
                    }
                }
                when {
                    read -> {
                        message=spotResults(result,draft)
                        results=result
                    }
                    approved!=null -> message=spotAcknowledgement(result)
                    else -> review=draft.review(result,Instant.now())
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                message=when {
                    approved!=null -> "Order status uncertain. Do not resend. Check order results and Kraken."
                    e is SpotConflict -> e.reason
                    e is AccessDenied -> "Verify account access and Kraken key permissions."
                    read -> "Results unavailable. Check Kraken directly before trading."
                    else -> "Review unavailable. Check the USD pair, limit, quantity, balance, permissions and protection."
                }
            } finally { busy=false }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(8.dp)) {
        TextButton(onClick=close, enabled=!busy) { Text("Back to journal") }
        Text("Kraken spot · ${roomAccountLabel(account)} · ${draft.scope}")
        Text("USD limit orders only. No short selling or margin.")
        Row {
            FilterChip(buy,{ reset();buy=true },{ Text("Buy") },enabled=!busy)
            FilterChip(!buy,{ reset();buy=false;stop="" },{ Text("Exit owned lot") },enabled=!busy)
        }
        OutlinedTextField(pair,{reset();pair=it.uppercase().take(40)},enabled=!busy,readOnly=fixed,label={Text("Exact Kraken pair · e.g. XBTUSD")})
        OutlinedTextField(quantity,{reset();quantity=it.take(33)},enabled=!busy,label={Text(if(buy) "Quantity · blank for minimum" else "Quantity · blank for full managed lot")})
        OutlinedTextField(price,{reset();price=it.take(33)},enabled=!busy,label={Text("USD limit · blank for current quote")})
        if (buy) OutlinedTextField(stop,{reset();stop=it.take(33)},enabled=!busy,label={Text("Protective stop USD")})
        else Text("Only an unreserved managed lot with verified release of protection may be sold.")
        Button({send()},enabled=!busy && runCatching { draft.body() }.isSuccess) { Text("Validate and review") }
        review?.let { r ->
            Text(r.display)
            Text("Review expires in ${java.time.Duration.between(now,r.expires).seconds.coerceAtLeast(0)} s")
            if (!r.enabled) Text("Manual trading disabled. No order sent.")
            else Button({confirm=true},enabled=!busy && now<r.expires) { Text("Review live order") }
            if (confirm) AlertDialog(onDismissRequest={confirm=false},title={Text("Send one live order?")},
                text={Text("${roomAccountLabel(account)} · ${draft.scope}\n${r.display}")},
                confirmButton={TextButton({send(approved=r)},enabled=now<r.expires && !busy){ Text("Send live order") }},
                dismissButton={TextButton({confirm=false}){Text("Cancel")}})
        }
        OutlinedButton({send(read=true)},enabled=!busy) { Text("Check order results") }
        results?.let { report ->
            key(report) {
                SpotOrders(report,draft) { change ->
                    if (!busy) {
                        busy=true
                        reset()
                        message="Outcome uncertain. Do not resend. Check order results."
                        scope.launch {
                            try {
                                val response=model.adminEvidence { api,token ->
                                    check(account.krakenEligible(model.customer?.userId) && model.selectedBroker==account.key() &&
                                        model.brokers.orEmpty().singleOrNull { it.key()==account.key() }==account)
                                    ensureActive()
                                    api.manageSpotEntry(token,change)
                                }
                                if (response.opt("acknowledged")==true && response.opt("reconciliation_required")==true)
                                    message="Change acknowledged. Check order results for the final status."
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { message="Change unverified. Do not resend. Check order results." }
                            finally { busy=false }
                        }
                    }
                }
            }
        }
        if (busy) Text("Checking Kraken…")
        if (message.isNotEmpty()) Text(message)
    }
}

private fun historicalEntry(row: JSONObject, pair: String): String {
    val observation=row.optJSONObject("entry_observation") ?: return ""
    val id=observation.optJSONArray("identity") ?: return ""
    if (id.length()!=4 || (0..3).map { id.opt(it) }!=listOf("kraken","spot",pair,"USD") ||
        observation.opt("execution_authority")!=false || observation.opt("receipt_only")!=true) return ""
    val exit=when (row.opt("exit_kind")) {
        "protective_stop" -> "Protective stop"
        "owned_exit" -> "Owned position exit"
        else -> return ""
    }
    val direction=when {
        observation.opt("noise")!=false -> "no clear direction"
        observation.opt("direction")==1 -> "rising"
        observation.opt("direction")==-1 -> "falling"
        else -> "no clear direction"
    }
    return "\n$exit · historical entry review · $direction"
}

private fun reconciledCosts(row:JSONObject,net:java.math.BigDecimal):String {
    val costs=row.optJSONObject("broker_costs") ?: return ""
    val gross=costs.signedAmount("gross")
    val fees=costs.numberString("total_fees").toBigDecimal()
    require(fees.compareTo(costs.numberString("entry_fee").toBigDecimal()+
        costs.numberString("exit_fee").toBigDecimal())==0 && (gross-fees).compareTo(net)==0)
    return "\nGross USD ${gross.toPlainString()} � fees USD ${fees.toPlainString()}"
}

internal fun spotEvidence(payload: JSONObject): List<String> {
    val missing=listOf("Kraken · verified outcomes unavailable")
    val j=payload.optJSONObject("spot_evidence") ?: return missing
    if (j.opt("training_eligible")!=false || j.opt("execution_authorized")!=false) return missing
    val rows=j.optJSONArray("outcomes") ?: return missing
    if (rows.length()>50) return missing
    return runCatching {
        val lines=(0 until rows.length()).map {
            val row=rows.getJSONObject(it)
            require(row.opt("provider")=="kraken" && row.opt("source")=="broker_readback" && row.opt("product")=="spot")
            val pair=row.getString("instrument")
            require(pair.matches(Regex("[A-Z0-9.]{1,37}USD")) && row.opt("quote") in listOf("USD","ZUSD"))
            val net=row.getString("net").toBigDecimal()
            require(net.scale() in -32..48)
            "$pair · net USD ${net.toPlainString()} · ${Instant.parse(row.getString("observed_at"))}" +
                historicalEntry(row,pair) + reconciledCosts(row,net)
        }
        val heading=listOf("Kraken · ${lines.size} reconciled spot outcomes · observation only")
        if (lines.isEmpty() || j.opt("single_scope")!=true) return@runCatching heading+lines
        var cumulative=java.math.BigDecimal.ZERO
        var peak=cumulative
        var drawdown=cumulative
        var previous: Instant?=null
        val quote=rows.getJSONObject(0).getString("quote")
        for (i in rows.length()-1 downTo 0) {
            val row=rows.getJSONObject(i)
            val at=Instant.parse(row.getString("observed_at"))
            require(row.getString("quote")==quote && previous?.isAfter(at)!=true)
            previous=at
            cumulative+=row.getString("net").toBigDecimal()
            peak=peak.max(cumulative)
            drawdown=drawdown.max(peak-cumulative)
        }
        heading+"Shown closes · net USD ${cumulative.toPlainString()} · realized drawdown USD ${drawdown.toPlainString()}"+lines
    }.getOrDefault(missing)
}

internal data class SpotLink(val id:String,val kind:String,val state:String)

internal class KrakenReadbackChanged : Exception()
internal class KrakenRetry(val seconds:Long):Exception()

internal fun checkKrakenReadback(result:JSONObject,captured:Instant) {
    // Previous servers still require the independent account roster comparison.
    if (!result.has("snapshot_readback")) return
    val receipt=result.getJSONObject("snapshot_readback")
    require(receipt.opt("verified")==true && krakenCapture(receipt.getString("captured_at"))==captured)
}

internal fun krakenSyncFailure(detail: JSONObject): String = when (detail.optString("stage")) {
    "SNAPSHOT", "COMMIT", "READBACK", "RESPONSE" -> "save_unconfirmed"
    "PERMISSIONS" -> "check_connection"
    else -> "sync_unavailable"
}

/** One in-flight snapshot per signed-in owner and canonical account, including recovery. */
internal class KrakenRefresh(private val clock:()->Long=::elapsed) {
    private data class Scope(val owner:String,val key:AccountKey,val kind:String)
    private val running=mutableMapOf<Scope,CompletableDeferred<KrakenReceipt>>()
    private val retryAt=mutableMapOf<Scope,Long>()
    suspend fun run(owner:String,key:AccountKey,kind:String,read:suspend ()->KrakenReceipt):KrakenReceipt {
        val scope=Scope(owner,key,kind)
        val mine=CompletableDeferred<KrakenReceipt>()
        val active=synchronized(this) {
            val now=clock()
            retryAt.entries.removeAll { it.value<=now }
            retryAt[scope]?.let { throw KrakenRetry((it-now+999)/1000) }
            running.getOrPut(scope){mine}
        }
        if (active!==mine) return active.await()
        try {
            return read().also { mine.complete(it) }
        } catch (e:Throwable) {
            if (e is ApiStatus || e is java.io.IOException || e is CancellationException) {
                val wait=maxOf((e as? ApiStatus)?.retryMs ?: 0L,30_000L)
                synchronized(this) { retryAt[scope]=clock()+wait+kotlin.random.Random.nextLong(1000) }
            }
            mine.completeExceptionally(e)
            throw e
        } finally {
            synchronized(this) { running.remove(scope) }
        }
    }
}
internal fun krakenFailure(error:Exception):String = when(error) {
    is Unauthorized -> "Session expired. Sign in again."
    is AccessDenied -> "Account access denied."
    is KrakenRetry -> "Retry this Kraken account in ${error.seconds} seconds."
    is KrakenReadbackChanged -> "Saved connection changed. Refresh saved status."
    is ApiStatus -> when {
        error.code == 429 -> "Kraken is limiting requests. Wait before refreshing."
        error.failure == "save_unconfirmed" -> "We couldn't confirm the saved balances. Check saved status before retrying."
        error.failure == "check_connection" -> "Check the Kraken connection and its read access."
        else -> "Kraken sync is temporarily unavailable. Try again later."
    }
    is java.net.UnknownHostException -> "Service address unavailable. Check the network."
    is java.net.SocketTimeoutException -> "Request timed out. Check saved status before trying again."
    is javax.net.ssl.SSLException -> "Secure connection failed."
    is java.io.IOException -> "Connection interrupted. Check saved status."
    is org.json.JSONException -> "Incomplete server response. Refresh saved status."
    is IllegalArgumentException -> "Account or receipt verification failed. Refresh saved status."
    is IllegalStateException -> "Account state changed or another operation is active."
    else -> "Unable to verify this connection. Refresh saved status."
}
internal fun spotLinks(items:org.json.JSONArray):Map<Int,SpotLink> {
    val rows=(0 until items.length()).map { items.getJSONObject(it) }
    val counts=rows.groupingBy { it.optString("connection_id").lowercase() }.eachCount()
    return buildMap {
        rows.forEachIndexed { index,c ->
            val id=c.optString("connection_id")
            val kind=c.optString("ownership_type")
            val state=c.optString("status")
            if (validId(id) && counts[id.lowercase()]==1 && kind in setOf("personal","business") &&
                c.opt("provider")=="kraken" && c.opt("binding_verified")==true && c.opt("is_active")==true &&
                state in setOf("connected","synced","error")) put(index,SpotLink(id,kind,state))
        }
    }
}
internal fun krakenBalanceReadback(balance:JSONObject):List<String> {
    val observed=Instant.parse(balance.getString("observed_at"))
    val assets=balance.getJSONArray("assets")
    val seen=mutableSetOf<String>()
    val holdings=mutableListOf<String>()
    repeat(assets.length()) { index ->
        val row=assets.getJSONObject(index)
        val asset=row.getString("asset")
        require(asset.matches(Regex("[a-zA-Z0-9._-]{1,48}")) && seen.add(asset))
        val total=row.numberString("total")
        val available=row.numberString("available")
        val held=row.numberString("reserved")
        require(available.toBigDecimal()<=total.toBigDecimal())
        if (total.toBigDecimal().signum()>0 || held.toBigDecimal().signum()>0)
            holdings.add("$asset · total $total · available $available · reserved $held")
    }
    return listOf("Broker balances observed at $observed",
        "${holdings.size} nonzero balances · saved holdings unchanged") + holdings
}

internal fun spotCapabilities(j:JSONObject,link:SpotLink,pair:String):String {
    val c=j.getJSONObject("connection")
    require(c.opt("connection_id")==link.id && c.opt("ownership_type")==link.kind &&
        c.opt("is_active")==true && c.opt("provider")=="kraken" && c.opt("status")==link.state)
    if (j.opt("success")!=true) return "Broker verification failed. Check the saved key and Kraken service status."
    val caps=j.getJSONObject("capabilities")
    require(caps.opt("provider")=="kraken" && caps.opt("product_scope")=="spot" && caps.opt("authority_verified")==true)
    val missing=mapOf("balances_readable" to "funds","open_orders_readable" to "open orders",
        "closed_history_readable" to "history","trading_modification_permitted" to "modify","close_permitted" to "close")
        .filterKeys { caps.opt(it)!=true }.values
    val balance=j.optJSONObject("live_balance")
    val rows=balance?.optJSONArray("assets")
    val usd=if(j.opt("balance_status")=="OBSERVED" && rows!=null)
        (0 until rows.length()).map { rows.getJSONObject(it) }.singleOrNull { it.opt("asset") in listOf("USD","ZUSD") }
            ?.numberString("available") else null
    val fees=j.optJSONObject("pair_fees")
    val rate=if (j.opt("fee_status")=="OBSERVED" && fees?.opt("pair")==pair)
        fees.numberString("taker_pct")+"%" else null
    val dispatch=caps.opt("execution_feature_enabled")
    val holdings=if (j.opt("balance_status")=="OBSERVED" && balance!=null)
        krakenBalanceReadback(balance) else listOf("Broker balances unavailable")
    if (BuildConfig.DISCOVER_ACCEPTANCE) android.util.Log.i("CigDiscoverQA",
        "spotAccess missing=${missing.joinToString(",")} balanceObserved=${balance!=null} usdObserved=${usd!=null} feeObserved=${rate!=null} dispatch=${dispatch==true}")
    return (listOf(if(missing.isEmpty()) "Five key permissions present" else "Unverified permissions · ${missing.joinToString()}",
        "Available USD ${usd?:"unavailable"} · $pair taker fee ${rate?:"unavailable"}",
        if(dispatch==false) "Server dispatch disabled" else "Review required",
        "Snapshot only · no trading authority")+holdings).joinToString("\n")
}
@Composable
internal fun KrakenCheck(model:ChaseModel,link:SpotLink) {
    val draft=SpotRequest("",link.id,link.kind,"",true,"","","")
    var history by remember { mutableStateOf<JSONObject?>(null) }
    var showHistory by remember { mutableStateOf(false) }
    var pair by remember { mutableStateOf("XXBTZUSD") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    var confirming by remember { mutableStateOf(false) }
    val owner=model.customer?.userId
    val recoverable=model.brokers.orEmpty().singleOrNull { it.connectionId==link.id && it.broker=="kraken" }
        ?.takeIf { it.recoverableKraken(owner,link) }
    fun checkLink(results:Boolean) {
        if (busy) return
        busy=true
        history=null; showHistory=false; message=""
        scope.launch {
            try {
                var response: JSONObject?=null
                message=model.adminEvidence { api,token ->
                    if (results) {
                        val data=api.krakenResults(token,link.id)
                        response=data
                        spotResults(data,draft) {
                            if (BuildConfig.DISCOVER_ACCEPTANCE) android.util.Log.i("CigDiscoverQA",it)
                        }
                    } else api.checkSpotLink(token,link,pair)
                }
                history=response
            } catch (e: CancellationException) { throw e }
            catch (e:Exception) {
                message=krakenFailure(e)
            } finally {busy=false}
        }
    }
    if (link.state=="error") Text("Connection error · trading blocked until a successful account sync.")
    OutlinedTextField(pair,{pair=it.uppercase().take(23);message="";history=null;showHistory=false},enabled=!busy,singleLine=true,label={Text("USD pair for fee check")})
    TextButton({checkLink(false)},enabled=!busy && pair.matches(Regex("[A-Z0-9]{2,20}USD"))) { Text("Check access and fees") }
    TextButton({checkLink(true)},enabled=!busy) { Text("Check order results") }
    if (recoverable!=null) {
        TextButton({confirming=true},enabled=!busy && !model.busy) { Text("Sync this Kraken account") }
        if (confirming) AlertDialog(onDismissRequest={confirming=false},title={Text("Refresh saved holdings?")},
            text={Text("${roomAccountLabel(recoverable)} · ${link.kind}. This updates the journal from Kraken. Positions missing from the new snapshot may be marked closed. No broker order is sent.")},
            confirmButton={TextButton({
                confirming=false
                busy=true
                scope.launch {
                    try {
                        message=model.recoverSpot(recoverable,link)
                    } catch (e:CancellationException) { throw e }
                    catch (e:Exception) {
                        message="Sync unconfirmed · ${krakenFailure(e)}"
                    } finally { busy=false }
                }
            },enabled=!busy) {Text("Sync holdings")}},
            dismissButton={TextButton({confirming=false}){Text("Cancel")}})
    }
    history?.let { report ->
        if (report.getJSONArray("records").length()>0) {
            TextButton({showHistory=true}){Text("View broker records")}
            if (showHistory) AlertDialog(onDismissRequest={showHistory=false},
                title={Text("Kraken · read only")},
                text={Column(Modifier.verticalScroll(rememberScrollState())) { SpotOrders(report,draft) }},
                confirmButton={TextButton({showHistory=false}){Text("Back")}})
        }
    }
    if (busy) Text("Checking Kraken…")
    if (message.isNotEmpty()) Text(message)
}
