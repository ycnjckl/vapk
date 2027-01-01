package com.vapk.core.scheduler

import com.vapk.core.model.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelativeTop8EngineTest {
    private val minute = 60_000L
    private val hour = 3_600_000L
    private val relativePolicy = SchedulerPolicy(relativeTop8Enabled = true, activeAutoCalibrationEnabled = false)

    private fun node(name: String) = ProxyNode(
        name = name,
        type = "vless",
        server = "$name.example.com",
        port = 443,
        uuid = "uuid-$name",
        tls = true,
        servername = "example.com",
        network = "ws",
    )

    private fun sample(
        node: ProxyNode,
        kind: SampleKind = SampleKind.ROUTINE,
        speedMbps: Double = 2.0,
        latencyMs: Long = 500L,
        slotId: String = "slot-1",
        timestampMs: Long = 1_000L,
        complete: Boolean = true,
        truncatedByServer: Boolean = false,
        truncatedByLimit: Boolean = false,
        status: Int = 200,
        bytesRead: Long = 256_000L,
        environment: SampleEnvironment = SampleEnvironment.OK,
        outcome: SampleOutcome = SampleOutcome.COMMITTED,
        errorClass: ErrorClass = ErrorClass.NONE,
        sampleBytes: Long = 256_000L,
    ): NodeSample = NodeSample(
        sampleId = "$slotId-$kind",
        slotId = slotId,
        subscriptionId = "sub",
        profileId = "p",
        nodeKey = node.uniqueKey(),
        generation = 1L,
        slotToken = 1L,
        configVersion = 1,
        testKind = kind,
        sampleBytes = sampleBytes,
        latencyMs = latencyMs,
        status = status,
        bytesRead = bytesRead,
        speedMbps = speedMbps,
        downloadDurationMs = 100L,
        bodyDurationMs = 100L,
        timestampMs = timestampMs,
        environment = environment,
        outcome = outcome,
        errorClass = errorClass,
        complete = complete,
        expectedBytes = sampleBytes,
        truncatedByServer = truncatedByServer,
        truncatedByLimit = truncatedByLimit,
    )

    private fun candidateWithRoutines(
        node: ProxyNode,
        speeds: List<Double>,
        latencyMs: Long = 500L,
        nowMs: Long = 10_000L,
        outcomes: List<AttemptOutcome> = speeds.map { AttemptOutcome.COMMITTED },
    ): NodeCandidateState {
        val c = NodeCandidateState(node = node, nodeKey = node.uniqueKey())
        c.validSamples.addAll(
            speeds.mapIndexed { i, speed ->
                sample(
                    node,
                    speedMbps = speed,
                    latencyMs = latencyMs,
                    slotId = "slot-${i + 1}",
                    timestampMs = nowMs - 100L - i,
                )
            },
        )
        c.recentOutcomes.addAll(outcomes)
        return c
    }

    @Test
    fun validSampleExcludesInvalidServerTruncationButAllowsLimitTruncation() {
        val n = node("a")
        assertTrue(sample(n).validSample)
        assertTrue(sample(n, truncatedByLimit = true).validSample)
        assertFalse(sample(n, complete = false).validSample)
        assertFalse(sample(n, truncatedByServer = true).validSample)
        assertFalse(sample(n, status = 500).validSample)
        assertFalse(sample(n, bytesRead = 0L).validSample)
        assertFalse(sample(n, outcome = SampleOutcome.DISCARDED_ABORTED).validSample)
        assertFalse(sample(n, environment = SampleEnvironment.DEGRADED).validSample)
        assertFalse(sample(n, kind = SampleKind.DEEP_DIAGNOSTIC).validSample)
    }

    @Test
    fun rankingSpeedUsesMedianOfUpToThreeValidRoutineSamplesAndIgnoresConfirm() {
        val engine = SchedulerEngine(relativePolicy)
        val n = node("a")
        val c = candidateWithRoutines(n, listOf(1.0, 3.0, 2.0))
        c.validSamples.add(sample(n, kind = SampleKind.CONFIRM, speedMbps = 9.0, slotId = "slot-c"))
        c.validSamples.add(sample(n, speedMbps = 20.0, complete = false, slotId = "slot-bad"))
        engine.refreshCandidateQuality(c, 10_000L)
        assertEquals(2.0, c.rankingSpeedMbps, 1e-9)
        assertEquals(3, c.rankingSampleCount)
        assertTrue(c.qualityUsable)
    }

    @Test
    fun qualityAndDegradedUsableRespectLatencySuccessRecoveryAndQuarantine() {
        val engine = SchedulerEngine(relativePolicy)
        val n = node("a")

        val highLatency = candidateWithRoutines(n, listOf(2.0), latencyMs = 2_500L)
        assertFalse(engine.isQualityUsable(highLatency, 10_000L))
        assertTrue(engine.isDegradedUsable(highLatency, 10_000L))

        val tooHigh = candidateWithRoutines(n, listOf(2.0), latencyMs = 8_001L)
        assertFalse(engine.isQualityUsable(tooHigh, 10_000L))
        assertFalse(engine.isDegradedUsable(tooHigh, 10_000L))

        val failedThenCommitted = candidateWithRoutines(
            n, listOf(2.0), outcomes = listOf(AttemptOutcome.FAILED, AttemptOutcome.COMMITTED),
        )
        failedThenCommitted.failStreak = 0
        assertEquals(0.5, failedThenCommitted.successRateRecent, 1e-9)
        assertTrue(engine.isQualityUsable(failedThenCommitted, 10_000L))

        val failedNotRecovered = candidateWithRoutines(
            n, listOf(2.0), outcomes = listOf(AttemptOutcome.COMMITTED, AttemptOutcome.FAILED),
        )
        assertFalse(engine.successRule(failedNotRecovered))

        val lowSuccessWithoutRecovery = candidateWithRoutines(
            n, listOf(2.0),
            outcomes = listOf(
                AttemptOutcome.COMMITTED, AttemptOutcome.FAILED, AttemptOutcome.FAILED,
                AttemptOutcome.FAILED, AttemptOutcome.FAILED,
            ),
        )
        assertFalse(engine.isQualityUsable(lowSuccessWithoutRecovery, 10_000L))

        val quarantined = candidateWithRoutines(n, listOf(2.0)).apply { quarantineUntilMs = 20_000L }
        assertFalse(engine.isQualityUsable(quarantined, 10_000L))
        assertFalse(engine.isDegradedUsable(quarantined, 10_000L))
    }

    @Test
    fun degradedModeScopeUsesOnlyFreshUnquarantinedCandidatesInScope() {
        val engine = SchedulerEngine(relativePolicy)
        val s = SchedulerSnapshot.create("sub", "p", 10_000L)
        val high = node("high")
        val high2 = node("high2")
        val staleHigh = node("stale")
        val quarantined = node("q")
        s.candidates[high.uniqueKey()] = candidateWithRoutines(high, listOf(2.0), latencyMs = 3_000L)
        s.candidates[high2.uniqueKey()] = candidateWithRoutines(high2, listOf(3.0), latencyMs = 3_500L)
        s.candidates[staleHigh.uniqueKey()] = candidateWithRoutines(
            staleHigh, listOf(4.0), latencyMs = 3_000L, nowMs = 10_000L - 3 * hour,
        )
        s.candidates[quarantined.uniqueKey()] = candidateWithRoutines(quarantined, listOf(2.0)).apply {
            quarantineUntilMs = 20_000L
        }
        assertTrue(engine.degradedMode(s, 10_000L, setOf(high.uniqueKey(), high2.uniqueKey(), staleHigh.uniqueKey(), quarantined.uniqueKey())))

        val quality = node("quality")
        s.candidates[quality.uniqueKey()] = candidateWithRoutines(quality, listOf(0.8), latencyMs = 800L)
        s.latestFetchedKeys = mutableListOf(high.uniqueKey(), high2.uniqueKey(), quality.uniqueKey())
        assertFalse(engine.degradedMode(s, 10_000L, setOf(high.uniqueKey(), high2.uniqueKey(), quality.uniqueKey())))
    }

    @Test
    fun lowSpeedSuccessDoesNotQuarantineInRelativeModeButConnectionFailuresStillDo() {
        val engine = SchedulerEngine(relativePolicy)
        val n = node("slow")
        val fast = node("fast")
        val s = SchedulerSnapshot.create("sub", "p", 1_000L)
        s.state = SchedulerState.PROBING
        s.profileGeneration = 1L
        s.candidates[n.uniqueKey()] = NodeCandidateState(node = n, nodeKey = n.uniqueKey())
        // Establish a normal fast baseline in the profile.
        s.candidates[fast.uniqueKey()] = candidateWithRoutines(fast, listOf(12.0), nowMs = 1_000L)

        fun commitSlow(slotId: String, now: Long) {
            val token = s.slotCounter + 1
            s.slotCounter = token
            s.inFlight = InFlightSlot(
                slotId, n.uniqueKey(), token, SampleKind.ROUTINE, SlotRole.RETEST,
                now, 1L, 300_000L, false,
            )
            val res = engine.recordSample(
                s,
                sample(n, speedMbps = 0.8, latencyMs = 900L, slotId = slotId, timestampMs = now)
                    .copy(slotToken = token),
                now, now,
                canAffordConfirm = false,
            )
            assertTrue(res.committed)
        }
        commitSlow("s1", 2_000L)
        commitSlow("s2", 3_000L)
        val c = s.candidates[n.uniqueKey()]!!
        assertEquals(0L, c.quarantineUntilMs)
        assertEquals(0, c.lowStreak)
        assertTrue(engine.isQualityUsable(c, 4_000L))

        // Connection failure streak still quarantines.
        for (i in 1..2) {
            val now = 4_000L + i * 100L
            val token = s.slotCounter + 1
            s.slotCounter = token
            val slotId = "f$i"
            s.inFlight = InFlightSlot(
                slotId, n.uniqueKey(), token, SampleKind.ROUTINE, SlotRole.RETEST,
                now, 1L, 300_000L, false,
            )
            engine.recordSample(
                s,
                sample(
                    n, speedMbps = 0.0, slotId = slotId, timestampMs = now,
                    complete = false, status = -1, bytesRead = 0L,
                    errorClass = ErrorClass.TIMEOUT_TRANSFER,
                ).copy(slotToken = token),
                now, now,
                canAffordConfirm = false,
            )
        }
        assertTrue(s.candidates[n.uniqueKey()]!!.quarantineUntilMs > 4_500L)
    }

    @Test
    fun relativeSwitchFreshStaleAndUnknownBranches() {
        val policy = IncrementalSwitchPolicy(relativePolicy)
        val now = 10 * hour

        val freshAccepted = policy.decideRelative(
            currentHealthy = true, autoSelect = true, manualLocked = false,
            inDwell = false, inCooldown = false, confirmValid = true,
            confirmSpeedMbps = 0.8, confirmQualityOk = true, temporalStable = true,
            activeRefSpeedMbps = 0.5, activeRefMeasuredAtMs = now - 10 * minute,
            activeRefSource = ActiveRefSource.CONFIRM, nowMs = now,
        )
        assertTrue(freshAccepted.accepted)
        assertEquals(DecisionCode.SWITCH_ACCEPTED, freshAccepted.decisionCode)

        val marginRejected = policy.decideRelative(
            currentHealthy = true, autoSelect = true, manualLocked = false,
            inDwell = false, inCooldown = false, confirmValid = true,
            confirmSpeedMbps = 0.55, confirmQualityOk = true, temporalStable = true,
            activeRefSpeedMbps = 0.5, activeRefMeasuredAtMs = now - 10 * minute,
            activeRefSource = ActiveRefSource.CONFIRM, nowMs = now,
        )
        assertFalse(marginRejected.accepted)
        assertEquals(DecisionCode.REJECT_MARGIN, marginRejected.decisionCode)

        val strongUnstable = policy.decideRelative(
            currentHealthy = true, autoSelect = true, manualLocked = false,
            inDwell = false, inCooldown = false, confirmValid = true,
            confirmSpeedMbps = 1.4, confirmQualityOk = true, temporalStable = false,
            activeRefSpeedMbps = 1.0, activeRefMeasuredAtMs = now - 10 * minute,
            activeRefSource = ActiveRefSource.CONFIRM, nowMs = now,
        )
        assertTrue(strongUnstable.accepted)

        val unstableRejected = policy.decideRelative(
            currentHealthy = true, autoSelect = true, manualLocked = false,
            inDwell = false, inCooldown = false, confirmValid = true,
            confirmSpeedMbps = 1.25, confirmQualityOk = true, temporalStable = false,
            activeRefSpeedMbps = 1.0, activeRefMeasuredAtMs = now - 10 * minute,
            activeRefSource = ActiveRefSource.CONFIRM, nowMs = now,
        )
        assertFalse(unstableRejected.accepted)
        assertEquals(DecisionCode.REJECT_NOT_STABLE, unstableRejected.decisionCode)

        val stale = policy.decideRelative(
            currentHealthy = true, autoSelect = true, manualLocked = false,
            inDwell = false, inCooldown = false, confirmValid = true,
            confirmSpeedMbps = 5.0, confirmQualityOk = true, temporalStable = true,
            activeRefSpeedMbps = 1.0, activeRefMeasuredAtMs = now - 90 * minute,
            activeRefSource = ActiveRefSource.CONFIRM, nowMs = now,
        )
        assertFalse(stale.accepted)
        assertEquals(DecisionCode.REJECT_ACTIVE_REF_STALE, stale.decisionCode)

        val unknown = policy.decideRelative(
            currentHealthy = true, autoSelect = true, manualLocked = false,
            inDwell = false, inCooldown = false, confirmValid = true,
            confirmSpeedMbps = 0.01, confirmQualityOk = true, temporalStable = true,
            activeRefSpeedMbps = null, activeRefMeasuredAtMs = 0L,
            activeRefSource = ActiveRefSource.UNKNOWN, nowMs = now,
        )
        assertTrue(unknown.accepted)

        val unknownUnstable = policy.decideRelative(
            currentHealthy = true, autoSelect = true, manualLocked = false,
            inDwell = false, inCooldown = false, confirmValid = true,
            confirmSpeedMbps = 100.0, confirmQualityOk = true, temporalStable = false,
            activeRefSpeedMbps = 1.0, activeRefMeasuredAtMs = now - 3 * hour,
            activeRefSource = ActiveRefSource.CONFIRM, nowMs = now,
        )
        assertFalse(unknownUnstable.accepted)
        assertEquals(DecisionCode.REJECT_NOT_STABLE, unknownUnstable.decisionCode)
    }

    @Test
    fun planNextSlotConsumesRetestAfterAndPrioritizesRecheck() {
        val engine = SchedulerEngine(relativePolicy)
        val s = SchedulerSnapshot.create("sub", "p", 1_000L)
        s.state = SchedulerState.PROBING
        val a = node("a")
        val b = node("b")
        val ca = NodeCandidateState(node = a, nodeKey = a.uniqueKey(), retestAfterMs = 5_000L)
        val cb = NodeCandidateState(node = b, nodeKey = b.uniqueKey(), retestAfterMs = 0L, recheckPriority = true)
        s.candidates[a.uniqueKey()] = ca
        s.candidates[b.uniqueKey()] = cb
        s.screenedPending.addAll(listOf(a.uniqueKey(), b.uniqueKey()))
        s.admittedKeys.addAll(listOf(a.uniqueKey(), b.uniqueKey()))
        val plan = engine.planNextSlot(
            s, activeNodeKey = null, nowMs = 2_000L,
            isConnected = true, isMetered = false, isRoaming = false,
        )
        assertNotNull(plan)
        assertEquals(b.uniqueKey(), plan!!.nodeKey)
        assertEquals(SlotRole.RETEST, plan.role)
    }

    @Test
    fun relativeModeStoredFlagsAndLegacyFieldsRoundTripInSnapshotCodec() {
        val s = SchedulerSnapshot.create("sub", "p", 1_000L)
        val n = node("a")
        s.activeNodeKey = n.uniqueKey()
        s.latestFetchedKeys.add(n.uniqueKey())
        s.activeRefSpeedMbps = 2.0
        s.activeRefMeasuredAtMs = 900L
        s.activeRefSource = ActiveRefSource.ROUTINE
        s.pendingRelativeRecheck.add(
            PendingRelativeRecheck(n.uniqueKey(), 800L, 2.5, 400L, "ACTIVE_REF_STALE", 900L, 901_000L),
        )
        s.candidates[n.uniqueKey()] = candidateWithRoutines(n, listOf(2.0)).apply {
            rankingSpeedMbps = 2.0
            rankingSampleCount = 1
            qualityUsable = true
            degradedUsable = true
            retestReason = RetestReason.RELATIVE_RECHECK
        }
        val decoded = SchedulerSnapshotCodec.decode(SchedulerSnapshotCodec.encode(s))!!
        assertEquals(2, decoded.schemaVersion)
        assertEquals(listOf(n.uniqueKey()), decoded.latestFetchedKeys)
        assertEquals(2.0, decoded.activeRefSpeedMbps!!, 1e-9)
        assertEquals(900L, decoded.activeRefMeasuredAtMs)
        assertEquals(ActiveRefSource.ROUTINE, decoded.activeRefSource)
        assertEquals("ACTIVE_REF_STALE", decoded.pendingRelativeRecheck.single().reason)
        val c = decoded.candidates[n.uniqueKey()]!!
        assertEquals(2.0, c.rankingSpeedMbps, 1e-9)
        assertTrue(c.qualityUsable)
        assertTrue(c.degradedUsable)
        assertEquals(RetestReason.RELATIVE_RECHECK, c.retestReason)
    }

    @Test
    fun v1SnapshotMissingNewFieldsDecodesWithFallbacks() {
        val nodeJson = """
            {"name":"A","type":"vless","server":"a.example.com","port":443,"uuid":"u","tls":true,
             "wsHeaders":{},"rawExtra":{}}
        """.trimIndent()
        val v1 = """
            {"schemaVersion":1,"subscriptionId":"sub","profileId":"p","state":"PROBING",
             "activeNodeKey":"${nodeKeyOf(nodeJson)}","manualNodeKey":null,"autoSelectedNodeKey":null,
             "lastGoodNodeKey":null,"screenedPending":[],"admittedKeys":[],"lastFetchStartedAtMs":0,
             "fetchFailureCount":0,"fetchBackoffUntilMs":0,"lastSlotStartedAtMs":0,"nextSlotDueAtMs":0,
             "slotCounter":0,"warmupSlotsRemaining":0,"lastUpdatedAtMs":1000,
             "candidates":[{"node":$nodeJson,"nodeKey":"${nodeKeyOf(nodeJson)}","source":"FRESH",
               "validSamples":[{"sampleId":"s1","slotId":"slot-1","subscriptionId":"sub","profileId":"p",
                 "nodeKey":"${nodeKeyOf(nodeJson)}","generation":1,"slotToken":1,"configVersion":1,
                 "testKind":"ROUTINE","sampleBytes":256000,"latencyMs":500,"status":200,"bytesRead":256000,
                 "speedMbps":3.0,"downloadDurationMs":100,"timestampMs":900,"complete":true,
                 "expectedBytes":256000}],
               "recentOutcomes":["COMMITTED"],"lastDecisionSpeedMbps":3.0,"lastDecisionAtMs":900,
               "lastTestedAtMs":900,"routineMedianSpeedMbps":3.0,"confirmSpeedMbps":null}]}
        """.trimIndent()
        val decoded = SchedulerSnapshotCodec.decode(v1)
        assertNotNull(decoded)
        decoded!!
        assertEquals(2, decoded.schemaVersion)
        assertEquals(3.0, decoded.activeRefSpeedMbps!!, 1e-9)
        assertEquals(ActiveRefSource.LEGACY_STALE, decoded.activeRefSource)
        assertTrue(decoded.latestFetchedKeys.contains(decoded.activeNodeKey))
        val c = decoded.candidates.values.single()
        assertEquals(3.0, c.rankingSpeedMbps, 1e-9)
        assertEquals(1, c.rankingSampleCount)
        assertTrue(c.qualityUsable)
        assertTrue(c.degradedUsable)
    }

    @Test
    fun expiredQuarantineWithoutSuccessfulRetestCannotReenterPoolOrQuality() {
        val engine = SchedulerEngine(relativePolicy)
        val n = node("expired-q")
        val c = candidateWithRoutines(n, listOf(3.0), nowMs = 10_000L)
        c.quarantineUntilMs = 5_000L // already expired but marker not cleared by a successful retest
        assertFalse(engine.isQualityUsable(c, 10_000L))
        assertFalse(engine.isDegradedUsable(c, 10_000L))
        val s = SchedulerSnapshot.create("sub", "p", 10_000L)
        s.candidates[c.nodeKey] = c
        assertFalse(engine.degradedMode(s, 10_000L, setOf(c.nodeKey)))
    }

    @Test
    fun relativeActiveCalibrationUsesDownloadSuccessAndUpdatesOnlyActiveRef() {
        val calibrationPolicy = SchedulerPolicy(
            relativeTop8Enabled = true,
            activeAutoCalibrationEnabled = true,
        )
        val n = node("active")
        fun snap() = SchedulerSnapshot.create("sub", "p", 1_000L).apply {
            state = SchedulerState.PROBING
            activeNodeKey = n.uniqueKey()
            profileGeneration = 1L
            candidates[n.uniqueKey()] = NodeCandidateState(node = n, nodeKey = n.uniqueKey(), lastScore = 20.0)
            inFlight = InFlightSlot(
                "cal-1", n.uniqueKey(), 1L, SampleKind.ACTIVE_CALIBRATION, SlotRole.RETEST,
                2_000L, 1L, 300_000L, false,
            )
        }
        val calSample = sample(
            n, kind = SampleKind.ACTIVE_CALIBRATION, speedMbps = 4.2, latencyMs = 600L,
            slotId = "cal-1", timestampMs = 2_000L,
        )

        // Default off: relative mode rejects calibration samples without touching activeRef.
        val disabledEngine = SchedulerEngine(relativePolicy)
        val disabledSnap = snap()
        val rejected = disabledEngine.recordSample(
            disabledSnap, calSample, 2_000L, 2_000L, allowActiveCalibration = true,
        )
        assertFalse(rejected.committed)
        assertNull(disabledSnap.activeRefSpeedMbps)

        val engine = SchedulerEngine(calibrationPolicy)
        val s = snap()
        val res = engine.recordSample(s, calSample, 2_000L, 2_000L, allowActiveCalibration = false)
        assertTrue(res.committed)
        assertTrue(res.updated)
        assertEquals(4.2, s.activeRefSpeedMbps!!, 1e-9)
        assertEquals(2_000L, s.activeRefMeasuredAtMs)
        assertEquals(ActiveRefSource.CALIBRATION, s.activeRefSource)
        val c = s.candidates[n.uniqueKey()]!!
        assertEquals(20.0, c.lastScore, 1e-9)
        assertTrue(c.validSamples.isEmpty())
        assertTrue(c.recentOutcomes.isEmpty())
    }

    @Test
    fun expiredOrGenerationMismatchedConfirmCacheIsClearedAndRequiresNewConfirm() {
        val engine = SchedulerEngine(relativePolicy)
        val active = node("active-cmp")
        val candidate = node("candidate-cache")
        val now = 10_000_000L
        fun makeSnapshot(): SchedulerSnapshot {
            val s = SchedulerSnapshot.create("sub", "p", now)
            s.state = SchedulerState.PROBING
            s.activeNodeKey = active.uniqueKey()
            s.profileGeneration = 2L
            s.configVersion = 1
            s.activeRefSpeedMbps = 1.0
            s.activeRefMeasuredAtMs = now - 1_000L
            s.activeRefSource = ActiveRefSource.CONFIRM
            s.candidates[active.uniqueKey()] = NodeCandidateState(
                node = active, nodeKey = active.uniqueKey(), source = NodeSource.ACTIVE,
            )
            val c = candidateWithRoutines(candidate, listOf(2.0), nowMs = now).apply {
                confirmSpeedMbps = 2.0
                confirmScore = 10.0
                confirmEligible = true
            }
            s.candidates[candidate.uniqueKey()] = c
            return s
        }

        val s1 = makeSnapshot()
        val c1 = s1.candidates[candidate.uniqueKey()]!!
        c1.validSamples.add(
            sample(
                candidate, kind = SampleKind.CONFIRM, speedMbps = 2.0, slotId = "old-c",
                timestampMs = now - relativePolicy.nodeSampleTtlMs - 1_000L,
                sampleBytes = 1_048_576L, bytesRead = 1_048_576L,
            ).copy(generation = 1L),
        )
        val decision = engine.decideSwitch(s1, candidate.uniqueKey(), true, true, now, setOf(active.uniqueKey(), candidate.uniqueKey()))
        assertFalse(decision.accepted)
        assertEquals(DecisionCode.CONFIRM_REQUIRED, decision.decisionCode)
        assertNull(c1.confirmSpeedMbps)
        assertNull(c1.confirmScore)
        assertTrue(c1.validSamples.none { it.testKind == SampleKind.CONFIRM })

        val s2 = makeSnapshot()
        val c2 = s2.candidates[candidate.uniqueKey()]!!
        c2.validSamples.add(
            sample(
                candidate, kind = SampleKind.CONFIRM, speedMbps = 2.0, slotId = "fresh-c",
                timestampMs = now - 100L, sampleBytes = 1_048_576L, bytesRead = 1_048_576L,
            ).copy(generation = 1L), // mismatched profileGeneration=2
        )
        val decision2 = engine.decideSwitch(s2, candidate.uniqueKey(), true, true, now, setOf(active.uniqueKey(), candidate.uniqueKey()))
        assertFalse(decision2.accepted)
        assertEquals(DecisionCode.CONFIRM_REQUIRED, decision2.decisionCode)
        assertNull(c2.confirmSpeedMbps)
    }

    @Test
    fun expiredSamplesAreExcludedFromRankingSpeedAndSampleCount() {
        val engine = SchedulerEngine(relativePolicy)
        val n = node("mixed-age")
        val now = 10_000_000L
        val c = NodeCandidateState(node = n, nodeKey = n.uniqueKey())
        c.validSamples.add(sample(n, speedMbps = 10.0, slotId = "old1", timestampMs = now - 3 * hour))
        c.validSamples.add(sample(n, speedMbps = 10.0, slotId = "old2", timestampMs = now - 2 * hour - 1_000L))
        c.validSamples.add(sample(n, speedMbps = 1.0, slotId = "fresh", timestampMs = now - 100L))
        c.recentOutcomes.add(AttemptOutcome.COMMITTED)
        engine.refreshCandidateQuality(c, now)
        assertEquals(1.0, c.rankingSpeedMbps, 1e-9)
        assertEquals(1, c.rankingSampleCount)
        assertTrue(c.qualityUsable)
    }

    @Test
    fun staleActiveRefRoutineSampleEnqueuesPendingRelativeRecheck() {
        val engine = SchedulerEngine(relativePolicy)
        val active = node("active")
        val candidate = node("candidate")
        val now = 10_000_000L
        val s = SchedulerSnapshot.create("sub", "p", now)
        s.state = SchedulerState.PROBING
        s.activeNodeKey = active.uniqueKey()
        s.profileGeneration = 1L
        s.activeRefSpeedMbps = 5.0
        s.activeRefMeasuredAtMs = now - 90 * minute
        s.activeRefSource = ActiveRefSource.CONFIRM
        s.candidates[active.uniqueKey()] = NodeCandidateState(node = active, nodeKey = active.uniqueKey())
        s.candidates[candidate.uniqueKey()] = NodeCandidateState(
            node = candidate, nodeKey = candidate.uniqueKey(), source = NodeSource.FRESH,
        )
        s.latestFetchedKeys.add(candidate.uniqueKey())
        s.inFlight = InFlightSlot(
            "slot-1", candidate.uniqueKey(), 1L, SampleKind.ROUTINE, SlotRole.NEW,
            now, 1L, 300_000L, true,
        )
        val res = engine.recordSample(
            s,
            sample(candidate, speedMbps = 6.0, slotId = "slot-1", timestampMs = now).copy(slotToken = 1L),
            now, now,
            canAffordConfirm = true,
            scopeKeys = setOf(active.uniqueKey(), candidate.uniqueKey()),
        )
        assertTrue(res.committed)
        assertEquals(DecisionCode.REJECT_ACTIVE_REF_STALE.name, s.candidates[candidate.uniqueKey()]!!.lastDecisionCode)
        assertTrue(s.pendingRelativeRecheck.any { it.nodeKey == candidate.uniqueKey() })
    }

    @Test
    fun confirmAttemptsLimitBlocksRepeatedMiBSamplesWithinTtl() {
        val engine = SchedulerEngine(relativePolicy)
        val n = node("attempt-limit")
        val now = 10_000_000L
        val s = SchedulerSnapshot.create("sub", "p", now)
        s.state = SchedulerState.PROBING
        s.activeNodeKey = n.uniqueKey()
        s.profileGeneration = 1L
        s.activeRefSpeedMbps = 0.5
        s.activeRefMeasuredAtMs = now - 1_000L
        s.activeRefSource = ActiveRefSource.CONFIRM
        val c = candidateWithRoutines(n, listOf(1.0), latencyMs = 500L, nowMs = now).apply {
            confirmAttempts = 2
            confirmAttemptsFirstAtMs = now - 1_000L
        }
        s.candidates[c.nodeKey] = c
        val trigger = engine.shouldRequestConfirmNow(
            s, c.nodeKey, now, canAffordConfirm = true,
            currentHealthy = true, autoSelect = true,
            scopeKeys = setOf(c.nodeKey),
        )
        assertNotNull(trigger)
        assertFalse(trigger!!.requestConfirm)
        assertEquals(DecisionCode.REJECT_CONFIRM_COOLDOWN, trigger.decisionCode)
    }

    @Test
    fun planNextSlotExcludesOutOfScopeHistoricalCandidates() {
        val engine = SchedulerEngine(relativePolicy)
        val historical = node("historical")
        val inScope = node("in-scope")
        val now = 100_000_000L
        val s = SchedulerSnapshot.create("sub", "p", now)
        s.state = SchedulerState.PROBING
        s.latestFetchedKeys.add(inScope.uniqueKey())
        s.candidates[historical.uniqueKey()] = NodeCandidateState(
            node = historical, nodeKey = historical.uniqueKey(),
            lastTestedAtMs = now - 10 * hour, lastDecisionAtMs = now - 10 * hour,
        )
        s.candidates[inScope.uniqueKey()] = NodeCandidateState(
            node = inScope, nodeKey = inScope.uniqueKey(),
            lastTestedAtMs = now - 10 * hour, lastDecisionAtMs = now - 10 * hour,
        )
        val plan = engine.planNextSlot(
            s, activeNodeKey = null, nowMs = now,
            isConnected = true, isMetered = false, isRoaming = false,
            scopeKeys = setOf(inScope.uniqueKey()),
        )
        assertNotNull(plan)
        assertEquals(inScope.uniqueKey(), plan!!.nodeKey)
    }

    @Test
    fun relativeConfirmQualityFailureClearsConfirmAndStartsFailureCooldownWithAttempts() {
        val engine = SchedulerEngine(relativePolicy)
        val n = node("slow-confirm")
        val s = SchedulerSnapshot.create("sub", "p", 10_000L)
        s.state = SchedulerState.PROBING
        s.activeNodeKey = n.uniqueKey()
        s.profileGeneration = 1L
        s.activeRefSpeedMbps = 2.0
        s.activeRefMeasuredAtMs = 9_000L
        s.activeRefSource = ActiveRefSource.ROUTINE
        val c = candidateWithRoutines(n, listOf(1.0), latencyMs = 500L, nowMs = 10_000L)
        s.candidates[c.nodeKey] = c
        val routine = c.validSamples.last()
        s.inFlight = InFlightSlot(
            "slot-1", n.uniqueKey(), 1L, SampleKind.CONFIRM, SlotRole.NEW,
            10_000L, 1L, 300_000L, true, routineCommitted = true, routineAwaitingConfirm = true,
        )
        val confirm = sample(
            n, kind = SampleKind.CONFIRM, speedMbps = 1.2, latencyMs = 2_500L,
            slotId = "slot-1", timestampMs = 10_000L, sampleBytes = 1_048_576L, bytesRead = 1_048_576L,
        ).copy(slotToken = 1L)
        engine.recordSample(s, confirm, 10_000L, 10_000L, canAffordConfirm = false)
        assertEquals(null, c.confirmSpeedMbps)
        assertEquals(1, c.confirmAttempts)
        assertEquals(10_000L + relativePolicy.confirmFailureCooldownMs, c.retestAfterMs)
        assertEquals(RetestReason.CONFIRM_FAILED, c.retestReason)
        assertTrue(c.validSamples.none { it.testKind == SampleKind.CONFIRM })
        assertEquals("quality-failed CONFIRM must not refresh activeRef", 2.0, s.activeRefSpeedMbps!!, 1e-9)
        assertEquals(9_000L, s.activeRefMeasuredAtMs)
        assertEquals(ActiveRefSource.ROUTINE, s.activeRefSource)

        // A second failure of a different kind (download failure) increments attempts; the TTL
        // attempt cap then blocks another 1MiB CONFIRM.
        s.inFlight = InFlightSlot(
            "slot-2", n.uniqueKey(), 2L, SampleKind.CONFIRM, SlotRole.NEW,
            11_000L, 1L, 300_000L, true, routineCommitted = true, routineAwaitingConfirm = true,
        )
        val failedDownload = sample(
            n, kind = SampleKind.CONFIRM, speedMbps = 0.0, latencyMs = -1L,
            slotId = "slot-2", timestampMs = 11_000L, complete = false,
            status = -1, bytesRead = 0L, errorClass = ErrorClass.TIMEOUT_TRANSFER,
            sampleBytes = 1_048_576L,
        ).copy(slotToken = 2L)
        engine.recordSample(s, failedDownload, 11_000L, 11_000L, canAffordConfirm = false)
        assertEquals(2, c.confirmAttempts)
        assertEquals(11_000L + relativePolicy.confirmFailureCooldownMs, c.retestAfterMs)
        assertEquals(RetestReason.CONFIRM_FAILED, c.retestReason)
    }

    @Test
    fun degradedModeCountsOnlyCandidatesInsideProvidedScope() {
        val engine = SchedulerEngine(relativePolicy)
        val s = SchedulerSnapshot.create("sub", "p", 10_000L)
        val degraded = node("deg")
        val outOfScopeQuality = node("outside")
        s.candidates[degraded.uniqueKey()] = candidateWithRoutines(degraded, listOf(2.0), latencyMs = 3_000L)
        s.candidates[outOfScopeQuality.uniqueKey()] = candidateWithRoutines(outOfScopeQuality, listOf(1.0), latencyMs = 500L)
        assertTrue(engine.degradedMode(s, 10_000L, setOf(degraded.uniqueKey())))
        assertFalse(engine.degradedMode(s, 10_000L, setOf(degraded.uniqueKey(), outOfScopeQuality.uniqueKey())))
    }

    @Test
    fun rollbackFlagOffIgnoresNewRecheckFieldsAndKeepsLegacyRole() {
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        val a = node("a")
        val s = SchedulerSnapshot.create("sub", "p", 1_000L)
        s.state = SchedulerState.PROBING
        val c = NodeCandidateState(
            node = a, nodeKey = a.uniqueKey(),
            retestAfterMs = 50_000L, retestReason = RetestReason.RELATIVE_RECHECK,
            recheckPriority = true, admittedInCycle = true,
        )
        s.candidates[c.nodeKey] = c
        s.screenedPending.add(c.nodeKey)
        s.admittedKeys.add(c.nodeKey)
        val plan = engine.planNextSlot(
            s, activeNodeKey = null, nowMs = 2_000L,
            isConnected = true, isMetered = false, isRoaming = false,
        )
        assertNotNull(plan)
        assertEquals(c.nodeKey, plan!!.nodeKey)
        assertEquals(SlotRole.NEW, plan.role)
    }

    @Test
    fun v1FallbackDoesNotMarkExpiredQuarantineMarkerQualityUsable() {
        val nodeJson = """
            {"name":"Q","type":"vless","server":"q.example.com","port":443,"uuid":"u","tls":true,
             "wsHeaders":{},"rawExtra":{}}
        """.trimIndent()
        val key = nodeKeyOf(nodeJson)
        val v1 = """
            {"schemaVersion":1,"subscriptionId":"sub","profileId":"p","state":"PROBING",
             "activeNodeKey":"$key","screenedPending":[],"admittedKeys":[],"lastFetchStartedAtMs":0,
             "fetchFailureCount":0,"fetchBackoffUntilMs":0,"lastSlotStartedAtMs":0,"nextSlotDueAtMs":0,
             "slotCounter":0,"warmupSlotsRemaining":0,"lastUpdatedAtMs":10000,
             "candidates":[{"node":$nodeJson,"nodeKey":"$key","source":"FRESH",
               "validSamples":[{"sampleId":"s1","slotId":"slot-1","subscriptionId":"sub","profileId":"p",
                 "nodeKey":"$key","generation":1,"slotToken":1,"configVersion":1,
                 "testKind":"ROUTINE","sampleBytes":256000,"latencyMs":500,"status":200,"bytesRead":256000,
                 "speedMbps":3.0,"downloadDurationMs":100,"timestampMs":900,"complete":true,
                 "expectedBytes":256000}],
               "recentOutcomes":["COMMITTED"],"lastDecisionSpeedMbps":3.0,"lastDecisionAtMs":900,
               "lastTestedAtMs":900,"quarantineUntilMs":500,"quarantineCount":1}]}
        """.trimIndent()
        val decoded = SchedulerSnapshotCodec.decode(v1)!!
        val c = decoded.candidates.values.single()
        assertFalse(c.qualityUsable)
        assertFalse(c.degradedUsable)
    }

    @Test
    fun snapshotCodecPreservesExplicitlyEmptyLatestFetchedKeysInV2() {
        val s = SchedulerSnapshot.create("sub", "p", 1_000L)
        val n = node("a")
        s.activeNodeKey = n.uniqueKey()
        s.candidates[n.uniqueKey()] = NodeCandidateState(node = n, nodeKey = n.uniqueKey(), source = NodeSource.FRESH)
        val encoded = SchedulerSnapshotCodec.encode(s)
        val decoded = SchedulerSnapshotCodec.decode(encoded)!!
        assertTrue(decoded.latestFetchedKeys.isEmpty())
    }

    @Test
    fun promoteNewQueuePrunesOutOfScopeAndRefillsOnlyInScope() {
        val engine = SchedulerEngine(
            SchedulerPolicy(
                relativeTop8Enabled = true,
                activeAutoCalibrationEnabled = false,
                newQueueMax = 10,
                newQueueLowWater = 2,
            )
        )
        val s = SchedulerSnapshot.create("sub", "p", 1_000L)
        s.state = SchedulerState.PROBING
        val outNodes = (1..10).map { node("scope-out-$it") }
        outNodes.forEach { n ->
            val key = n.uniqueKey()
            s.candidates[key] = NodeCandidateState(
                node = n,
                nodeKey = key,
                admittedInCycle = true,
                screenedLatencyMs = 500L,
            )
            s.screenedPending.add(key)
            s.admittedKeys.add(key)
        }
        val inNodes = listOf(node("scope-in-1"), node("scope-in-2"))
        val scope = inNodes.map { it.uniqueKey() }.toSet()
        inNodes.forEach { n ->
            val key = n.uniqueKey()
            s.candidates[key] = NodeCandidateState(node = n, nodeKey = key, screenedLatencyMs = 450L)
            s.screenedPending.add(key)
        }

        val promoted = engine.promoteNewQueue(s, activeNodeKey = null, nowMs = 2_000L, scopeKeys = scope)

        assertEquals(scope, promoted.toSet())
        assertEquals(scope, s.admittedKeys.toSet())
        assertTrue(s.screenedPending.all { it in scope })
        assertEquals(2, s.screenedPending.size)
        outNodes.forEach { assertFalse(s.candidates[it.uniqueKey()]!!.admittedInCycle) }
        inNodes.forEach { assertTrue(s.candidates[it.uniqueKey()]!!.admittedInCycle) }
    }

    @Test
    fun applyScreeningPrunesOutOfScopePendingAndFreesCapacity() {
        val engine = SchedulerEngine(
            SchedulerPolicy(
                relativeTop8Enabled = true,
                activeAutoCalibrationEnabled = false,
                screenedPendingMax = 4,
            )
        )
        val s = SchedulerSnapshot.create("sub", "p", 1_000L)
        val outNodes = (1..4).map { node("screen-out-$it") }
        outNodes.forEach { n ->
            val key = n.uniqueKey()
            s.candidates[key] = NodeCandidateState(
                node = n,
                nodeKey = key,
                admittedInCycle = true,
                lastScreenedAtMs = 100L,
            )
            s.screenedPending.add(key)
            s.admittedKeys.add(key)
        }
        val inNodes = listOf(node("screen-in-1"), node("screen-in-2"))
        val scope = inNodes.map { it.uniqueKey() }.toSet()
        val latencies = inNodes.associate { it.uniqueKey() to 500L as Long? }

        val result = engine.applyScreening(
            s, inNodes, latencies, nowMs = 2_000L, scopeKeys = scope,
        )

        assertEquals(2, result.keptKeys.size)
        assertEquals(2, result.admittedKeys.size)
        assertEquals(2, s.screenedPending.size)
        assertTrue(s.screenedPending.all { it in scope })
        assertTrue(s.admittedKeys.isEmpty())
        assertEquals(4, result.droppedOutOfScopePending)
        assertEquals(4, result.droppedOutOfScopeAdmitted)
        assertEquals(2, result.candidateScopeSize)
        assertEquals(2, result.inScopePending)
        assertEquals(0, result.inScopeAdmitted)
        assertTrue(result.admittedInScope)
        outNodes.forEach { assertFalse(s.candidates[it.uniqueKey()]!!.admittedInCycle) }
    }

    @Test
    fun applyScreeningEmptyNodesOrInvalidLatenciesStillPrunesOutOfScopeQueues() {
        val engine = SchedulerEngine(relativePolicy)
        val out = node("prune-empty-out")
        val outKey = out.uniqueKey()
        val inNode = node("prune-empty-in")
        val scope = setOf(inNode.uniqueKey())

        fun snapshot(): SchedulerSnapshot = SchedulerSnapshot.create("sub", "p", 1_000L).apply {
            candidates[outKey] = NodeCandidateState(node = out, nodeKey = outKey, admittedInCycle = true)
            screenedPending.add(outKey)
            admittedKeys.add(outKey)
        }

        val emptySnap = snapshot()
        val emptyResult = engine.applyScreening(
            emptySnap, emptyList(), emptyMap(), nowMs = 2_000L, scopeKeys = scope,
        )
        assertTrue(emptySnap.screenedPending.isEmpty())
        assertTrue(emptySnap.admittedKeys.isEmpty())
        assertEquals(1, emptyResult.droppedOutOfScopePending)
        assertEquals(1, emptyResult.droppedOutOfScopeAdmitted)
        assertEquals(1, emptyResult.candidateScopeSize)
        assertTrue(emptyResult.admittedInScope)
        assertFalse(emptySnap.candidates[outKey]!!.admittedInCycle)

        val invalidSnap = snapshot()
        val invalidResult = engine.applyScreening(
            invalidSnap, listOf(inNode), mapOf(inNode.uniqueKey() to null), nowMs = 2_000L, scopeKeys = scope,
        )
        assertTrue(invalidSnap.screenedPending.isEmpty())
        assertTrue(invalidSnap.admittedKeys.isEmpty())
        assertEquals(listOf(inNode.uniqueKey()), invalidResult.timedOutKeys)
        assertEquals(1, invalidResult.droppedOutOfScopePending)
        assertEquals(1, invalidResult.droppedOutOfScopeAdmitted)
        assertTrue(invalidResult.admittedInScope)
        assertFalse(invalidSnap.candidates[outKey]!!.admittedInCycle)
    }

    @Test
    fun planNextSlotSelectsInScopePendingWhenAdmittedKeysAreOutOfScope() {
        val engine = SchedulerEngine(relativePolicy)
        val out = node("plan-out")
        val target = node("plan-in")
        val s = SchedulerSnapshot.create("sub", "p", 1_000L)
        s.state = SchedulerState.PROBING
        val outKey = out.uniqueKey()
        val inKey = target.uniqueKey()
        s.candidates[outKey] = NodeCandidateState(
            node = out,
            nodeKey = outKey,
            admittedInCycle = true,
            screenedLatencyMs = 400L,
        )
        s.screenedPending.add(outKey)
        s.admittedKeys.add(outKey)
        s.candidates[inKey] = NodeCandidateState(
            node = target,
            nodeKey = inKey,
            screenedLatencyMs = 500L,
            retestAfterMs = 0L,
        )
        s.screenedPending.add(inKey)

        val plan = engine.planNextSlot(
            s,
            activeNodeKey = null,
            nowMs = 2_000L,
            isConnected = true,
            isMetered = false,
            isRoaming = false,
            scopeKeys = setOf(inKey),
        )

        assertNotNull(plan)
        assertEquals(inKey, plan!!.nodeKey)
        assertTrue(s.state != SchedulerState.IDLE_NO_CANDIDATES)
        assertEquals(listOf(inKey), s.admittedKeys)
        assertFalse(outKey in s.screenedPending)
        assertFalse(s.candidates[outKey]!!.admittedInCycle)
        assertTrue(s.candidates[inKey]!!.admittedInCycle)
    }

    @Test
    fun planNextSlotRemainsIdleForFreshNotDueCandidateInScope() {
        val engine = SchedulerEngine(relativePolicy)
        val now = 10_000_000L
        val n = node("fresh-not-due")
        val s = SchedulerSnapshot.create("sub", "p", now)
        s.state = SchedulerState.PROBING
        val c = candidateWithRoutines(n, listOf(2.0), nowMs = now).apply {
            retestAfterMs = now + 5 * minute
            lastTestedAtMs = now - 1_000L
        }
        s.candidates[c.nodeKey] = c
        assertTrue(engine.isQualityUsable(c, now))

        val plan = engine.planNextSlot(
            s,
            activeNodeKey = null,
            nowMs = now,
            isConnected = true,
            isMetered = false,
            isRoaming = false,
            scopeKeys = setOf(c.nodeKey),
        )

        assertNull(plan)
        assertEquals(SchedulerState.IDLE_NO_CANDIDATES, s.state)
    }

    @Test
    fun pruneHistoricalCandidatesKeepsScopeAndBoundedRecentTestedOnly() {
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = true))
        val scopeNode = node("scope")
        val protectedFresh = node("fresh-protected")
        val untestedHistorical = node("old-untested")
        val s = SchedulerSnapshot.create("sub", "p", 1L)
        s.candidates[scopeNode.uniqueKey()] = NodeCandidateState(
            node = scopeNode,
            nodeKey = scopeNode.uniqueKey(),
            lastTestedAtMs = 1L,
        )
        s.candidates[protectedFresh.uniqueKey()] = NodeCandidateState(
            node = protectedFresh,
            nodeKey = protectedFresh.uniqueKey(),
        )
        s.latestFetchedKeys.add(protectedFresh.uniqueKey())
        s.candidates[untestedHistorical.uniqueKey()] = NodeCandidateState(
            node = untestedHistorical,
            nodeKey = untestedHistorical.uniqueKey(),
        )
        for (i in 1..150) {
            val n = node("hist$i")
            s.candidates[n.uniqueKey()] = NodeCandidateState(
                node = n,
                nodeKey = n.uniqueKey(),
                lastTestedAtMs = 1_000L + i,
            )
        }
        s.activeNodeKey = scopeNode.uniqueKey()

        val removed = engine.pruneHistoricalCandidates(
            s,
            scopeKeys = setOf(scopeNode.uniqueKey()),
            maxHistorical = 100,
        )

        // 151 untested/tested out-of-scope entries minus 100 kept recent tested.
        assertEquals(51, removed)
        assertEquals(102, s.candidates.size)
        assertTrue(scopeNode.uniqueKey() in s.candidates)
        assertTrue(protectedFresh.uniqueKey() in s.candidates)
        assertFalse(untestedHistorical.uniqueKey() in s.candidates)
        assertTrue(node("hist150").uniqueKey() in s.candidates)
        assertTrue(node("hist51").uniqueKey() in s.candidates)
        assertFalse(node("hist50").uniqueKey() in s.candidates)
    }

    private fun nodeKeyOf(nodeJson: String): String {
        val map = com.vapk.core.config.SimpleJson.parseObject(nodeJson)!!
        val node = ProxyNode(
            name = map["name"].toString(),
            type = map["type"].toString(),
            server = map["server"].toString(),
            port = (map["port"] as Number).toInt(),
            uuid = map["uuid"].toString(),
            tls = map["tls"] == true,
        )
        return node.uniqueKey()
    }
}
