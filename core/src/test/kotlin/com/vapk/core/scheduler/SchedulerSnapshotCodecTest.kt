package com.vapk.core.scheduler

import com.vapk.core.model.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SchedulerSnapshotCodecTest {
    @Test
    fun roundTripPreservesSchedulerStateCandidatesSamplesBudgetAndInFlight() {
        val node = ProxyNode(
            name = "CF优选16",
            type = "vless",
            server = "104.26.15.101",
            port = 443,
            uuid = "u-1",
            tls = true,
            servername = "example.com",
            network = "ws",
            wsPath = "/ws",
            wsHeaders = mapOf("Host" to "example.com"),
            raw = mapOf("alpn" to "h2", "custom" to "kept"),
        )
        val s = SchedulerSnapshot.create("sub-1", "abcdef0123456789", 1_000L)
        s.coordinatorEpoch = 2
        s.subscriptionEpoch = 3
        s.profileGeneration = 4
        s.configVersion = 5
        s.selectionVersion = 6
        s.fetchGeneration = 7
        s.state = SchedulerState.PROBING
        s.activeNodeKey = node.uniqueKey()
        s.manualNodeKey = null
        s.autoSelectedNodeKey = node.uniqueKey()
        s.lastGoodNodeKey = node.uniqueKey()
        s.screenedPending = mutableListOf("k2")
        s.admittedKeys = mutableListOf("k2")
        s.nextSlotDueAtMs = 123_456L
        s.slotCounter = 9
        s.warmupSlotsRemaining = 2
        s.budget = DailyBudgetState("20261227", 111L, 222L, 4_196L, "boot-1")
        s.inFlight = InFlightSlot(
            slotId = "slot-9", nodeKey = "k2", token = 9, kind = SampleKind.CONFIRM,
            role = SlotRole.QUARANTINE_RETRY, startedAtMs = 100L, generation = 4,
            slotIntervalMs = 120_000L, isNewQueue = false, routineCommitted = true, routineAwaitingConfirm = true,
        )
        val c = NodeCandidateState(
            node = node,
            nodeKey = node.uniqueKey(),
            source = NodeSource.LEGACY,
            provisional = false,
            routineMedianSpeedMbps = 8.5,
            routineMedianLatencyMs = 450L,
            routineScore = 48.2,
            routineEligible = true,
            confirmSpeedMbps = 9.7,
            confirmScore = 51.9,
            confirmEligible = true,
            lastScore = 51.9,
            lastDecisionSpeedMbps = 9.7,
            lastDecisionScore = 51.9,
            lastDecisionAtMs = 900L,
            lastDecisionKind = SampleKind.CONFIRM,
            lastLabel = "BC",
            lastEligible = true,
            lastStable = true,
            lastTestedAtMs = 950L,
            lastTestedElapsedMs = 960L,
            lowStreak = 0,
            failStreak = 1,
            lowStreakSlots = mutableListOf("slot-1"),
            failStreakSlots = mutableListOf("slot-2"),
            quarantineUntilMs = 500_000L,
            quarantineCount = 1,
            screenedLatencyMs = 900L,
            lastScreenedAtMs = 800L,
            admittedInCycle = false,
            switchFailureCount = 2,
            switchCooldownUntilMs = 700_000L,
            retestAfterMs = 999L,
        )
        c.validSamples.add(
            NodeSample(
                sampleId = "s1", slotId = "slot-1", subscriptionId = "sub-1", profileId = "abcdef0123456789",
                nodeKey = node.uniqueKey(), generation = 4, slotToken = 1, configVersion = 5,
                testKind = SampleKind.ROUTINE, sampleBytes = 256_000L, latencyMs = 450L, status = 200,
                bytesRead = 256_000L, speedMbps = 9.0, downloadDurationMs = 227L, bodyDurationMs = 227L,
                responseDurationMs = 300L, totalMs = 500L, environment = SampleEnvironment.OK,
                outcome = SampleOutcome.COMMITTED, errorClass = ErrorClass.NONE, timestampMs = 900L,
            )
        )
        c.recentOutcomes.add(AttemptOutcome.COMMITTED)
        c.recentOutcomes.add(AttemptOutcome.DEGRADED)
        s.candidates[c.nodeKey] = c

        val encoded = SchedulerSnapshotCodec.encode(s)
        assertFalse(encoded.contains("\n"))
        val decoded = SchedulerSnapshotCodec.decode(encoded)
        assertNotNull(decoded)
        decoded!!
        assertEquals(SchedulerSnapshotCodec.SCHEMA_VERSION, decoded.schemaVersion)
        assertEquals("sub-1", decoded.subscriptionId)
        assertEquals("abcdef0123456789", decoded.profileId)
        assertEquals(2L, decoded.coordinatorEpoch)
        assertEquals(3L, decoded.subscriptionEpoch)
        assertEquals(4L, decoded.profileGeneration)
        assertEquals(5, decoded.configVersion)
        assertEquals(6L, decoded.selectionVersion)
        assertEquals(7L, decoded.fetchGeneration)
        assertEquals(SchedulerState.PROBING, decoded.state)
        assertEquals(node.uniqueKey(), decoded.activeNodeKey)
        assertEquals("k2", decoded.screenedPending.single())
        assertEquals(listOf("k2"), decoded.admittedKeys)
        assertEquals(123_456L, decoded.nextSlotDueAtMs)
        assertEquals(9L, decoded.slotCounter)
        assertEquals(2, decoded.warmupSlotsRemaining)
        assertEquals("20261227", decoded.budget.dayKey)
        assertEquals(4_196L, decoded.budget.usedBytes)
        assertEquals("boot-1", decoded.budget.bootId)
        assertNotNull(decoded.inFlight)
        assertEquals(SampleKind.CONFIRM, decoded.inFlight!!.kind)
        assertEquals(SlotRole.QUARANTINE_RETRY, decoded.inFlight!!.role)
        assertTrue(decoded.inFlight!!.routineAwaitingConfirm)

        val dc = decoded.candidates[node.uniqueKey()]
        assertNotNull(dc)
        dc!!
        assertEquals(NodeSource.LEGACY, dc.source)
        assertEquals("CF优选16", dc.node.name)
        assertEquals(node.uniqueKey(), dc.node.uniqueKey())
        assertEquals(8.5, dc.routineMedianSpeedMbps, 1e-6)
        assertEquals(9.7, dc.confirmSpeedMbps!!, 1e-6)
        assertEquals(51.9, dc.lastDecisionScore, 1e-6)
        assertEquals(SampleKind.CONFIRM, dc.lastDecisionKind)
        assertEquals(1, dc.failStreak)
        assertEquals(listOf("slot-2"), dc.failStreakSlots)
        assertEquals(500_000L, dc.quarantineUntilMs)
        assertEquals(2, dc.switchFailureCount)
        assertEquals(listOf(AttemptOutcome.COMMITTED, AttemptOutcome.DEGRADED), dc.recentOutcomes)
        assertEquals(1, dc.validSamples.size)
        val ds = dc.validSamples.single()
        assertEquals(4L, ds.generation)
        assertEquals(1L, ds.slotToken)
        assertEquals(5, ds.configVersion)
        assertEquals(SampleKind.ROUTINE, ds.testKind)
        assertEquals(256_000L, ds.bytesRead)
        assertEquals(227L, ds.bodyDurationMs)
        assertTrue(ds.speedSampleValid)
    }

    @Test
    fun corruptOrTruncatedSnapshotDecodesToNullWithoutThrowing() {
        assertNull(SchedulerSnapshotCodec.decode(""))
        assertNull(SchedulerSnapshotCodec.decode("{"))
        assertNull(SchedulerSnapshotCodec.decode("{\"schemaVersion\":1}"))
        assertNull(SchedulerSnapshotCodec.decode("not json"))
        assertNull(SchedulerSnapshotCodec.decode("[1,2,3]"))
    }
}
