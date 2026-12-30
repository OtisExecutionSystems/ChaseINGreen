package com.otisexecutionsystems.chaseingreen

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.delay
import org.json.JSONObject

internal fun instantOf(value: String?) = value?.let { runCatching { Instant.parse(it) }.getOrNull() }
internal fun validId(value: String?) = value != null && runCatching {
    UUID.fromString(value).toString().equals(value, true)
}.getOrDefault(false)

// Display only. Never infer a program or trading rules from balances or login suffixes.
internal fun BrokerAccount.aquaProgramLabel(): String {
    val fields = listOfNotNull(fundingType, accountType).map {
        it.trim().lowercase().replace('_', ' ').replace('-', ' ')
    }
    val programs = fields.mapNotNull {
        when (it) {
            "competition", "contest" -> "Competition"
            "instant pro" -> "Instant Pro"
            "evaluation", "challenge" -> "Evaluation"
            "instant" -> "Instant"
            "funded" -> "Funded"
            else -> null
        }
    }.distinct()
    val program = programs.singleOrNull() ?: "Program unverified"
    val ownership = when (ownershipType?.lowercase()) {
        "business" -> "Business"
        "personal" -> "Personal"
        else -> "Ownership unverified"
    }
    return "$program � $ownership"
}

internal fun aquaRefreshWait(retryMs: Long, status: Int?): Long =
    if (status == 429 && retryMs > 0L) retryMs else maxOf(120_000L, retryMs)

internal fun BrokerAccount.aquaEligible(subject: String?) =
    !subject.isNullOrBlank() && owner == subject && RoomBroker.AQUA.matches(broker) &&
    isActive && accountStatus == "active" && status == "connected" && sourceMode == "broker_confirmed" &&
    connectionMode == "official_trader_api" && (participation ?: "active") == "active" &&
    validId(id) && id.equals(canonicalId, true) && validId(connectionId) && !number.isNullOrBlank() &&
    !currency.isNullOrBlank()

internal data class IntakeBinding(val state: String, val native: String?, val canonical: String?,
    val connection: String?, val readOnly: Boolean)

internal fun BrokerAccount.ownedSyncPath(subject: String, bindings: List<IntakeBinding>): String {
    require(aquaEligible(subject))
    val match = bindings.single { it.state == "BOUND" && it.canonical.equals(id, true) }
    require(match.readOnly && match.native == number && match.connection.equals(connectionId, true))
    return aquaPath(sync = true)
}

internal data class AquaItem(val id: String, val title: String, val volume: Double?, val stop: Double?, val target: Double?)
internal data class Limits(val at: Instant, val expiry: Instant, val reset: Instant?, val currency: String,
    val rule: String, val total: Double, val allowance: Double?, val exempt: Boolean,
    val daily: Double?, val dailyAllowance: Double?, val nearest: Double?, val target: Double?, val initial: Double?) {
    fun current(snapshot: Instant, code: String?, now: Instant) = at == snapshot && currency == code &&
        at <= now && now < expiry && rule in listOf("STATIC","TRAILING") &&
        now < at.plusSeconds(if (rule == "TRAILING") 20 else 120) && total.isFinite() &&
        (if (exempt) daily == null && reset == null else daily?.isFinite() == true && reset != null && now < reset)
}

internal data class BalanceTiming(
    val receipt: Instant? = null, val cached: Instant? = null,
    val savedObservation: Instant? = null, val commit: Instant? = null,
    val selection: Instant? = null
) {
    fun status() = if (cached != null) "Cached balance. Provider time unknown."
        else "Balance time unverified."
}

internal data class AquaSnapshot(val key: AccountKey, val observed: Instant, val currency: String,
    val balance: Double, val equity: Double, val positions: List<AquaItem>, val orders: List<AquaItem>,
    val limits: Limits?, val freeMargin: Double? = null, val timing: BalanceTiming = BalanceTiming()) {
    fun current(row: BrokerAccount, owner: String?, now: Instant): Boolean =
        row.aquaEligible(owner) && key == row.key() && row.currency == currency &&
        observed <= now && now < observed.plusSeconds(120) &&
        (instantOf(row.snapshotAt)?.let { observed >= it } ?: true)
}

internal fun observedLimits(row: BrokerAccount, direct: AquaSnapshot?, now: Instant): Limits? {
    if (direct != null && (row.key() != direct.key || row.currency != direct.currency)) return null
    val stamp = instantOf(row.snapshotAt)
    val at = direct?.observed ?: stamp ?: return null
    val limits = direct?.limits ?: row.limits?.takeIf { !row.stale && stamp == at }
    return limits?.takeIf { it.current(at, row.currency, now) }
}

internal data class AquaCatalog(val key: AccountKey, val owner: String, val observed: Instant, val symbols: List<String>) {
    fun current(row: BrokerAccount, subject: String?, now: Instant) =
        subject == owner && row.aquaEligible(subject) && key == row.key() &&
            observed <= now && now < observed.plusSeconds(120)
}

private fun JSONObject.amount(key: String) = optDouble(key).takeIf { it.isFinite() }
internal fun JSONObject.limits(): Limits? {
    val cap = optJSONObject("account_capacity") ?: return null
    return with(cap) {
        val reset = if (isNull("reset_at")) null else instantOf(optString("reset_at")) ?: return null
        if (optBoolean("daily_exempt") && !isNull("daily_left")) return null
        Limits(instantOf(optString("observed_at")) ?: return null, instantOf(optString("expires_at")) ?: return null,
            reset, optString("currency"), optString("rule"), amount("total_left") ?: return null,
            amount("total_allowance"), optBoolean("daily_exempt"), amount("daily_left"),
            amount("daily_allowance"), amount("nearest_floor_distance"), amount("target_balance"), amount("initial_balance"))
    }
}

internal fun completeItems(ids: List<String>, state: String) = ids.size <= 750 &&
    state == (if (ids.isEmpty()) "CONFIRMED_EMPTY" else "CURRENT") &&
    ids.none { it.isBlank() } && ids.distinct().size == ids.size

private fun JSONObject.items(name: String): List<AquaItem> {
    val array = getJSONArray(name)
    require(array.length() <= 750)
    val result = List(array.length()) { index ->
        val item = array.getJSONObject(index)
        val label = listOf("symbol","side","type").mapNotNull { item.opt(it) as? String }.joinToString(" · ")
        AquaItem(item.get("id") as String, label.ifBlank { "Instrument unverified" }, item.amount("volume"),
            item.amount("slPrice"), item.amount("tpPrice"))
    }
    require(completeItems(result.map { it.id }, getString(name + "_state")))
    return result
}

internal class AquaReadRejected(val reason: String) : Exception()

// Recheck only after the device reaches the observation. Never move the freshness window.
internal fun observationWait(observed: Instant, now: Instant): Long {
    if (observed <= now) return 0
    if (observed > now.plusSeconds(5)) throw AquaReadRejected("observation ahead of device clock · " + observed)
    return java.time.Duration.between(now, observed).toMillis() + 1
}

internal suspend fun decodeAqua(json: JSONObject, row: BrokerAccount, subject: String): AquaSnapshot = with(json) {
    require(row.aquaEligible(subject) && get("success") == true && get("execution_authorized") == false)
    require(getString("provider") == "match_trader" && getString("broker") == "aqua_funded")
    require(getString("account_id") == row.number && getString("canonical_account_id").equals(row.id, true) &&
        getString("connection_id").equals(row.connectionId, true))
    val bindings = getJSONArray("accounts")
    require(bindings.length() == 1)
    val binding = bindings.getJSONObject(0)
    val positions = items("positions")
    require(binding.getString("account_uuid").equals(row.id, true) && binding.getString("account_id") == row.number &&
        binding.get("available") == true && binding.getInt("count") == positions.size)
    val times = optJSONObject("balance_timing")
    fun time(key: String) = instantOf(times?.optString(key))
    val read = AquaSnapshot(row.key(), Instant.parse(getString("observed_at")), getString("currency"),
        getDouble("balance"), getDouble("equity"), positions, items("pending_orders"), limits(), amount("free_margin"),
        BalanceTiming(time("summary_received_at"), time("cache_read_at"),
            time("saved_observation_at"), time("commit_acknowledged_at")))
    val received = Instant.now()
    if (BuildConfig.DEBUG) android.util.Log.d("CigPerf", "aqua_observation_lead " +
        java.time.Duration.between(received, read.observed).toMillis() + "ms")
    delay(observationWait(read.observed, received))
    val now = Instant.now()
    if (read.currency != row.currency) throw AquaReadRejected("currency mismatch")
    if (read.observed > now) throw AquaReadRejected("observation ahead of device clock")
    if (now >= read.observed.plusSeconds(120)) throw AquaReadRejected("observation expired")
    if (instantOf(row.snapshotAt)?.let { it > read.observed } == true) throw AquaReadRejected("newer roster evidence")
    require(read.balance.isFinite() && read.equity.isFinite() && read.current(row, subject, now))
    read
}

internal fun aquaWaitSeconds(deadline: Long, now: Long): Long {
    val remaining = deadline - now
    return if (remaining <= 0) 0 else 1 + (remaining - 1) / 1000
}

private val dateFormat = DateTimeFormatter.ofPattern("MMM d, yyyy · HH:mm:ss z").withZone(ZoneId.systemDefault())

@Composable
internal fun AquaEvidence(model: ChaseModel, account: BrokerAccount) {
    val key = account.key()
    val read = model.aquaReads[key]
    val deadline = model.aquaSyncDeadline(key)
    var seconds by remember(key, deadline) { mutableLongStateOf(aquaWaitSeconds(deadline, elapsed())) }
    LaunchedEffect(key, deadline) {
        while (seconds > 0) {
            delay((deadline - elapsed()).coerceIn(1L, 1000L))
            seconds = aquaWaitSeconds(deadline, elapsed())
        }
    }
    var now by remember(key, read, account) { mutableStateOf(Instant.now()) }
    LaunchedEffect(key, read, account) {
        val limits = read?.limits ?: account.limits
        val deadlines = listOfNotNull(read?.observed?.plusSeconds(120), limits?.expiry, limits?.reset,
            limits?.at?.plusSeconds(if (limits.rule == "TRAILING") 20 else 120))
        while (true) {
            val next = deadlines.filter { it > now }.minOrNull() ?: break
            delay(java.time.Duration.between(Instant.now(), next).toMillis().coerceIn(0, 120_000) + 1)
            now = Instant.now()
        }
    }
    val direct = read?.takeIf { it.current(account, model.customer?.userId, now) }
    val accent = RoomBroker.AQUA.accent
    val currency = account.currency
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(roomAccountLabel(account), color = accent)
        Text(account.aquaProgramLabel(), color = Color.LightGray, fontSize = 12.sp)
        if (model.customer?.isAdmin == true && account.aquaEligible(model.customer?.userId)) {
            key(account.key(), model.customer?.userId) { BrokerManagement(model,account) }
        }
        Text(if (model.aquaReads[key] != null && direct == null && model.reading != key)
            "Previous broker read expired or superseded." else model.aquaMessages[key] ?: "Select an eligible connected account for a broker read.")
        TextButton(enabled = seconds == 0L && !model.busy && model.reading == null && account.aquaEligible(model.customer?.userId),
            onClick = { model.readAqua(account, true) }) {
            Text(if (seconds > 0) "Sync available in ${seconds}s" else "Sync selected account")
        }
        if (direct != null) {
            Text(direct.timing.status(), color = accent)
            val times = direct.timing
            Text("Snapshot received · " + dateFormat.format(direct.observed))
            times.receipt?.let { Text("Balance received · " + dateFormat.format(it)) }
            times.cached?.let { Text("Cache read · " + dateFormat.format(it)) }
            times.commit?.let { Text("Save confirmed · " + dateFormat.format(it)) }
            (account.snapshotAt ?: account.lastSync)?.let { Text("Roster observation · " + it, color = Color.LightGray) }
            Text(account.balanceLabel() + "  " + accountMoney(direct.balance, currency))
            Text("Equity  " + accountMoney(direct.equity, currency))
            Text("Free margin  " + (direct.freeMargin?.let { accountMoney(it, currency) } ?: "Unavailable"))
            listOf("Open positions" to direct.positions, "Pending orders" to direct.orders).forEach { (title, rows) ->
                Text(title + " · " + rows.size, color = accent)
                rows.forEach { item ->
                    Text(item.title)
                    item.volume?.let { Text("Volume  $it") }
                    Text("Stop price  " + (item.stop?.takeIf { it > 0 } ?: "Unconfirmed"))
                    Text("Take profit  " + (item.target?.takeIf { it > 0 } ?: "Unconfirmed"))
                }
            }
            Text("Reported stop prices alone cannot confirm protection.")
        } else {
            Text("No current direct broker read", color = Color(0xFFFF9E38))
            Text("Roster observation · " + (account.snapshotAt ?: account.lastSync ?: "Unavailable"))
            Text("Retained positions · " + (account.positionsCount ?: "Unconfirmed"))
            Text("Retained pending orders · " + (account.pendingOrders ?: "Unconfirmed"))
        }
        val limits = observedLimits(account, direct, now)
        if (limits != null) {
            Text("Account capacity · " + limits.rule, color = accent)
            listOf(Triple("Total", limits.total, limits.allowance), Triple("Daily", limits.daily, limits.dailyAllowance))
                .forEach { (label, left, allowance) ->
                    if (left != null) {
                        Text("$label remaining  " + accountMoney(left, currency))
                        if (allowance != null && allowance > 0 && (left / allowance).isFinite()) {
                            val used = (1 - left / allowance).coerceAtLeast(0.0)
                            LinearProgressIndicator(progress = { used.coerceAtMost(1.0).toFloat() }, modifier = Modifier.fillMaxWidth(), color = accent)
                            Text("%.1f%% utilized".format(used * 100))
                        }
                    }
                }
            if (limits.exempt) Text("Daily limit exempt")
            limits.initial?.let { Text("Initial balance  " + accountMoney(it, currency)) }
            limits.target?.let { Text("Target balance  " + accountMoney(it, currency)) }
            limits.nearest?.let { Text("Nearest floor  " + accountMoney(it, currency)) }
            limits.reset?.let { Text("Reset  " + dateFormat.format(it)) }
        } else Text("Current account capacity unavailable", color = Color(0xFFFF9E38))
    }
}

internal fun aquaConnectionStatus(state: String): String = when (state) {
    "BOUND" -> "Account linked. Refresh to check current access."
    "RECEIVED", "VALIDATING" -> "Checking your connection. Refresh saved status shortly."
    "EXPIRED" -> "Connection request expired. Start again."
    "DISCONNECTED" -> "Disconnected"
    "PROVIDER_AUTH_FAILED", "PERMISSION_FAILED" -> "Check your Match-Trader key and read access."
    "RATE_LIMITED", "PROVIDER_RATE_LIMITED" -> "Please wait before refreshing."
    "RECOVERY_REQUIRED", "PERSISTENCE_FAILED" -> "We couldn't confirm the saved connection. Refresh saved status before retrying."
    else -> "Connection unavailable. Try again later."
}
