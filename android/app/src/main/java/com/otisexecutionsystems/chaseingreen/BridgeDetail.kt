package com.otisexecutionsystems.chaseingreen

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject

internal data class BridgeBalances(val observed: Instant, val currency: String?,
    val amounts: List<Double?>, val retained: Boolean, val history: String)

internal fun bridgeBalances(data: JSONObject, row: BrokerAccount, owner: String): BridgeBalances {
    require(data.get("broker") == "ibkr" && RoomBroker.IBKR.matches(row.broker) &&
        owner.isNotBlank() && owner == row.owner && validId(row.connectionId) &&
        validId(row.id) && !row.accountId.isNullOrBlank() && (row.number == null || row.number == row.accountId))
    val items = data.getJSONArray("accounts")
    val item = (0 until items.length()).map { items.getJSONObject(it) }.single { it.opt("id") == row.id }
    require(item.get("user_id") == owner && item.get("broker_connection_id") == row.connectionId &&
        item.get("account_id") == row.accountId && item.get("visible") == true)
    val summary = item.getJSONObject("summary")
    val currency = summary.opt("currency") as? String
    val observed = Instant.parse(item.getString("snapshot_observed_at"))
    val amounts = listOf("cash_balance","available_funds","margin_requirement","maintenance_margin","excess_liquidity")
        .map { (summary.opt(it) as? Number)?.toDouble()?.takeIf(Double::isFinite) }
    return BridgeBalances(observed, currency, amounts,
        item.opt("stale") != false || item.opt("data_state") != "live" || data.opt("success") != true,
        when (item.opt("history_status")) {
            "recent_selected_account" -> "Recent selected-account history · " +
                (instantOf(item.optString("history_observed_at"))?.toString() ?: "Time unknown")
            "not_requested" -> "History not requested by this bridge"
            "unavailable" -> "Bridge history unavailable"
            else -> "Bridge history unconfirmed"
        })
}

@Composable
internal fun BridgeDetail(model: ChaseModel, account: BrokerAccount) {
    val owner = model.customer?.userId ?: return
    if (account.owner != owner || !validId(account.connectionId) || account.sourceMode == "manual") {
        Text("No verified bridge binding. Check IBKR enrollment.")
        return
    }
    key(owner, account.key()) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var data by remember { mutableStateOf<BridgeBalances?>(null) }
        var status by remember { mutableStateOf("") }
        var refresh by remember { mutableIntStateOf(0) }
        var loading by remember { mutableStateOf(false) }
        LaunchedEffect(lifecycle, refresh) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    loading = true
                    status = try {
                        val next = model.bridgeSummary(account, owner)
                        if (data?.observed?.isAfter(next.observed) == true) "Older bridge report ignored."
                        else {
                            data = next
                            if (next.retained || next.observed !in Instant.now().minusSeconds(60)..Instant.now())
                                "Retained report. Check Gateway sign-in and bridge status." else ""
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Unauthorized) { "Session expired. Sign in again." }
                    catch (_: AccessDenied) { "Check IBKR access permissions." }
                    catch (e: ApiStatus) {
                        if (e.code == 429) "IBKR refresh paused. Retry in ${e.retryMs / 1000 + 1} seconds."
                        else "Bridge read failed (HTTP ${e.code}). Check bridge status."
                    } catch (_: java.io.IOException) { "Network interrupted. Retry bridge read." }
                    catch (_: Exception) { "Account report unverified. Check IBKR enrollment and Gateway." }
                    finally { loading = false }
                    delay(30_000)
                }
            }
        }
        data?.let { report ->
            Text("IBKR observed · " + report.observed)
            listOf("Cash", "Available funds", "Margin requirement", "Maintenance margin", "Excess liquidity")
                .zip(report.amounts).forEach { (label, amount) -> Text(label + "  " + accountMoney(amount, report.currency)) }
            Text(report.history)
        }
        if (status.isNotEmpty()) Text(status)
        TextButton(enabled = !loading, onClick = { refresh++ }) {
            Text(if (loading) "Reading bridge…" else "Refresh IBKR report")
        }
    }
}
