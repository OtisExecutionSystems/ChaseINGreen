package com.otisexecutionsystems.chaseingreen

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import android.util.Base64
import android.net.Uri
import java.net.HttpURLConnection
import java.net.URL

internal class Unauthorized : Exception()
internal class AccessDenied : Exception()
// The Kraken adapter emits naive_utc_now() for captured_at. This rule is specific to that field.
internal fun krakenCapture(value: String): java.time.Instant =
    instantOf(value) ?: java.time.LocalDateTime.parse(value).toInstant(java.time.ZoneOffset.UTC)

internal fun retryDelayMs(value: String?, now: java.time.Instant = java.time.Instant.now()): Long {
    val raw = value?.trim() ?: return 0L
    val seconds = raw.toLongOrNull()
    if (seconds != null) return seconds.coerceIn(0, Long.MAX_VALUE / 2000) * 1000
    return runCatching {
        val deadline = java.time.ZonedDateTime.parse(raw, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
        java.time.Duration.between(now, deadline.toInstant()).toMillis().coerceAtLeast(0L)
    }.getOrDefault(0L)
}

internal fun aquaPath(sync: Boolean) = if (sync) "/match-trader/accounts/sync" else "/match-trader/positions"

// Only allowlisted classes may leave the HTTP layer. Never log response bodies or URLs.
internal fun robinFailure(detail: String): String = when (detail) {
    "Robinhood read unavailable: SIGNATURE_REJECTED" -> "Check the paired signing key in Robinhood settings."
    "Robinhood read unavailable: AUTH_REJECTED" -> "Check Robinhood authorization and the signing clock."
    "Robinhood read unavailable: PERMISSION_DENIED" -> "Check Robinhood crypto read permissions."
    "Robinhood read unavailable: PROVIDER_UNAVAILABLE" -> "Robinhood is unavailable. Retry later."
    "Robinhood read unavailable: NORMALIZATION_FAILURE" -> "Robinhood returned an unreadable account report."
    else -> "Robinhood refresh unavailable. Check saved connection status before retrying."
}

internal fun aquaReadFailure(status: Int, source: String?, body: String): String {
    val detail = runCatching { JSONObject(body).optJSONObject("detail") }.getOrNull()
    val category = detail?.optString("failure_category")
    return when {
        status == 503 && category in setOf("ADMISSION_STORAGE_UNAVAILABLE", "ADMISSION_LOCK_CONTENDED") ->
            "Account verification is temporarily unavailable."
        status == 503 && detail?.optString("status") == "UNAVAILABLE" ->
            "The service could not complete this account update."
        status == 429 && (source == "provider" || category == "PROVIDER_HTTP_429") ->
            "Aqua is limiting refreshes for this account."
        status == 429 && source in setOf("admission","queue") ->
            "Refresh capacity is busy. Wait for the countdown."
        status == 429 -> "Account refresh paused. Wait for the countdown."
        else -> "The account update could not be confirmed."
    }
}

internal fun movementFailure(body: String): String = when (
    runCatching { JSONObject(body).optString("detail") }.getOrNull()
) {
    "Service busy. Check transaction status before resubmitting." -> "db_capacity"
    "Market source unavailable" -> "public_cache"
    "Authentication verification is temporarily unavailable." -> "auth_verification"
    "Authentication verification is not configured." -> "auth_configuration"
    else -> "unclassified"
}

internal class ApiStatus(val code: Int, val retryMs: Long = 0L, val failure: String = "unclassified") : IllegalStateException("ChaseINGreen API returned HTTP $code")

/** Decoded only for local consistency checks; the backend verifies the token signature. */
internal fun tokenAudienceMatches(accessToken: String): Boolean = runCatching {
    val payload = accessToken.split('.').getOrNull(1) ?: return false
    val claims = JSONObject(String(Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP)))
    val audience = claims.opt("aud")
    when (audience) {
        is String -> audience == BuildConfig.AUTH_AUDIENCE
        is JSONArray -> (0 until audience.length()).any { audience.optString(it) == BuildConfig.AUTH_AUDIENCE }
        else -> false
    }
}.getOrDefault(false)

internal fun ownerToken(token: String, owner: String): Boolean = tokenAudienceMatches(token) && runCatching {
    JSONObject(String(Base64.decode(token.split('.')[1], Base64.URL_SAFE or Base64.NO_WRAP))).getString("sub") == owner
}.getOrDefault(false)

/** Owner-scoped AWS requests. Redirects are disabled for bearer-authenticated traffic. */
internal class ChaseApi {
    private val krakenRefresh = KrakenRefresh()

    private suspend fun request(path: String, accessToken: String, method: String, body: String? = null): String = withContext(Dispatchers.IO) {
        require(path.startsWith("/") && !path.startsWith("//"))
        val connection = URL(BuildConfig.API_BASE + path).openConnection() as HttpURLConnection
        val operation = if (!BuildConfig.DEBUG && !BuildConfig.DISCOVER_ACCEPTANCE) null else when (path.substringBefore('?')) {
            "/pre-trade/context" -> "pre_trade"
            "/trade-opportunities/analyze" -> "trade_opportunity"
            "/me" -> "profile"
            "/me/google-play-subscription/context" -> "play_context"
            "/me/google-play-subscription/sync" -> "play_sync"
            "/trades/open" -> "open_trades"
            "/broker-accounts" -> "account_roster"
            "/match-trader/readonly/intakes" -> "aqua_connections"
            "/crypto-brokers/kraken/connections" -> "kraken_connections"
            "/crypto-brokers/robinhood/connections" -> "robinhood_connections"
            "/ibkr/accounts" -> "ibkr_summary"
            "/ibkr/health" -> "ibkr_health"
            "/ibkr/enrollment/connections" -> "ibkr_connections"
            "/match-trader/positions" -> "aqua_snapshot"
            "/match-trader/accounts/sync" -> "aqua_sync"
            "/match-trader/instruments" -> "aqua_instruments"
            "/crypto-brokers/kraken/sync" -> "kraken_snapshot"
            "/trading-calendar" -> "calendar"
            else -> if (path.startsWith("/crypto-brokers/robinhood/connections/") && path.endsWith("/refresh")) "robinhood_refresh"
                else if (path.startsWith("/trading-calendar/day/")) "calendar_day" else null
        }
        val started = elapsed()
        var status = 0
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = method
            connection.connectTimeout = 10_000
            connection.readTimeout = when {
                path.startsWith("/match-trader/readonly/intakes/") -> 90_000
                path.startsWith("$DISCOVER_MARKET/movements?") -> 10_000
                path.startsWith("/opportunity-screener") -> 45_000
                else -> 25_000
            }
            connection.setRequestProperty("Authorization", "Bearer $accessToken")
            connection.setRequestProperty("Accept", "application/json")
            if (path == "/pre-trade/context" || path == "/trade-opportunities/analyze")
                connection.setRequestProperty("X-CIG-Market-Evidence", "2")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                if (path.startsWith("/crypto-brokers/kraken/manual/") || path.startsWith("/crypto-brokers/kraken/managed-orders/"))
                    connection.setFixedLengthStreamingMode(body.toByteArray(Charsets.UTF_8).size)
                connection.outputStream.bufferedWriter().use { it.write(body) }
            }
            status = connection.responseCode
            if (BuildConfig.DISCOVER_ACCEPTANCE) {
                val op = when (path.substringBefore('?')) {
                    "$DISCOVER_MARKET/movements" -> "movements " + path.substringAfter("provider=").substringBefore("&").takeIf { it in movementProviders }
                    DISCOVER_MARKET -> "market"
                    "$DISCOVER_MARKET/account" -> "selected"
                    else -> null
                }
                if (op != null) android.util.Log.i("CigDiscoverQA", "${java.time.Instant.now()} $op status=$status")
            }
            if (BuildConfig.DEBUG && operation == "aqua_snapshot" && connection.date > 0)
                android.util.Log.d("CigPerf", "response_date_lead " + (connection.date - System.currentTimeMillis()) + "ms")
            when (status) {
                in 200..299 -> connection.inputStream.bufferedReader().use { it.readText() }
                401 -> throw Unauthorized()
                403 -> throw AccessDenied()
                else -> {
                    if (status == 409 && (path.startsWith("$MANAGEMENT/") || path == KRAKEN_REVIEW)) {
                        val reason = runCatching {
                            connection.errorStream?.bufferedReader()?.use { reader ->
                                val text = CharArray(1024)
                                var size = 0
                                while (size < text.size) {
                                    val n = reader.read(text,size,text.size-size)
                                    if (n <= 0) break
                                    size += n
                                }
                                if (size in 1 until text.size) JSONObject(String(text,0,size)).optString("detail") else null
                            }
                        }.getOrNull()
                        if (path == KRAKEN_REVIEW) throw SpotConflict(spotReason(reason))
                        throw BrokerReviewConflict(brokerConflict(reason))
                    }
                    val failure = if (status == 503 && path.startsWith("/crypto-brokers/robinhood/connections/") &&
                        path.endsWith("/refresh")) runCatching {
                        robinFailure(JSONObject(connection.errorStream.bufferedReader().use { it.readText() }).optString("detail"))
                    }.getOrNull() else if (path=="/crypto-brokers/kraken/sync" && status in setOf(502,503)) runCatching {
                        val detail=JSONObject(connection.errorStream.bufferedReader().use { it.readText() }).getJSONObject("detail")
                        krakenSyncFailure(detail)
                    }.getOrNull() else if (status in setOf(429,503) &&
                        (path == aquaPath(true) || path == aquaPath(false))) runCatching {
                        val bytes = ByteArray(2048)
                        val size = connection.errorStream?.use { stream ->
                            var n = 0
                            while (n < bytes.size) {
                                val count = stream.read(bytes,n,bytes.size-n)
                                if (count <= 0) break
                                n += count
                            }
                            n
                        } ?: 0
                        aquaReadFailure(status, connection.getHeaderField("X-Aqua-Limit"),
                            if (size in 1 until bytes.size) String(bytes,0,size) else "")
                    }.getOrNull() else if (status == 503 &&
                        path.startsWith("$DISCOVER_MARKET/movements?")) runCatching {
                        connection.errorStream?.use { stream ->
                            val bytes = ByteArray(512)
                            val size = stream.read(bytes)
                            if (size in 1 until bytes.size) movementFailure(String(bytes, 0, size)) else null
                        }
                    }.getOrNull() else null
                    throw ApiStatus(status, retryDelayMs(connection.getHeaderField("Retry-After")),
                        failure ?: "unclassified")
                }
            }
        } finally {
            connection.disconnect()
            if (BuildConfig.DISCOVER_ACCEPTANCE && operation != null)
                android.util.Log.i("CigDiscoverQA","$operation status=$status elapsed_ms=${elapsed()-started}")
            if (operation != null) metric("aws_${operation}_$status", started)
        }
    }

    private suspend fun get(path: String, accessToken: String) = request(path, accessToken, "GET")

    suspend fun me(token: String): Customer {
        val json = JSONObject(get("/me", token))
        val subject = json.text("user_id") ?: throw Unauthorized()
        val claims = JSONObject(String(Base64.decode(token.split('.')[1], Base64.URL_SAFE or Base64.NO_WRAP)))
        if (subject.isBlank() || claims.optString("sub") != subject || !tokenAudienceMatches(token)) throw Unauthorized()
        return Customer(subject, json.text("email"), json.optString("plan", "free"),
            json.opt("is_gold") == true, json.opt("is_banned") != false, json.opt("is_admin") == true,
            json.opt("is_secret") == true)
    }

    suspend fun health(token: String): String = JSONObject(get("/health", token)).text("status") ?: "unavailable"

    suspend fun tradeStats(token: String): TradeStats {
        val json = JSONObject(get("/trade-stats/summary", token))
        return TradeStats(json.optInt("total_closed_trades"), json.optInt("winning_trades"),
            json.optDoubleOrNull("win_rate"), json.optDoubleOrNull("total_net_pnl"),
            json.optDoubleOrNull("total_realized_pnl"), json.text("currency"),
            json.optBoolean("monetary_totals_comparable"), json.optInt("unconfirmed_closed_trades"),
            json.optDoubleOrNull("total_gross_pnl"), json.optDoubleOrNull("total_supported_costs"),
            json.optDoubleOrNull("avg_win"), json.optDoubleOrNull("avg_loss"))
    }

    suspend fun tradingCalendar(token: String, start: String?, end: String?, accountKey: String? = null): TradingCalendar {
        val zone = java.time.ZoneId.systemDefault().id
        val query = buildList {
            add("timezone=${Uri.encode(zone)}")
            start?.let { add("start_date=$it") }
            end?.let { add("end_date=$it") }
            accountKey?.let { add("account_key=${Uri.encode(it)}") }
        }.joinToString("&")
        val json = JSONObject(get("/trading-calendar?$query", token))
        val scope = json.getJSONObject("scope")
        require(json.get("success") == true && scope.text("account_key") == accountKey &&
            scope.text("timezone") == zone && scope.text("start_date") == start && scope.text("end_date") == end)
        val rows = json.getJSONArray("days")
        val summary = json.optJSONObject("summary")
        return TradingCalendar(summary?.optInt("total_days"),
            (0 until rows.length()).mapNotNull { index ->
                val item = rows.optJSONObject(index) ?: return@mapNotNull null
                TradingDay(item.text("trade_date") ?: return@mapNotNull null,
                    item.text("summary"), item.text("calendar_tone"),
                    item.optDoubleOrNull("total_pnl"), item.text("currency"),
                    item.optInt("total_trades"), item.optInt("winning_trades"), item.optInt("losing_trades"),
                    item.optInt("unconfirmed_pnl_trades"), item.optBoolean("monetary_totals_comparable", true))
            }, summary?.optInt("green_days"), summary?.optInt("red_days"), summary?.optInt("flat_days"),
            summary?.optDoubleOrNull("total_pnl"), summary?.optDoubleOrNull("average_daily_pnl"),
            summary?.optDoubleOrNull("win_rate"), summary?.text("currency"),
            summary?.optBoolean("monetary_totals_comparable", false) ?: false,
            summary?.optInt("total_trades"), summary?.optInt("unconfirmed_pnl_count"))
    }

    suspend fun tradingCalendarDay(token: String, date: String, accountKey: String? = null): TradingCalendarDayDetail {
        require(date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        val accountQuery = accountKey?.let { "&account_key=${Uri.encode(it)}" }.orEmpty()
        val json = JSONObject(get("/trading-calendar/day/$date?timezone=${Uri.encode(java.time.ZoneId.systemDefault().id)}$accountQuery", token))
        val day = json.optJSONObject("day")
        require(json.get("success") == true && (day == null || day.text("trade_date") == date))
        val trades = json.getJSONArray("trades")
        val fills = json.getJSONArray("broker_executions")
        val page = json.getJSONObject("pagination")
        require(!page.getBoolean("has_more") && page.getInt("total") == trades.length())
        return TradingCalendarDayDetail(date, day?.text("summary"), day?.optInt("total_trades"),
            day?.optDoubleOrNull("total_pnl"), day?.text("currency"),
            day?.optBoolean("monetary_totals_comparable", false) ?: false,
            day?.optDoubleOrNull("win_rate"),
            List(trades.length()) { index ->
                val item = trades.getJSONObject(index)
                val closed = item.opt("is_open") == false && item.opt("exit_price_confirmed") == true
                CalendarTrade(item.getString("symbol"), item.text("direction"),
                    if (closed) item.decimalText("realized_pnl") else null, item.text("currency"),
                    item.opt("broker_confirmed") == true, item.decimalText("fees_paid"))
            }, List(fills.length()) { index ->
                val fill = fills.getJSONObject(index)
                require(fill.text("provenance") == "broker_execution" &&
                    (accountKey == null || fill.text("canonical_account_id") == accountKey))
                CalendarFill(fill.getString("symbol"), fill.getString("side"), fill.getString("executed_at"),
                    fill.decimalText("quantity"), fill.decimalText("price"), fill.text("currency"),
                    fill.decimalText("commission"), fill.decimalText("fees"))
            })
    }

    suspend fun playAccountId(token: String): String =
        JSONObject(request("/me/google-play-subscription/context", token, "GET"))
            .getString("obfuscated_account_id")

    suspend fun syncPlayPurchase(token: String, purchaseToken: String): PlayVerification {
        require(purchaseToken.isNotBlank())
        val body = JSONObject().put("purchase_token", purchaseToken).toString()
        val result = JSONObject(request("/me/google-play-subscription/sync", token, "POST", body))
        val subscription = result.getJSONObject("subscription")
        return PlayVerification(result.get("success") == true, result.get("is_gold") == true,
            subscription.get("is_active") == true, subscription.getString("status"))
    }

    suspend fun deleteAccount(token: String): Boolean =
        JSONObject(request("/me", token, "DELETE")).optBoolean("account_deleted", false)

    suspend fun connectionStatus(token: String, room: RoomBroker): BrokerInventory {
        val response = JSONObject(get(room.inventoryPath, token))
        if (room == RoomBroker.KRAKEN) require(response.getBoolean("success"))
        val items = response.getJSONArray(if (room == RoomBroker.AQUA) "intakes" else "connections")
        val binding = if (room == RoomBroker.ROBINHOOD)
            response.text("onboarding_owner")?.takeIf(::validPlayBinding) else null
        val retries = mutableMapOf<Int, String>()
        val health = if (room == RoomBroker.IBKR && items.length() > 0) {
            try { JSONObject(get("/ibkr/health", token)) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (auth: Unauthorized) { throw auth }
            catch (denied: AccessDenied) { throw denied }
            catch (_: Exception) { null }
        } else null
        val records = List(items.length()) { index ->
            val item = items.getJSONObject(index)
            if (room == RoomBroker.AQUA && item.opt("credential_retained") == true &&
                item.optString("state") in setOf("RECEIVED", "PROVIDER_UNAVAILABLE", "UNKNOWN_FAILURE",
                    "PERSISTENCE_FAILED", "RECOVERY_REQUIRED", "PROVIDER_AUTH_FAILED", "PERMISSION_FAILED")) {
                item.getString("intake_id").takeIf(::validId)?.let { retries[index] = it }
            }
            when (room) {
                RoomBroker.CRYPTO_COM -> error("No Crypto.com connection inventory")
                RoomBroker.AQUA -> "••••" + item.getString("intake_id").takeLast(6) + " · " + aquaConnectionStatus(item.getString("state"))
                RoomBroker.KRAKEN -> safeAccountLabel(item.getString("connection_name")) + " · " +
                    (item.text("ownership_type") ?: "Unknown ownership") + " · " + item.getString("status")
                RoomBroker.IBKR -> safeAccountLabel(item.getString("label")) +
                    if (item.opt("active") == true) " · Enrolled\n" +
                        ibkrBridgeStatus(item.optString("connection_id"), health) else " · Inactive"
                RoomBroker.ROBINHOOD -> safeAccountLabel(item.getString("name")) + " · " + item.getString("status")
            }
        }
        val links=if (room==RoomBroker.KRAKEN) spotLinks(items) else emptyMap()
        return BrokerInventory(records, binding, retries, true, links)
    }

    suspend fun connectBroker(token: String, room: RoomBroker, body: JSONObject, allowed: () -> Boolean): String {
        require(allowed())
        return when (room) {
            RoomBroker.AQUA -> {
                val id = java.util.UUID.fromString(body.getString("intake_id"))
                if (body.opt("retry") == true) {
                    val saved = JSONObject(request("/match-trader/readonly/intakes/$id/validate?retry=true", token, "POST"))
                    require(java.util.UUID.fromString(saved.getString("intake_id")) == id)
                    return "Aqua verification · " + aquaConnectionStatus(saved.getString("state"))
                }
                var receipt = JSONObject(request("/match-trader/readonly/connect", token, "POST", body.toString()))
                require(java.util.UUID.fromString(receipt.getString("intake_id")) == id)
                if (receipt.getString("state") == "RECEIVED" && receipt.getBoolean("credential_retained")) {
                    require(allowed())
                    receipt = JSONObject(request("/match-trader/readonly/intakes/$id/validate", token, "POST"))
                    require(java.util.UUID.fromString(receipt.getString("intake_id")) == id)
                }
                "Aqua verification · " + aquaConnectionStatus(receipt.getString("state"))
            }
            RoomBroker.KRAKEN -> {
                val receipt = JSONObject(request(room.inventoryPath, token, "POST", body.toString()))
                val connection = receipt.getJSONObject("connection")
                require(receipt.getBoolean("success") && connection.getString("connection_id").isNotBlank() &&
                    connection.getString("ownership_type") == body.getString("ownership_type"))
                "Kraken · " + connection.getString("status")
            }
            RoomBroker.ROBINHOOD -> {
                val result = JSONObject(request(room.inventoryPath, token, "POST", body.toString()))
                require(validId(result.getString("id")) && result.get("execution_authorized") == false)
                "Robinhood key saved · " + result.getString("status")
            }
            RoomBroker.CRYPTO_COM, RoomBroker.IBKR -> error("Dedicated enrollment required")
        }
    }

    suspend fun watchlists(token: String): List<Watchlist> {
        val array = JSONArray(get("/watchlists", token))
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val symbols = item.optJSONArray("symbols") ?: JSONArray()
            Watchlist(item.optString("id"), item.optString("title", "Watchlist"),
                (0 until symbols.length()).map { symbols.optString(it) })
        }
    }

    suspend fun syncKraken(token: String, row: BrokerAccount, subject: String, recovery:SpotLink?=null): KrakenReceipt {
        val claims = JSONObject(String(Base64.decode(token.split(".")[1], Base64.URL_SAFE or Base64.NO_WRAP)))
        require(tokenAudienceMatches(token) && claims.getString("sub") == subject)
        if (recovery==null) require(row.krakenEligible(subject))
        else require(row.recoverableKraken(subject,recovery))
        return krakenRefresh.run(subject,row.key(),requireNotNull(row.accountType)) {
            if (recovery!=null && recovery !in connectionStatus(token,RoomBroker.KRAKEN).krakenLinks.values)
                throw KrakenReadbackChanged()
            requestKrakenSnapshot(token,row)
        }
    }

    private suspend fun requestKrakenSnapshot(token:String,row:BrokerAccount):KrakenReceipt {
        val payload = JSONObject().put("connection_id", row.connectionId)
        val result = JSONObject(request("/crypto-brokers/kraken/sync", token, "POST", payload.toString()))
        val binding = result.getJSONObject("connection")
        val summary = result.getJSONObject("account_summary")
        val truth = result.getJSONObject("broker_truth")
        val status = result.getString("sync_status")
        val captured = krakenCapture(summary.getString("captured_at"))
        checkKrakenReadback(result,captured)
        val now = java.time.Instant.now()
        require(result.get("success") == true && binding.getString("provider") == "kraken" &&
            binding.get("is_active") == true && binding.getString("connection_id") == row.connectionId &&
            binding.getString("ownership_type") == row.accountType && truth.getString("ownership_type") == row.accountType &&
            truth.getString("source") == "broker_confirmed" && truth.get("complete") == true &&
            truth.get("fresh") == true && truth.getString("sync_status") == status &&
            status in setOf("SUCCESS_CURRENT", "HISTORY_INCOMPLETE") &&
            java.time.Instant.parse(truth.getString("observed_at")) == captured &&
            captured <= now && now < captured.plusSeconds(900))
        return KrakenReceipt(captured, status == "SUCCESS_CURRENT", summary.get("valuation_complete") == true)
    }

    private fun aquaIdentity(token: String, row: BrokerAccount, subject: String): JSONObject {
        val claims = JSONObject(String(Base64.decode(token.split(".")[1], Base64.URL_SAFE or Base64.NO_WRAP)))
        require(tokenAudienceMatches(token) && claims.getString("sub") == subject && row.aquaEligible(subject))
        return JSONObject().put("broker", "Aqua Funding").put("account_id", row.number)
            .put("canonical_account_id", row.id).put("connection_id", row.connectionId)
    }

    suspend fun aquaInstruments(token: String, row: BrokerAccount, subject: String): AquaCatalog {
        val body = aquaIdentity(token, row, subject)
        val data = JSONObject(request("/match-trader/instruments", token, "POST", body.toString()))
        with(data) {
            require(get("success") == true && get("execution_authorized") == false &&
                getString("provider") == "match_trader" && getString("broker") == "aqua_funded" &&
                getString("account_id") == row.number && getString("canonical_account_id").equals(row.id, true) &&
                getString("connection_id").equals(row.connectionId, true))
            val rows = getJSONArray("instruments")
            require(getInt("count") == rows.length())
            val names = List(rows.length()) { rows.getJSONObject(it).get("symbol") as String }
            require(names.none { it.isBlank() } && names.toSet().size == names.size)
            return AquaCatalog(row.key(), subject, java.time.Instant.parse(getString("observed_at")), names)
        }
    }

    suspend fun readAqua(token: String, row: BrokerAccount, subject: String, sync: Boolean, internalAccess: Boolean, selected: () -> Boolean): AquaSnapshot {
        val body = aquaIdentity(token, row, subject)
            .put("symbols", JSONArray()).put("include_empty_accounts", false)
        val path = if (!internalAccess) {
            require(sync)
            val list = JSONObject(get(RoomBroker.AQUA.inventoryPath, token)).getJSONArray("intakes")
            row.ownedSyncPath(subject, List(list.length()) {
                val item = list.getJSONObject(it)
                IntakeBinding(item.getString("state"), item.text("native_account_id"),
                    item.text("canonical_account_id"), item.text("connection_id"), item.opt("trade_authorized") == false)
            })
        } else {
            aquaPath(sync)
        }
        require(selected())
        return decodeAqua(JSONObject(request(path, token, "POST", body.toString())), row, subject)
    }

    suspend fun addManual(token: String, id: String, broker: String, label: String, balance: Double) {
        require(broker.isNotBlank() && label.isNotBlank() && balance.isFinite())
        val body = JSONObject().put("creation_id", id).put("broker", broker.trim())
            .put("account_name", label.trim()).put("balance", balance).put("currency", "USD")
        val saved = JSONObject(request("/broker-accounts/manual-sync", token, "POST", body.toString()))
        check(saved.text("id") == id)
    }

    suspend fun participation(token: String, id: String, state: String) {
        require(java.util.UUID.fromString(id).toString() == id && state in listOf("active", "available", "ignored"))
        request("/broker-accounts/$id/participation", token, "PATCH",
            JSONObject().put("participation_state", state).toString())
    }

    suspend fun ibkrSummary(token: String, row: BrokerAccount, owner: String): BridgeBalances {
        require(ownerToken(token, owner) && row.owner == owner && validId(row.connectionId))
        return bridgeBalances(JSONObject(get("/ibkr/accounts?connection_id=" + row.connectionId, token)), row, owner)
    }

    suspend fun brokerAccounts(token: String, includeInactive: Boolean = false): List<BrokerAccount> = withContext(Dispatchers.Default) {
        val array = JSONArray(get("/broker-accounts?include_inactive=$includeInactive", token))
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val state = item.optJSONObject("broker_current_state")
            val sync = state?.text("snapshot_received_at") ?: item.text("last_successful_sync")
            val current = freshBrokerSnapshot(sync, state?.optDoubleOrNull("snapshot_max_age_seconds"),
                state?.optBoolean("snapshot_fresh") == true, item.optBoolean("stale"))
            val capacity = state?.optJSONObject("account_capacity")?.takeIf {
                val stamp = instantOf(state.text("snapshot_received_at"))
                current && stamp != null && state.limits()?.current(stamp, item.text("currency"), java.time.Instant.now()) == true
            }
            // A retained zero cannot establish flat exposure on an incomplete snapshot.
            val count = verifiedHoldingCount(state?.optDoubleOrNull("current_holding_count"),
                current && state?.text("snapshot_received_at") != null,
                state?.optBoolean("membership_complete") == true)
            BrokerAccount(item.optString("id"), item.optString("broker", "Broker"),
                item.text("account_name") ?: item.text("account_number") ?: "Account",
                item.text("connection_status") ?: "Unknown",
                item.text("data_state") ?: "Unknown", item.text("canonical_account_id"),
                capacity?.optDoubleOrNull("equity") ?: item.optDoubleOrNull("equity"),
                item.text("account_type") ?: item.text("broker_account_type"),
                item.text("account_status"), item.optDoubleOrNull("daily_drawdown_limit"),
                item.optDoubleOrNull("daily_drawdown_remaining"), sync,
                item.text("currency"), item.text("account_id"), item.text("display_name"),
                item.text("provider_account_name"), item.optBoolean("is_active", false),
                item.text("participation_state"), item.text("source_mode"), item.text("account_mode"),
                item.text("ownership_type"), item.text("funding_type"), item.optBoolean("stale") || (state != null && !current),
                item.text("last_manual_update_at"), item.text("broker_connection_id"),
                count, item.text("connection_mode"),
                capacity?.optDoubleOrNull("balance") ?: item.optDoubleOrNull("balance"),
                item.optDoubleOrNull("cash_balance"), state?.optDoubleOrNull("current_account_value")?.takeIf { current },
                state?.optDoubleOrNull("pending_orders_count")?.takeIf {
                    current && state.optBoolean("pending_orders_complete") && it >= 0 && it % 1 == 0.0
                }?.toInt(), item.optDoubleOrNull("broker_reported_equity")?.takeIf { current },
                item.optDoubleOrNull("buying_power"), item.text("user_id"), item.text("account_number"),
                state?.text("snapshot_received_at"), state?.limits(), item.text("workspace_state"),
                item.text("verified_identity_key"), state?.optDoubleOrNull("snapshot_max_age_seconds"),
                state?.optBoolean("snapshot_fresh") == true)
        }
    }

    suspend fun openTrades(token: String): List<OpenTrade> = withContext(Dispatchers.Default) {
        val rows = JSONArray(get("/trades/open", token))
        (0 until rows.length()).mapNotNull { index ->
            val item = rows.optJSONObject(index) ?: return@mapNotNull null
            OpenTrade(item.text("id") ?: return@mapNotNull null,
                item.text("symbol") ?: return@mapNotNull null,
                item.text("direction") ?: "unknown", item.optDoubleOrNull("quantity"),
                item.text("broker_account_name") ?: item.text("account_display_name"),
                item.optDoubleOrNull("current_unrealized_pnl") ?: item.optDoubleOrNull("open_pnl"),
                item.text("broker_freshness"), item.text("mark_at"), item.optBoolean("broker_confirmed"),
                item.text("currency"), item.text("provider") ?: item.text("platform") ?: "unknown",
                item.text("connection_id"), item.text("canonical_account_id"),
                item.text("account_group_key"), item.text("broker_account_id"),
                item.text("activity_subtype"), item.optBoolean("active_eligible", true),
                item.text("open_state"), item.text("source_mode"), item.text("entry_source"),
                item.text("external_position_id"), item.text("provider_pair"),
                item.optDoubleOrNull("entry_price"), item.optDoubleOrNull("current_price"),
                item.optDoubleOrNull("stop_loss"), item.optDoubleOrNull("take_profit"), item.optDoubleOrNull("available_quantity"))
        }
    }

    suspend fun adminSummary(token: String): AdminSummary {
        val json = JSONObject(get("/admin/dashboard", token))
        val users = json.optJSONObject("users")
        val trades = json.optJSONObject("trades")
        fun JSONObject?.count(key: String) = (this?.opt(key) as? Int)?.takeIf { it >= 0 }
        return AdminSummary(users.count("total"), users.count("gold"), trades.count("open"), trades.count("closed"),
            listOf("free","premium","paid_gold","sandbox_gold","admin","banned","secret_non_admin_count","secret_access_count")
                .associateWith { users.count(it) })
    }

    suspend fun productMetrics(token: String, window: String): Map<String,List<String>> {
        require(window in metricWindows)
        val data = JSONObject(get("/admin/dashboard/product-intelligence?window=$window",token))
        require(data.getString("window") == window)
        return metricSections(data)
    }

    suspend fun accessHistory(token: String, record: AdminRecord): List<String> {
        val id = java.util.UUID.fromString(record.id)
        val data = JSONObject(get("/admin/users/$id/access-history",token))
        fun describe(value: JSONObject) = "Override " + (value.text("override") ?: "automatic") +
            " · Secret " + value.getBoolean("secret") + " · Banned " + value.getBoolean("banned")
        return listOf(data.getString("retention")) + data.getJSONArray("events").objects().map {
            val change = it.getJSONObject("changes")
            it.getString("at") + "\n" + describe(change.getJSONObject("before")) + "\n→ " + describe(change.getJSONObject("after"))
        }.ifEmpty { listOf("No retained changes.") }
    }

    suspend fun registry(token: String, selected: RegistryRow?): RegistryResult {
        val query = selected?.let { "?account_id=${it.id}&connection_id=${requireNotNull(it.link)}" }.orEmpty()
        return decodeRegistry(JSONObject(get("/admin/auto-trader/account-registry$query",token)),selected)
    }

    suspend fun adminReview(token: String, section: ReviewSection, cursor: String? = null): ReviewPage {
        require(cursor == null || section == ReviewSection.ACTIVITY)
        val query = if (cursor == null) "" else "?cursor=" + java.net.URLEncoder.encode(cursor,"UTF-8")
        val raw = get(section.path + query,token)
        return withContext(Dispatchers.Default) { reviewPage(section,JSONObject(raw)) }
    }

    suspend fun shadowHistory(token: String, episode: java.util.UUID, before: String?): ReviewPage {
        val query = before?.let { "?before=${java.util.UUID.fromString(it)}" }.orEmpty()
        val raw = get("${ReviewSection.SHADOW.path}/$episode/history$query",token)
        return withContext(Dispatchers.Default) { shadowTimeline(JSONObject(raw),episode) }
    }

    suspend fun replay(token: String, episode: java.util.UUID): List<String> {
        val raw = get("/admin/auto-trader/trading-lab/$episode/replay",token)
        return withContext(Dispatchers.Default) { replayTimeline(JSONObject(raw),episode) }
    }

    suspend fun ross(token: String, row: RegistryRow): List<String> {
        val link = requireNotNull(row.link)
        val data = JSONObject(get("/admin/auto-trader/ross-picks?account_id=${row.id}&connection_id=$link",token))
        return rossEvidence(data,row)
    }

    suspend fun resolveEnrollment(token: String, claim: ClaimReview, approve: Boolean) {
        require(claim.code.matches(Regex("[A-Za-z0-9_-]{24}")))
        val path = "/ibkr/enrollment/requests/" + claim.code
        val latest = JSONObject(get(path,token))
        require(claim == readClaim(latest,claim.duplicate) && latest.getString("status") == "pending")
        require(!approve || !claim.duplicate)
        val response = JSONObject(request(path + if (approve) "/approve" else "/reject",token,"POST"))
        require(response.opt("credential_in_owner_response") == false)
        require(response.getString("status") == if (approve) "approved" else "rejected")
        if (approve) java.util.UUID.fromString(response.getString("connection_id"))
    }

    suspend fun brokerReadback(token: String, row: BrokerAccount): BrokerReadback {
        val scope = row.manualScope()
        val snapshot = JSONObject(get("$MANAGEMENT/context?$scope&interactive=true",token))
        val tickets = JSONArray(get("$MANAGEMENT/tickets/unresolved?$scope",token))
        return decodeReadback(snapshot,tickets,row.id,requireNotNull(row.connectionId),requireNotNull(row.number))
    }

    suspend fun savedBrokerStatus(token: String, row: BrokerAccount, item: PendingReview): String {
        val saved=JSONObject(get("${item.path}?${row.manualScope()}",token))
        return item.status(saved,row.id,requireNotNull(row.connectionId),requireNotNull(row.number))
    }

    suspend fun checkBrokerReview(token: String, row: BrokerAccount, check: BrokerReview): String {
        row.manualScope()
        val payload = check.body(row.id,requireNotNull(row.connectionId))
        val path = if (check.entry) "ticket-preview" else "qualify"
        val result = JSONObject(request("$MANAGEMENT/$path",token,"POST",payload.toString()))
        return check.receipt(result,payload,requireNotNull(row.number))
    }

    suspend fun checkSpotLink(token:String,link:SpotLink,pair:String): String {
        require(pair.matches(Regex("[A-Z0-9]{2,20}USD")))
        require(link in connectionStatus(token,RoomBroker.KRAKEN).krakenLinks.values)
        val path="/crypto-brokers/kraken/connections/${java.util.UUID.fromString(link.id)}/execution-capabilities?pair=$pair"
        val j=JSONObject(request(path,token,"POST","{}"))
        require(link in connectionStatus(token,RoomBroker.KRAKEN).krakenLinks.values)
        return spotCapabilities(j,link,pair)
    }
    suspend fun manageSpotEntry(token: String, change: SpotChange): JSONObject {
        val operation = if (change.quantity == null) "cancel" else "amend"
        val body = change.consume(java.time.Instant.now())
        return JSONObject(request("/crypto-brokers/kraken/managed-orders/$operation",token,"POST",body.toString()))
    }

    suspend fun krakenReview(token:String, body:JSONObject) =
        JSONObject(request(KRAKEN_REVIEW,token,"POST",body.toString()))
    suspend fun krakenConfirm(token:String, body:JSONObject) =
        JSONObject(request("/crypto-brokers/kraken/manual/confirm",token,"POST",body.toString()))
    suspend fun krakenResults(token:String, connection:String) =
        JSONObject(request("/crypto-brokers/kraken/connections/${java.util.UUID.fromString(connection)}/order-results",token,"POST","{}"))

    suspend fun labMarketInputs(token: String): List<String> {
        val raw = get("/admin/auto-trader/trading-lab",token)
        return withContext(Dispatchers.Default) { val payload=JSONObject(raw)
            val spot=spotEvidence(payload)
            if (BuildConfig.DISCOVER_ACCEPTANCE) {
                val journal=payload.optJSONObject("spot_journal")
                val missing=journal?.optJSONObject("missing")
                val names=missing?.optJSONArray("broker_execution_intents.UPDATE")
                val protected=setOf("owner_approval_id","owner_approval_expires_at","owner_approved_at","submission_lease_token","submission_lease_expires_at")
                val expected=missing?.length()==1 && names!=null && names.length()==5 && (0 until 5).map { names.optString(it) }.toSet()==protected
                android.util.Log.i("CigDiscoverQA","journalProtectedOnly=$expected spotCount=${payload.optJSONObject("spot_evidence")?.optJSONArray("outcomes")?.length()} groups=${payload.optJSONObject("market_evidence")?.optJSONArray("groups")?.length()} ledgerBlocked=${!payload.isNull("ledger_unavailable")}")
            }
            marketInputs(payload)+spot }
    }

    suspend fun intelligence(token: String, lab: Boolean): List<String> {
        val route = if (lab) "/admin/dashboard/intelligence/ml-lab" else "/admin/dashboard/intelligence"
        val data = JSONObject(get("$route?demo=false",token))
        require(data.opt("demo") != true)
        return data.keys().asSequence().sorted().mapNotNull { key ->
            val value = data.opt(key)
            if (value is Number || value is Boolean) key.replace('_',' ') + " · " + value else null
        }.toList().ifEmpty { listOf("No owner-scoped summary measures returned.") }
    }

    suspend fun customers(token: String) = JSONArray(get("/admin/users", token)).objects().map(::adminRecord)

    suspend fun editCustomer(token: String, actor: String, record: AdminRecord, changes: Map<String,String>) {
        val id = java.util.UUID.fromString(record.id)
        val receipt = JSONObject(request("/admin/users/$id", token, "PATCH", record.checkedPatch(actor,changes).toString()))
        val updated = adminRecord(receipt)
        require(updated.id == record.id && updated.subject == record.subject)
    }

    suspend fun autoTraderSnapshot(token: String): AutoTraderSnapshot {
        val json = JSONObject(get("/admin/auto-trader/snapshot", token))
        return AutoTraderSnapshot(json.text("generated_at"), json.text("mode"),
            json.text("blocker"), json.opt("trading_enabled") as? Boolean,
            json.text("risk_status"), json.text("recovery"), json.optInt("revision",-1),
            json.optJSONArray("watch")?.objects().orEmpty().map {
                WatchPreference(it.getString("id"), it.getString("label"), it.getBoolean("enabled"), it.getInt("priority"))
            }, json.optJSONArray("accounts")?.objects().orEmpty().map {
                listOf("provider","label","status","protection","eligibility","last_sync").joinToString(" · ") { key -> it.text(key) ?: "unknown" }
            }, json.text("last_observation_cycle"), json.text("last_decision"))
    }

    suspend fun events(token: String, cursor: String?): EventPage {
        val query = cursor?.let { "?cursor=" + java.net.URLEncoder.encode(it, "UTF-8") }.orEmpty()
        val page = JSONObject(get("/admin/auto-trader/events$query", token))
        return EventPage(page.getJSONArray("events").objects().map { row ->
            listOf("at","instrument","new_state","type","source").joinToString(" · ") { row.text(it) ?: "unknown" } +
                " " + row.optJSONArray("reasons")?.join(", ").orEmpty()
        }, page.text("next_cursor"))
    }

    suspend fun saveWatch(token: String, revision: Int, items: List<WatchPreference>) {
        val result = JSONObject(request("/admin/auto-trader/watch-universe", token, "PUT",
            watchPatch(revision, items).toString()))
        require(result.opt("saved") == true && result.opt("trading_enabled") == false && result.getInt("revision") > revision)
    }

    suspend fun movements(token: String, provider: String, selected: Boolean) = withContext(Dispatchers.Default) {
        require(provider in movementProviders)
        val foreground = if (provider in foregroundProviders && selected) "&selected=true" else ""
        val raw = get("$DISCOVER_MARKET/movements?provider=$provider$foreground", token)
        val body = JSONObject(raw)
        val wait = movementWaitMs(body, provider, java.time.Instant.now().seconds())
        if (wait > 0) {
            if (BuildConfig.DISCOVER_ACCEPTANCE) android.util.Log.i("CigDiscoverQA",
                "clockProvider=$provider receiptWaitMs=$wait")
            kotlinx.coroutines.delay(wait)
        }
        val catalog = decodeMovements(body, provider, java.time.Instant.now())
        if (BuildConfig.DISCOVER_ACCEPTANCE && provider in publicCatalogs) {
            // Compare public metadata sets without writing individual searches or account identifiers.
            val keys = (catalog.prices.map { it.instrument() } + catalog.unpriced)
                .map { it.identity + "\u001f" + it.symbol }.sorted().joinToString("\n")
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(keys.toByteArray())
            android.util.Log.i("CigDiscoverQA", "public=$provider digest=" +
                digest.joinToString("") { "%02x".format(it) })
        }
        catalog
    }

    suspend fun scan(token: String): DiscoverBatch = withContext(Dispatchers.Default) {
        val start = android.os.SystemClock.elapsedRealtime()
        val body = get("$DISCOVER_MARKET?venues=true", token)
        val duration = android.os.SystemClock.elapsedRealtime() - start
        val raw = JSONObject(body)
        val arrived = java.time.Instant.now()
        val checked = raw.optJSONObject("venue_cache")?.opt("checked_at") as? Number
        val leadMs = checked?.let { kotlin.math.ceil((it.toDouble() - arrived.seconds()) * 1000).toLong() }
        // A server check can slightly lead the handset. Suspend only this read until the
        // check is in the past. Never relax the observation cutoff or shift an expiry.
        kotlinx.coroutines.delay(receiptWaitMs(checked, arrived.seconds()))
        val now = java.time.Instant.now()
        val batch = decodeMarket(raw, now, arrived)
        if (BuildConfig.DISCOVER_ACCEPTANCE) {
            val cache = raw.optJSONObject("venue_cache")
            val source = cache?.optString("source")?.takeIf { it in setOf("cache","request","unavailable","cached","retained","memory","snapshot") } ?: "other"
            val count = cache?.opt("count") as? Number
            val evaluated = (cache?.opt("evaluated_at") as? Number)?.toDouble()
            val delta = if (checked != null && evaluated != null) ((checked.toDouble() - evaluated) * 1000).toLong() else null
            val venues = raw.optJSONArray("venue_observations")
            val ages = (0 until minOf(16, venues?.length() ?: 0)).mapNotNull { i ->
                (venues?.optJSONObject(i)?.opt("observed") as? Number)?.let { ((now.seconds() - it.toDouble()) * 1000).toLong() }
            }
            val age = runCatching { java.time.Duration.between(java.time.Instant.parse(raw.getString("evaluated_at")), now).toMillis() }.getOrNull()
            android.util.Log.i("CigDiscoverQA", "requestMs=$duration checkedMinusEvaluationMs=$delta ageMs=$age tradeMinMs=${ages.minOrNull()} tradeMaxMs=${ages.maxOrNull()}")
            android.util.Log.i("CigDiscoverQA", "$now source=$source count=$count checkLeadMs=$leadMs expires=${batch.expires} accepted=${batch.rows.size} current=${batch.rows.count { it.current(now) }} kraken=${batch.rows.count { it.provider == "kraken" }}")
        }
        batch
    }

    suspend fun instruments(token: String, catalog: VenueSummary, offset: Int, previous: InstrumentPage?) =
        withContext(Dispatchers.Default) {
            require(catalog.current(java.time.Instant.now().seconds()))
            decodePage(JSONObject(get(catalog.path(offset), token)), catalog, offset, previous, java.time.Instant.now().seconds())
        }

    suspend fun syncRobinhood(token: String, binding: DiscoverBinding) = withContext(Dispatchers.IO) {
        require(ownerToken(token, binding.owner) &&
            binding.key.broker == "robinhood" && validId(binding.key.connection))
        val path = "/crypto-brokers/robinhood/connections/" + binding.key.connection
        val data = JSONObject(request("$path/refresh", token, "POST", "{}"))
        require(data.getJSONObject("connection").get("id") == binding.key.connection)
        val accounts = data.getJSONArray("accounts")
        val row = (0 until accounts.length()).map { accounts.getJSONObject(it) }.single {
            val identity = it.getJSONObject("snapshot").getJSONObject("account").getJSONObject("identity")
            identity.opt("owner") == binding.owner && identity.opt("broker") == "robinhood" &&
                identity.opt("connection_id") == binding.key.connection && identity.opt("canonical_account_id") == binding.key.id
        }
        val snapshot = row.getJSONObject("snapshot")
        val account = snapshot.getJSONObject("account")
        val stamp = java.time.Instant.parse(account.getString("received_at"))
        val age = java.time.Duration.between(stamp, java.time.Instant.now()).toMillis()
        if (BuildConfig.DISCOVER_ACCEPTANCE) {
            val stage = data.optJSONObject("diagnostics")?.optString("stage")?.takeIf {
                it in setOf("CREDENTIAL_LOAD","PROVIDER_READ","NORMALIZATION","PERSISTENCE","COMPLETE")
            } ?: "unknown"
            val health = row.optJSONObject("endpoint_health")
            val codes = listOf("authentication","accounts","products","quotes","holdings","orders").joinToString(" ") { field ->
                val status = health?.opt(field)
                val values = if (status is JSONObject) status.keys().asSequence().map { status.opt(it) }.toSet() else setOf(status)
                field + "=" + values.map { if (it in setOf("HEALTHY","NOT_CHECKED","RATE_LIMITED","NORMALIZATION_FAILURE","UNAVAILABLE","AUTHENTICATION_FAILED","PERMISSION_DENIED")) it else "unknown" }.distinct().joinToString(",")
            }
            val positions = snapshot.opt("positions_complete") as? Boolean
            val orders = snapshot.opt("orders_complete") as? Boolean
            val fresh = account.opt("freshness") == "FRESH"
            android.util.Log.i("CigDiscoverQA", "${java.time.Instant.now()} sync=true ageMs=$age fresh=$fresh positionsComplete=$positions ordersComplete=$orders stage=$stage $codes")
        }
        kotlinx.coroutines.delay(receiptWaitMs(stamp.seconds(), java.time.Instant.now().seconds()))
        require(account.opt("freshness") == "FRESH" && snapshot.opt("positions_complete") == true &&
            java.time.Duration.between(stamp, java.time.Instant.now()).seconds in 0L..59L)
        stamp
    }

    suspend fun discoverAccount(token: String, binding: DiscoverBinding) = withContext(Dispatchers.Default) {
        require(ownerToken(token, binding.owner))
        val raw = JSONObject(get(binding.path, token))
        val arrival = java.time.Instant.now().seconds()
        val matched = raw.opt("account_id") == binding.key.id && raw.opt("connection_id") == binding.key.connection &&
            raw.opt("provider") == binding.key.broker
        if (BuildConfig.DISCOVER_ACCEPTANCE) {
            if (matched) {
                val products = raw.optJSONArray("catalog")
                val flags = List(products?.length() ?: 0) { products?.optJSONObject(it)?.opt("api_tradable") }
                android.util.Log.i("CigDiscoverQA", "scope=${binding.key.broker} catalog=${products?.length()} " +
                    "apiTrue=${flags.count { it == true }} apiFalse=${flags.count { it == false }} " +
                    "noTrade=${raw.opt("action") == "NO_TRADE"}")
            }
            val available = raw.opt("available") as? Boolean
            val reason = if (raw.opt("reason") == "stale_or_incomplete") "stale_or_incomplete" else "unspecified"
            val now = java.time.Instant.now()
            val receiptAge = (raw.opt("received_at") as? Number)?.let { ((now.seconds() - it.toDouble()) * 1000).toLong() }
            // Active 14 IBKR derives its account deadline from snapshot_observed_at + 60 s.
            val observedAge = if (matched && binding.key.broker == "ibkr")
                (raw.opt("expires") as? Number)?.let { ((now.seconds() - it.toDouble() + 60) * 1000).toLong() } else null
            android.util.Log.i("CigDiscoverQA", "$now matched=$matched available=$available reason=$reason receiptAgeMs=$receiptAge ibkrObservedAgeMs=$observedAge")
        }
        if (matched && raw.opt("available") == true) {
            kotlinx.coroutines.delay(receiptWaitMs(raw.opt("received_at") as? Number, arrival))
        }
        decodeAccount(raw, binding, java.time.Instant.now().seconds(), arrival)
    }

    internal fun decodeMarket(batch: JSONObject, now: java.time.Instant, arrived: java.time.Instant = now): DiscoverBatch {
        if (batch.isNull("expires_at") || batch.isNull("evaluated_at")) return decodeVenues(batch, emptyList(), now, arrived)
        val expiry = java.time.Instant.parse(batch.getString("expires_at"))
        val rows = if (batch.has("candidates")) batch.getJSONArray("candidates") else JSONArray()
        require(rows.length() <= 256)
        val broad = (0 until rows.length()).mapNotNull { index ->
            runCatching {
                val row = rows.getJSONObject(index)
                val i = row.getJSONObject("instrument")
                val o = row.getJSONObject("observation")
                val m = row.getJSONObject("market")
                val symbol = i.getString("symbol")
                val price = o.price("price")
                val bias = row.optJSONObject("insight")?.text("direction") ?: when {
                    (m.optDoubleOrNull("momentum_pct") ?: 0.0) > 0 -> "LONG"
                    (m.optDoubleOrNull("momentum_pct") ?: 0.0) < 0 -> "SHORT"
                    else -> "NEUTRAL"
                }
                val provider = i.getString("provider")
                val identity = i.getString("canonical_id")
                val native = i.text("provider_symbol")
                val product = i.text("instrument_type")
                require(row.get("execution_authority") == false && i.text("currency") == "USD" &&
                    symbol.isNotBlank() && price.isFinite() && price > 0 && when (provider) {
                        "yahoo" -> identity == "yahoo:$symbol"
                        "kraken", "ibkr", "robinhood", "crypto_com", "coinbase" -> !native.isNullOrBlank() && !product.isNullOrBlank() &&
                            identity.startsWith("$provider:") && identity.length > provider.length + 1
                        else -> false
                    })
                ScanRow(symbol, price, java.time.Instant.parse(o.getString("observed_at")),
                    minOf(expiry, m.text("stale_at")?.let(java.time.Instant::parse) ?: java.time.Instant.EPOCH),
                    row.text("freshness") == "fresh", o.getString("delivery"), m.text("phase"),
                    m.optInt("signal_rank").takeIf { it > 0 }, m.optDoubleOrNull("signal_at"),
                    m.optDoubleOrNull("signal_until"), m.optDoubleOrNull("rvol"), m.optDoubleOrNull("momentum_pct"),
                    i.text("venue"), java.time.Instant.parse(batch.getString("evaluated_at")), expiry,
                    m.optDoubleOrNull("volume"), m.optDoubleOrNull("session_volume"), m.text("source"),
                    o.text("session") == "PRE", provider, o.text("session"), identity, product, i.text("asset_class"), bias,
                    o.text("retrieved_at")?.let(java.time.Instant::parse), native = native ?: symbol)
            }.getOrNull()
        }
        return decodeVenues(batch, broad, now, arrived)
    }

    suspend fun recent(token: String, before: Int?): ObservationPage {
        val json = JSONObject(get("/opportunity-screener/market/recent" + (before?.let { "?before=$it" } ?: ""), token))
        val rows = json.getJSONArray("items")
        require(rows.length() <= 50)
        val ids = mutableSetOf<Int>()
        val items = (0 until rows.length()).map { index ->
            val item = rows.getJSONObject(index)
            val evidence = item.getJSONObject("evidence")
            val i = evidence.getJSONObject("instrument")
            val symbol = i.getString("symbol")
            val o = evidence.getJSONObject("observation")
            val last = item.getJSONObject("latest")
            val market = evidence.getJSONObject("market")
            val price = o.price("price")
            val latest = last.price("price")
            require(ids.add(item.getInt("id")) && evidence.get("execution_authority") == false &&
                i.text("provider") == "yahoo" && i.text("currency") == "USD" &&
                symbol.isNotBlank() && i.text("canonical_id") == "yahoo:$symbol" &&
                price.isFinite() && price > 0 && latest.isFinite() && latest > 0)
            val row = ScanRow(symbol, price, java.time.Instant.parse(o.getString("observed_at")),
                java.time.Instant.parse(item.getString("expires")), false, "historical", null, null, null, null,
                market.optDoubleOrNull("rvol"), market.optDoubleOrNull("momentum_pct"), i.text("venue"),
                java.time.Instant.parse(item.getString("detected")), volume = market.optDoubleOrNull("volume"),
                sessionVolume = market.optDoubleOrNull("session_volume"))
            ObservationRecord(row, latest, java.time.Instant.parse(last.getString("observed_at")),
                item.text("reason") ?: "Observation expires " + row.expires)
        }
        return ObservationPage(items, if (json.isNull("before")) null else json.getInt("before"), false)
    }

    suspend fun sizing(token: String, key: AccountKey, symbol: String, side: String, entry: Double, stop: Double): String {
        val row = resolveSelection(accountPages(brokerAccounts(token), false), key)
        val equity = row?.reportedEquity
        if (row == null || row.stale || equity == null || equity <= 0 || row.sourceMode == "manual")
            return "Fresh broker equity unavailable for this account. No default balance was used."
        require(validPlan(side, entry, stop))
        val body = JSONObject().put("account_key", row.id).put("broker", row.broker).put("symbol", symbol)
            .put("account_balance", row.balance).put("account_equity", equity).put("buying_power", row.buyingPower)
            .put("side", side).put("entry_price", entry).put("stop_price", stop)
            .put("pdt_sensitive", false).put("prop_firm", row.isFunded())
        val response = JSONObject(request("/position-size/recommend", token, "POST", body.toString()))
        check(response.optBoolean("success"))
        val result = response.getJSONObject("position_size")
        require(result.text("account_key")?.let { it == row.id } != false &&
            result.text("symbol")?.let { it == symbol } != false)
        return listOfNotNull(result.text("summary"),
            "Suggested quantity: " + (result.optDoubleOrNull("recommended_size") ?: "Unavailable"),
            "Modeled risk: " + (result.optDoubleOrNull("dollar_risk") ?: "Unavailable") + " · account currency",
            result.optJSONArray("warnings")?.strings()?.joinToString("\n")).joinToString("\n")
    }

    suspend fun discoverOpportunities(token: String): ScreenerSnapshot {
        val json = JSONObject(get("/opportunity-screener?asset=ALL&direction=BOTH", token))
        val generation = json.optJSONObject("generation")
        val rows = generation?.optJSONArray("candidates") ?: JSONArray()
        return ScreenerSnapshot(json.text("availability") ?: "unavailable", json.text("status") ?: "unavailable",
            generation?.text("evaluated_at"), discoveryIndices(rows.length()).mapNotNull { index ->
                val item = rows.optJSONObject(index) ?: return@mapNotNull null
                val instrument = item.optJSONObject("instrument") ?: return@mapNotNull null
                ScreenerCandidate(instrument.text("symbol") ?: return@mapNotNull null,
                    instrument.text("name"), item.text("qualification"), item.text("state"),
                    item.optDoubleOrNull("score"), item.text("freshness"),
                    instrument.text("asset_class"), item.text("direction"), item.optInt("rank").takeIf { item.has("rank") },
                    item.optJSONArray("reasons")?.strings() ?: emptyList(), instrument.text("provider"),
                    instrument.text("provider_symbol"), instrument.text("canonical_id"),
                    item.optJSONObject("observation")?.text("observed_at"), item.text("candle_observed_at"),
                    instrument.text("currency"), item.optJSONObject("observation")?.optDoubleOrNull("price"),
                    item.optJSONObject("thesis")?.text("why_this"), item.optJSONObject("thesis")?.text("why_now"),
                    item.optJSONObject("thesis")?.text("confirmation"), item.optJSONObject("thesis")?.text("invalidation"),
                    item.optJSONObject("thesis")?.text("timing_risk"),
                    item.optJSONObject("discovery")?.text("delivery"),
                    item.optJSONObject("discovery")?.optDoubleOrNull("provider_delay_minutes"),
                    item.optJSONObject("discovery")?.optBoolean("reference_only", false) == true,
                    item.optJSONObject("observation")?.text("session"), instrument.text("instrument_type"))
            }, generation?.text("expires_at"), generation?.optInt("universe_count"),
            generation?.optInt("observed_count"), generation?.optInt("ranked_count"),
            generation?.optInt("scanned_count"), generation?.optInt("unavailable_count"), rows.length())
    }

    suspend fun preTradeContext(token: String, symbol: String): PreTradeContext {
        val body = JSONObject().put("symbol", symbol)
            .put("use_match_trader_quote", false)
            .put("include_match_trader_timeframes", false).toString()
        val json = JSONObject(request("/pre-trade/context", token, "POST", body))
        val semantics = json.optJSONObject("market_semantics")
        val semanticEvidence = semantics?.optJSONObject("evidence")
        val evidenceAvailable = if (json.has("market_evidence_available") && !json.isNull("market_evidence_available"))
            json.optBoolean("market_evidence_available")
        else semanticEvidence?.text("status") == "available" && semanticEvidence.optBoolean("confirmed")
        return PreTradeContext(json.text("symbol"), json.optBoolean("can_enter"),
            json.text("setup_quality"), json.text("plain_english_read"),
            json.text("confirmation"), json.text("invalidation"),
            json.optJSONArray("warnings")?.strings() ?: emptyList(),
            json.optDoubleOrNull("entry_grade")?.toInt(),
            evidenceAvailable, json.text("setup_bias"),
            json.text("trade_timing"), json.text("scenario"), json.text("next_expected_event"),
            json.optJSONArray("reasons")?.strings() ?: emptyList(),
            json.optJSONArray("actions")?.strings() ?: emptyList(), json.text("price_source"),
            json.text("direction_signal"), semantics?.text("entry_side"),
            semanticEvidence?.text("confirmation_through"), semantics?.optBoolean("should_avoid", false) == true,
            semanticEvidence?.text("status") == "available" && semanticEvidence.optBoolean("confirmed"),
            json.optDoubleOrNull("support_level"), json.optDoubleOrNull("resistance_level"),
            json.optDoubleOrNull("target_1"), json.optDoubleOrNull("breakout_above"), json.optDoubleOrNull("breakdown_below"))
    }

    suspend fun tradeOpportunity(token: String, symbol: String): TradeOpportunity {
        val body = JSONObject().put("symbol", symbol).toString()
        val json = JSONObject(request("/trade-opportunities/analyze", token, "POST", body))
            .optJSONObject("opportunity") ?: throw IllegalStateException("Opportunity unavailable")
        return TradeOpportunity(json.text("symbol"), json.text("bias"), json.text("setup_quality"),
            json.text("decision"), json.text("alert_text"),
            json.optJSONArray("data_needed")?.strings() ?: emptyList(),
            json.optJSONObject("entry_window")?.text("type"),
            json.optJSONObject("entry_window")?.optDoubleOrNull("low"),
            json.optJSONObject("entry_window")?.optDoubleOrNull("high"),
            json.optJSONObject("entry_window")?.optDoubleOrNull("trigger"),
            json.optJSONArray("waiting_for")?.strings() ?: emptyList(),
            json.optJSONObject("signal_presentation")?.text("trade_readiness"),
            json.optJSONObject("signal_presentation")?.text("current_pressure"),
            json.optJSONObject("signal_presentation")?.text("thesis_condition"),
            json.optJSONObject("signal_presentation")?.text("evidence_confirmation"),
            json.optJSONObject("signal_presentation")?.text("quote_provider"),
            json.optJSONObject("signal_presentation")?.text("quote_observed_at"),
            json.optJSONObject("risk")?.let { risk ->
                risk.optInt("risk_score").takeIf { risk.has("risk_score") &&
                    risk.optJSONObject("score_availability")?.optBoolean("risk_score", true) != false } },
            json.optJSONObject("accuracy_context")?.let { accuracy ->
                accuracy.optInt("confidence").takeIf { accuracy.has("confidence") &&
                    accuracy.optJSONObject("score_availability")?.optBoolean("confidence", true) != false } },
            json.optJSONObject("timing")?.text("wait_urgency"), json.optBoolean("runner_potential"),
            json.optJSONArray("passed_gates")?.strings() ?: emptyList(),
            json.optJSONArray("failed_gates")?.strings() ?: emptyList(),
            json.optJSONArray("decision_reasons")?.strings() ?: emptyList(),
            json.optJSONObject("signal_presentation")?.optBoolean("authoritative_direction", false) == true)
    }

    suspend fun createManualTrade(token: String, symbol: String, direction: String,
                                  entryPrice: Double, quantity: Double,
                                  stopLoss: Double?, takeProfit: Double?, notes: String,
                                  account: BrokerAccount? = null): Boolean {
        val body = JSONObject().put("symbol", symbol).put("direction", direction)
            .put("entry_price", entryPrice).put("quantity", quantity)
            .put("platform", account?.broker ?: "manual")
        account?.let {
            body.put("canonical_account_id", it.id)
            body.put("broker_account_name", it.displayName ?: it.name)
        }
        if (stopLoss != null) body.put("stop_loss", stopLoss)
        if (takeProfit != null) body.put("take_profit", takeProfit)
        if (notes.isNotBlank()) body.put("notes", notes.take(1000))
        return JSONObject(request("/trades", token, "POST", body.toString())).text("id") != null
    }

    suspend fun tradeAlert(token: String, trade: OpenTrade): TradeAlert {
        val entry = trade.entryPrice ?: throw IllegalStateException("Entry evidence unavailable")
        val body = JSONObject().put("trade_id", trade.id).put("symbol", trade.symbol)
            .put("direction", trade.direction).put("entry_price", entry)
            .put("execution_availability", "unknown")
        trade.externalPositionId?.let { body.put("position_id", it) }
        trade.canonicalAccountId?.let { body.put("account_id", it) }
        trade.quantity?.let { body.put("quantity", it) }
        trade.stopLoss?.let { body.put("stop_loss", it) }
        trade.takeProfit?.let { body.put("take_profit", it) }
        if (trade.brokerConfirmed && trade.freshness.equals("fresh", true))
            trade.currentPrice?.let { body.put("current_broker_price", it) }
        val json = JSONObject(request("/trade-alerts/", token, "POST", body.toString()))
        return TradeAlert(json.text("symbol"), json.text("title"), json.text("message"),
            json.text("severity"), json.text("decision"),
            json.optJSONArray("warnings")?.strings() ?: emptyList(),
            json.text("price_source"), json.text("alert_type"),
            json.optJSONArray("reasons")?.strings() ?: emptyList(),
            json.optJSONArray("actions")?.strings() ?: emptyList(),
            json.optBoolean("needs_user_response"), json.optJSONArray("response_options")?.strings() ?: emptyList(),
            json.optBoolean("flash_alert"), json.optInt("confidence").takeIf { json.has("confidence") && json.optBoolean("confidence_available", true) },
            json.text("market_phase"), json.text("trade_state"), json.text("plain_english_read"),
            json.text("scenario"), json.text("next_expected_event"), json.text("profit_protection_state"),
            json.optDoubleOrNull("profit_giveback_percent"), json.text("session_context"))
    }

    suspend fun quote(token: String, symbol: String): MarketQuote {
        val json = JSONObject(get("/quotes/${Uri.encode(symbol)}?freshness=normal", token))
        return MarketQuote(
            json.optString("display_symbol", symbol), json.text("instrument_name"),
            json.optDoubleOrNull("price"), json.optDoubleOrNull("percent_change"),
            json.text("currency"), json.text("provider"), json.text("freshness"),
            json.text("last_updated"), json.text("market_data_status"),
        )
    }

    suspend fun candles(token: String, symbol: String, timeframe: String): List<MarketCandle> {
        require(timeframe in setOf("1m", "5m", "15m", "30m", "1h", "4h"))
        val rows = JSONArray(get("/market/candles/${Uri.encode(symbol)}?timeframe=$timeframe", token))
        return (0 until rows.length()).mapNotNull { index ->
            val item = rows.optJSONObject(index) ?: return@mapNotNull null
            val close = item.optDoubleOrNull("close") ?: return@mapNotNull null
            MarketCandle(item.text("timestamp"), close, item.optDoubleOrNull("open"),
                item.optDoubleOrNull("high"), item.optDoubleOrNull("low"),
                item.text("provider"), item.text("data_status"), item.text("effective_timeframe"),
                item.optDoubleOrNull("volume"), item.text("volume_kind"), item.text("session_id"), item.text("finality"))
        }.takeLast(80)
    }
}

private fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (isNull(key) || !has(key)) null else optDouble(key).takeIf { it.isFinite() }
private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }

private fun JSONObject.decimalText(key: String) =
    text(key)?.toBigDecimalOrNull()?.toString()

private fun JSONObject.text(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() && it != "null" }

internal data class Customer(val userId: String?, val email: String?, val plan: String, val isGold: Boolean,
    val isBanned: Boolean, val isAdmin: Boolean, val isSecret: Boolean)
internal data class TradeStats(val closed: Int, val winning: Int, val winRate: Double?, val netPnl: Double?,
    val realizedPnl: Double?, val currency: String?, val comparable: Boolean, val unconfirmed: Int,
    val grossPnl: Double?, val costs: Double?, val avgWin: Double?, val avgLoss: Double?)
internal data class TradingCalendar(val activityDays: Int?, val days: List<TradingDay>,
    val greenDays: Int?, val redDays: Int?, val flatDays: Int?, val totalPnl: Double?,
    val averageDailyPnl: Double?, val winRate: Double?, val currency: String?,
    val comparable: Boolean, val totalTrades: Int?, val unconfirmedPnlCount: Int?)
internal data class TradingDay(val date: String, val summary: String?, val tone: String?, val netPnl: Double?, val currency: String?,
    val trades: Int, val wins: Int, val losses: Int, val unconfirmed: Int, val comparable: Boolean)
internal data class TradingCalendarDayDetail(val date: String, val summary: String?, val trades: Int?,
    val pnl: Double?, val currency: String?, val comparable: Boolean, val winRate: Double?,
    val recordedTrades: List<CalendarTrade>, val fills: List<CalendarFill>)
internal data class CalendarTrade(val symbol: String, val direction: String?, val realizedPnl: String?,
    val currency: String?, val confirmed: Boolean, val fees: String?)
internal data class CalendarFill(val symbol: String, val side: String, val executedAt: String,
    val quantity: String?, val price: String?, val currency: String?, val commission: String?, val fees: String?)
internal fun reportedAmount(value: String?, currency: String?) =
    if (value == null || currency.isNullOrBlank()) "Unavailable" else "$value $currency"
internal data class Watchlist(val id: String, val title: String, val symbols: List<String>)
internal data class BrokerAccount(val id: String, val broker: String, val name: String, val status: String,
    val dataState: String, val canonicalId: String?, val equity: Double?, val accountType: String?,
    val accountStatus: String?, val dailyDrawdownLimit: Double?, val dailyDrawdownRemaining: Double?,
    val lastSync: String?, val currency: String?, val accountId: String? = null,
    val displayName: String? = null, val providerAccountName: String? = null, val isActive: Boolean = true,
    val participation: String? = null, val sourceMode: String? = null, val accountMode: String? = null,
    val ownershipType: String? = null, val fundingType: String? = null, val stale: Boolean = false,
    val lastManualUpdate: String? = null, val connectionId: String? = null, val positionsCount: Int? = null,
    val connectionMode: String? = null, val balance: Double? = null, val cash: Double? = null, val snapshotValue: Double? = null, val pendingOrders: Int? = null,
    val reportedEquity: Double? = null, val buyingPower: Double? = null,
    val owner: String? = null, val number: String? = null, val snapshotAt: String? = null,
    val limits: Limits? = null, val workspace: String? = null, val verifiedKey: String? = null,
    val maxAgeSeconds: Double? = null, val snapshotFresh: Boolean = false)
internal data class OpenTrade(val id: String, val symbol: String, val direction: String, val quantity: Double?,
    val account: String?, val unrealizedPnl: Double?, val freshness: String?,
    val markedAt: String?, val brokerConfirmed: Boolean, val currency: String?, val provider: String,
    val connectionId: String?, val canonicalAccountId: String?, val accountGroupKey: String?,
    val brokerAccountId: String?, val activitySubtype: String?, val activeEligible: Boolean, val openState: String?,
    val sourceMode: String?, val entrySource: String?, val externalPositionId: String?, val providerPair: String?,
    val entryPrice: Double?, val currentPrice: Double?, val stopLoss: Double?, val takeProfit: Double?, val availableQuantity: Double? = null)
internal data class TradeAlert(val symbol: String?, val title: String?, val message: String?, val severity: String?,
    val decision: String?, val warnings: List<String>, val priceSource: String?, val alertType: String?,
    val reasons: List<String>, val actions: List<String>, val needsUserResponse: Boolean,
    val responseOptions: List<String>, val flashAlert: Boolean, val confidence: Int?, val marketPhase: String?,
    val tradeState: String?, val plainEnglish: String?, val scenario: String?, val nextExpectedEvent: String?,
    val protectionState: String?, val givebackPercent: Double?, val sessionContext: String?)
internal data class AdminSummary(val users: Int?, val goldUsers: Int?, val openTrades: Int?, val closedTrades: Int?, val counts: Map<String,Int?>)
internal data class AutoTraderSnapshot(val generatedAt: String?, val mode: String?, val blocker: String?,
    val tradingEnabled: Boolean?, val riskStatus: String?, val recovery: String?, val revision: Int,
    val watch: List<WatchPreference>, val accounts: List<String>, val cycle: String?, val decision: String?)
internal data class ScreenerSnapshot(val availability: String, val status: String, val evaluatedAt: String?,
    val candidates: List<ScreenerCandidate>, val expiresAt: String?, val universeCount: Int?,
    val observedCount: Int?, val rankedCount: Int?, val scannedCount: Int?, val unavailableCount: Int?,
    val returnedCount: Int = candidates.size)
internal data class ScreenerCandidate(val symbol: String, val name: String?, val qualification: String?,
    val state: String?, val score: Double?, val freshness: String?, val assetClass: String?,
    val direction: String?, val rank: Int?, val reasons: List<String>, val provider: String?,
    val providerSymbol: String?, val canonicalId: String?, val observedAt: String?, val candleObservedAt: String?,
    val currency: String? = null, val observedPrice: Double? = null, val whyThis: String? = null,
    val whyNow: String? = null, val confirmation: String? = null, val invalidation: String? = null,
    val timingRisk: String? = null, val delivery: String? = null,
    val delayMinutes: Double? = null, val referenceOnly: Boolean = false, val session: String? = null, val product: String? = null)
internal data class PreTradeContext(val symbol: String?, val canEnter: Boolean, val setupQuality: String?,
    val plainEnglish: String?, val confirmation: String?, val invalidation: String?, val warnings: List<String>,
    val entryGrade: Int?, val evidenceAvailable: Boolean, val setupBias: String?, val tradeTiming: String?,
    val scenario: String?, val nextExpectedEvent: String?, val reasons: List<String>,
    val actions: List<String>, val priceSource: String?, val directionSignal: String?, val entrySide: String?,
    val confirmationThrough: String?, val shouldAvoid: Boolean, val closedEvidenceConfirmed: Boolean,
    val supportLevel: Double? = null, val resistanceLevel: Double? = null, val target1: Double? = null,
    val breakoutAbove: Double? = null, val breakdownBelow: Double? = null)
internal data class TradeOpportunity(val symbol: String?, val bias: String?, val setupQuality: String?,
    val decision: String?, val alertText: String?, val dataNeeded: List<String>,
    val entryType: String?, val entryLow: Double?, val entryHigh: Double?, val entryTrigger: Double?,
    val waitingFor: List<String>, val readiness: String?, val pressure: String?, val thesisCondition: String?,
    val confirmation: String?, val quoteProvider: String?, val quoteObservedAt: String?,
    val riskScore: Int? = null, val confidence: Int? = null, val timing: String? = null, val runnerPotential: Boolean = false,
    val passedGates: List<String> = emptyList(), val failedGates: List<String> = emptyList(), val reasoning: List<String> = emptyList(),
    val authoritativeDirection: Boolean = false)
internal data class MarketQuote(val symbol: String, val name: String?, val price: Double?,
    val percentChange: Double?, val currency: String?, val provider: String?,
    val freshness: String?, val providerTime: String?, val dataStatus: String?, val receivedAt: Long = System.currentTimeMillis())
internal data class MarketCandle(val timestamp: String?, val close: Double,
    val open: Double? = null, val high: Double? = null, val low: Double? = null,
    val provider: String? = null, val dataStatus: String? = null, val effectiveTimeframe: String? = null,
    val volume: Double? = null, val volumeKind: String? = null, val sessionId: String? = null,
    val finality: String? = null)

private fun JSONArray.objects() = List(length()) { getJSONObject(it) }
internal data class WatchPreference(val id: String, val label: String, val enabled: Boolean, val priority: Int)
internal data class EventPage(val rows: List<String>, val cursor: String?)
internal data class AdminRecord(val id: String, val subject: String, val email: String, val effective: String,
    val fields: Map<String,String>, val activity: String, val goldMember: Boolean?, val provenance: String,
    val name: String, val segments: Set<String>, val created: String, val lastActivity: String,
    val recent: Boolean?, val reportKeys: Set<String>, val profileName: String?, val isAdmin: Boolean?) {
    fun mayEditAccess(actor: String?): Boolean =
        !actor.isNullOrBlank() && subject.isNotBlank() && actor.trim() != subject.trim()
    fun mayEditSecret(actor: String?) = mayEditAccess(actor) && isAdmin == false

    fun checkedPatch(actor: String?, changes: Map<String,String>): JSONObject {
        require(changes.all { (key,value) ->
            value != fields[key] && when (key) {
                in profileFields -> true
                "plan", "is_banned" -> mayEditAccess(actor)
                "is_secret" -> mayEditSecret(actor)
                else -> false
            }
        })
        return customerPatch(changes)
    }

    val reference get() = "CIG-" + id.take(8).uppercase()
    val provider get() = when (subject.substringBefore('|')) {
        "apple" -> "Apple"
        "google-oauth2" -> "Google"
        "auth0" -> "Auth0"
        else -> "Other"
    }
}

internal val profileFields = mapOf("alias" to "Alias", "tester_group" to "Tester group",
    "app_version_label" to "Version label", "notes" to "Notes")
internal val plans = listOf("automatic","admin")
internal fun adminRecord(row: JSONObject): AdminRecord {
    val fields = profileFields.keys.associateWith { if (row.isNull(it)) "" else row.getString(it) } +
        mapOf("plan" to (row.text("admin_plan_override") ?: "automatic"),
            "is_secret" to row.getBoolean("is_secret").toString(), "is_banned" to row.getBoolean("is_banned").toString())
    return AdminRecord(row.getString("id"),row.getString("auth0_user_id"),
        if (row.isNull("email")) "No email" else row.getString("email"),row.getString("plan"),fields,
        "Logins: " + (row.opt("login_count") as? Number ?: "unknown") +
            " · Active in 24h: " + (row.opt("recently_active") as? Boolean ?: "unknown"),
        row.optJSONObject("membership_reporting")?.opt("gold_member") as? Boolean,
        listOf("created_at","entitlement_source","apple_subscription_environment","apple_subscription_verification_status",
            "apple_subscription_verified_at","apple_subscription_expires_at").joinToString("\n") {
            it.replace('_',' ') + ": " + (row.text(it) ?: "unknown")
        }, row.text("alias") ?: row.text("profile_name") ?: row.text("email") ?: ("CIG-" + row.getString("id").take(8).uppercase()),
        buildSet {
            add("All")
            if (row.opt("recently_active") == true) add("Recent")
            if (row.opt("is_banned") == true) addAll(listOf("Banned","Restricted"))
            if (row.opt("is_secret") == true || row.opt("is_admin") == true) add("Secret/Admin")
            memberSegments.forEach { (key,title) ->
                if (row.optJSONObject("membership_reporting")?.opt(key) == true) add(title)
            }
        }, row.text("created_at").orEmpty(),row.text("last_observed_app_activity_at").orEmpty(),
        row.opt("recently_active") as? Boolean,
        memberSegments.filterKeys { row.optJSONObject("membership_reporting")?.opt(it) is Boolean }.values.toSet(),
        row.text("profile_name"),row.opt("is_admin") as? Boolean)
}
internal fun customerPatch(changes: Map<String,String>): JSONObject {
    require(changes.isNotEmpty())
    val json = JSONObject()
    changes.forEach { (field,value) ->
        when (field) {
            in profileFields -> json.put(field, if (value.isBlank()) JSONObject.NULL else value.trim())
            "plan" -> { require(value in plans); json.put(field,value) }
            "is_banned","is_secret" -> json.put(field,value.toBooleanStrict())
            else -> error("Unsupported field")
        }
    }
    return json
}
internal fun watchPatch(revision: Int, items: List<WatchPreference>): JSONObject {
    require(revision >= 0 && items.size == 11 && items.distinctBy { it.id }.size == 11)
    val rows = JSONArray()
    items.forEach {
        require(it.priority in 0..100 && it.id.isNotBlank())
        rows.put(JSONObject().put("id",it.id).put("priority",it.priority).put("enabled",it.enabled))
    }
    return JSONObject().put("revision",revision).put("instruments",rows)
}

internal val metricWindows = mapOf("today" to "Today", "7d" to "7 days", "30d" to "30 days",
    "90d" to "90 days", "all" to "Retained history")
internal fun metricSections(data: JSONObject): Map<String,List<String>> {
    fun String.label() = replace('_',' ').replaceFirstChar { it.uppercase() }
    fun JSONObject.value(key: String) = if (isNull(key)) "unknown" else get(key).toString()
    fun JSONObject.lines() = keys().asSequence().sorted().map { it.label() + ": " + value(it) }.toList()
    return buildMap {
        put("Coverage",listOf("Available since (UTC): " + data.value("available_since"),
            "Collection enabled: " + data.value("collection_enabled"),
            "Partial sample: " + data.value("sample_truncated"),
            "Mark and P/L disagreements: " + data.value("same_request_mark_pl_disagreements")))
        for (key in listOf("overview","features","daily_active","new_accounts_by_day","platform_event_counts",
            "device_event_counts","os_event_counts","release_active_accounts","plan_accounts","plan_active_accounts",
            "pipeline_event_counts","broker_outcomes_by_release","reliability_categories","workflow_completions","recording_health")) {
            data.optJSONObject(key)?.let { put(key.label(), it.lines()) }
        }
        data.optJSONObject("brokers")?.let { brokers ->
            brokers.keys().forEach { provider -> put("Broker · $provider",brokers.getJSONObject(provider).lines()) }
        }
        for (key in listOf("account_inventory","connection_inventory")) {
            data.optJSONArray(key)?.let { put(key.label(),it.objects().map { row -> row.lines().joinToString(" · ") }) }
        }
        data.optJSONArray("limitations")?.let { list -> put("Limitations",List(list.length()) { list.getString(it) }) }
    }
}

internal data class RegistryRow(val id: java.util.UUID, val link: java.util.UUID?, val broker: String,
    val suffix: String?, val mode: String?, val participation: String?)
internal data class RegistryResult(val rows: List<RegistryRow>, val details: List<String>)
internal fun decodeRegistry(data: JSONObject, selected: RegistryRow?): RegistryResult {
    fun JSONObject.verify() = require(opt("execution_authorized") == false)
    fun JSONObject.id(key: String) = java.util.UUID.fromString(getString(key))
    data.verify()
    require(data.getString("schema") == "oes.owner.registry.v1" && data.getString("mode") == "STOPPED")
    val links = data.getJSONArray("connections").objects().map { it.verify(); it.id("id") }
    require(links.size == links.distinct().size)
    val rows = data.getJSONArray("accounts").objects().map {
        it.verify()
        val link = if (it.isNull("connection_id")) null else it.id("connection_id")
        require(link == null || link in links)
        require(it.text("suffix").orEmpty().length <= 3)
        RegistryRow(it.id("id"),link,it.getString("broker"),it.text("suffix"),it.text("mode"),it.text("participation"))
    }
    require(rows.distinctBy { it.id }.size == rows.size)
    if (selected == null) {
        require(data.isNull("retained_evidence"))
        return RegistryResult(rows,emptyList())
    }
    val evidence = data.getJSONObject("retained_evidence")
    require(selected in rows && evidence.getString("source") == "RETAINED_ONLY" &&
        evidence.id("account_id") == selected.id && evidence.id("connection_id") == selected.link)
    val info = listOf("provider_at","received_at","orders_at","stale","positions","pending_orders").map {
        it.replace('_',' ') + ": " + if (evidence.isNull(it)) "unknown" else evidence.get(it).toString()
    }
    val holdings = if (evidence.isNull("inventory")) emptyList() else evidence.getJSONArray("inventory").objects().map {
        it.verify()
        val actions = it.getJSONObject("actions")
        val labels = setOf("HOLD","ADD","REDUCE","EXIT","PROTECT")
        require(actions.keys().asSequence().toSet() == labels && labels.all { key -> !actions.text(key).isNullOrBlank() })
        it.getString("asset") + " · " + it.getString("pricing") + " · " + it.getString("permission") +
            " · available " + (it.text("available") ?: "unknown")
    }
    return RegistryResult(rows, info + holdings)
}

internal val memberSegments = mapOf("free_member" to "Free", "gold_member" to "Gold",
    "production_subscriber" to "Production Apple", "sandbox_subscriber" to "Sandbox Apple",
    "administrator" to "Administrators", "complimentary" to "Complimentary",
    "expired_subscription" to "Expired Apple", "unverified_member" to "Unverified")
