package com.otisexecutionsystems.chaseingreen

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class IbkrBridgeStatusTest {
    private val business = "00000000-0000-4000-8000-000000000001"
    private val personal = "00000000-0000-4000-8000-000000000002"
    private val online = JSONObject("""{"connection_id":"$business","worker_status":"online","snapshot_fresh":true,
        "stale":false,"competing":false,"success":true,"gateway_reachable":true,"data_state":"fresh",
        "authenticated":true,"session_usable":true,"connected":true,"established":true}""")
    private val list = JSONArray().put(online).put(JSONObject().put("connection_id",personal).put("worker_status","offline"))
    private val response = JSONObject().put("service","IBKR").put("backend_reachable",true)
        .put("success",false).put("connections",list)

    @Test fun normalizesOnlyTheBridgeUtcTimestamp() {
        online.put("last_successful_sync","2026-12-29T13:15:33")
        assertTrue(ibkrBridgeStatus(business,response).endsWith("13:15:33Z"))
        online.put("last_successful_sync","2026-12-29T08:15:33-05:00")
        assertTrue(ibkrBridgeStatus(business,response).endsWith("13:15:33Z"))
    }

    @Test fun independentConnections() {
        assertEquals("Account snapshot verified",ibkrBridgeStatus(business,response))
        assertEquals("Bridge offline",ibkrBridgeStatus(personal,response))
        list.put(online)
        assertEquals("Bridge status unavailable",ibkrBridgeStatus(business,response))
    }
    @Test fun staleConflictingOrMissingEvidenceCannotShowHealthy() {
        online.remove("authenticated")
        assertEquals("Bridge status unavailable",ibkrBridgeStatus(business,response))
        online.put("stale",true)
        assertEquals("No current account snapshot",ibkrBridgeStatus(business,response))
        online.put("competing",true)
        assertEquals("Competing Gateway session",ibkrBridgeStatus(business,response))
        assertEquals("Bridge status unavailable",ibkrBridgeStatus(personal,null))
    }
}
