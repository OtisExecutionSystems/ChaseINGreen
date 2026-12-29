package com.otisexecutionsystems.chaseingreen

import org.junit.Assert.assertEquals
import org.junit.Test

class BrokerRoomCarouselTest {
    private fun account(id: String, broker: String, active: Boolean = true) =
        BrokerAccount(id, broker, "Account", "active", "fresh", null, null, null,
            "active", null, null, null, null, isActive = active)

    @Test fun allRoomsHaveOneCenterAcrossWraps() {
        val rooms = RoomBroker.entries
        for (turn in -15..15) {
            val offsets = rooms.indices.map { roomDistance(it, turn.toFloat()).toInt() }
            assertEquals(listOf(-2,-1,0,1,2), offsets.sorted())
            assertEquals(0, offsets[Math.floorMod(turn, rooms.size)])
        }
        assertEquals(listOf("crypto"), roomAccounts(listOf(account("crypto", "crypto_com"),
            account("r", "Robinhood Crypto"), account("c","Coinbase")), RoomBroker.CRYPTO_COM, false).map { it.id })
    }

    @Test fun bridgeIdentityAndNullAmounts() {
        val row = account("00000000-0000-4000-8000-000000000001", "ibkr").copy(
            connectionId="00000000-0000-4000-8000-000000000002", accountId="synthetic", owner="owner")
        val item = org.json.JSONObject().put("id", row.id).put("user_id", row.owner)
            .put("account_id",row.accountId).put("broker_connection_id",row.connectionId)
            .put("visible",true).put("snapshot_observed_at","2026-01-01T00:00:00Z")
            .put("summary",org.json.JSONObject().put("cash_balance",0).put("currency","USD"))
        val items = org.json.JSONArray().put(item)
        val data = org.json.JSONObject().put("broker","ibkr").put("accounts",items)
        fun read() = bridgeBalances(data,row,"owner")
        assertEquals(listOf(0.0,null,null,null,null),read().amounts)
        assertEquals(true, read().retained)
        item.put("history_status", "recent_selected_account")
        assertEquals("Recent selected-account history · Time unknown", read().history)
        item.put("history_status", "not_requested")
        assertEquals("History not requested by this bridge", read().history)
        for (field in listOf("id","user_id","account_id","broker_connection_id","visible")) {
            val old = item.get(field)
            item.put(field,"other")
            assertEquals(true,runCatching { read() }.isFailure)
            item.put(field,old)
        }
        items.put(item)
        assertEquals(true,runCatching { read() }.isFailure)
        assertEquals(robinFailure(""),robinFailure("sensitive"))
    }

    @Test fun appleProviderOrderAndStableAccountsRemainSeparate() {
        assertEquals(listOf(RoomBroker.KRAKEN, RoomBroker.AQUA, RoomBroker.IBKR, RoomBroker.ROBINHOOD, RoomBroker.CRYPTO_COM), RoomBroker.entries)
        val all = listOf(account("personal-a", "IBKR"), account("business", "IBKR"),
            account("personal-b", "Interactive Brokers"), account("historical", "IBKR", false),
            account("funded", "Aqua / MatchTrader"))
        assertEquals(listOf("personal-a", "business", "personal-b"),
            roomAccounts(all, RoomBroker.IBKR, false).map { it.id })
        assertEquals(listOf("personal-a", "business", "personal-b", "historical"),
            roomAccounts(all, RoomBroker.IBKR, true).map { it.id })
        assertEquals(listOf("funded"), roomAccounts(all, RoomBroker.AQUA, false).map { it.id })
        assertEquals(listOf("personal-a", "business"),
            groupRoomAccounts(roomAccounts(all, RoomBroker.IBKR, true),
                mapOf("personal-a" to "Owner", "business" to "Owner", "personal-b" to "Other"), "Owner").map { it.id })
    }

    @Test fun sameNameAccountsShowDifferentMaskedNativeSuffixes() {
        val first = account("first", "IBKR").copy(displayName = "Owner", accountId = "U21161141")
        val second = account("second", "IBKR").copy(displayName = "Owner", accountId = "U21665747")
        assertEquals("Owner · ••••1141", roomAccountLabel(first))
        assertEquals("Owner · ••••5747", roomAccountLabel(second))
    }

    @Test fun observationMustReachItsRealTimestamp() {
        val now = java.time.Instant.parse("2026-12-18T12:00:00Z")
        assertEquals(0L, observationWait(now, now))
        assertEquals(0L, observationWait(now.minusSeconds(200), now))
        assertEquals(301L, observationWait(now.plusMillis(300), now))
        assertEquals(true, runCatching { observationWait(now.plusSeconds(6), now) }.exceptionOrNull() is AquaReadRejected)
    }

    @Test fun noFundedOrAmbiguousCash() {
        val personal = account("p", "kraken").copy(accountType = "personal", cash = 50.0, buyingPower = 200.0)
        assertEquals(50.0, personal.personalCash())
        assertEquals(null, personal.copy(broker = "Aqua Funding").personalCash())
        assertEquals("Funded balance", personal.copy(broker = "Aqua Funding").balanceLabel())
        assertEquals(null, personal.copy(fundingType = "prop_firm").personalCash())
        assertEquals(null, personal.copy(ownershipType = "business").personalCash())
        assertEquals(null, personal.copy(cash = null).personalCash())
        assertEquals(null, personal.copy(cash = Double.NaN).personalCash())
        assertEquals("Unavailable", accountMoney(null, "USD"))
        assertEquals("Unavailable", accountMoney(20.0, null))
    }

    @Test fun preserveArchivedRecordSharingVerifiedIdentity() {
        val row = account("new", "kraken").copy(connectionId = "connection", verifiedKey = "same")
        val old = row.copy(id = "old", participation = "ignored")
        val failed = row.copy(id = "failed", status = "failed")
        val rows = listOf(old, failed, row)
        assertEquals(listOf(row), filterRoom(rows, RoomFilter.Active))
        assertEquals(listOf(old), filterRoom(rows, RoomFilter.Archived))
        assertEquals(rows, filterRoom(rows, RoomFilter.All))
        assertEquals(emptyList<BrokerAccount>(), filterRoom(listOf(row, row), RoomFilter.Active))
    }

    @Test fun separateHistoricalRecords() {
        val row = account("live", "aqua")
        val history = listOf(row.copy(id = "old", isActive = false), row.copy(id = "bad", status = "failed"),
            row.copy(id = "off", status = "disconnected"), row.copy(id = "past", accountStatus = "historical"),
            row.copy(id = "ignored", participation = "ignored"), row.copy(id = "inactive", accountStatus = "inactive"))
        assertEquals(listOf(row), accountPages(history + row, false))
        assertEquals(history, accountPages(history + row, true))
    }

    @Test fun neverSubstituteAccountsOnRefresh() {
        val row = account("one", "aqua").copy(connectionId = "c", accountId = "n")
        val other = row.copy(id = "two")
        assertEquals(row, resolveSelection(listOf(other, row), row.key()))
        assertEquals(null, resolveSelection(listOf(other), row.key()))
        assertEquals(null, resolveSelection(listOf(row.copy(connectionId = "d")), row.key()))
        assertEquals(null, resolveSelection(listOf(row.copy(accountId = "m")), row.key()))
        assertEquals(null, resolveSelection(listOf(row), null))
        assertEquals(emptyList<BrokerAccount>(), accountPages(listOf(row, row), false))
    }
}
