package com.otisexecutionsystems.chaseingreen

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UnifiedAdminTest {
    private fun account(alias: String,active: String,joined: String) = adminRecord(JSONObject()
        .put("id",UUID.randomUUID().toString()).put("auth0_user_id","apple|test")
        .put("plan","free").put("alias",alias).put("is_secret",false).put("is_banned",false)
        .put("created_at",joined).put("last_observed_app_activity_at",active).put("profile_name","Synthetic"))
    @Test fun rosterSearchAndOrderingUseAppleFields() {
        val a = account("Alpha","2026-11-03","2026-11-01")
        val b = account("Beta","2026-11-02","2026-11-02")
        val rows = listOf(b,a)
        assertEquals(a,filterRoster(rows,"All","","Name").first())
        assertEquals(b,filterRoster(rows,"All","","Newest").first())
        assertEquals(a,filterRoster(rows,"All","","Last activity").first())
        assertEquals(listOf(a),filterRoster(rows,"All",a.reference,"Membership"))
        assertEquals(2,filterRoster(rows,"All","synthetic","Name").size)
        assertEquals("—",membershipTotal(rows,"Gold"))
        assertEquals("0",membershipTotal(rows,"Banned"))
    }
    @Test fun newRoutesPreserveCaller() {
        for ((parent,child) in listOf(ChaseDestination.ADMIN to ChaseDestination.USERS,
            ChaseDestination.ADMIN to ChaseDestination.OVERVIEW,ChaseDestination.ADMIN to ChaseDestination.BROKER_CENTER,
            ChaseDestination.HOME to ChaseDestination.PORTFOLIO,ChaseDestination.PORTFOLIO to ChaseDestination.BATCAVE)) {
            assertEquals(parent,pushDestination(listOf(parent),child).dropLast(1).last())
        }
    }
    @Test fun monitoringRejectsLiveEvidence() {
        for (section in listOf(ReviewSection.ACTIVITY,ReviewSection.OBSERVATIONS,ReviewSection.REPLAY)) {
            assertThrows(IllegalArgumentException::class.java) {
                reviewPage(section,JSONObject("""{"events":[{"execution_enabled":true}],"live_transport":true,"execution_authorized":true}"""))
            }
        }
    }
    @Test fun scopedScannerFailsClosed() {
        val row = RegistryRow(UUID.randomUUID(),UUID.randomUUID(),"sample",null,null,null)
        val data = JSONObject("""{"schema":"oes.ross.auto/1","mode":"STOPPED","execution_authorized":false,"account_id":"${row.id}","connection_id":"${row.link}","rows":[]}""")
        assertTrue(rossEvidence(data,row).isNotEmpty())
        data.put("account_id",UUID.randomUUID().toString())
        assertThrows(IllegalArgumentException::class.java) { rossEvidence(data,row) }
    }
    @Test fun replayRejectsUnrelatedEvidence() {
        val id = UUID.randomUUID()
        val data = JSONObject("""{"version":1,"episode_id":"$id","execution_authorized":false,"evidence_hash":"recorded","start_at":"2026-01-01T00:00:00Z","end_at":"2026-01-01T00:00:01Z","candles":[],"variants":[{"mode":"RECORDED_SHADOW","frames":[],"markers":[],"evidence_hash":"a"},{"mode":"COUNTERFACTUAL","evidence_hash":"b"}]}""")
        assertThrows(IllegalArgumentException::class.java) { replayTimeline(data,id) }
    }
}
