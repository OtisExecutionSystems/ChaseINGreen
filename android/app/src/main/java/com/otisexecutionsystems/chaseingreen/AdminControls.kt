package com.otisexecutionsystems.chaseingreen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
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
    OutlinedTextField(query, { query = it }, label = { Text("Search users") }, singleLine = true,
        modifier = Modifier.fillMaxWidth())
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        (listOf("All","Recent","Secret/Admin","Banned") + memberSegments.values).forEach { name ->
            FilterChip(group == name, { group = name }, { Text(name) })
        }
    }
    val matches = remember(rows,group,query) {
        rows.filter { row ->
            group in row.segments && listOf(row.name,row.email,row.fields["alias"],row.fields["tester_group"],row.id.takeLast(6))
                .any { it?.contains(query.trim(),true) == true }
        }.sortedBy { it.name.lowercase() }
    }
    var page by remember(query,group,rows) { mutableIntStateOf(0) }
    Text(if (matches.isEmpty()) "No matching accounts" else "${page*10+1}–${minOf(page*10+10,matches.size)} of ${matches.size}")
    matches.drop(page*10).take(10).forEach { row ->
        HorizontalDivider()
        TextButton(onClick = { selected = row }, enabled = !model.busy, modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 4.dp,vertical = 2.dp)) {
            Text(row.name, Modifier.weight(1f),maxLines = 1,overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text(if (row.fields["is_banned"] == "true") "Banned  ›" else row.effective + "  ›")
        }
    }
    Row {
        if (page > 0) TextButton({ page-- }) { Text("Previous") }
        if ((page+1)*10 < matches.size) TextButton({ page++ }) { Text("Next") }
    }
    selected?.takeIf { it in rows }?.let { row ->
        var values by remember(row) { mutableStateOf(row.fields) }
        var confirm by remember(row) { mutableStateOf(false) }
        val changes = values.filter { (field,value) -> row.fields[field] != value }
        val self = model.customer?.userId == row.subject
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
                        Text("Plan override")
                        plans.forEach { plan ->
                            FilterChip(values["plan"] == plan, { values = values + ("plan" to plan) },
                                { Text(plan) }, enabled = !self)
                        }
                        mapOf("is_secret" to "Secret access","is_banned" to "Banned").forEach { (field,label) ->
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Checkbox(values[field] == "true", { values = values + (field to it.toString()) },
                                    enabled = !(self && field == "is_banned"))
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
        RegistrySelector(model)
        model.autoTraderSnapshot?.let { state ->
            Text("Last cycle: " + (state.cycle ?: "unknown"))
            Text("Last decision: " + (state.decision ?: "unknown"))
            Text("Broker evidence · status, protection, eligibility and sync")
            var filter by remember(state) { mutableStateOf("") }
            OutlinedTextField(filter, { filter = it }, label = { Text("Filter broker evidence") },singleLine = true)
            state.accounts.filter { it.contains(filter,true) }.ifEmpty { listOf("No matching account evidence.") }.forEach { Text(it) }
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
internal fun ProductMetrics(model: ChaseModel) {
    var open by remember { mutableStateOf(false) }
    TextButton({
        open = true
        model.loadMetrics(model.metricsWindow)
    },enabled = !model.busy) { Text("Product metrics") }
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
private fun RegistrySelector(model: ChaseModel) {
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
