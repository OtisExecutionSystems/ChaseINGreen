package com.otisexecutionsystems.chaseingreen

import androidx.compose.runtime.*
import androidx.compose.material3.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal const val MANAGEMENT = "/match-trader/manual-management"

internal fun BrokerAccount.manualScope(): String {
    require(validId(id) && validId(connectionId) && id == canonicalId)
    return "account_id=$id&connection_id=$connectionId"
}

internal data class BrokerTarget(val id: String, val symbol: String, val pending: Boolean)
internal data class BrokerReadback(val summary: String, val targets: List<BrokerTarget>, val unresolved: List<PendingReview>)

internal data class PendingReview(val id: String, val ticket: Boolean, val state: String, val evidence: String) {
    init {
        require(validId(id) && evidence.matches(Regex("[a-f0-9]{64}")))
        require(state.matches(Regex("[a-z_]{1,48}")))
    }
    val path get() = "$MANAGEMENT/${if (ticket) "tickets" else "intents"}/$id/status"

    fun status(data: JSONObject, account: String, connection: String, native: String): String {
        val row=data.getJSONObject("intent")
        row.bound(account,connection,native)
        require(row.get("intent_id")==id && row.get("evidence_hash")==evidence && row.get("automatic_retry")==false)
        val latest=row.getString("state")
        require(latest.matches(Regex("[a-z_]{1,48}")) && row.get("verified")==(latest=="filled"))
        val attempt=when(data.get("submission_attempted")) {
            true -> "Submission attempted"
            false -> "No submission attempt recorded"
            else -> error("Missing submission status")
        }
        return "Saved status · ${latest.replace('_',' ')} · $attempt. No order sent by this check."
    }
}

private fun JSONObject.bound(account: String, connection: String, native: String) {
    require(get("account_id") == account && get("connection_id") == connection && get("native_account_id") == native)
}

internal fun decodeReadback(data: JSONObject, tickets: JSONArray, account: String, connection: String, native: String): BrokerReadback {
    require(data.get("canonical_account") == account && data.get("connection") == connection &&
        data.get("native_account") == native && data.get("positions_complete") == true && data.get("pending_complete") == true)
    val observed = Instant.parse(data.getString("observed_at"))
    fun targets(key: String) = data.getJSONArray(key).let { items ->
        List(items.length()) { i ->
            val r = items.getJSONObject(i)
            val id = r.getString("id")
            val symbol = r.getString("symbol")
            require(id.isNotBlank() && symbol.isNotBlank())
            BrokerTarget(id,symbol,key == "pending")
        }.also { rows -> require(rows.distinctBy { it.id }.size == rows.size) }
    }
    val positions = targets("positions")
    val pending = targets("pending")
    val changes = data.getJSONArray("unresolved")
    val unresolved = listOf(tickets,changes).flatMap { entries ->
        List(entries.length()) { i ->
            val r = entries.getJSONObject(i)
            r.bound(account,connection,native)
            require(r.get("automatic_retry") == false && r.get("verified") == false)
            PendingReview(r.getString("intent_id"),entries === tickets,r.getString("state"),r.getString("evidence_hash"))
        }
    }
    require(unresolved.distinctBy { it.id }.size == unresolved.size)
    val states = unresolved.map { it.state }
    val message = if (states.isEmpty()) "No unresolved records returned. Fill status requires independent evidence."
        else "Unresolved · " + states.groupingBy { it }.eachCount().entries.joinToString { "${it.value} ${it.key}" } +
            (if (tickets.length()==20 || changes.length()==20) " · limited sample" else "") + " · do not retry"
    return BrokerReadback("As of $observed · ${positions.size} positions · ${pending.size} pending orders\n$message", positions + pending, unresolved)
}

private val priceActions = setOf("STOP_LOSS","TAKE_PROFIT","PARTIAL_CLOSE")
private val actions = listOf("STOP_LOSS","TAKE_PROFIT","BREAK_EVEN","PARTIAL_CLOSE","CLOSE_POSITION")
private fun positive(s: String) = s.matches(Regex("[0-9]+([.][0-9]+)?")) && s.toBigDecimalOrNull()?.signum() == 1

internal data class BrokerReview(val symbol: String, val side: String = "", val orderType: String = "",
    val quantity: String = "", val stop: String = "", val profit: String = "", val activation: String = "",
    val movement: String = "", val loss: String = "", val margin: String = "",
    val target: BrokerTarget? = null, val action: String = "", val value: String = "") {
    val entry get() = target == null
    fun body(account: String, connection: String): JSONObject {
        require(symbol.isNotBlank() && symbol.length <= 80)
        val json = JSONObject().put("account_id",account).put("connection_id",connection).put("symbol",symbol)
        if (target != null) {
            require(target.symbol == symbol && target.id.isNotBlank() &&
                (if (target.pending) action == "CANCEL_PENDING" else action in actions))
            if (action in priceActions) { require(positive(value)); json.put("value",value) }
            return json.put("action",action).put("target_id",target.id)
        }
        require(side in listOf("BUY","SELL") && orderType in listOf("MARKET","LIMIT","STOP"))
        require(listOf(quantity,stop,loss,margin).all(::positive) && (profit.isEmpty() || positive(profit)))
        require(movement.matches(Regex("[0-9]+([.][0-9]+)?")))
        if (orderType != "MARKET") { require(positive(activation)); json.put("activation_price",activation) }
        if (profit.isNotEmpty()) json.put("take_profit",profit)
        return json.put("side",side).put("order_type",orderType).put("quantity",quantity).put("stop",stop)
            .put("price_move",movement).put("maximum_loss",loss).put("maximum_margin",margin)
            .put("execution_policy","QUALIFIED_RISK")
    }

    fun receipt(r: JSONObject, request: JSONObject, native: String): String {
        r.bound(request.getString("account_id"),request.getString("connection_id"),native)
        val at = Instant.parse(r.getString("observed_at"))
        val count = r.getJSONArray("blockers").length()
        val result = if (target == null) {
            require(r.get("state") == "PREVIEW_ONLY" && r.get("can_submit") == false &&
                r.get("execution_policy") == "QUALIFIED_RISK" && r.get("symbol") == symbol &&
                r.get("side") == side && r.get("order_type") == orderType && r.getString("quantity") == quantity)
            val risk = r.getJSONObject("account_protection")
            val passed = risk.opt("result") == "RISK_CHECK_PASSED" && count == 0
            fun amount(name: String) = r.optString(name).toBigDecimalOrNull()?.toPlainString() ?: "unavailable"
            "Risk ${if (passed) "check passed" else "unconfirmed"} · modeled loss ${amount("modeled_risk")} · margin ${amount("required_margin")}"
        } else {
            require(r.get("qualified") == true && r.get("execution_authorized") == false &&
                r.get("qualification_scope") == "read_and_compile_only" && r.get("action") == action &&
                r.get("target_id") == target.id)
            "Broker rules checked · $action"
        }
        return "$result · $count blockers · as of $at · no order sent"
    }
}

@Composable
internal fun BrokerCheck(model: ChaseModel, account: BrokerAccount, check: BrokerReview, ready: Boolean) {
    key(account.key(),model.customer?.userId,check) {
        var requested by remember { mutableIntStateOf(0) }
        var result by remember { mutableStateOf<String?>(null) }
        val valid = ready && runCatching { check.body(account.id,requireNotNull(account.connectionId)) }.isSuccess
        TextButton(enabled = valid && (requested == 0 || result != null), onClick = { result = null; requested++ }) {
            Text(if (check.entry) "Check broker risk · preview only" else "Check broker rules · no order")
        }
        if (requested > 0) {
            LaunchedEffect(requested) {
                fetchEvidence({ result = it }) {
                    model.adminEvidence { api,token ->
                        require(account.aquaEligible(model.customer?.userId))
                        api.checkBrokerReview(token,account,check)
                    }
                }?.let { result = it }
            }
            Text(result ?: "Checking broker rules…")
        }
    }
}

@Composable
internal fun BrokerManagement(model: ChaseModel, account: BrokerAccount) {
    var generation by remember { mutableIntStateOf(0) }
    var read by remember { mutableStateOf<BrokerReadback?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    TextButton(enabled = generation == 0 || error != null || read != null,
        onClick = { read = null; error = null; generation++ }) { Text("Check positions and unresolved orders") }
    if (generation == 0) return
    LaunchedEffect(generation) {
        read = fetchEvidence({ error = it }) {
            model.adminEvidence { api,token -> api.brokerReadback(token,account) }
        }
    }
    val snapshot = read
    if (snapshot == null) { Text(error ?: "Checking broker records…"); return }
    Text(snapshot.summary)
    snapshot.unresolved.forEachIndexed { index, item -> key(item,generation) {
        var checking by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf<String?>(null) }
        TextButton(enabled = !checking, onClick = { status=null; checking=true }) {
            Text("Check saved ${if (item.ticket) "order" else "change"} #${index+1} · ${item.state.replace('_',' ')}")
        }
        if (checking) LaunchedEffect(item) {
            try {
                fetchEvidence({ status=it }) {
                    model.adminEvidence { api,token ->
                        require(account.aquaEligible(model.customer?.userId))
                        api.savedBrokerStatus(token,account,item)
                    }
                }?.let { status=it }
            } finally { checking=false }
        }
        status?.let { Text(it) }
    } }
    snapshot.targets.forEach { target -> key(target,generation) {
        var expanded by remember { mutableStateOf(false) }
        TextButton(onClick = { expanded = !expanded }) {
            Text("${target.symbol} · ${if (target.pending) "Pending" else "Position"} · ${target.id}")
        }
        if (expanded) {
            var selected by remember { mutableStateOf("") }
            val options = if (target.pending) listOf("CANCEL_PENDING") else actions
            options.forEach { action ->
                TextButton(onClick = { selected = action }) { Text("Check " + action.lowercase().replace('_',' ')) }
            }
            if (selected.isNotEmpty()) {
                var value by remember(selected) { mutableStateOf("") }
                Text("Review only · " + selected.lowercase().replace('_',' '))
                if (selected in priceActions) OutlinedTextField(value, { value = it.take(32) },
                    label = { Text(if (selected == "PARTIAL_CLOSE") "Volume to reduce" else "Protection price") })
                BrokerCheck(model,account,BrokerReview(target.symbol,target=target,action=selected,value=value),true)
            }
        }
    } }
}

// Never display arbitrary transport text, identifiers or request details.
internal class BrokerReviewConflict(val safeReason: String) : Exception()
internal fun brokerConflict(detail: String?): String = when (detail) {
    "Qualified economics required for confirmation limits" -> "Account risk and margin economics could not be qualified."
    "Current risk or margin exceeds owner confirmation limit" -> "Modeled risk or margin exceeds the entered limit."
    "Verified contract risk sensitivity required" -> "Contract risk sensitivity is unverified."
    "Fresh broker quote required", "Fresh exact quote required", "Stale provider quote",
    "Exact quote evidence unavailable", "Invalid spread" -> "A current broker quote is unavailable."
    "Exact instrument evidence unavailable" -> "The broker did not verify this exact instrument."
    "Provider full trading access required for entry preview", "Provider trading access unavailable" ->
        "The provider did not confirm the required trading access."
    "Verified current official account binding required", "Provider account/platform identity mismatch",
    "Exact account/connection evidence required" -> "The selected account binding needs verification."
    "Pending activation price remains exact", "Pending activation on invalid side" -> "Check the pending activation price and tolerance."
    "Stop must bound entry risk", "Target on invalid side" -> "Check stop and target direction against the entry."
    "Fresh balance and equity required" -> "Current broker balance and equity are unavailable."
    "Stale broker state", "Incomplete broker state", "Complete positions/orders required" ->
        "Current position or pending order evidence is incomplete."
    "Exact active target unavailable" -> "The selected broker target is no longer available."
    else -> when {
        detail?.startsWith("Fresh provider evidence unavailable: RATE_LIMITED") == true -> "Provider read limit reached. Wait before checking again."
        detail?.startsWith("Fresh provider evidence unavailable:") == true -> "Fresh provider evidence unavailable."
        else -> "The broker review could not be verified. No order was sent."
    }
}
