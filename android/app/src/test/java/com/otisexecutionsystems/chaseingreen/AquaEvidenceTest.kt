package com.otisexecutionsystems.chaseingreen

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class AquaEvidenceTest {
    @Test fun balanceTimingNeverInfersProviderTimeFromSelectionOrSave() {
        val now = Instant.now()
        val timing = BalanceTiming(receipt = now.minusSeconds(9), selection = now, commit = now)
        assertEquals("Balance time unverified.", timing.status())
        val hit = timing.copy(cached = now)
        assertTrue(hit.status().contains("Cached"))
        assertEquals(now.minusSeconds(9), hit.receipt)
    }

    @Test fun programAndOwnerUseExplicitFieldsOnly() {
        assertEquals("Competition · Personal", row.copy(fundingType="competition", ownershipType="personal").aquaProgramLabel())
        assertEquals("Instant Pro · Business", row.copy(fundingType="Instant_Pro", ownershipType="business").aquaProgramLabel())
        assertTrue(row.copy(accountType="evaluation").aquaProgramLabel().startsWith("Evaluation"))
        assertTrue(row.copy(accountType="evaluation", fundingType="competition").aquaProgramLabel().startsWith("Program unverified"))
        assertTrue(row.copy(name="Competition",balance=100000.0).aquaProgramLabel().startsWith("Program unverified"))
    }
    @Test fun onlyAllowlistedAquaFailuresReachTheCustomer() {
        val body = """{"detail":{"status":"UNAVAILABLE","failure_category":"ADMISSION_STORAGE_UNAVAILABLE","message":"private diagnostic"}}"""
        assertEquals("Account verification is temporarily unavailable.", aquaReadFailure(503,null,body))
        assertFalse(aquaReadFailure(503,null,"private diagnostic").contains("private"))
        assertTrue(aquaReadFailure(429,"provider","").startsWith("Aqua"))
        assertFalse(aquaReadFailure(429,"admission","").startsWith("Aqua"))
        assertEquals(87000L, aquaRefreshWait(87000,429))
        assertEquals(192000L, aquaRefreshWait(192000,429))
        assertEquals(120000L, aquaRefreshWait(0,429))
    }

    @Test fun statusNeverEchoesServiceDiagnostics() {
        listOf("RECOVERY_REQUIRED", "PERSISTENCE_FAILED", "private diagnostics").forEach {
            assertFalse(aquaConnectionStatus(it).contains(it))
        }
    }

    @Test fun cooldownUsesTheActualDeadlineAndRoundsUp() {
        assertEquals(121L, aquaWaitSeconds(122001L, 2000L))
        assertEquals(1L, aquaWaitSeconds(122001L, 122000L))
        assertEquals(0L, aquaWaitSeconds(122001L, 122001L))
        assertEquals(0L, aquaWaitSeconds(122001L, 130000L))
    }

    private val at = Instant.parse("2026-12-17T15:30:00Z")
    private val uuid = "00000000-0000-0000-0000-000000000001"
    private val row = BrokerAccount(uuid, "aqua_funded", "A", "connected", "stale", uuid, null, null,
        "active", null, null, "2026-12-13T12:00:00Z", "USD", owner = "user", number = "test",
        sourceMode = "broker_confirmed", connectionMode = "official_trader_api",
        connectionId = "00000000-0000-0000-0000-000000000002")
    private val read = AquaSnapshot(row.key(), at, "USD", 1.0, 2.0, emptyList(), emptyList(), null)
    private val limits = Limits(at, at.plusSeconds(120), at.plusSeconds(100), "USD", "TRAILING",
        30.0, 60.0, false, 10.0, 12.0, null, null, null)

    @Test fun ordinarySyncRequiresOneExactOwnerBinding() {
        val b = IntakeBinding("BOUND", row.number, uuid, row.connectionId, true)
        assertEquals("/match-trader/accounts/sync",
            row.ownedSyncPath("user", listOf(b)))
        for (bad in listOf(emptyList(), listOf(b, b), listOf(b.copy(native = "other")),
            listOf(b.copy(canonical = null)), listOf(b.copy(connection = uuid)),
            listOf(b.copy(readOnly = false)), listOf(b.copy(state = "DISCONNECTED")))) {
            assertTrue(runCatching { row.ownedSyncPath("user", bad) }.isFailure)
        }
        assertTrue(runCatching { row.ownedSyncPath("other", listOf(b)) }.isFailure)
    }

    @Test fun passiveAndExplicitRoutesAreSeparate() {
        assertEquals("/match-trader/positions", aquaPath(false))
        assertEquals("/match-trader/accounts/sync", aquaPath(true))
    }
    @Test fun requireMatchingFreshRosterAfterSync() {
        val saved = row.copy(snapshotAt = at.toString(), snapshotFresh = true, maxAgeSeconds = 120.0)
        assertTrue(saved.matchesReceipt(row, at, at.plusSeconds(1)))
        assertFalse(saved.matchesReceipt(row, at.minusSeconds(1), at))
        assertFalse(saved.matchesReceipt(row, at, at.plusSeconds(121)))
        assertFalse(saved.copy(stale = true).matchesReceipt(row, at, at))
        assertFalse(saved.copy(snapshotFresh = false).matchesReceipt(row, at, at))
        assertFalse(saved.copy(currency = "EUR").matchesReceipt(row, at, at))
        assertFalse(saved.copy(owner = "different").matchesReceipt(row, at, at))
        assertFalse(saved.copy(connectionId = uuid).matchesReceipt(row, at, at))
        assertFalse(saved.copy(number = "other").matchesReceipt(row, at, at))
    }

    @Test fun perpsNeverUsesMatchTraderCredentialsOrAssumesFunding() {
        val perps = row.copy(broker = "AquaPerps")
        assertFalse(RoomBroker.AQUA.matches(perps.broker))
        assertFalse(perps.aquaEligible("user"))
        assertFalse(perps.isFunded())
    }

    @Test fun respectRetryAfter() {
        assertEquals(180000L, retryDelayMs("180", at))
        assertEquals(300000L, retryDelayMs("Thu, 17 Dec 2026 15:35:00 GMT", at))
        assertEquals(0L, retryDelayMs("-5", at))
        assertEquals(0L, retryDelayMs("Thu, 17 Dec 2026 15:25:00 GMT", at))
        assertEquals(0L, retryDelayMs(null, at))
        assertEquals(0L, retryDelayMs("unknown", at))
    }
    @Test fun catalogRequiresCurrentExactBinding() {
        val catalog = AquaCatalog(row.key(), "user", at, listOf("BTCUSD"))
        assertTrue(catalog.current(row, "user", at.plusSeconds(119)))
        assertFalse(catalog.current(row, "user", at.plusSeconds(120)))
        assertFalse(catalog.current(row, "user", at.minusMillis(1)))
        assertFalse(catalog.current(row.copy(connectionId = uuid), "user", at))
        assertFalse(catalog.current(row, "other", at))
    }

    @Test fun capacityRequiresMatchingRosterTime() {
        val saved = row.copy(snapshotAt = at.toString(), limits = limits)
        assertEquals(limits, observedLimits(saved, read, at))
        assertNull(observedLimits(saved.copy(stale = true), read, at))
        assertNull(observedLimits(saved.copy(snapshotAt = at.minusMillis(1).toString()), read, at))
        assertNull(observedLimits(saved.copy(currency = "CAD"), read, at))
        assertNull(observedLimits(saved.copy(number = "other"), read, at))
        assertNull(observedLimits(saved, read, at.plusSeconds(20)))
    }

    @Test fun krakenRequiresExactOwnerAndConnection() {
        val personal = row.copy(broker = "kraken", accountType = "personal", accountId = row.connectionId, connectionMode = "api")
        assertTrue(personal.krakenEligible("user"))
        assertTrue(personal.copy(accountType = "business").krakenEligible("user"))
        assertFalse(personal.copy(accountId = uuid).krakenEligible("user"))
        assertFalse(personal.copy(accountType = null).krakenEligible("user"))
        assertFalse(personal.copy(participation = "ignored").krakenEligible("user"))
        assertFalse(personal.krakenEligible("other"))
        val failed=personal.copy(status="error",accountStatus="active")
        val link=SpotLink(requireNotNull(personal.connectionId),"personal","error")
        assertFalse(failed.krakenEligible("user"))
        assertTrue(failed.recoverableKraken("user",link))
        assertFalse(failed.recoverableKraken("other",link))
        assertFalse(failed.copy(participation="ignored").recoverableKraken("user",link))
        assertFalse(failed.recoverableKraken("user",link.copy(kind="business")))
    }

    @Test fun krakenTimestampUsesUtcOnTheLegacyFieldOnly() {
        assertEquals(at, krakenCapture("2026-12-17T15:30:00"))
        assertEquals(at, krakenCapture("2026-12-17T10:30:00-05:00"))
        assertNull(instantOf("2026-12-17T15:30:00"))
    }

    @Test fun noInferredFeesOrCurrency() {
        assertEquals("Unavailable", reportedAmount(null, "USD"))
        assertEquals("Unavailable", reportedAmount("10", null))
        assertEquals("0.00001234 BTC", reportedAmount("0.00001234", "BTC"))
    }

    @Test fun exactAccountOnly() {
        assertTrue(read.current(row, "user", at))
        for (other in listOf(row.copy(owner = "other"), row.copy(number = "other"), row.copy(connectionId = uuid),
            row.copy(canonicalId = null), row.copy(status = "disconnected"), row.copy(participation = "ignored"),
            row.copy(isActive = false), row.copy(currency = "CAD"), row.copy(sourceMode = "manual")))
            assertFalse(read.current(other, "user", at))
    }
    @Test fun neverOverrideNewerEvidence() {
        assertFalse(read.current(row.copy(snapshotAt = at.plusSeconds(1).toString()), "user", at.plusSeconds(2)))
        assertFalse(read.current(row, "user", at.plusSeconds(120)))
        assertFalse(read.current(row, "user", at.minusSeconds(1)))
    }
    @Test fun emptyRequiresExplicitConfirmation() {
        assertTrue(completeItems(emptyList(), "CONFIRMED_EMPTY"))
        assertFalse(completeItems(emptyList(), "CURRENT"))
        assertFalse(completeItems(listOf("a","a"), "CURRENT"))
        assertFalse(completeItems(listOf("a"), "UNKNOWN"))
        assertTrue(completeItems(listOf("a","b"), "CURRENT"))
    }
    @Test fun trailingLimitExpiresIndependently() {
        assertTrue(limits.current(at,"USD",at.plusSeconds(19)))
        assertFalse(limits.current(at,"USD",at.plusSeconds(20)))
        assertFalse(limits.current(at.minusSeconds(1),"USD",at))
        assertFalse(limits.current(at,"GBP",at))
        assertFalse(limits.copy(rule = "STATIC").current(at,"USD",at.plusSeconds(100)))
    }
    @Test fun workspaceFilterSeparatesUnboundAndArchived() {
        val archived = row.copy(id = "old", participation = "ignored")
        val unbound = row.copy(id = "unknown", connectionId = null)
        val roster = listOf(row, archived, unbound)
        assertEquals(listOf(row), filterRoom(roster, RoomFilter.Active))
        assertEquals(listOf(archived), filterRoom(roster, RoomFilter.Archived))
        assertEquals(roster, filterRoom(roster, RoomFilter.All))
    }
}
