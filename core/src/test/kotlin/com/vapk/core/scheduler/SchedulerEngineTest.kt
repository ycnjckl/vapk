package com.vapk.core.scheduler

import com.vapk.core.config.SimpleJson
import com.vapk.core.model.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SchedulerEngineTest {

    private val minute = 60_000L
    private val hour = 3_600_000L

    private fun node(name: String, server: String = "104.26.15.1") = ProxyNode(
        name = name,
        type = "vless",
        server = server,
        port = 443,
        uuid = "uuid-$name",
        tls = true,
        servername = "example.com",
        network = "ws",
    )

    private fun snapshotWith(
        vararg nodes: ProxyNode,
        activeKey: String? = null,
        policy: SchedulerPolicy = SchedulerPolicy(relativeTop8Enabled = false),
    ): SchedulerSnapshot {
        val s = SchedulerSnapshot.create("sub-1", "p", 1_000L)
        s.state = SchedulerState.PROBING
        s.activeNodeKey = activeKey
        nodes.forEach { n ->
            s.candidates[n.uniqueKey()] = NodeCandidateState(node = n, nodeKey = n.uniqueKey())
        }
        return s
    }

    private fun sample(
        key: String,
        plan: SlotPlan,
        kind: SampleKind = SampleKind.ROUTINE,
        speedMbps: Double = 9.0,
        latencyMs: Long = 500L,
        sampleBytes: Long = 256_000L,
        status: Int = 200,
        bytesRead: Long = sampleBytes,
        environment: SampleEnvironment = SampleEnvironment.OK,
        outcome: SampleOutcome = SampleOutcome.COMMITTED,
        errorClass: ErrorClass = ErrorClass.NONE,
        complete: Boolean = true,
        truncatedByServer: Boolean = false,
        nowMs: Long = 2_000L,
        generation: Long = 1L,
        cfgVersion: Int = 1,
        token: Long? = null,
        subscriptionId: String = "sub-1",
        profileId: String = "p",
        nodeKey: String = key,
    ): NodeSample {
        val duration = if (speedMbps > 0.0) ((bytesRead * 8.0) / (speedMbps * 1000.0)).toLong().coerceAtLeast(1L) else 0L
        return NodeSample(
            sampleId = "s-${plan.slotId}-$kind",
            slotId = plan.slotId,
            subscriptionId = subscriptionId,
            profileId = profileId,
            nodeKey = nodeKey,
            generation = generation,
            slotToken = token ?: plan.token,
            configVersion = cfgVersion,
            testKind = kind,
            sampleBytes = sampleBytes,
            latencyMs = latencyMs,
            status = status,
            bytesRead = bytesRead,
            speedMbps = speedMbps,
            downloadDurationMs = duration,
            bodyDurationMs = duration,
            environment = environment,
            outcome = outcome,
            errorClass = errorClass,
            timestampMs = nowMs,
            complete = complete,
            truncatedByServer = truncatedByServer,
        )
    }

    private fun admit(snapshot: SchedulerSnapshot, node: ProxyNode) {
        val key = node.uniqueKey()
        val c = snapshot.candidates.getOrPut(key) { NodeCandidateState(node = node, nodeKey = key) }
        if (c.screenedLatencyMs == null) c.screenedLatencyMs = 800L
        c.admittedInCycle = true
        if (key !in snapshot.screenedPending) snapshot.screenedPending.add(key)
        if (key !in snapshot.admittedKeys) snapshot.admittedKeys.add(key)
    }

    private fun planFor(
        engine: SchedulerEngine,
        snapshot: SchedulerSnapshot,
        nodeKey: String,
        nowMs: Long,
        isMetered: Boolean = false,
        isRoaming: Boolean = false,
    ): SlotPlan? = engine.planNextSlot(
        snapshot = snapshot,
        activeNodeKey = snapshot.activeNodeKey,
        nowMs = nowMs,
        isConnected = true,
        isMetered = isMetered,
        isRoaming = isRoaming,
        jitterMs = 0L,
    )

    @Test
    fun confidenceCurveAndSourceFactorsAreExact() {
        val policy = IncrementalSwitchPolicy(SchedulerPolicy(relativeTop8Enabled = false))
        assertEquals(1.0, policy.confidence(0L), 1e-9)
        assertEquals(1.0, policy.confidence(30 * minute), 1e-9)
        assertEquals(0.85, policy.confidence(75 * minute), 1e-9)
        assertEquals(0.70, policy.confidence(120 * minute), 1e-9)
        assertEquals(0.60, policy.confidence(240 * minute), 1e-9)
        assertEquals(0.50, policy.confidence(360 * minute), 1e-9)
        assertEquals(0.50, policy.confidence(900 * minute), 1e-9)
        assertEquals(1.0, policy.sourceFactor(CurrentScoreSource.ACTIVE_HISTORY), 1e-9)
        assertEquals(0.7, policy.sourceFactor(CurrentScoreSource.SEED), 1e-9)
        assertEquals(0.8, policy.sourceFactor(CurrentScoreSource.LEGACY), 1e-9)
        assertEquals(49.5, policy.effectiveScore(55.0, 60 * minute, CurrentScoreSource.ACTIVE_HISTORY), 1e-9)
        assertEquals(34.65, policy.effectiveScore(55.0, 60 * minute, CurrentScoreSource.SEED), 1e-9)
        assertEquals(39.6, policy.effectiveScore(55.0, 60 * minute, CurrentScoreSource.LEGACY), 1e-9)
    }

    @Test
    fun switchPolicyMarginsNoBaselineStabilityDwellCooldownManualAndFailoverBoundary() {
        val policy = IncrementalSwitchPolicy(SchedulerPolicy(relativeTop8Enabled = false))
        val base = mapOf(
            "currentLastScore" to 55.0,
            "currentLastSpeedMbps" to 10.0,
            "scoreAgeMs" to hour,
            "source" to CurrentScoreSource.ACTIVE_HISTORY,
            "currentHealthy" to true,
            "currentLastEligible" to true,
            "currentLastStable" to false,
            "candidateConfirmScore" to 51.9,
            "candidateConfirmSpeedMbps" to 9.7,
            "confirmValid" to true,
            "confirmEligible" to true,
            "temporalStable" to true,
            "manualLocked" to false,
            "autoSelect" to true,
            "inDwell" to false,
            "inCooldown" to false,
        )
        fun decide(overrides: Map<String, Any?>): SwitchDecision {
            val m = base + overrides
            return policy.decide(
                currentLastScore = m["currentLastScore"] as Double,
                currentLastSpeedMbps = m["currentLastSpeedMbps"] as Double,
                scoreAgeMs = m["scoreAgeMs"] as Long,
                source = m["source"] as CurrentScoreSource,
                currentHealthy = m["currentHealthy"] as Boolean,
                currentLastEligible = m["currentLastEligible"] as Boolean,
                currentLastStable = m["currentLastStable"] as Boolean,
                candidateRoutineScore = null,
                candidateRoutineEligible = true,
                candidateConfirmScore = m["candidateConfirmScore"] as Double?,
                candidateConfirmSpeedMbps = m["candidateConfirmSpeedMbps"] as Double?,
                confirmValid = m["confirmValid"] as Boolean,
                confirmEligible = m["confirmEligible"] as Boolean,
                temporalStable = m["temporalStable"] as Boolean,
                manualLocked = m["manualLocked"] as Boolean,
                autoSelect = m["autoSelect"] as Boolean,
                inDwell = m["inDwell"] as Boolean,
                inCooldown = m["inCooldown"] as Boolean,
            )
        }

        val rejectMargin = decide(emptyMap())
        assertFalse(rejectMargin.accepted)
        assertEquals(DecisionCode.REJECT_MARGIN, rejectMargin.decisionCode)
        assertEquals(49.5, rejectMargin.currentEffectiveScore, 1e-9)

        // margin threshold equality accepted (51.9 < 55*0.928...? use exact boundary: effective 49.5 + 5 = 54.5)
        val accepted = decide(mapOf("candidateConfirmScore" to 54.5, "candidateConfirmSpeedMbps" to 9.7))
        assertTrue(accepted.accepted)
        assertEquals(DecisionCode.SWITCH_ACCEPTED, accepted.decisionCode)

        val clearlyFaster = decide(
            mapOf("currentLastScore" to 40.0, "currentLastSpeedMbps" to 5.0, "candidateConfirmScore" to 50.0, "candidateConfirmSpeedMbps" to 6.0, "temporalStable" to false)
        )
        assertTrue(clearlyFaster.accepted)

        val notStable = decide(mapOf("currentLastScore" to 40.0, "currentLastSpeedMbps" to 5.0, "candidateConfirmScore" to 50.0, "candidateConfirmSpeedMbps" to 5.3, "temporalStable" to false))
        assertFalse(notStable.accepted)
        assertEquals(DecisionCode.REJECT_NOT_STABLE, notStable.decisionCode)

        val noBaseline = decide(
            mapOf(
                "currentLastScore" to 0.0,
                "currentLastSpeedMbps" to 0.0,
                "scoreAgeMs" to Long.MAX_VALUE,
                "source" to CurrentScoreSource.NONE,
                "temporalStable" to false,
                "candidateConfirmScore" to 20.0,
                "candidateConfirmSpeedMbps" to 2.0,
            )
        )
        assertTrue(noBaseline.accepted)
        assertTrue(noBaseline.reason.contains("NO_CURRENT_BASELINE"))

        val noBaselineSlow = decide(
            mapOf(
                "currentLastScore" to 0.0,
                "currentLastSpeedMbps" to 0.0,
                "scoreAgeMs" to Long.MAX_VALUE,
                "source" to CurrentScoreSource.NONE,
                "temporalStable" to false,
                "candidateConfirmScore" to 20.0,
                "candidateConfirmSpeedMbps" to 1.99,
            )
        )
        assertFalse(noBaselineSlow.accepted)

        assertEquals(DecisionCode.REJECT_NOT_ELIGIBLE, decide(mapOf("confirmEligible" to false)).decisionCode)
        assertEquals(DecisionCode.CONFIRM_REQUIRED, decide(mapOf("confirmValid" to false, "candidateConfirmScore" to null, "candidateConfirmSpeedMbps" to null)).decisionCode)
        assertEquals(DecisionCode.REJECT_DWELL, decide(mapOf("inDwell" to true)).decisionCode)
        assertEquals(DecisionCode.REJECT_COOLDOWN, decide(mapOf("inCooldown" to true)).decisionCode)
        assertEquals(DecisionCode.REJECT_MANUAL_LOCK, decide(mapOf("manualLocked" to true)).decisionCode)
        assertEquals(DecisionCode.REJECT_MANUAL_LOCK, decide(mapOf("autoSelect" to false)).decisionCode)
        val unhealthy = decide(mapOf("currentHealthy" to false))
        assertFalse(unhealthy.accepted)
        assertTrue(unhealthy.requiresOrderedFailover)
        assertEquals(DecisionCode.UNHEALTHY_FAILOVER_REQUIRED, unhealthy.decisionCode)

        // Young stale-unstable flag must not bypass margin.
        val staleStable = decide(mapOf("currentLastStable" to false, "scoreAgeMs" to 5 * minute))
        assertFalse(staleStable.accepted)
        assertEquals(DecisionCode.REJECT_MARGIN, staleStable.decisionCode)
    }

    @Test
    fun confirmTriggerCoversBaselineBranchMarginRatioNoBaselineAndBudgetDeferral() {
        val policy = IncrementalSwitchPolicy(SchedulerPolicy(relativeTop8Enabled = false))
        val triggerNoBaseline = policy.shouldRequestConfirm(
            routineSpeedMbps = 2.5, routineScore = 25.0, routineEligible = true,
            currentLastScore = 0.0, currentLastSpeedMbps = 0.0, scoreAgeMs = Long.MAX_VALUE,
            source = CurrentScoreSource.NONE, currentHealthy = true, manualLocked = false,
            autoSelect = true, canAffordConfirm = true,
        )
        assertTrue(triggerNoBaseline.requestConfirm)
        assertEquals(DecisionCode.CONFIRM_REQUIRED, triggerNoBaseline.decisionCode)

        val deferred = policy.shouldRequestConfirm(
            routineSpeedMbps = 2.5, routineScore = 25.0, routineEligible = true,
            currentLastScore = 0.0, currentLastSpeedMbps = 0.0, scoreAgeMs = Long.MAX_VALUE,
            source = CurrentScoreSource.NONE, currentHealthy = true, manualLocked = false,
            autoSelect = true, canAffordConfirm = false,
        )
        assertFalse(deferred.requestConfirm)
        assertEquals(DecisionCode.REJECT_CONFIRM_DEFERRED_BUDGET, deferred.decisionCode)

        val belowCLine = policy.shouldRequestConfirm(
            routineSpeedMbps = 1.9, routineScore = 10.0, routineEligible = false,
            currentLastScore = 0.0, currentLastSpeedMbps = 0.0, scoreAgeMs = Long.MAX_VALUE,
            source = CurrentScoreSource.NONE, currentHealthy = true, manualLocked = false,
            autoSelect = true, canAffordConfirm = true,
        )
        assertFalse(belowCLine.requestConfirm)
        assertEquals(DecisionCode.REJECT_NOT_ELIGIBLE, belowCLine.decisionCode)

        val margin = policy.shouldRequestConfirm(
            routineSpeedMbps = 8.0, routineScore = 45.0, routineEligible = true,
            currentLastScore = 55.0, currentLastSpeedMbps = 10.0, scoreAgeMs = hour,
            source = CurrentScoreSource.ACTIVE_HISTORY, currentHealthy = true, manualLocked = false,
            autoSelect = true, canAffordConfirm = true,
        )
        assertFalse(margin.requestConfirm)
        assertEquals(DecisionCode.REJECT_MARGIN, margin.decisionCode)

        val marginPass = policy.shouldRequestConfirm(
            routineSpeedMbps = 9.0, routineScore = 60.0, routineEligible = true,
            currentLastScore = 55.0, currentLastSpeedMbps = 10.0, scoreAgeMs = hour,
            source = CurrentScoreSource.ACTIVE_HISTORY, currentHealthy = true, manualLocked = false,
            autoSelect = true, canAffordConfirm = true,
        )
        assertTrue(marginPass.requestConfirm)

        val ratioPass = policy.shouldRequestConfirm(
            routineSpeedMbps = 12.0, routineScore = 50.0, routineEligible = true,
            currentLastScore = 55.0, currentLastSpeedMbps = 10.0, scoreAgeMs = hour,
            source = CurrentScoreSource.ACTIVE_HISTORY, currentHealthy = true, manualLocked = false,
            autoSelect = true, canAffordConfirm = true,
        )
        assertTrue(ratioPass.requestConfirm)
    }

    @Test
    fun screeningUsesRelativeLatencyEvenMedianAndOverflowDoesNotPreempt() {
        val fastNodes = (1..8).map { node("fast$it", "104.0.0.$it") }
        val outlier = node("slow", "104.0.0.9")
        val timeoutNode = node("timeout", "104.0.0.10")
        val nodes = fastNodes + outlier + timeoutNode
        val snapshot = SchedulerSnapshot.create("s", "p", 0)
        val engine = SchedulerEngine(SchedulerPolicy(screenedPendingMax = 4))
        val latencies = buildMap<String, Long?> {
            fastNodes.forEachIndexed { index, n -> put(n.uniqueKey(), 900L + index * 20L) }
            put(outlier.uniqueKey(), 5000L)
            put(timeoutNode.uniqueKey(), null)
        }
        val result = engine.applyScreening(snapshot, nodes, latencies, nowMs = 10_000L)
        // valid includes outlier 5000: 9 values -> median = 980; threshold = max(3000, 2940) = 3000
        assertEquals(980L, result.medianLatencyMs)
        assertTrue(fastNodes[0].uniqueKey() in result.keptKeys)
        assertTrue(fastNodes[7].uniqueKey() in result.keptKeys)
        assertTrue(outlier.uniqueKey() in result.rejectedByLatencyKeys)
        assertTrue(timeoutNode.uniqueKey() in result.timedOutKeys)
        assertEquals(timeoutNode.uniqueKey(), result.timedOutKeys.single())
        assertEquals(4, snapshot.screenedPending.size)
        assertEquals(4, result.admittedKeys.size)
        assertEquals(4, result.overflowKeys.size)
        assertTrue(result.overflowKeys.none { it in snapshot.screenedPending })

        // Full pending: new screening cannot preempt existing admitted nodes.
        val secondBatch = (1..4).map { node("new$it", "104.1.0.$it") }
        val secondLat = secondBatch.associate { it.uniqueKey() to 700L }
        val before = snapshot.screenedPending.toList()
        val result2 = engine.applyScreening(snapshot, secondBatch, secondLat, nowMs = 11_000L)
        assertEquals(before, snapshot.screenedPending.toList())
        assertEquals(0, result2.admittedKeys.size)
        assertEquals(4, result2.overflowKeys.size)

        // Failed/recent candidates are excluded from screening until TTL.
        val candidateNode = node("cursor", "104.2.0.1")
        snapshot.candidates[candidateNode.uniqueKey()] = NodeCandidateState(
            node = candidateNode,
            nodeKey = candidateNode.uniqueKey(),
            lastTestedAtMs = 10_000L,
        )
        assertFalse(engine.selectCandidatesForScreening(snapshot, listOf(candidateNode), nowMs = 20_000L).any { it.uniqueKey() == candidateNode.uniqueKey() })
        assertTrue(engine.selectCandidatesForScreening(snapshot, listOf(candidateNode), nowMs = 10_000L + 2 * hour).any { it.uniqueKey() == candidateNode.uniqueKey() })
    }

    @Test
    fun prioritizeFreshScreeningReplacesOldPendingAndFrontloadsAdmittedQueue() {
        val old = (1..4).map { node("old$it", "104.3.0.$it") }
        val fresh = (1..2).map { node("fresh$it", "104.4.0.$it") }
        val snapshot = SchedulerSnapshot.create("s", "p", 0).apply { activeNodeKey = null }
        val engine = SchedulerEngine(SchedulerPolicy(screenedPendingMax = 4, newQueueMax = 2))
        old.forEachIndexed { index, n ->
            snapshot.candidates[n.uniqueKey()] = NodeCandidateState(
                node = n,
                nodeKey = n.uniqueKey(),
                screenedLatencyMs = 900L + index,
                lastScreenedAtMs = 1_000L + index,
            )
            snapshot.screenedPending.add(n.uniqueKey())
            snapshot.admittedKeys.add(n.uniqueKey())
        }
        val latencies = fresh.associate { it.uniqueKey() to 700L as Long? }
        val result = engine.applyScreening(snapshot, fresh, latencies, nowMs = 5_000L, prioritizeFreshKeys = fresh.map { it.uniqueKey() }.toSet())

        assertEquals(2, result.keptKeys.size)
        assertEquals(2, result.admittedKeys.size)
        assertEquals(2, result.evictedKeys.size)
        assertTrue(result.evictedKeys.all { it in old.map { n -> n.uniqueKey() } })
        assertEquals(fresh.map { it.uniqueKey() }, snapshot.admittedKeys)
        assertEquals(fresh.map { it.uniqueKey() }, snapshot.screenedPending.take(2))
        assertEquals(4, snapshot.screenedPending.size)
        assertTrue(result.evictedKeys.none { it in snapshot.screenedPending })
        assertTrue(result.evictedKeys.none { it in snapshot.admittedKeys })
    }

    @Test
    fun forceRefreshScreensRecentAndActiveNodesInCatalogOrder() {
        val activeNode = node("cursor", "104.2.0.1")
        val other = node("other", "104.1.0.9")
        val snapshot = snapshotWith(activeNode, other, activeKey = activeNode.uniqueKey())
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        snapshot.candidates[activeNode.uniqueKey()] =
            NodeCandidateState(node = activeNode, nodeKey = activeNode.uniqueKey(), lastTestedAtMs = 10_000L)
        snapshot.candidates[other.uniqueKey()] =
            NodeCandidateState(node = other, nodeKey = other.uniqueKey(), lastTestedAtMs = 10_000L)
        snapshot.screenedPending.add(other.uniqueKey())

        val picked = engine.selectCandidatesForScreening(
            snapshot, listOf(activeNode, other), nowMs = 20_000L, forceRefresh = true,
        )

        assertEquals(listOf(other.uniqueKey(), activeNode.uniqueKey()), picked.map { it.uniqueKey() })
    }

    @Test
    fun queuePromotionExcludesActiveAndRespectsLowWaterSubsetAndRetestCycle() {
        val active = node("active", "104.1.0.1")
        val nodes = (1..12).map { node("n$it", "104.1.0.${it + 1}") }
        val snapshot = snapshotWith(active, *nodes.toTypedArray(), activeKey = active.uniqueKey())
        nodes.forEachIndexed { index, n ->
            val c = snapshot.candidates[n.uniqueKey()]!!
            c.screenedLatencyMs = 900L + index
            c.lastScreenedAtMs = 1_000L + index
            snapshot.screenedPending.add(n.uniqueKey())
        }
        snapshot.screenedPending.add(0, active.uniqueKey())
        snapshot.admittedKeys.add(active.uniqueKey())
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        val promoted = engine.promoteNewQueue(snapshot, active.uniqueKey(), nowMs = 2_000L)
        assertEquals(10, promoted.size)
        assertFalse(active.uniqueKey() in promoted)
        assertTrue(promoted.all { it in snapshot.screenedPending })
        assertTrue(snapshot.admittedKeys.all { snapshot.candidates[it]?.admittedInCycle == true })

        val plan = planFor(engine, snapshot, "", nowMs = 10_000L)!!
        assertEquals(SlotRole.NEW, plan.role)
        assertEquals(5 * minute, plan.slotIntervalMs)
        assertTrue(snapshot.inFlight != null)
        // While in flight, no second plan.
        assertNull(planFor(engine, snapshot, "", nowMs = 11_000L))
        // Due gating after completion.
        engine.completeSlot(snapshot, nowMs = 12_000L)
        assertTrue(snapshot.nextSlotDueAtMs >= 10_000L + 5 * minute)
        assertNull(planFor(engine, snapshot, "", nowMs = 20_000L))
        assertNotNull(planFor(engine, snapshot, "", nowMs = snapshot.nextSlotDueAtMs))

        // Metered interval
        val meteredSnap = SchedulerSnapshot.create("s", "p", 0)
        meteredSnap.state = SchedulerState.PROBING
        val m = node("m1", "104.2.0.1")
        meteredSnap.candidates[m.uniqueKey()] = NodeCandidateState(
            node = m, nodeKey = m.uniqueKey(), screenedLatencyMs = 800L, admittedInCycle = true,
        )
        meteredSnap.screenedPending.add(m.uniqueKey())
        meteredSnap.admittedKeys.add(m.uniqueKey())
        val mPlan = planFor(engine, meteredSnap, "", nowMs = 10_000L, isMetered = true)!!
        assertEquals(15 * minute, mPlan.slotIntervalMs)

        // Roaming -> PAUSED(ROAMING_LIMIT)
        val roamingSnap = SchedulerSnapshot.create("s", "p", 0)
        roamingSnap.state = SchedulerState.PROBING
        assertNull(planFor(engine, roamingSnap, "", nowMs = 10_000L, isRoaming = true))
        assertEquals(SchedulerState.PAUSED, roamingSnap.state)
        assertEquals(HoldReason.ROAMING_LIMIT, roamingSnap.holdReason)

        // Retest slot reservation with newQueue non-empty
        val retestSnap = SchedulerSnapshot.create("s", "p", 0)
        retestSnap.state = SchedulerState.PROBING
        retestSnap.slotCounter = 2L
        val fresh = node("fresh", "104.3.0.1")
        val old = node("old", "104.3.0.2")
        retestSnap.candidates[fresh.uniqueKey()] = NodeCandidateState(
            node = fresh, nodeKey = fresh.uniqueKey(), screenedLatencyMs = 900L, admittedInCycle = true,
        )
        retestSnap.screenedPending.add(fresh.uniqueKey())
        retestSnap.admittedKeys.add(fresh.uniqueKey())
        retestSnap.candidates[old.uniqueKey()] = NodeCandidateState(
            node = old, nodeKey = old.uniqueKey(), lastTestedAtMs = 1_000L,
        )
        val retestPlan = planFor(engine, retestSnap, "", nowMs = 1_000L + 2 * hour)!!
        assertEquals(SlotRole.RETEST, retestPlan.role)
        assertEquals(old.uniqueKey(), retestPlan.nodeKey)

        // No candidates -> IDLE_NO_CANDIDATES, no spin.
        val empty = SchedulerSnapshot.create("s", "p", 0)
        empty.state = SchedulerState.PROBING
        assertNull(planFor(engine, empty, "", nowMs = 1_000L))
        assertEquals(SchedulerState.IDLE_NO_CANDIDATES, empty.state)
    }

    @Test
    fun newQueueIsNotStarvedByOverdueOrQuarantineRetests() {
        val now = 10 * hour
        val snapshot = SchedulerSnapshot.create("s", "p", 0)
        snapshot.state = SchedulerState.PROBING
        snapshot.slotCounter = 0L
        val fresh = node("fresh", "104.4.1.1")
        val overdue = node("overdue", "104.4.1.2")
        val quarantined = node("quarantined", "104.4.1.3")
        snapshot.candidates[fresh.uniqueKey()] = NodeCandidateState(
            node = fresh, nodeKey = fresh.uniqueKey(), screenedLatencyMs = 900L, admittedInCycle = true,
        )
        snapshot.screenedPending.add(fresh.uniqueKey())
        snapshot.admittedKeys.add(fresh.uniqueKey())
        snapshot.candidates[overdue.uniqueKey()] = NodeCandidateState(
            node = overdue, nodeKey = overdue.uniqueKey(), lastTestedAtMs = now - 4 * hour,
        )
        snapshot.candidates[quarantined.uniqueKey()] = NodeCandidateState(
            node = quarantined, nodeKey = quarantined.uniqueKey(),
            lastTestedAtMs = now - 2 * hour, quarantineUntilMs = now - 60_000L, quarantineCount = 1,
        )
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))

        // Slots 1 and 2 go to the new queue despite overdue/quarantine retests being due.
        val p1 = planFor(engine, snapshot, "", nowMs = now)!!
        assertEquals(SlotRole.NEW, p1.role)
        assertEquals(fresh.uniqueKey(), p1.nodeKey)
        snapshot.inFlight = null
        val p2 = planFor(engine, snapshot, "", nowMs = now)!!
        assertEquals(SlotRole.NEW, p2.role)
        assertEquals(fresh.uniqueKey(), p2.nodeKey)
        snapshot.inFlight = null
        // Slot 3 is the reserved retest slot; quarantine retry has priority over overdue.
        val p3 = planFor(engine, snapshot, "", nowMs = now)!!
        assertEquals(SlotRole.QUARANTINE_RETRY, p3.role)
        assertEquals(quarantined.uniqueKey(), p3.nodeKey)
        snapshot.inFlight = null
        val p4 = planFor(engine, snapshot, "", nowMs = now)!!
        assertEquals(SlotRole.NEW, p4.role)
        assertEquals(fresh.uniqueKey(), p4.nodeKey)
    }

    @Test
    fun routineThenSameSlotConfirmCommitsWithoutMixingMediansAndClosesSlot() {
        val n = node("fast", "104.4.0.1")
        val snapshot = snapshotWith(n)
        snapshot.candidates[n.uniqueKey()]!!.apply {
            screenedLatencyMs = 800L
            admittedInCycle = true
        }
        snapshot.screenedPending.add(n.uniqueKey())
        snapshot.admittedKeys.add(n.uniqueKey())
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        val plan = planFor(engine, snapshot, "", nowMs = 10_000L)!!
        val routine = engine.recordSample(snapshot, sample(n.uniqueKey(), plan, speedMbps = 9.0), nowMs = 12_000L, nowElapsedMs = 12_000L)
        assertTrue(routine.committed)
        assertTrue(routine.updated)
        assertTrue(routine.awaitingConfirm)
        assertTrue(routine.confirmTrigger!!.requestConfirm)
        assertNotNull(snapshot.inFlight)
        val c = snapshot.candidates[n.uniqueKey()]!!
        assertEquals(9.0, c.routineMedianSpeedMbps, 1e-6)
        assertEquals(9.0, c.lastDecisionSpeedMbps, 1e-6)
        assertEquals(1, c.validSamples.size)
        assertTrue(c.routineEligible)
        assertTrue(c.lastEligible)
        assertFalse(c.provisional)
        assertTrue(c.lastScore > 0.0)
        // Duplicate routine in same slot must be rejected and release the pending stage.
        val dup = engine.recordSample(snapshot, sample(n.uniqueKey(), plan, kind = SampleKind.ROUTINE, speedMbps = 20.0), nowMs = 13_000L, nowElapsedMs = 13_000L)
        assertFalse(dup.committed)
        assertTrue(dup.discarded)
        assertNull(snapshot.inFlight)

        // Fresh slot for full routine + CONFIRM flow (retest after 2h TTL).
        val plan2 = planFor(engine, snapshot, "", nowMs = snapshot.nextSlotDueAtMs + 2 * hour)!!
        val routine2 = engine.recordSample(snapshot, sample(n.uniqueKey(), plan2, speedMbps = 9.0, nowMs = 100_000L), nowMs = 100_000L, nowElapsedMs = 100_000L)
        assertTrue(routine2.awaitingConfirm)
        val confirm = engine.recordSample(
            snapshot,
            sample(n.uniqueKey(), plan2, kind = SampleKind.CONFIRM, speedMbps = 8.0, sampleBytes = 1_048_576L, nowMs = 101_000L),
            nowMs = 101_000L,
            nowElapsedMs = 101_000L,
        )
        assertTrue(confirm.committed)
        assertTrue(confirm.updated)
        assertFalse(confirm.awaitingConfirm)
        assertNull(snapshot.inFlight)
        val c2 = snapshot.candidates[n.uniqueKey()]!!
        assertEquals(8.0, c2.confirmSpeedMbps!!, 1e-6)
        // CONFIRM must not be mixed into routine median.
        val routineSpeeds = c2.validSamples.filter { it.testKind == SampleKind.ROUTINE }.map { it.speedMbps }
        assertEquals(listOf(9.0, 9.0), routineSpeeds)
        assertTrue(c2.routineMedianSpeedMbps == 9.0)
        assertTrue(c2.confirmSpeedMbps == 8.0)
        assertEquals(SampleKind.CONFIRM, c2.lastDecisionKind)
        assertEquals(8.0, c2.lastDecisionSpeedMbps, 1e-6)
        assertTrue(snapshot.nextSlotDueAtMs >= 100_000L + 5 * minute)
    }

    @Test
    fun staleSubmissionTokenGenerationConfigUnknownCandidateAndDiscardReleaseSlot() {
        val n = node("target", "104.5.0.1")
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))

        fun freshSlot(
            configure: (SchedulerSnapshot) -> Unit = {},
        ): Pair<SchedulerSnapshot, SlotPlan> {
            val s = SchedulerSnapshot.create("sub-1", "p", 0)
            s.state = SchedulerState.PROBING
            s.candidates[n.uniqueKey()] = NodeCandidateState(node = n, nodeKey = n.uniqueKey(), screenedLatencyMs = 800L, admittedInCycle = true)
            s.screenedPending.add(n.uniqueKey())
            s.admittedKeys.add(n.uniqueKey())
            s.warmupSlotsRemaining = 4
            configure(s)
            return s to planFor(engine, s, "", nowMs = 1_000L)!!
        }

        // Wrong token
        run {
            val (s, p) = freshSlot()
            val r = engine.recordSample(s, sample(n.uniqueKey(), p, token = 999L), nowMs = 2_000L, nowElapsedMs = 2_000L)
            assertFalse(r.committed && r.updated)
            assertTrue(r.discarded)
            assertEquals("DISCARDED_STALE: slot token mismatch", r.reason)
            assertNull(s.inFlight)
            assertTrue(s.candidates[n.uniqueKey()]!!.validSamples.isEmpty())
        }
        // Wrong generation (profileGeneration moved)
        run {
            val (s, p) = freshSlot()
            s.profileGeneration = 2L
            val r = engine.recordSample(s, sample(n.uniqueKey(), p, generation = 1L), nowMs = 2_000L, nowElapsedMs = 2_000L)
            assertTrue(r.discarded)
            assertNull(s.inFlight)
            assertTrue(s.candidates[n.uniqueKey()]!!.validSamples.isEmpty())
        }
        // Wrong configVersion
        run {
            val (s, p) = freshSlot()
            val r = engine.recordSample(s, sample(n.uniqueKey(), p, cfgVersion = 2), nowMs = 2_000L, nowElapsedMs = 2_000L)
            assertTrue(r.discarded)
            assertNull(s.inFlight)
        }
        // Wrong subscription/profile
        run {
            val (s, p) = freshSlot()
            val r = engine.recordSample(s, sample(n.uniqueKey(), p, subscriptionId = "other"), nowMs = 2_000L, nowElapsedMs = 2_000L)
            assertTrue(r.discarded)
            // Slot isn't terminal for unrelated mismatch -> remains for valid sample.
            assertNotNull(s.inFlight)
        }
        // Unknown candidate still releases slot
        run {
            val (s, p) = freshSlot()
            s.candidates.remove(n.uniqueKey())
            val r = engine.recordSample(s, sample(n.uniqueKey(), p), nowMs = 2_000L, nowElapsedMs = 2_000L)
            assertTrue(r.discarded)
            assertTrue(r.reason.contains("unknown candidate"))
            assertNull(s.inFlight)
        }
        // Discarded outcome releases slot and records next due
        run {
            val (s, p) = freshSlot()
            val r = engine.recordSample(s, sample(n.uniqueKey(), p, outcome = SampleOutcome.DISCARDED_ABORTED), nowMs = 2_000L, nowElapsedMs = 2_000L)
            assertFalse(r.committed)
            assertTrue(r.discarded)
            assertNull(s.inFlight)
            assertTrue(s.nextSlotDueAtMs >= 1_000L + 2 * minute)
            assertEquals(3, s.warmupSlotsRemaining)
        }
        // Abort releases warmup count and state
        run {
            val (s, p) = freshSlot()
            val r = engine.recordSample(s, sample(n.uniqueKey(), p, outcome = SampleOutcome.DISCARDED_ABORTED), nowMs = 2_000L, nowElapsedMs = 2_000L)
            assertTrue(r.discarded)
            assertEquals(3, s.warmupSlotsRemaining)
        }
    }

    @Test
    fun degradedDoesNotScoreOrRefreshAgeAndUnscorableErrorsDoNotPenalizeNode() {
        val n = node("degraded", "104.6.0.1")
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        val snapshot = snapshotWith(n, policy = SchedulerPolicy(relativeTop8Enabled = false))
        snapshot.warmupSlotsRemaining = 0
        val key = n.uniqueKey()
        admit(snapshot, n)
        val plan = planFor(engine, snapshot, "", nowMs = 1_000L)!!
        val degraded = engine.recordSample(
            snapshot,
            sample(key, plan, speedMbps = 9.0, environment = SampleEnvironment.DEGRADED, nowMs = 2_000L),
            nowMs = 2_000L,
            nowElapsedMs = 2_000L,
        )
        assertTrue(degraded.committed)
        assertFalse(degraded.updated)
        assertTrue(degraded.degraded)
        val c = snapshot.candidates[key]!!
        assertTrue(c.validSamples.isEmpty())
        assertEquals(0L, c.lastTestedAtMs)
        assertEquals(0L, c.lastDecisionAtMs)
        assertEquals(0.0, c.lastScore, 1e-9)
        assertEquals(listOf(AttemptOutcome.DEGRADED), c.recentOutcomes)
        assertEquals(0, c.failStreak)
        assertNull(snapshot.inFlight)

        // CANCELLED / PROBE_CORE_START_FAIL are recorded but never increase failStreak or TTL.
        val plan2 = planFor(engine, snapshot, "", nowMs = snapshot.nextSlotDueAtMs)!!
        val cancelled = engine.recordSample(
            snapshot,
            sample(key, plan2, speedMbps = 0.0, status = -1, bytesRead = 0L, errorClass = ErrorClass.CANCELLED, complete = false, nowMs = 400_000L),
            nowMs = 400_000L,
            nowElapsedMs = 400_000L,
        )
        assertTrue(cancelled.committed)
        assertEquals(0, c.failStreak)
        assertEquals(0L, c.lastTestedAtMs)

        // Two distinct-slot timeouts quarantine.
        val plan3 = planFor(engine, snapshot, "", nowMs = snapshot.nextSlotDueAtMs)!!
        engine.recordSample(
            snapshot,
            sample(key, plan3, speedMbps = 0.0, status = -1, bytesRead = 0L, errorClass = ErrorClass.TIMEOUT_TRANSFER, complete = false, nowMs = 800_000L),
            nowMs = 800_000L,
            nowElapsedMs = 800_000L,
        )
        assertEquals(1, c.failStreak)

        val plan4 = planFor(engine, snapshot, "", nowMs = snapshot.nextSlotDueAtMs)!!
        engine.recordSample(
            snapshot,
            sample(key, plan4, speedMbps = 0.0, status = -1, bytesRead = 0L, errorClass = ErrorClass.TIMEOUT_TRANSFER, complete = false, nowMs = 1_200_000L),
            nowMs = 1_200_000L,
            nowElapsedMs = 1_200_000L,
        )
        assertTrue(c.quarantineUntilMs >= 1_200_000L + 30 * minute)
        assertEquals(0, c.failStreak)
    }

    @Test
    fun temporalStabilityRequiresDistinctSlotsAndUsesEvenMedians() {
        val n = node("stable", "104.7.0.1")
        val snapshot = snapshotWith(n)
        val key = n.uniqueKey()
        admit(snapshot, n)
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        // No baseline trigger disabled via canAffordConfirm=false so routine slot closes.
        val p1 = planFor(engine, snapshot, "", nowMs = 1_000L)!!
        engine.recordSample(snapshot, sample(key, p1, speedMbps = 9.0, latencyMs = 400L, nowMs = 2_000L), nowMs = 2_000L, nowElapsedMs = 2_000L, canAffordConfirm = false)
        val c = snapshot.candidates[key]!!
        assertFalse(c.lastStable)
        assertEquals(listOf(AttemptOutcome.COMMITTED), c.recentOutcomes)

        val p2 = planFor(engine, snapshot, "", nowMs = snapshot.nextSlotDueAtMs + 2 * hour)!!
        engine.recordSample(snapshot, sample(key, p2, speedMbps = 8.0, latencyMs = 500L, nowMs = 400_000L), nowMs = 400_000L, nowElapsedMs = 400_000L, canAffordConfirm = false)
        // distinct slots (p1, p2) -> temporal stable
        assertTrue(c.lastStable)
        // routine median of 9 and 8 is 8.5
        assertEquals(8.5, c.routineMedianSpeedMbps, 1e-6)
        // CONFIRM not part of routine sample count/median.
        val p3 = planFor(engine, snapshot, "", nowMs = snapshot.nextSlotDueAtMs + 2 * hour)!!
        engine.recordSample(snapshot, sample(key, p3, speedMbps = 9.0, latencyMs = 450L, nowMs = 800_000L), nowMs = 800_000L, nowElapsedMs = 800_000L)
        engine.recordSample(snapshot, sample(key, p3, kind = SampleKind.CONFIRM, speedMbps = 7.0, sampleBytes = 1_048_576L, nowMs = 801_000L), nowMs = 801_000L, nowElapsedMs = 801_000L)
        val routines = c.validSamples.filter { it.testKind == SampleKind.ROUTINE }
        assertEquals(3, routines.size)
        assertEquals(9.0, c.routineMedianSpeedMbps, 1e-6)
        assertEquals(450L, c.routineMedianLatencyMs)
        assertTrue(c.lastStable)
    }

    @Test
    fun definitiveFailureAndPoorQualityRoutineInvalidatePreviousConfirm() {
        val n = node("confirm-stale", "104.8.1.1")
        val snapshot = snapshotWith(n)
        val key = n.uniqueKey()
        admit(snapshot, n)
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))

        val p1 = planFor(engine, snapshot, "", nowMs = 1_000L)!!
        engine.recordSample(
            snapshot, sample(key, p1, speedMbps = 9.0, latencyMs = 400L, nowMs = 2_000L),
            nowMs = 2_000L, nowElapsedMs = 2_000L, canAffordConfirm = false,
        )
        val c = snapshot.candidates[key]!!
        c.confirmSpeedMbps = 8.5
        c.confirmScore = 35.0
        c.confirmEligible = true
        c.lastDecisionKind = SampleKind.CONFIRM
        c.lastEligible = true

        admit(snapshot, n)
        val p2 = planFor(engine, snapshot, "", nowMs = snapshot.nextSlotDueAtMs)!!
        engine.recordSample(
            snapshot,
            sample(key, p2, speedMbps = 0.0, status = -1, bytesRead = 0L, errorClass = ErrorClass.TIMEOUT_TRANSFER, complete = false, nowMs = 400_000L),
            nowMs = 400_000L, nowElapsedMs = 400_000L,
        )
        assertNull(c.confirmSpeedMbps)
        assertNull(c.confirmScore)
        assertFalse(c.confirmEligible)
        assertFalse(c.lastEligible)
        assertEquals(SampleKind.ROUTINE, c.lastDecisionKind)
        assertEquals(400_000L, c.lastDecisionAtMs)
        assertEquals(0.0, c.lastDecisionSpeedMbps, 0.0)

        // A fresh routine sample that is quality-ineligible (latency > 2s) also invalidates CONFIRM.
        c.confirmSpeedMbps = 7.0
        c.confirmScore = 30.0
        c.confirmEligible = true
        admit(snapshot, n)
        val p3 = planFor(engine, snapshot, "", nowMs = 800_000L + 2 * hour)!!
        engine.recordSample(
            snapshot, sample(key, p3, speedMbps = 9.0, latencyMs = 2500L, nowMs = 800_000L + 2 * hour),
            nowMs = 800_000L + 2 * hour, nowElapsedMs = 800_000L + 2 * hour, canAffordConfirm = false,
        )
        assertNull(c.confirmSpeedMbps)
        assertFalse(c.confirmEligible)
    }

    @Test
    fun lowBaselineAllowsRelativeSwitchAndAvoidsLowSpeedQuarantineLoop() {
        val policy = IncrementalSwitchPolicy(SchedulerPolicy(relativeTop8Enabled = false))
        val trigger = policy.shouldRequestConfirm(
            routineSpeedMbps = 1.5, routineScore = 0.0, routineEligible = false,
            currentLastScore = 0.0, currentLastSpeedMbps = 1.0, scoreAgeMs = 0L,
            source = CurrentScoreSource.NONE, currentHealthy = true, manualLocked = false,
            autoSelect = true, canAffordConfirm = true,
            lowBaselineEnvironment = true, candidateQualityUsable = true,
        )
        assertTrue(trigger.requestConfirm)

        fun decide(
            currentSpeed: Double,
            candidateSpeed: Double,
            qualityUsable: Boolean = true,
            lowBaseline: Boolean = true,
            confirmEligible: Boolean = false,
        ): SwitchDecision = policy.decide(
            currentLastScore = 0.0,
            currentLastSpeedMbps = currentSpeed,
            scoreAgeMs = 0L,
            source = CurrentScoreSource.NONE,
            currentHealthy = true,
            currentLastEligible = false,
            currentLastStable = false,
            candidateRoutineScore = 0.0,
            candidateRoutineEligible = false,
            candidateConfirmScore = 0.0,
            candidateConfirmSpeedMbps = candidateSpeed,
            confirmValid = true,
            confirmEligible = confirmEligible,
            temporalStable = true,
            manualLocked = false,
            autoSelect = true,
            inDwell = false,
            inCooldown = false,
            lowBaselineEnvironment = lowBaseline,
            candidateQualityUsable = qualityUsable,
        )
        assertFalse(decide(1.6, 1.7).accepted)
        assertTrue(decide(1.2, 1.8).accepted)
        assertTrue(decide(0.0, 1.5).accepted)
        assertFalse(decide(1.2, 1.8, qualityUsable = false).accepted)
        assertFalse(decide(1.2, 1.8, qualityUsable = false, confirmEligible = true).accepted)
        assertFalse(decide(1.2, 1.8, lowBaseline = false).accepted)

        val n = node("slow-ok", "104.8.0.9")
        val snapshot = snapshotWith(n)
        val key = n.uniqueKey()
        admit(snapshot, n)
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        val p1 = planFor(engine, snapshot, "", nowMs = 1_000L)!!
        engine.recordSample(
            snapshot, sample(key, p1, speedMbps = 1.5, latencyMs = 600L, nowMs = 2_000L),
            nowMs = 2_000L, nowElapsedMs = 2_000L, canAffordConfirm = false,
        )
        val secondNow = snapshot.nextSlotDueAtMs + 2 * hour
        val p2 = planFor(engine, snapshot, "", nowMs = secondNow)!!
        engine.recordSample(
            snapshot, sample(key, p2, speedMbps = 1.4, latencyMs = 650L, nowMs = secondNow),
            nowMs = secondNow, nowElapsedMs = secondNow, canAffordConfirm = false,
        )
        val c = snapshot.candidates[key]!!
        assertEquals(0L, c.quarantineUntilMs)
        assertEquals(0, c.lowStreak)

        // A fast in-TTL historical sample on the same node must not mask a slow regression.
        val regressed = node("regressed", "104.8.0.10")
        val rs = snapshotWith(regressed)
        val rk = regressed.uniqueKey()
        admit(rs, regressed)
        val rp1 = planFor(engine, rs, "", nowMs = 1_000L)!!
        engine.recordSample(
            rs, sample(rk, rp1, speedMbps = 9.0, latencyMs = 500L, nowMs = 2_000L),
            nowMs = 2_000L, nowElapsedMs = 2_000L, canAffordConfirm = false,
        )
        admit(rs, regressed)
        val rp2 = planFor(engine, rs, "", nowMs = rs.nextSlotDueAtMs)!!
        engine.recordSample(
            rs, sample(rk, rp2, speedMbps = 1.4, latencyMs = 600L, nowMs = 400_000L),
            nowMs = 400_000L, nowElapsedMs = 400_000L, canAffordConfirm = false,
        )
        val rc = rs.candidates[rk]!!
        assertEquals(0L, rc.quarantineUntilMs)
        assertEquals(0, rc.lowStreak)
    }

    @Test
    fun lowestScoreStreakOnlyCountsDistinctSlotsAndQuarantineLifecycleBackoff() {
        val n = node("low", "104.8.0.1")
        val fast = node("fast", "104.8.0.2")
        val fast2 = node("fast2", "104.8.0.3")
        val snapshot = snapshotWith(n, fast, fast2)
        snapshot.candidates[fast.uniqueKey()]!!.apply {
            lastDecisionSpeedMbps = 9.0
            lastDecisionAtMs = 1_000L
        }
        snapshot.candidates[fast2.uniqueKey()]!!.apply {
            lastDecisionSpeedMbps = 8.0
            lastDecisionAtMs = 1_000L
        }
        val key = n.uniqueKey()
        admit(snapshot, n)
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))

        val p1 = planFor(engine, snapshot, "", nowMs = 1_000L)!!
        engine.recordSample(snapshot, sample(key, p1, speedMbps = 1.5, latencyMs = 600L, nowMs = 2_000L), nowMs = 2_000L, nowElapsedMs = 2_000L)
        val c = snapshot.candidates[key]!!
        assertTrue(c.provisional)
        assertEquals(1, c.lowStreak)
        assertTrue(c.lowSuspect)
        // duplicate same slot sample must not count twice (and stale anyway)
        val dup = engine.recordSample(snapshot, sample(key, p1, speedMbps = 1.4, latencyMs = 600L), nowMs = 2_100L, nowElapsedMs = 2_100L)
        assertFalse(dup.committed)

        val p2 = planFor(engine, snapshot, "", nowMs = snapshot.nextSlotDueAtMs)!!
        engine.recordSample(snapshot, sample(key, p2, speedMbps = 1.4, latencyMs = 650L, nowMs = 400_000L), nowMs = 400_000L, nowElapsedMs = 400_000L)
        assertTrue(c.isQuarantined(400_000L))
        val firstUntil = c.quarantineUntilMs
        assertEquals(400_000L + 30 * minute, firstUntil)
        assertEquals(1, c.quarantineCount)

        // After 30 min, quarantine retry is due even though TTL is 2h.
        val retryNow = firstUntil
        val p3 = planFor(engine, snapshot, "", nowMs = retryNow)!!
        assertEquals(SlotRole.QUARANTINE_RETRY, p3.role)
        assertEquals(key, p3.nodeKey)
        // Failing low again extends to 60 min.
        engine.recordSample(snapshot, sample(key, p3, speedMbps = 1.3, latencyMs = 700L, nowMs = retryNow + 1_000L), nowMs = retryNow + 1_000L, nowElapsedMs = retryNow + 1_000L)
        assertEquals(retryNow + 1_000L + 60 * minute, c.quarantineUntilMs)
        assertEquals(2, c.quarantineCount)

        // Second quarantine retry succeeds fast -> clears quarantine/lowSuspect.
        val retry2 = planFor(engine, snapshot, "", nowMs = c.quarantineUntilMs)!!
        assertEquals(SlotRole.QUARANTINE_RETRY, retry2.role)
        engine.recordSample(snapshot, sample(key, retry2, speedMbps = 9.0, latencyMs = 500L, nowMs = c.quarantineUntilMs + 1_000L), nowMs = c.quarantineUntilMs + 1_000L, nowElapsedMs = c.quarantineUntilMs + 1_000L)
        assertEquals(0L, c.quarantineUntilMs)
        assertEquals(0, c.quarantineCount)
        assertEquals(0, c.lowStreak)
        assertFalse(c.lowSuspect)
        assertFalse(c.provisional)
    }

    @Test
    fun provisionalOnlyForSlowUsableSuccessfulNodes() {
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        fun probe(speed: Double, latency: Long, scoreIneligibleByLatency: Boolean = false, ok: Boolean = true): NodeCandidateState {
            val n = node("p-$speed-$latency-$scoreIneligibleByLatency", "104.9.0.${(speed * 10).toInt().coerceAtMost(250)}")
            val s = snapshotWith(n)
            admit(s, n)
            val p = planFor(engine, s, "", nowMs = 1_000L)!!
            val latencyUse = if (scoreIneligibleByLatency) 2500L else latency
            engine.recordSample(
                s,
                sample(n.uniqueKey(), p, speedMbps = speed, latencyMs = latencyUse, status = if (ok) 200 else -1, bytesRead = if (ok) 256_000L else 0L, complete = ok, nowMs = 2_000L),
                nowMs = 2_000L,
                nowElapsedMs = 2_000L,
                canAffordConfirm = false,
            )
            return s.candidates[n.uniqueKey()]!!
        }
        assertTrue(probe(1.5, 500L).provisional)
        assertTrue(probe(1.0, 500L).provisional)
        assertTrue(probe(1.99, 500L).provisional)
        // 2+ Mbps eligible: not provisional
        assertFalse(probe(9.0, 500L).provisional)
        // High speed but latency-ineligible must NOT be provisional.
        assertFalse(probe(25.0, 500L, scoreIneligibleByLatency = true).provisional)
    }

    @Test
    fun switchResultUpdatesActiveCleansQueuesAndFailureCooldownGoes2To5To10Min() {
        val oldActive = node("oldActive", "104.10.0.1")
        val candidate = node("candidate", "104.10.0.2")
        val third = node("third", "104.10.0.3")
        val engine = SchedulerEngine(SchedulerPolicy(relativeTop8Enabled = false))
        val snapshot = snapshotWith(oldActive, candidate, third, activeKey = oldActive.uniqueKey())
        snapshot.candidates[oldActive.uniqueKey()]!!.apply {
            lastDecisionAtMs = 1_000L
            lastDecisionScore = 50.0
            lastEligible = true
            confirmSpeedMbps = 9.0
            confirmScore = 50.0
            confirmEligible = true
        }
        val cand = snapshot.candidates[candidate.uniqueKey()]!!
        cand.screenedLatencyMs = 800L
        cand.confirmSpeedMbps = 9.5
        cand.confirmScore = 51.0
        cand.confirmEligible = true
        snapshot.candidates[third.uniqueKey()]!!.apply {
            confirmSpeedMbps = 9.8
            confirmScore = 52.0
            confirmEligible = true
        }
        snapshot.screenedPending.add(candidate.uniqueKey())
        snapshot.admittedKeys.add(candidate.uniqueKey())
        cand.admittedInCycle = true

        // Failure cooldown ladder 2m -> 5m -> 10m, then cap 10m.
        engine.recordSwitchResult(snapshot, candidate.uniqueKey(), success = false, nowMs = 100_000L)
        assertEquals(100_000L + 2 * minute, cand.switchCooldownUntilMs)
        engine.recordSwitchResult(snapshot, candidate.uniqueKey(), success = false, nowMs = 300_000L)
        assertEquals(300_000L + 5 * minute, cand.switchCooldownUntilMs)
        engine.recordSwitchResult(snapshot, candidate.uniqueKey(), success = false, nowMs = 700_000L)
        assertEquals(700_000L + 10 * minute, cand.switchCooldownUntilMs)
        engine.recordSwitchResult(snapshot, candidate.uniqueKey(), success = false, nowMs = 1_500_000L)
        assertEquals(1_500_000L + 10 * minute, cand.switchCooldownUntilMs)
        // decideSwitch rejects while cooldown active.
        val denied = engine.decideSwitch(snapshot, candidate.uniqueKey(), currentHealthy = true, autoSelect = true, nowMs = 1_500_001L)
        assertEquals(DecisionCode.REJECT_COOLDOWN, denied.decisionCode)

        // Success clears cooldown, resets failure count, updates active and warmup.
        engine.recordSwitchResult(snapshot, candidate.uniqueKey(), success = true, nowMs = 2_000_000L)
        assertEquals(candidate.uniqueKey(), snapshot.activeNodeKey)
        assertEquals(candidate.uniqueKey(), snapshot.autoSelectedNodeKey)
        assertEquals(candidate.uniqueKey(), snapshot.lastGoodNodeKey)
        assertEquals(0, cand.switchFailureCount)
        assertEquals(0L, cand.switchCooldownUntilMs)
        assertEquals(4, snapshot.warmupSlotsRemaining)
        assertFalse(candidate.uniqueKey() in snapshot.admittedKeys)
        assertFalse(candidate.uniqueKey() in snapshot.screenedPending)
        assertTrue(oldActive.uniqueKey() in snapshot.candidates)
        // Dwell blocks a second switch within 10 minutes.
        val dwell = engine.decideSwitch(snapshot, third.uniqueKey(), currentHealthy = true, autoSelect = true, nowMs = 2_000_000L + minute)
        assertEquals(DecisionCode.REJECT_DWELL, dwell.decisionCode)

        // Health failover quarantines the old active.
        val before = 5_000_000L
        engine.recordFailoverResult(snapshot, oldActive.uniqueKey(), success = true, nowMs = before)
        assertEquals(oldActive.uniqueKey(), snapshot.activeNodeKey)
        assertTrue(snapshot.candidates[candidate.uniqueKey()]!!.isQuarantined(before))
    }

    @Test
    fun budgetLedgerOverheadReserveClockProtectionAndBootReanchor() {
        val engine = SchedulerEngine(SchedulerPolicy(requestOverheadBytes = 4_096L))
        val snapshot = SchedulerSnapshot.create("s", "p", 0)
        snapshot.budget.bootId = "boot-1"
        assertTrue(engine.ensureBudgetDay(snapshot, nowWallMs = 1_000L, nowElapsedMs = 1_000L, localDayKey = "20261227", bootId = "boot-1"))
        engine.chargeBudget(snapshot, 100L)
        assertEquals(4_196L, snapshot.budget.usedBytes)
        assertTrue(engine.canAfford(snapshot, quotaLimited = true, dailyBudgetMb = 1, reserveBytes = 1_000L, nowWallMs = 2_000L, nowElapsedMs = 2_000L, localDayKey = "20261227", bootId = "boot-1"))
        assertFalse(engine.canAfford(snapshot, quotaLimited = true, dailyBudgetMb = 0, reserveBytes = 1L, nowWallMs = 2_000L, nowElapsedMs = 2_000L, localDayKey = "20261227", bootId = "boot-1"))
        assertTrue(engine.canAfford(snapshot, quotaLimited = false, dailyBudgetMb = 0, reserveBytes = 999_999_999L, nowWallMs = 2_000L, nowElapsedMs = 2_000L, localDayKey = "20261227", bootId = "boot-1"))

        // Wall-clock forward jump alone (>20h) must NOT reset budget.
        assertFalse(engine.ensureBudgetDay(snapshot, nowWallMs = 1_000L + 25 * hour, nowElapsedMs = 10 * minute, localDayKey = "20261228", bootId = "boot-1"))
        assertEquals("20261227", snapshot.budget.dayKey)
        assertEquals(4_196L, snapshot.budget.usedBytes)

        // Wall-clock rollback must not grant a free reset.
        assertFalse(engine.ensureBudgetDay(snapshot, nowWallMs = 1_000L - 3 * hour, nowElapsedMs = 25 * hour, localDayKey = "20261226", bootId = "boot-1"))
        assertEquals(4_196L, snapshot.budget.usedBytes)

        // Monotonic >=20h + local date changed + forward wall -> rollover.
        assertTrue(engine.ensureBudgetDay(snapshot, nowWallMs = 1_000L + 25 * hour, nowElapsedMs = 25 * hour, localDayKey = "20261228", bootId = "boot-1"))
        assertEquals(0L, snapshot.budget.usedBytes)
        assertEquals("20261228", snapshot.budget.dayKey)
        assertFalse(engine.ensureBudgetDay(snapshot, nowWallMs = 1_000L + 25 * hour, nowElapsedMs = 25 * hour, localDayKey = "20261225", bootId = "boot-1"))

        // Reboot (new bootId, monotonic resets): keep today's used unless local date changed.
        engine.chargeBudget(snapshot, 500L)
        assertFalse(engine.ensureBudgetDay(snapshot, nowWallMs = 1_000L + 25 * hour + minute, nowElapsedMs = 5_000L, localDayKey = "20261228", bootId = "boot-2"))
        assertEquals(4_596L, snapshot.budget.usedBytes)
        assertEquals("boot-2", snapshot.budget.bootId)
        // Reboot into a new local day resets the byte counter.
        assertTrue(engine.ensureBudgetDay(snapshot, nowWallMs = 1_000L + 49 * hour, nowElapsedMs = 5_000L, localDayKey = "20261229", bootId = "boot-3"))
        assertEquals(0L, snapshot.budget.usedBytes)
        assertEquals("20261229", snapshot.budget.dayKey)

        // Reserve constants available in policy.
        val p = SchedulerPolicy(relativeTop8Enabled = false)
        assertEquals(8_192L, p.latencyReserveBytes)
        assertEquals(2 * (256_000L + 4_096L), p.routineReserveBytes)
        assertEquals(1_048_576L + 4_096L, p.confirmReserveBytes)
        assertEquals(16 * 4_096L, p.screenReserveBytes)
    }

    @Test
    fun diagnosticsJsonlProtectsHeadersSanitizesTextAndRedactsEndpoints() {
        val lines = ArrayList<String>()
        val sink = JsonlDiagnosticsSink(writeLine = { lines.add(it) }, redactEndpoints = true, clock = { 123L })
        sink.emit(
            schema = "probe-samples/1",
            event = "probe_sample",
            fields = mapOf(
                "v" to 99,
                "schema" to "evil",
                "event" to "overwrite",
                "ts" to 456,
                "nodeName" to "CF移动优选16",
                "endpoint" to "104.26.15.101:443",
                "errorMessage" to "failed https://user:pass@secret.example/sub?token=abc&x=1 retry token=xyz",
                "url" to "https://secret.example/sub?token=abc",
                "token" to "abc",
                "uuid" to "u",
                "nested" to mapOf("password" to "p", "speedMbps" to 9.7),
            ),
        )
        assertEquals(1, lines.size)
        val line = lines.single()
        assertFalse(line.contains("\n"))
        assertFalse(line.contains("secret.example"))
        assertFalse(line.contains("token=abc"))
        assertFalse(line.contains("CF移动优选16"))
        assertFalse(line.contains("104.26.15.101"))
        val parsed = SimpleJson.parseObject(line)!!
        assertEquals(1L, parsed["v"])
        assertEquals("probe-samples/1", parsed["schema"])
        assertEquals("probe_sample", parsed["event"])
        assertEquals(123L, parsed["ts"])
        assertTrue(parsed["endpoint"].toString().startsWith("redacted:"))
        assertTrue(parsed["errorMessage"].toString().contains("<url>"))
        assertTrue(parsed["errorMessage"].toString().contains("token=<redacted>"))
        assertNull(parsed["url"])
        assertNull(parsed["token"])
        val nested = parsed["nested"] as Map<*, *>
        assertNull(nested["password"])
        assertEquals(9.7, (nested["speedMbps"] as Number).toDouble(), 1e-6)

        // Special characters stay parseable and single-line.
        lines.clear()
        sink.emit("scheduler/1", "slot_event", mapOf("reason" to "quote\" back\\slash\nnewline\u0001ctrl"))
        val special = SimpleJson.parseObject(lines.single())!!
        assertEquals("slot_event", special["event"])
        assertTrue(special["reason"].toString().contains("quote\" back\\slash\nnewline"))
    }
}
