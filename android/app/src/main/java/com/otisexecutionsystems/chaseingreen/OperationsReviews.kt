package com.otisexecutionsystems.chaseingreen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

internal enum class ReviewSection(val label: String, val path: String) {
    ENROLLMENT("Pending Actions", "/ibkr/enrollment/requests"),
    ACTIVITY("Recent broker activity", "/admin/auto-trader/broker-evidence"),
    OBSERVATIONS("Selected trade viewer", "/admin/auto-trader/trade-observations"),
    SHADOW("OES Scanner · shadow history", "/admin/auto-trader/shadow-trades"),
    REPLAY("Episode history", "/admin/auto-trader/trading-lab/episodes")
}

internal data class ClaimReview(val code: String, val name: String, val agent: String, val ownership: String,
    val expires: String, val replacement: String?, val duplicate: Boolean)
internal data class Episode(val id: UUID, val title: String)
internal data class ReviewPage(val lines: List<String> = emptyList(), val cursor: String? = null,
    val claims: List<ClaimReview> = emptyList(), val episodes: List<Episode> = emptyList())

private fun JSONObject.rows(key: String) = getJSONArray(key).let { a -> List(a.length()) { a.getJSONObject(it) } }
private fun JSONObject.display(key: String) = if (isNull(key)) "unknown" else get(key).toString()
internal fun readClaim(row: JSONObject, duplicate: Boolean): ClaimReview {
    require(row.getString("status") == "pending")
    return ClaimReview(row.getString("request_code"),row.getString("connection_name"),row.getString("agent_label"),
        row.getString("ownership_type"),row.getString("expires_at"),
        if (row.isNull("replacement_connection_id")) null else row.getString("replacement_connection_id"),duplicate)
}

internal fun reviewPage(section: ReviewSection, data: JSONObject): ReviewPage = when (section) {
    ReviewSection.ENROLLMENT -> {
        val claims = data.rows("requests").map { readClaim(it,it.opt("potential_duplicate") != false) }
        ReviewPage(listOf(when {
            claims.isEmpty() -> "No pending enrollment requests."
            data.getBoolean("has_more") -> "Newest requests only. Refresh after review."
            else -> "Verify the machine and code independently. Labels are unverified."
        }),claims = claims)
    }
    ReviewSection.ACTIVITY -> {
        val events = data.rows("events").map { row ->
            require(row.opt("execution_enabled") == false)
            listOf("broker","symbol","event_type","observed_at","freshness","protection").joinToString(" · ") { row.display(it) } +
                "\n" + row.getJSONArray("warnings").join(" · ")
        }
        ReviewPage(listOf(data.getString("note")) + events.ifEmpty { listOf("No retained activity.") },
            if (data.getBoolean("more")) data.getJSONArray("cursor").toString() else null)
    }
    ReviewSection.OBSERVATIONS -> {
        require(data.opt("live_transport") == false)
        val events = data.rows("observations").map { row ->
            require(row.opt("execution_enabled") == false && row.opt("live_transport") == false)
            val snapshot = row.getJSONObject("snapshot")
            val account = snapshot.getJSONObject("account")
            listOf(row.getString("recorded_at"),row.getString("control_state"),account.display("freshness"),
                "Positions " + snapshot.getJSONArray("positions").length(),
                "Orders " + snapshot.getJSONArray("orders").length(),
                "Fills " + snapshot.getJSONArray("fills").length()).joinToString(" · ") +
                row.rows("events").joinToString("\n",prefix = "\n") { it.display("event_type") + " · " + it.display("event_at") }
        }
        ReviewPage(listOf("Stored observations · no live transport") + events.ifEmpty { listOf("No recorded observations.") })
    }
    ReviewSection.SHADOW -> {
        data.requireShadow()
        val episodes = data.rows("trades").map { trade ->
            trade.requireShadow()
            val context = trade.getJSONObject("context")
            Episode(UUID.fromString(trade.getString("id")),
                listOf("venue","instrument","direction","status","freshness").joinToString(" · ") { context.display(it) } +
                    "\n" + trade.display("decision_at"))
        }
        ReviewPage(listOf(when {
            episodes.isEmpty() -> "No shadow episodes returned."
            data.optBoolean("truncated") -> "Recent simulations only · older episodes omitted"
            else -> "Recorded simulations · no orders"
        }), episodes = episodes)
    }
    ReviewSection.REPLAY -> {
        require(data.opt("execution_authorized") == false)
        val episodes = data.rows("episodes").map { row ->
            Episode(UUID.fromString(row.getString("id")),listOf("symbol","venue","side","at").joinToString(" · ") { row.display(it) })
        }
        ReviewPage(listOf(when {
            episodes.isEmpty() -> "No retained episodes."
            data.getBoolean("truncated") -> "Latest 100 simulated episodes."
            else -> "Recorded shadow decisions · simulated only"
        }),episodes = episodes)
    }
}

private fun JSONObject.requireShadow() {
    require(opt("mode") == "SHADOW" && opt("auto_trader") == false)
}

internal fun shadowTimeline(data: JSONObject, id: UUID): ReviewPage {
    data.requireShadow()
    require(data.getString("episode") == id.toString())
    val older = if (data.isNull("next_before")) null else UUID.fromString(data.getString("next_before")).toString()
    val source = when (data.optString("source_linkage")) {
        "LINKED" -> "Linked scanner evidence"
        "NOT_IN_THIS_PAGE" -> "Load earlier events to check the scanner link"
        else -> "Scanner link unavailable"
    }
    val status = source + if (data.opt("incomplete") == false) "" else " · incomplete history"
    val events = data.rows("markers").map {
        listOf(it.display("at"), it.display("kind"), it.display("price")).joinToString(" · ") +
            "\n" + it.display("reason")
    }
    return ReviewPage(listOf(status) + events, cursor = older)
}

internal fun rossEvidence(data: JSONObject, row: RegistryRow): List<String> {
    require(data.getString("schema") == "oes.ross.auto/1" && data.getString("mode") == "STOPPED" &&
        data.opt("execution_authorized") == false && UUID.fromString(data.getString("account_id")) == row.id &&
        UUID.fromString(data.getString("connection_id")) == row.link)
    val picks = data.rows("rows")
    require(picks.size <= 32 && picks.distinctBy { it.getString("id") }.size == picks.size)
    return listOf("Stopped · observation only") + picks.map {
        val reasons = it.getJSONArray("reasons")
        require(it.opt("eligible") == false && it.isNull("entry") && it.isNull("protection") &&
            (0 until reasons.length()).any { i -> reasons.getString(i) == "STOP" } &&
            it.getInt("rank") in 1..100 && it.getDouble("price") > 0 && it.getString("identity").isNotBlank())
        listOf("rank","identity","phase","lifecycle","provenance","risk_limit").joinToString(" · ") { key -> it.display(key) } +
            "\n" + reasons.join(" · ")
    }.ifEmpty { listOf("No account-specific observations returned.") }
}

internal fun replayTimeline(data: JSONObject, episode: UUID): List<String> {
    require(data.getInt("version") == 1 && data.opt("execution_authorized") == false &&
        UUID.fromString(data.getString("episode_id")) == episode && data.getString("evidence_hash").isNotBlank() &&
        Instant.parse(data.getString("start_at")) <= Instant.parse(data.getString("end_at")))
    val variants = data.rows("variants")
    require(variants.first().getString("mode") == "RECORDED_SHADOW")
    val events = mutableListOf<Pair<Instant,String>>()
    data.rows("candles").forEach { c ->
        val at = Instant.parse(c.getString("available_at"))
        val end = Instant.parse(c.getString("end"))
        require(Instant.parse(c.getString("start")) < end && end <= at)
        val prices = listOf("open","high","low","close").map { c.getDouble(it) }
        require(prices.all { it.isFinite() && it > 0 } && prices.min() == prices[2] && prices.max() == prices[1])
        events.add(at to ("Recorded OHLC · " + prices.joinToString(" / ")))
    }
    for (variant in variants) {
        val mode = variant.getString("mode")
        require(mode == "RECORDED_SHADOW" || (mode == "COUNTERFACTUAL" &&
            !variant.isNull("evidence_hash") && variant.getString("evidence_hash") == variants.first().getString("evidence_hash")))
        for (frame in variant.rows("frames")) {
            val details = frame.getJSONObject("details")
            val numbers = frame.getJSONObject("numbers")
            val parts = listOf(details,numbers).flatMap { obj -> obj.keys().asSequence().map { it + " · " + obj.display(it) }.toList() }
            events.add(Instant.parse(frame.getString("at")) to (mode + "\n" + parts.joinToString("\n")))
        }
        for (marker in variant.rows("markers")) events.add(Instant.parse(marker.getString("at")) to
            (mode + " · " + marker.getString("action") + " · " + marker.display("price") + "\n" + marker.display("reason")))
    }
    val missing = data.getJSONArray("missing_evidence").join(" · ")
    val notice = (if (data.getBoolean("truncated")) "Partial history. " else "") + missing
    return events.sortedBy { it.first }.map { "${it.first}\n${it.second}\n$notice" }.ifEmpty { listOf("No replay evidence. $notice") }
}

@Composable
internal fun OperationsReviews(model: ChaseModel, sections: List<ReviewSection> = ReviewSection.entries,
    title: String? = null) {
    var screen by remember { mutableStateOf<ReviewSection?>(null) }
    sections.forEach { entry ->
        AdminLink(title ?: entry.label) { screen = entry }
    }
    val section = screen ?: return
    var generation by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<ReviewPage?>(null) }
    var cursor by remember { mutableStateOf<String?>(null) }
    var episode by remember { mutableStateOf<Episode?>(null) }
    var before by remember { mutableStateOf<String?>(null) }
    var older by remember { mutableStateOf<String?>(null) }
    var frames by remember { mutableStateOf<List<String>>(emptyList()) }
    var index by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var decision by remember { mutableStateOf<Pair<ClaimReview,Boolean>?>(null) }
    fun back() {
        when {
            decision != null -> decision = null
            episode != null -> { episode = null; before = null; older = null; playing = false; frames = emptyList(); index = 0; error = null }
            else -> screen = null
        }
    }
    LaunchedEffect(generation,cursor) {
        loading = true
        error = null
        if (cursor == null) page = null
        val next = fetchEvidence({ error = it }) { model.adminEvidence { api,token -> api.adminReview(token,section,cursor) } }
        if (next != null) page = if (cursor == null) next else next.copy(lines = page.orEmptyLines() + next.lines)
        loading = false
    }
    episode?.let { selected ->
        LaunchedEffect(selected,before) {
            if (section == ReviewSection.SHADOW) {
                val cursorId = before
                fetchEvidence({ error = it }) {
                    model.adminEvidence { api,token -> api.shadowHistory(token,selected.id,cursorId) }
                }?.let { frames = it.lines; older = it.cursor?.takeUnless { value -> value == cursorId } }
            } else fetchEvidence({ error = it }) { model.adminEvidence { api,token -> api.replay(token,selected.id) } }?.let { frames = it }
        }
    }
    LaunchedEffect(playing) {
        while (playing && index < frames.lastIndex) { delay(900); index++ }
        playing = false
    }
    AlertDialog(onDismissRequest = ::back, title = { Text(episode?.title ?: section.label) },
        dismissButton = { TextButton(::back) { Text("Back") } },
        confirmButton = {
            val action = decision
            if (action != null) TextButton({
                model.reviewClaim(action.first,action.second)
                screen = null
            }, enabled = !model.busy) { Text(if (action.second) "Confirm approval" else "Confirm rejection") }
            else if (episode == null) TextButton({ cursor = null; generation++ },enabled = !loading) { Text("Refresh") }
        },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (loading || (episode != null && frames.isEmpty() && error == null)) item { LinearProgressIndicator() }
                error?.let { item { Text(it) } }
                val action = decision
                if (action != null) item {
                    Text(if (action.second) "Approve this machine enrollment?" else "Reject this request?")
                    ClaimDetails(action.first)
                } else if (episode != null) {
                    if (section == ReviewSection.SHADOW) {
                        items(frames) { Text(it); HorizontalDivider() }
                        older?.let { next -> item {
                            TextButton({
                                before = next; older = null; frames = emptyList(); error = null
                            }) { Text("Earlier events") }
                        } }
                    } else if (frames.isNotEmpty()) item {
                        Text("Simulated · step ${index+1} of ${frames.size}")
                        Row {
                            TextButton({ playing = false; index-- }, enabled = index > 0) { Text("Prev") }
                            TextButton({ playing = !playing },enabled = index < frames.lastIndex) { Text(if (playing) "Pause" else "Play") }
                            TextButton({ playing = false; index++ },enabled = index < frames.lastIndex) { Text("Next") }
                        }
                        Text(frames[index])
                    }
                } else {
                    items(page.orEmptyLines()) { Text(it); HorizontalDivider() }
                    items(page?.episodes.orEmpty()) { row -> TextButton({ episode = row }) { Text(row.title) } }
                    items(page?.claims.orEmpty()) { row ->
                        ClaimDetails(row)
                        Row {
                            TextButton({ decision = row to false }) { Text("Reject") }
                            TextButton({ decision = row to true },enabled = !row.duplicate) { Text("Approve") }
                        }
                    }
                    page?.cursor?.let { next -> item { TextButton({ cursor = next; generation++ },enabled = !loading) { Text("Older activity") } } }
                }
            }
        })
}
private fun ReviewPage?.orEmptyLines() = this?.lines.orEmpty()

@Composable
private fun ClaimDetails(row: ClaimReview) {
    Text(row.name + " · " + row.agent + " · " + row.ownership)
    Text("Code " + row.code + "\nExpires " + row.expires)
    if (row.replacement != null) Text("Replaces an existing connection.")
    if (row.duplicate) Text("Possible duplicate. Review existing connections before proceeding.")
}

// Owner-only projection. A matched input is neither a stored decision nor a training outcome.
internal fun marketInputs(payload: JSONObject): List<String> {
    val lines = mutableListOf<String>()
    if (!payload.isNull("ledger_unavailable")) {
        lines += if (payload.opt("ledger_unavailable") == "ACCESS_EVENT")
            "Historical ledger unavailable · database access required" else "Historical ledger unavailable"
    }
    val evidence = payload.optJSONObject("market_evidence")
        ?: return lines + "Market inputs unavailable"
    require(evidence.opt("identity_match") == true && evidence.opt("observation_match") == true && evidence.opt("action") == "NO_TRADE" &&
        evidence.opt("execution_authorized") == false && evidence.opt("training_eligible") == false)
    val stamp = (evidence.get("as_of") as Number).toDouble()
    require(stamp.isFinite() && stamp > 0)
    lines += "Matched identities and observations at ${epochLabel(stamp)} · observation only · no trade or training"
    val groups = evidence.rows("groups")
    if (groups.isEmpty()) lines += "No current market inputs at snapshot time"
    for (row in groups) {
        fun count(key: String) = (row.get(key) as Int).also { require(it in 0..8192) }
        val up = count("up")
        val down = count("down")
        val neutral = count("neutral")
        val total = up + down + neutral
        val eligible = count("account_eligible")
        val receipt = count("receipt_only")
        val unknown = count("unverified")
        val buy = count("catalog_buy")
        val owned = count("catalog_sell_owned")
        require(eligible + unknown <= total && receipt <= total && buy <= total && owned <= total)
        lines += listOf("provider","product","currency","basis").joinToString(" · ") { row.getString(it) } +
            "\n$total observations · $eligible account eligible · $receipt receipt only" +
            "\n$unknown unverified · catalog only · $buy buy · $owned sell owned" +
            "\n$up up · $neutral neutral · $down down"
        row.optJSONObject("paths")?.let { path ->
            fun observed(field: String) = (path.get(field) as Int).also { require(it in 0..total) }
            val samples = observed("samples")
            val bullish = observed("bullish")
            val bearish = observed("bearish")
            val noise = observed("noise")
            val books = observed("book_samples")
            val buying = observed("buying_pressure")
            val selling = observed("selling_pressure")
            require(bullish + bearish + noise == samples && buying + selling <= books && books <= samples)
            lines += "Recent price paths · $bullish bullish · $bearish bearish · $noise neutral or noisy"
            lines += listOf("continuation","reversal","exhaustion_candidate","failed_breakout","accelerating")
                .joinToString(" · ") { field ->
                    val n = observed(field)
                    require(n <= samples)
                    "$n ${field.replace('_',' ')}"
                }
            if (books > 0) lines += "Accelerating book pressure · $buying bid · $selling ask · $books sampled"
        }
    }
    return lines
}
