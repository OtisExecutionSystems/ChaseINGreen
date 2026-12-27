package com.otisexecutionsystems.chaseingreen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.temporal.ChronoUnit

private val adminGold = Color(0xFFF2C565)
private val tile = Color.White.copy(alpha = .07f)

@Composable
internal fun AdminGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xff19191d))
        .padding(horizontal = 16.dp,vertical = 10.dp)) {
        Text(title,color = adminGold,fontWeight = FontWeight.Bold,fontSize = 18.sp,modifier = Modifier.padding(vertical = 5.dp))
        content()
    }
}

@Composable
internal fun AdminLink(label: String, enabled: Boolean = true, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled,role = Role.Button,onClick = action)
        .padding(vertical = 6.dp),verticalAlignment = Alignment.CenterVertically) {
        Text(label,Modifier.weight(1f),color = if (!enabled) Color.Gray else if (label == "Pending Actions") adminGold else Color.White,
            fontWeight = if (label == "Pending Actions") FontWeight.Bold else FontWeight.Normal)
        Text("›",color = adminGold,fontSize = 23.sp)
    }
}

private val tiles = listOf("Total" to "All","Free" to "Free","Gold" to "Gold",
    "Paid" to "Production Apple","Sandbox" to "Sandbox Apple","Complimentary" to "Complimentary",
    "Admin" to "Administrators","Restricted" to "Restricted","Banned" to "Banned")

internal fun filterRoster(rows: List<AdminRecord>,group: String,query: String,sort: String): List<AdminRecord> {
    val result = rows.filter { row ->
        group in row.segments && listOf(row.name,row.email,row.profileName,row.fields["alias"],row.fields["tester_group"],row.reference)
            .any { it?.contains(query.trim(),true) == true }
    }.sortedBy { it.name.lowercase() }
    return when (sort) {
        "Newest" -> result.sortedByDescending { it.created }
        "Last activity" -> result.sortedByDescending { it.lastActivity }
        "Membership" -> result.sortedBy { it.effective }
        else -> result
    }
}

internal fun membershipTotal(rows: List<AdminRecord>,group: String): String =
    if (group in memberSegments.values && rows.any { group !in it.reportKeys }) "—"
    else rows.count { group in it.segments }.toString()

@Composable
internal fun UserStats(rows: List<AdminRecord>,group: String, choose: (String) -> Unit) {
    val counts = remember(rows) { tiles.associate { it.second to membershipTotal(rows,it.second) } }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        tiles.chunked(3).forEach { line ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                line.forEach { (title,key) ->
                    val shape = RoundedCornerShape(10.dp)
                    val active = group == key
                    Column(Modifier.weight(1f).clip(shape).background(tile)
                        .border(1.dp,if (active) adminGold else Color.Transparent,shape)
                        .clickable(enabled = counts[key] != "—",role = Role.Button) { choose(key) }
                        .heightIn(min = 52.dp).padding(vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(counts.getValue(key),color = adminGold,fontWeight = FontWeight.Bold,fontSize = 17.sp)
                        Text(title,fontWeight = FontWeight.SemiBold,fontSize = if (title.length > 11) 10.sp else 12.sp,
                            maxLines = 1,overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    var open by remember { mutableStateOf(false) }
    AdminLink(if (open) "Hide activity & sources" else "Activity & sources") { open = !open }
    if (open) {
        Text("Restricted includes bans. Only bans are reported. Paid counts verified Production subscriptions.")
        val cutoff = Instant.now().minus(7,ChronoUnit.DAYS)
        val dates = rows.map { runCatching { Instant.parse(it.created) }.getOrNull() }
        Text("Joined in 7 days · " + if (dates.any { it == null }) "Unavailable" else dates.count { it!!.isAfter(cutoff) })
        Text("Active in 24h · " + if (rows.all { it.recent != null }) rows.count { it.recent == true } else "Unavailable")
        rows.groupingBy { it.provider }.eachCount().toSortedMap().forEach { (provider,count) -> Text("$provider · $count") }
        Text("Expired · " + membershipTotal(rows,"Expired Apple"))
        Text("Unverified · " + membershipTotal(rows,"Unverified"))
        Text("Sales and proceeds unavailable")
    }
}

@Composable
internal fun RosterPicker(label: String,value: String,options: List<String>,modifier: Modifier,choose: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(onClick = { open = true },modifier = Modifier.fillMaxWidth(),contentPadding = PaddingValues(6.dp)) {
            Text("$label · $value ▾",color = adminGold,maxLines = 1,overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open,onDismissRequest = { open = false }) {
            options.forEach { item ->
                DropdownMenuItem(text = { Text(item) },onClick = { choose(item); open = false })
            }
        }
    }
}

@Composable
internal fun UserCard(row: AdminRecord,enabled: Boolean,select: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tile)
        .clickable(enabled = enabled,role = Role.Button,onClick = select).padding(11.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(row.name,Modifier.weight(1f),maxLines = 1,overflow = TextOverflow.Ellipsis,fontWeight = FontWeight.SemiBold)
            Text(row.effective,Modifier.background(adminGold.copy(.12f),RoundedCornerShape(20.dp)).padding(horizontal = 8.dp),
                color = adminGold,fontSize = 12.sp)
            Text("  ›",color = Color.LightGray)
        }
        if (row.email != row.name) Text(row.email,maxLines = 1,fontSize = 12.sp,overflow = TextOverflow.Ellipsis)
        Row {
            Text(row.reference,Modifier.weight(1f),fontSize = 12.sp,color = Color.LightGray)
            listOf("Production Apple","Sandbox Apple","Complimentary","Expired Apple").firstOrNull { it in row.segments }
                ?.let { Text(it,fontSize = 12.sp,color = adminGold) }
            if ("Banned" in row.segments) Text(" Banned",color = Color(0xffff9999),fontSize = 12.sp)
        }
    }
}

@Composable
internal fun AccountOverview(model: ChaseModel) {
    val stats = model.adminSummary
    if (stats != null) {
        AdminGroup("Customers") {
            Text("Users · " + (stats.users ?: "—"))
            Text("Gold members · " + (stats.goldUsers ?: "—"))
            stats.counts.forEach { (label,value) -> Text(label.replace('_',' ').replaceFirstChar { it.uppercase() } + " · " + (value ?: "—")) }
        }
        AdminGroup("Logged trades") {
            Text("Open · " + (stats.openTrades ?: "—"))
            Text("Closed · " + (stats.closedTrades ?: "—"))
        }
    } else Text(if (model.busy) "Loading…" else "Summary unavailable")
    TextButton(onClick = model::loadAdmin,enabled = !model.busy) { Text("Refresh customers") }
}

@Composable
internal fun IntelligenceLink(model: ChaseModel,lab: Boolean) {
    var open by remember { mutableStateOf(false) }
    val label = if (lab) "ML Learning Lab" else "Trade Intelligence"
    AdminLink(label) { open = true }
    if (open) {
        var result by remember { mutableStateOf(listOf("Loading…")) }
        LaunchedEffect(lab) {
            fetchEvidence({ result = listOf(it) }) { model.adminEvidence { api,token -> api.intelligence(token,lab) } }
                ?.let { result = it }
        }
        AlertDialog(onDismissRequest = { open = false },title = { Text(label) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { result.forEach { Text(it) } } },
            confirmButton = { TextButton({ open = false }) { Text("Back") } })
    }
}
