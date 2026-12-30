package com.otisexecutionsystems.chaseingreen

import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneOffset

// Enrollment is configuration. Each gateway has an independent authenticated heartbeat.
internal fun ibkrBridgeStatus(id: String, response: JSONObject?): String {
    val unknown = "Bridge status unavailable"
    if (!validId(id) || response?.opt("service") != "IBKR" || response.opt("backend_reachable") != true) return unknown
    val connections = response.optJSONArray("connections") ?: return unknown
    val status = (0 until connections.length()).mapNotNull { connections.optJSONObject(it) }
        .singleOrNull { it.opt("connection_id") == id } ?: return unknown
    val message = when {
        status.opt("worker_status") == "offline" -> "Bridge offline"
        status.opt("worker_status") != "online" -> unknown
        status.opt("competing") == true -> "Competing Gateway session"
        status.opt("gateway_reachable") == false -> "Gateway unreachable"
        status.opt("reauth_required") == true -> "Sign in at the Gateway"
        status.opt("stale") == true -> "No current account snapshot"
        status.opt("competing") == false && status.opt("stale") == false &&
            status.opt("data_state") == "fresh" &&
            listOf("success", "session_usable", "gateway_reachable", "authenticated", "connected",
                "established", "snapshot_fresh").all { status.opt(it) == true } -> "Account snapshot verified"
        else -> unknown
    }
    // Revision 42 stores this field as a UTC DateTime without an offset.
    val last = (status.opt("last_successful_sync") as? String)?.let {
        instantOf(it) ?: runCatching { LocalDateTime.parse(it).toInstant(ZoneOffset.UTC) }.getOrNull()
    }
    return if (last == null) message else message + "\nLast successful sync · " + last.toString()
}
