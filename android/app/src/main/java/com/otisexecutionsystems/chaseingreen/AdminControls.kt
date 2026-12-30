package com.otisexecutionsystems.chaseingreen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun CustomerDirectory(model: ChaseModel) {
    var query by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf<AdminRecord?>(null) }
    val rows = model.directory
    if (rows == null) {
        Text(if (model.busy) "Loading directory…" else "Directory unavailable. Refresh to retry.")
        return
    }
    val members = if (rows.all { it.goldMember != null }) rows.count { it.goldMember == true } else null
    var group by rememberSaveable { mutableStateOf("All") }
    val stats = model.adminSummary
    if (stats != null && (stats.users != rows.size || (members != null && stats.goldUsers != null && stats.goldUsers != members)))
        Text("Directory and dashboard totals differ. Refresh before editing.")
    UserStats(rows,group) { group = it }
    var sort by rememberSaveable { mutableStateOf("Name") }
    androidx.compose.foundation.text.BasicTextField(query, { query = it },singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),cursorBrush = SolidColor(Color.White),
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search users" }
            .background(Color.White.copy(.10f),RoundedCornerShape(10.dp)).padding(12.dp),
        decorationBox = { input -> Box {
            if (query.isEmpty()) Text("Name, alias, email or reference",color = Color.LightGray)
            input()
        } })
    val matches = remember(rows,group,sort,query) { filterRoster(rows,group,query,sort) }
    var limit by remember(query,group,sort,rows) { mutableIntStateOf(30) }
    Row(Modifier.fillMaxWidth(),verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        RosterPicker("Filter",group,listOf("All","Recent","Secret/Admin","Banned","Restricted") + memberSegments.values,
            Modifier.weight(1f)) { group = it }
        Text(matches.size.toString())
        RosterPicker("Sort",sort,listOf("Name","Newest","Last activity","Membership"),Modifier.width(90.dp)) { sort = it }
    }
    if (matches.isEmpty()) Text("No matching accounts")
    matches.take(limit).forEach { row -> UserCard(row,!model.busy) { selected = row } }
    if (limit < matches.size) TextButton({ limit += 30 }) { Text("Load 30 more users") }
    TextButton(onClick = model::loadAdmin,enabled = !model.busy) { Text("Refresh customers") }
    selected?.takeIf { it in rows }?.let { row ->
        var values by remember(row) { mutableStateOf(row.fields) }
        var confirm by remember(row) { mutableStateOf(false) }
        val changes = values.filter { (field,value) -> row.fields[field] != value }
        val actor = model.customer?.userId
        fun dismiss() { if (confirm) confirm = false else selected = null }
        AlertDialog(onDismissRequest = ::dismiss,
            title = { Text(if (confirm) "Confirm customer changes" else "Customer details") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(row.email)
                    Text("Effective plan: " + row.effective)
                    Text(row.activity)
                    if (!confirm) {
                        Text(row.provenance)
                        var history by remember(row) { mutableStateOf(false) }
                        TextButton({ history = !history }) { Text(if (history) "Hide history" else "Access history") }
                        if (history) EvidenceRead(row) {
                            model.adminEvidence { api, token -> api.accessHistory(token,row) }
                        }
                    }
                    if (confirm) changes.forEach { (key,value) ->
                        Text(key.replace('_',' ') + " → " + value.ifBlank { "Clear" })
                    } else {
                        profileFields.forEach { (field,label) ->
                            OutlinedTextField(values.getValue(field), { values = values + (field to it) },
                                label = { Text(label) }, singleLine = field != "notes")
                        }
                        Text("Administrative access")
                        row.fields["plan"]?.takeUnless { it in plans }?.let { Text("Existing override: $it") }
                        if (!row.mayEditAccess(actor)) Text("Access controls require a verified, different account.")
                        Text("Access changes do not change billing.")
                        plans.forEach { plan ->
                            FilterChip(values["plan"] == plan, { values = values + ("plan" to plan) },
                                { Text(plan) }, enabled = row.mayEditAccess(actor))
                        }
                        mapOf("is_secret" to "Secret access","is_banned" to "Banned").forEach { (field,label) ->
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Checkbox(values[field] == "true", { values = values + (field to it.toString()) },
                                    enabled = if (field == "is_secret") row.mayEditSecret(actor) else row.mayEditAccess(actor))
                                Text(label)
                            }
                        }
                    }
                }
            },
            dismissButton = { TextButton(::dismiss) { Text(if (confirm) "Edit" else "Cancel") } },
            confirmButton = {
                TextButton({
                    if (confirm) { model.saveCustomer(row,changes); selected = null } else confirm = true
                }, enabled = changes.isNotEmpty() && !model.busy) { Text(if (confirm) "Save" else "Review") }
            })
    }
}

@Composable
internal fun OperationsDetails(model: ChaseModel) {
    Column(Modifier.fillMaxWidth().padding(10.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OperationsReviews(model)
        IntelligenceLink(model,lab = true)
        RegistrySelector(model)
        model.autoTraderSnapshot?.let { state ->
            Text("Last cycle: " + (state.cycle ?: "unknown"))
            Text("Last decision: " + (state.decision ?: "unknown"))
            BrokerEvidence(model)
            Text("Observation preferences · no orders")
            var draft by remember(state) { mutableStateOf(state.watch) }
            val editable = state.revision >= 0 && state.tradingEnabled == false && state.watch.size == 11 && !model.busy
            draft.forEachIndexed { i,item ->
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(item.enabled, { enabled ->
                        draft = draft.toMutableList().apply { set(i,item.copy(enabled = enabled)) }
                    }, enabled = editable)
                    Text(item.label, Modifier.weight(1f))
                    TextButton({
                        draft = draft.toMutableList().apply {
                            add(i-1,removeAt(i))
                        }.mapIndexed { index, entry -> entry.copy(priority = index) }
                    },enabled = editable && i > 0) { Text("Move up") }
                }
            }
            Button({ model.saveWatch(state,draft) },enabled = editable && draft != state.watch) { Text("Save observation list") }
        }
        Text("Decision history · recorded events only",style = MaterialTheme.typography.titleLarge)
        TextButton({ model.loadLedger() },enabled = !model.busy) { Text("Refresh history") }
        model.ledgerError?.let { Text(it) }
        model.ledger?.let { ledger ->
            if (ledger.rows.isEmpty()) Text("No recorded decisions returned.")
            ledger.rows.forEach { Text(it); HorizontalDivider() }
            ledger.cursor?.let { cursor ->
                TextButton({ model.loadLedger(cursor) },enabled = !model.busy) { Text("Older decisions") }
            }
        }
    }
}

@Composable
internal fun ProductMetrics(model: ChaseModel, title: String = "Product metrics") {
    var open by remember { mutableStateOf(false) }
    AdminLink(title, !model.busy) {
        open = true
        model.loadMetrics(model.metricsWindow)
    }
    if (!open) return
    AlertDialog(onDismissRequest = { open = false }, title = { Text("Product metrics · UTC") },
        confirmButton = { TextButton({ open = false }) { Text("Back") } },
        dismissButton = {
            TextButton({ model.loadMetrics(model.metricsWindow) },enabled = !model.busy) { Text("Refresh") }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                metricWindows.forEach { (key,title) ->
                    FilterChip(model.metricsWindow == key,{ model.loadMetrics(key) },{ Text(title) },enabled = !model.busy)
                }
                val sections = model.metrics
                if (sections == null) Text(if (model.busy) "Loading…" else model.message ?: "Metrics unavailable.")
                sections?.forEach { (name,rows) ->
                    key(model.metricsWindow,name) {
                        var expanded by remember { mutableStateOf(name == "Coverage" || name == "Overview") }
                        TextButton({ expanded = !expanded }) { Text((if (expanded) "− " else "+ ") + name) }
                        if (expanded) rows.ifEmpty { listOf("No observations collected.") }.forEach { Text(it) }
                    }
                }
            }
        })
}

internal suspend fun <T> fetchEvidence(onFailure: (String) -> Unit, read: suspend () -> T): T? {
    return try { read() }
    catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: Exception) {
        onFailure(when (e) {
            is AccessDenied -> "Access denied."
            is Unauthorized -> "Session expired. Refresh access."
            is BrokerReviewConflict -> "Broker review blocked (HTTP 409) · ${e.safeReason}"
            is ApiStatus -> "Evidence unavailable (HTTP ${e.code})."
            is java.io.IOException -> "Connection interrupted."
            else -> "Evidence could not be verified."
        })
        null
    }
}

@Composable
private fun EvidenceRead(identity: Any, load: suspend () -> List<String>) {
    var lines by remember(identity) { mutableStateOf(listOf("Loading…")) }
    LaunchedEffect(identity) {
        fetchEvidence({ lines = listOf(it) },load)?.let { lines = it }
    }
    lines.forEach { Text(it) }
}

@Composable
internal fun RegistrySelector(model: ChaseModel) {
    var refresh by remember { mutableIntStateOf(0) }
    var selected by remember(refresh) { mutableStateOf<RegistryRow?>(null) }
    var rows by remember(refresh) { mutableStateOf<List<RegistryRow>?>(null) }
    var status by remember(refresh) { mutableStateOf("Loading…") }
    TextButton({ refresh++ }) { Text(if (refresh == 0) "Select monitoring account" else "Refresh monitoring accounts") }
    if (refresh == 0) return
    LaunchedEffect(refresh) {
        val registry = fetchEvidence({ status = it }) { model.adminEvidence { api,token -> api.registry(token,null) } }
        if (registry != null) {
            rows = registry.rows
            status = if (registry.rows.isEmpty()) "No monitoring accounts returned." else "Stopped · retained evidence only"
        }
    }
    Text(status)
    rows?.forEach { row ->
        FilterChip(selected == row, { selected = if (selected == row) null else row }, {
            Text(listOfNotNull(row.broker,row.mode,row.suffix?.let { "•••$it" },row.participation).joinToString(" · "))
        }, enabled = row.link != null)
        if (selected == row) {
            EvidenceRead(row) { model.adminEvidence { api,token -> api.registry(token,row).details } }
            var picks by remember(row) { mutableStateOf(false) }
            TextButton({ picks = !picks }) { Text(if (picks) "Hide OES Scanner review" else "OES Scanner · account review") }
            if (picks) EvidenceRead(row) { model.adminEvidence { api,token -> api.ross(token,row) } }
        }
    }
}

@Composable
internal fun BrokerEvidence(model: ChaseModel) {
    val state = model.autoTraderSnapshot
    if (state == null) Text(if (model.busy) "Loading accounts…" else "Account snapshot unavailable.")
    else {
            Text("Broker evidence · status, protection, eligibility and sync")
            var filter by remember(state) { mutableStateOf("") }
            OutlinedTextField(filter, { filter = it }, label = { Text("Filter broker evidence") },singleLine = true)
            state.accounts.filter { it.contains(filter,true) }.ifEmpty { listOf("No matching account evidence.") }.forEach { Text(it) }
    }
}
