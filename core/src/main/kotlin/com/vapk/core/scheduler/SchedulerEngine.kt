package com.vapk.core.scheduler

import com.vapk.core.config.AppDefaults
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode
import com.vapk.core.scoring.ScoringEngine
import kotlin.math.max
import kotlin.math.min

/**
 * Pure stateful scheduler rules shared by Android and Windows. Platform adapters own timers,
 * probe core transport, persistence and UI; this class owns queue/budget/scoring/switch rules.
 */
class SchedulerEngine(private val policy: SchedulerPolicy = SchedulerPolicy()) {

    private val switchPolicy = IncrementalSwitchPolicy(policy)

    fun selectCandidatesForScreening(
        snapshot: SchedulerSnapshot,
        catalogNodes: List<ProxyNode>,
        nowMs: Long,
        limit: Int = policy.batchFetchMaxNodes,
        forceRefresh: Boolean = false,
    ): List<ProxyNode> {
        val activeKey = snapshot.activeNodeKey
        if (forceRefresh) {
            // Manual refresh must always update from the freshly fetched catalog even when every
            // node still has a fresh score inside the sample TTL. Keep merged catalog order
            // (protected nodes, then freshly fetched nodes, then historical) and move the active
            // node last so other nodes get screened first.
            return catalogNodes
                .sortedBy { if (it.uniqueKey() == activeKey) 1 else 0 }
                .take(limit.coerceAtLeast(1))
        }
        return catalogNodes
            .asSequence()
            .filter { it.uniqueKey() != activeKey }
            .filter { it.uniqueKey() !in snapshot.screenedPending }
            .filter { node ->
                val c = snapshot.candidates[node.uniqueKey()]
                if (c == null) return@filter true
                if (policy.relativeTop8Enabled) {
                    val fresh = freshValidRoutineSample(c, nowMs) != null
                    if (fresh) return@filter false
                    val legacyFallback = c.source == NodeSource.SEED ||
                        c.source == NodeSource.LEGACY ||
                        c.source == NodeSource.HISTORICAL
                    if (legacyFallback) return@filter true
                    c.lastTestedAtMs <= 0L || nowMs - c.lastTestedAtMs >= policy.nodeSampleTtlMs
                } else {
                    c.lastTestedAtMs <= 0L || nowMs - c.lastTestedAtMs >= policy.nodeSampleTtlMs
                }
            }
            .sortedWith(
                compareBy<ProxyNode> { snapshot.candidates[it.uniqueKey()]?.lastScreenedAtMs ?: 0L }
                    .thenBy { stableHash(it.uniqueKey()) }
                    .thenBy { it.uniqueKey() }
            )
            .take(limit.coerceAtLeast(1))
            .toList()
    }

    /**
     * Drops accumulated candidate states outside CandidateScope. Historical endpoints from
     * rotated subscriptions are not used for scheduling once they leave scope; keep only the
     * most recently tested ones (bounded by [SchedulerPolicy.historicalCandidatesMax]) so the
     * snapshot and node list do not grow without bound. Returns the number of removed states.
     */
    fun pruneHistoricalCandidates(
        snapshot: SchedulerSnapshot,
        scopeKeys: Set<String>,
        maxHistorical: Int = policy.historicalCandidatesMax,
    ): Int {
        val keep = HashSet<String>(scopeKeys)
        keep.addAll(snapshot.latestFetchedKeys)
        keep.addAll(snapshot.admittedKeys)
        keep.addAll(snapshot.screenedPending)
        snapshot.inFlight?.nodeKey?.let { keep.add(it) }
        snapshot.pendingRelativeRecheck.forEach { keep.add(it.nodeKey) }
        listOfNotNull(
            snapshot.activeNodeKey,
            snapshot.manualNodeKey,
            snapshot.autoSelectedNodeKey,
            snapshot.lastGoodNodeKey,
        ).forEach { keep.add(it) }
        val historical = snapshot.candidates.values.filter { it.nodeKey !in keep }
        if (historical.isEmpty()) return 0
        val limit = maxHistorical.coerceAtLeast(0)
        val keptHistorical = historical.asSequence()
            .filter { it.lastTestedAtMs > 0L || it.lastDecisionAtMs > 0L }
            .sortedWith(
                compareByDescending<NodeCandidateState> { maxOf(it.lastTestedAtMs, it.lastDecisionAtMs) }
                    .thenBy { it.nodeKey },
            )
            .take(limit)
            .map { it.nodeKey }
            .toHashSet()
        val before = snapshot.candidates.size
        snapshot.candidates.keys.removeAll { it !in keep && it !in keptHistorical }
        return before - snapshot.candidates.size
    }

    /** Removes pending/admitted keys outside CandidateScope and re-syncs admittedInCycle. */
    fun pruneOutOfScopeQueues(
        snapshot: SchedulerSnapshot,
        scopeKeys: Set<String>,
    ): OutOfScopePruneResult {
        val droppedPending = snapshot.screenedPending.count { it !in scopeKeys }
        if (droppedPending > 0) {
            snapshot.screenedPending.removeAll { it !in scopeKeys }
        }
        val droppedAdmitted = snapshot.admittedKeys.count { it !in scopeKeys }
        if (droppedAdmitted > 0) {
            snapshot.admittedKeys.removeAll { it !in scopeKeys }
        }
        for (c in snapshot.candidates.values) {
            c.admittedInCycle = c.nodeKey in snapshot.admittedKeys
        }
        return OutOfScopePruneResult(
            droppedPending = droppedPending,
            droppedAdmitted = droppedAdmitted,
        )
    }

    fun applyScreening(
        snapshot: SchedulerSnapshot,
        nodes: List<ProxyNode>,
        latenciesMs: Map<String, Long?>,
        nowMs: Long,
        prioritizeFreshKeys: Set<String> = emptySet(),
        scopeKeys: Set<String>? = null,
    ): ScreeningResult {
        val prune = scopeKeys?.let { pruneOutOfScopeQueues(snapshot, it) }
        val droppedPending = prune?.droppedPending ?: 0
        val droppedAdmitted = prune?.droppedAdmitted ?: 0
        fun finalize(result: ScreeningResult): ScreeningResult {
            val inScopePending = if (scopeKeys == null) {
                snapshot.screenedPending.size
            } else {
                snapshot.screenedPending.count { it in scopeKeys }
            }
            val inScopeAdmitted = if (scopeKeys == null) {
                snapshot.admittedKeys.size
            } else {
                snapshot.admittedKeys.count { it in scopeKeys }
            }
            val admittedInScope = if (scopeKeys == null) {
                true
            } else {
                snapshot.admittedKeys.all { it in scopeKeys }
            }
            return result.copy(
                candidateScopeSize = scopeKeys?.size ?: 0,
                inScopePending = inScopePending,
                inScopeAdmitted = inScopeAdmitted,
                admittedInScope = admittedInScope,
                droppedOutOfScopePending = droppedPending,
                droppedOutOfScopeAdmitted = droppedAdmitted,
            )
        }
        val scopedNodes = if (scopeKeys == null) nodes else nodes.filter { it.uniqueKey() in scopeKeys }
        if (scopedNodes.isEmpty()) {
            return finalize(
                ScreeningResult(emptyList(), emptyList(), emptyMap(), emptyList(), emptyList(), emptyList(), null)
            )
        }
        val byKey = scopedNodes.associateBy { it.uniqueKey() }
        val timedOut = scopedNodes.map { it.uniqueKey() }.filter { latenciesMs[it] == null || latenciesMs[it]!! < 0L }
        val valid = latenciesMs.entries
            .filter { it.key in byKey && it.value != null && it.value!! >= 0L }
            .map { it.key to it.value!! }
        if (valid.isEmpty()) {
            return finalize(
                ScreeningResult(emptyList(), emptyList(), emptyMap(), timedOut, emptyList(), emptyList(), null)
            )
        }
        val sortedValid = valid.sortedWith(compareBy<Pair<String, Long>> { it.second }.thenBy { it.first })
        val median = medianLong(sortedValid.map { it.second }) ?: 0L
        val threshold = max(3000L, median * 3L)
        var accepted = sortedValid.filter { it.second <= threshold }
        val minKeep = min(8, sortedValid.size)
        if (accepted.size < minKeep) accepted = sortedValid.take(minKeep)
        val qualified = accepted.map { it.first to it.second }
        val qualifiedKeys = qualified.map { it.first }
        val qualifiedMap = qualified.toMap()
        val rejected = valid.filter { it.first !in qualifiedMap }.map { it.first }

        val prioritize = prioritizeFreshKeys.isNotEmpty()
        val freshQualified = if (prioritize) {
            qualified.filter {
                it.first in prioritizeFreshKeys &&
                    it.first != snapshot.activeNodeKey &&
                    (scopeKeys == null || it.first in scopeKeys)
            }
        } else emptyList()
        val freshSet = freshQualified.map { it.first }.toSet()
        val protectedKeys = setOfNotNull(snapshot.activeNodeKey, snapshot.inFlight?.nodeKey)
        val evictedKeys = ArrayList<String>()
        val pending = snapshot.screenedPending
        if (prioritize) {
            // Newly fetched subscription nodes take priority over stale pending entries. Existing
            // fresh keys keep their place; when the queue is full the oldest non-fresh, non-active
            // pending entries are replaced so fresh nodes can never be dropped on overflow.
            val oldPending = pending.filter {
                it !in freshSet && (scopeKeys == null || it in scopeKeys)
            }.sortedWith(
                compareBy<String> { snapshot.candidates[it]?.lastScreenedAtMs ?: 0L }
                    .thenBy { snapshot.candidates[it]?.screenedLatencyMs ?: Long.MAX_VALUE }
                    .thenBy { it }
            )
            val protectedOld = oldPending.filter { it in protectedKeys }
            val evictableOld = oldPending.filter { it !in protectedKeys }
            val freshKeys = freshQualified.map { it.first }.filter { it !in protectedOld }
            val inFlightFresh = snapshot.inFlight?.nodeKey?.takeIf { it in freshKeys }
            val orderedFresh = listOfNotNull(inFlightFresh) + freshKeys.filter { it != inFlightFresh }
            val maxFresh = (policy.screenedPendingMax - protectedOld.size - (if (inFlightFresh != null) 1 else 0))
                .coerceAtLeast(0)
            val freshOrderAll = (listOfNotNull(inFlightFresh) + orderedFresh.drop(if (inFlightFresh != null) 1 else 0))
                .take((if (inFlightFresh != null) 1 else 0) + maxFresh)
            val maxOld = (policy.screenedPendingMax - freshOrderAll.size - protectedOld.size).coerceAtLeast(0)
            val keepOld = protectedOld + evictableOld.take(maxOld)
            evictedKeys.addAll(evictableOld.drop(maxOld))
            pending.clear()
            pending.addAll(freshOrderAll)
            pending.addAll(keepOld)
            if (pending.size > policy.screenedPendingMax) {
                val dropped = pending.drop(policy.screenedPendingMax)
                evictedKeys.addAll(dropped)
                pending.subList(policy.screenedPendingMax, pending.size).clear()
            }
            for (victim in evictedKeys) {
                snapshot.admittedKeys.remove(victim)
                snapshot.candidates[victim]?.admittedInCycle = false
            }
        }

        val capacity = (policy.screenedPendingMax - pending.size).coerceAtLeast(0)
        val toAdd = if (prioritize) {
            // Fresh qualified keys were already arranged above; only non-fresh qualified nodes may
            // fill any remaining slots, in latency order.
            qualified.filter { it.first !in freshSet && it.first !in pending }.take(capacity)
        } else {
            qualified.take(capacity)
        }
        val overflow = if (prioritize) {
            qualified.filter { it.first !in freshSet && it.first !in pending && it !in toAdd }.map { it.first }
        } else {
            qualified.drop(capacity).map { it.first }
        }
        val allNew = if (prioritize) {
            freshQualified.filter { it.first in pending } + toAdd
        } else toAdd
        for ((key, latency) in allNew) {
            val node = byKey[key] ?: continue
            val existing = snapshot.candidates[key]
            if (existing == null) {
                snapshot.candidates[key] = NodeCandidateState(
                    node = node,
                    source = NodeSource.SCREENED_PENDING,
                    screenedLatencyMs = latency,
                    lastScreenedAtMs = nowMs,
                )
            } else {
                existing.screenedLatencyMs = latency
                existing.lastScreenedAtMs = nowMs
            }
            if (key !in pending) pending.add(key)
        }
        // Overflow nodes never preempt admitted pending; record their screening timestamp so
        // callers can persist it back to the catalog for fair rotation.
        for (key in overflow) {
            val existing = snapshot.candidates[key]
            if (existing != null && key !in pending) {
                existing.lastScreenedAtMs = nowMs
            }
        }
        if (prioritize) {
            val freshOrder = freshQualified.map { it.first }.filter { it in pending }
            val rest = pending.filter { it !in freshOrder }.sortedWith(
                compareBy<String> { snapshot.candidates[it]?.lastScreenedAtMs ?: 0L }
                    .thenBy { snapshot.candidates[it]?.screenedLatencyMs ?: Long.MAX_VALUE }
                    .thenBy { it }
            )
            pending.clear()
            pending.addAll(freshOrder)
            pending.addAll(rest)
            // Put fresh qualified nodes at the front of the rolling test queue while keeping the
            // queue bounded by newQueueMax.
            val freshAdmitted = freshOrder.filter { it !in protectedKeys }.take(policy.newQueueMax)
            val oldAdmitted = snapshot.admittedKeys.filter {
                it in pending && it !in freshAdmitted && it !in protectedKeys &&
                    (scopeKeys == null || it in scopeKeys)
            }
            snapshot.admittedKeys = LinkedHashSet<String>().apply {
                addAll(freshAdmitted)
                addAll(oldAdmitted)
            }.take(policy.newQueueMax).toMutableList()
            for (c in snapshot.candidates.values) {
                c.admittedInCycle = c.nodeKey in snapshot.admittedKeys
            }
        } else {
            pending.sortWith(
                compareBy<String> { snapshot.candidates[it]?.lastScreenedAtMs ?: 0L }
                    .thenBy { snapshot.candidates[it]?.screenedLatencyMs ?: Long.MAX_VALUE }
                    .thenBy { it }
            )
        }
        snapshot.lastUpdatedAtMs = nowMs
        val admittedReport = if (prioritize) {
            freshQualified.map { it.first }.filter { it in snapshot.admittedKeys }
        } else {
            toAdd.map { it.first }
        }
        return finalize(
            ScreeningResult(
                keptKeys = qualifiedKeys,
                admittedKeys = admittedReport,
                keptLatencyMs = qualifiedMap,
                timedOutKeys = timedOut,
                rejectedByLatencyKeys = rejected,
                overflowKeys = overflow,
                medianLatencyMs = median,
                evictedKeys = evictedKeys,
            )
        )
    }

    fun promoteNewQueue(
        snapshot: SchedulerSnapshot,
        activeNodeKey: String?,
        nowMs: Long,
        scopeKeys: Set<String>? = null,
    ): List<String> {
        if (scopeKeys != null) pruneOutOfScopeQueues(snapshot, scopeKeys)
        val active = activeNodeKey
        if (active != null) {
            snapshot.admittedKeys.remove(active)
            snapshot.candidates[active]?.admittedInCycle = false
        }
        val alive = snapshot.admittedKeys.filter { key ->
            key != active &&
                (scopeKeys == null || key in scopeKeys) &&
                key in snapshot.screenedPending &&
                snapshot.candidates[key]?.let { !it.isQuarantined(nowMs) } == true
        }.toMutableList()
        if (alive.size <= policy.newQueueLowWater) {
            for (key in snapshot.screenedPending) {
                if (alive.size >= policy.newQueueMax) break
                if (key in alive || key == active) continue
                if (scopeKeys != null && key !in scopeKeys) continue
                val c = snapshot.candidates[key] ?: continue
                if (c.isQuarantined(nowMs)) continue
                alive.add(key)
            }
        }
        val aliveSet = alive.toSet()
        for ((key, c) in snapshot.candidates) {
            c.admittedInCycle = key in aliveSet
        }
        snapshot.admittedKeys = alive
        return alive.toList()
    }

    fun planNextSlot(
        snapshot: SchedulerSnapshot,
        activeNodeKey: String?,
        nowMs: Long,
        isConnected: Boolean,
        isMetered: Boolean,
        isRoaming: Boolean,
        jitterMs: Long = 0L,
        scopeKeys: Set<String>? = null,
    ): SlotPlan? {
        if (!isConnected) return null
        if (isRoaming) {
            if (snapshot.state != SchedulerState.PAUSED) {
                snapshot.state = SchedulerState.PAUSED
                snapshot.holdReason = HoldReason.ROAMING_LIMIT
                snapshot.lastUpdatedAtMs = nowMs
            }
            return null
        }
        if (snapshot.state == SchedulerState.PAUSED) return null
        if (snapshot.inFlight != null) return null
        if (snapshot.nextSlotDueAtMs > 0L && nowMs < snapshot.nextSlotDueAtMs) return null
        if (snapshot.state !in setOf(
                SchedulerState.PROBING,
                SchedulerState.WARMUP,
                SchedulerState.IDLE_NO_CANDIDATES,
                SchedulerState.IDLE,
            )
        ) {
            return null
        }
        val liveActive = activeNodeKey ?: snapshot.activeNodeKey
        val relativeScope = if (policy.relativeTop8Enabled) scopeKeys else null
        fun inScope(key: String): Boolean = relativeScope == null || key in relativeScope
        promoteNewQueue(snapshot, activeNodeKey, nowMs, relativeScope)
        val newKey = snapshot.admittedKeys.firstOrNull { key ->
            key != liveActive &&
                inScope(key) &&
                key in snapshot.screenedPending &&
                snapshot.candidates[key]?.let {
                    !it.isQuarantined(nowMs) && (!policy.relativeTop8Enabled || it.retestAfterMs <= nowMs)
                } == true
        }

        val quarantineCandidates = snapshot.candidates.values
            .filter {
                it.nodeKey != liveActive && inScope(it.nodeKey) &&
                    it.quarantineRetestDue(nowMs) && it.retestAfterMs <= nowMs
            }
        val lowSuspectCandidates = snapshot.candidates.values
            .filter { c ->
                c.nodeKey != liveActive &&
                    inScope(c.nodeKey) &&
                    (c.lowSuspect || c.failStreak > 0) &&
                    !c.isQuarantined(nowMs) &&
                    !c.admittedInCycle &&
                    c.retestAfterMs <= nowMs &&
                    c.lastTestedAtMs > 0L
            }
        val overdueRetest = snapshot.candidates.values
            .filter { c ->
                c.nodeKey != liveActive &&
                    inScope(c.nodeKey) &&
                    !c.isQuarantined(nowMs) &&
                    !c.admittedInCycle &&
                    c.retestAfterMs <= nowMs &&
                    c.lastTestedAtMs > 0L &&
                    nowMs - c.lastTestedAtMs >= policy.maxRetestAgeMs
            }
            .minByOrNull { it.lastTestedAtMs }
        val retestCandidate = quarantineCandidates.minByOrNull { it.quarantineUntilMs }
            ?: lowSuspectCandidates.maxByOrNull { it.lastTestedAtMs }
            ?: overdueRetest
            ?: snapshot.candidates.values
                .filter { c ->
                    c.nodeKey != liveActive &&
                        inScope(c.nodeKey) &&
                        !c.isQuarantined(nowMs) &&
                        !c.admittedInCycle &&
                        c.retestAfterMs <= nowMs &&
                        c.lastTestedAtMs > 0L &&
                        nowMs - c.lastTestedAtMs >= policy.nodeSampleTtlMs
                }
                .minByOrNull { it.lastTestedAtMs }

        val reserveRetestSlot = policy.retestReserveDenominator > 0 &&
            snapshot.slotCounter % policy.retestReserveDenominator.toLong() == (policy.retestReserveDenominator - 1).toLong()
        // Relative Top 8 recheck candidates explicitly marked by calibration/pending recheck are
        // prioritized for the next free slot without faking a CONFIRM in a closed slot.
        val recheckCandidate = if (policy.relativeTop8Enabled) {
            snapshot.candidates.values
                .filter { c ->
                    val duePriority = c.recheckPriority ||
                        c.retestReason == RetestReason.RELATIVE_RECHECK ||
                        c.retestReason == RetestReason.CONFIRM_FAILED
                    c.nodeKey != liveActive &&
                        inScope(c.nodeKey) &&
                        c.quarantineUntilMs == 0L &&
                        !c.isQuarantined(nowMs) &&
                        c.retestAfterMs <= nowMs &&
                        duePriority &&
                        freshValidRoutineSample(c, nowMs) != null
                }
                .minByOrNull { it.lastTestedAtMs }
        } else null
        // When a fresh queue exists, only the periodic reserve slot (or an empty new queue) may
        // run retests (quarantine retry first). Otherwise overdue/low-suspect retests could
        // permanently starve newly admitted nodes. When no new node is pending, retests use every
        // slot as before.
        val useRetest = retestCandidate != null && (newKey == null || reserveRetestSlot)
        val chosen = when {
            recheckCandidate != null -> recheckCandidate
            useRetest -> retestCandidate
            else -> newKey?.let { snapshot.candidates[it] } ?: retestCandidate
        }
        if (chosen == null) {
            snapshot.state = SchedulerState.IDLE_NO_CANDIDATES
            snapshot.lastUpdatedAtMs = nowMs
            return null
        }
        val role = when {
            chosen.quarantineRetestDue(nowMs) -> SlotRole.QUARANTINE_RETRY
            policy.relativeTop8Enabled &&
                (chosen.recheckPriority ||
                    chosen.retestReason == RetestReason.RELATIVE_RECHECK ||
                    chosen.retestReason == RetestReason.CONFIRM_FAILED) -> SlotRole.RETEST
            chosen.admittedInCycle -> SlotRole.NEW
            else -> SlotRole.RETEST
        }
        val interval = slotIntervalFor(snapshot, isMetered)
        val token = snapshot.slotCounter + 1L
        val slotId = "${snapshot.profileId.take(8)}-${token}"
        val slot = InFlightSlot(
            slotId = slotId,
            nodeKey = chosen.nodeKey,
            token = token,
            kind = SampleKind.ROUTINE,
            role = role,
            startedAtMs = nowMs,
            generation = snapshot.profileGeneration,
            slotIntervalMs = interval,
            isNewQueue = chosen.admittedInCycle,
        )
        snapshot.slotCounter = token
        snapshot.lastSlotStartedAtMs = nowMs
        snapshot.inFlight = slot
        snapshot.state = if (snapshot.warmupSlotsRemaining > 0) SchedulerState.WARMUP else SchedulerState.PROBING
        snapshot.lastUpdatedAtMs = nowMs
        // jitter is applied when the slot completes in computeNextDue.
        return SlotPlan(
            slotId = slotId,
            nodeKey = chosen.nodeKey,
            nodeName = chosen.node.name,
            role = role,
            kind = SampleKind.ROUTINE,
            token = token,
            startedAtMs = nowMs,
            slotIntervalMs = interval,
        )
    }

    fun recordSample(
        snapshot: SchedulerSnapshot,
        sample: NodeSample,
        nowMs: Long,
        nowElapsedMs: Long,
        jitterMs: Long = 0L,
        canAffordConfirm: Boolean = true,
        currentHealthy: Boolean = true,
        autoSelect: Boolean = true,
        allowActiveCalibration: Boolean = policy.allowActiveCalibration,
        scopeKeys: Set<String>? = null,
    ): SampleCommitResult {
        val slot = snapshot.inFlight
        val staleReason: String? = when {
            sample.subscriptionId != snapshot.subscriptionId -> "subscription mismatch"
            sample.profileId != snapshot.profileId -> "profile mismatch"
            slot == null -> "no active slot"
            slot.slotId != sample.slotId -> "slot mismatch"
            slot.nodeKey != sample.nodeKey -> "slot node mismatch"
            sample.slotToken != slot.token -> "slot token mismatch"
            sample.generation != slot.generation || sample.generation != snapshot.profileGeneration -> "generation mismatch"
            sample.configVersion != snapshot.configVersion -> "config version mismatch"
            else -> null
        }
        if (staleReason != null) {
            val activeSlot = snapshot.inFlight
            if (activeSlot != null && sample.slotId == activeSlot.slotId) {
                val terminal = sample.slotToken != activeSlot.token ||
                    sample.generation != snapshot.profileGeneration ||
                    sample.configVersion != snapshot.configVersion ||
                    activeSlot.generation != snapshot.profileGeneration
                if (terminal) finishSlot(snapshot, activeSlot, nowMs, jitterMs)
            }
            return SampleCommitResult(
                committed = false,
                updated = false,
                discarded = true,
                nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                reason = "DISCARDED_STALE: $staleReason",
            )
        }
        val liveSlot = slot!!
        val candidate = snapshot.candidates[sample.nodeKey]
        if (candidate == null) {
            finishSlot(snapshot, liveSlot, nowMs, jitterMs)
            return SampleCommitResult(
                committed = false,
                updated = false,
                discarded = true,
                nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                reason = "DISCARDED_STALE: unknown candidate",
            )
        }
        if (sample.outcome != SampleOutcome.COMMITTED) {
            finishSlot(snapshot, liveSlot, nowMs, jitterMs)
            return SampleCommitResult(
                committed = false,
                updated = false,
                discarded = true,
                nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                reason = "discarded:${sample.outcome}",
            )
        }

        // DEEP diagnostics and (unless enabled) active calibration never touch candidate scores,
        // test age, streaks or queues.
        if (sample.testKind == SampleKind.DEEP_DIAGNOSTIC) {
            finishSlot(snapshot, liveSlot, nowMs, jitterMs)
            return SampleCommitResult(
                committed = true,
                updated = false,
                nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                reason = "deep diagnostic sample not scored",
            )
        }
        if (sample.testKind == SampleKind.ACTIVE_CALIBRATION) {
            val calibrationAllowed = if (policy.relativeTop8Enabled) {
                policy.activeAutoCalibrationEnabled
            } else {
                allowActiveCalibration
            }
            if (!calibrationAllowed) {
                finishSlot(snapshot, liveSlot, nowMs, jitterMs)
                return SampleCommitResult(
                    committed = false,
                    updated = false,
                    nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                    reason = "active calibration disabled",
                )
            }
        }
        // CONFIRM only valid after the same slot's ROUTINE committed and is awaiting confirm.
        if (sample.testKind == SampleKind.ACTIVE_CALIBRATION && policy.relativeTop8Enabled) {
            if (sample.downloadSuccess && sample.nodeKey == snapshot.activeNodeKey) {
                updateActiveRef(snapshot, sample.speedMbps, nowMs, ActiveRefSource.CALIBRATION)
            }
            finishSlot(snapshot, liveSlot, nowMs, jitterMs)
            return SampleCommitResult(
                committed = true,
                updated = sample.downloadSuccess,
                nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                reason = "active calibration committed (relative)",
            )
        }
        if (sample.testKind == SampleKind.CONFIRM && !liveSlot.routineAwaitingConfirm) {
            finishSlot(snapshot, liveSlot, nowMs, jitterMs)
            return SampleCommitResult(
                committed = false,
                updated = false,
                discarded = true,
                nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                reason = "DISCARDED_STALE: CONFIRM without routine stage",
            )
        }
        if (sample.testKind == SampleKind.ROUTINE && liveSlot.routineCommitted) {
            finishSlot(snapshot, liveSlot, nowMs, jitterMs)
            return SampleCommitResult(
                committed = false,
                updated = false,
                discarded = true,
                nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                reason = "DISCARDED_STALE: duplicate routine for slot",
            )
        }
        if (sample.environment != SampleEnvironment.OK) {
            candidate.recentOutcomes.add(AttemptOutcome.DEGRADED)
            candidate.recentOutcomes = candidate.recentOutcomes.takeLast(policy.recentOutcomesWindow).toMutableList()
            if (policy.relativeTop8Enabled && sample.testKind == SampleKind.CONFIRM) {
                markConfirmFailure(candidate, nowMs, "confirm_invalid")
            }
            refreshCandidateQuality(candidate, nowMs)
            finishSlot(snapshot, liveSlot, nowMs, jitterMs)
            return SampleCommitResult(
                committed = true,
                updated = false,
                degraded = true,
                nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                reason = "environment degraded; sample not scored",
            )
        }

        if (sample.testKind == SampleKind.ROUTINE || sample.testKind == SampleKind.CONFIRM) {
            val ok = sample.downloadSuccess
            val ignorableFailure = sample.errorClass == ErrorClass.CANCELLED ||
                sample.errorClass == ErrorClass.PROBE_CORE_START_FAIL
            val baselineMbps = environmentBaselineMbps(
                snapshot,
                nowMs = nowMs,
                updatedNodeKey = sample.nodeKey,
                updatedSpeedMbps = if (ok) sample.speedMbps else 0.0,
            )
            if (ok) {
                commitSuccess(candidate, sample, liveSlot, nowMs, nowElapsedMs, baselineMbps)
            } else {
                candidate.recentOutcomes.add(if (ignorableFailure) AttemptOutcome.DEGRADED else AttemptOutcome.FAILED)
                candidate.recentOutcomes = candidate.recentOutcomes.takeLast(policy.recentOutcomesWindow).toMutableList()
                candidate.provisional = false
                if (!ignorableFailure) {
                    candidate.lastTestedAtMs = nowMs
                    candidate.lastTestedElapsedMs = nowElapsedMs
                    // Any definitive ROUTINE/CONFIRM failure invalidates earlier CONFIRM evidence;
                    // stale confirm scores must not authorize a switch after a failed probe.
                    candidate.confirmSpeedMbps = null
                    candidate.confirmScore = null
                    candidate.confirmEligible = false
                    candidate.retestAfterMs = 0L
                    candidate.lastDecisionAtMs = nowMs
                    candidate.lastDecisionKind = sample.testKind
                    candidate.lastDecisionSpeedMbps = 0.0
                    candidate.lastDecisionScore = 0.0
                    candidate.lastScore = 0.0
                    candidate.lastEligible = false
                    candidate.lastLabel = ""
                    candidate.lastStable = false
                    if (candidate.failStreakSlots.addDistinct(liveSlot.slotId)) candidate.failStreak += 1
                    if (candidate.failStreak >= policy.lowSpeedStreakDemote) {
                        quarantine(candidate, nowMs, "probe_failure")
                        candidate.failStreak = 0
                        candidate.failStreakSlots.clear()
                    }
                }
                if (policy.relativeTop8Enabled && sample.testKind == SampleKind.CONFIRM) {
                    markConfirmFailure(candidate, nowMs, "confirm_failed")
                }
                refreshCandidateQuality(candidate, nowMs)
            }
            if (sample.testKind == SampleKind.ROUTINE) {
                if (!ignorableFailure) removeTestedFromQueues(snapshot, sample.nodeKey)
                if (ok && policy.relativeTop8Enabled && sample.nodeKey == snapshot.activeNodeKey) {
                    updateActiveRef(
                        snapshot = snapshot,
                        speedMbps = sample.speedMbps,
                        measuredAtMs = nowMs,
                        source = ActiveRefSource.ROUTINE,
                    )
                }
                val trigger = if (ok && sample.downloadSuccess) {
                    confirmTrigger(
                        snapshot, candidate, nowMs, canAffordConfirm,
                        currentHealthy = currentHealthy,
                        autoSelect = autoSelect,
                        scopeKeys = scopeKeys,
                    )
                } else null
                if (policy.relativeTop8Enabled && trigger != null &&
                    !trigger.requestConfirm && trigger.decisionCode == DecisionCode.REJECT_ACTIVE_REF_STALE
                ) {
                    enqueuePendingRelativeRecheck(snapshot, candidate, "ACTIVE_REF_STALE", nowMs)
                }
                if (trigger != null && trigger.requestConfirm) {
                    // Keep the slot open for same-slot CONFIRM; do not compute next due yet.
                    snapshot.inFlight = liveSlot.copy(
                        kind = SampleKind.CONFIRM,
                        routineCommitted = true,
                        routineAwaitingConfirm = true,
                    )
                    snapshot.lastUpdatedAtMs = nowMs
                    return SampleCommitResult(
                        committed = true,
                        updated = true,
                        confirmTrigger = trigger,
                        awaitingConfirm = true,
                        nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                        reason = "routine committed; awaiting CONFIRM",
                    )
                }
                finishSlot(snapshot, liveSlot, nowMs, jitterMs)
                return SampleCommitResult(
                    committed = true,
                    updated = true,
                    confirmTrigger = trigger,
                    awaitingConfirm = false,
                    nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                    reason = if (ok) "routine committed" else "routine failure committed",
                )
            } else {
                if (ok && policy.relativeTop8Enabled) {
                    val degraded = degradedMode(snapshot, nowMs, scopeKeys)
                    val confirmLatency = candidate.validSamples
                        .lastOrNull { it.testKind == SampleKind.CONFIRM && it.validSample }?.latencyMs
                        ?: sample.latencyMs
                    val maxLatency = if (degraded) policy.degradedMaxLatencyMs else policy.qualityMaxLatencyMs
                    val candidateQuality = isQualityUsable(candidate, nowMs) ||
                        (degraded && isDegradedUsable(candidate, nowMs))
                    val attempts = candidate.recentOutcomes.filter { it != AttemptOutcome.DEGRADED }
                    val lastTwoCommitted = attempts.size >= 2 &&
                        attempts.takeLast(2).all { it == AttemptOutcome.COMMITTED }
                    val confirmValid = candidate.confirmSpeedMbps != null && candidate.confirmScore != null
                    val switchQualityRule = candidate.successRateRecent >= policy.qualitySwitchMinSuccessRate ||
                        (lastTwoCommitted && candidate.lastStable && candidate.failStreak == 0 && confirmValid)
                    val confirmQualityOk = candidateQuality &&
                        confirmLatency in 1L..maxLatency && switchQualityRule
                    if (!confirmQualityOk) {
                        markConfirmFailure(candidate, nowMs, "quality")
                    } else {
                        candidate.confirmAttempts = 0
                        candidate.confirmAttemptsFirstAtMs = 0L
                        candidate.retestAfterMs = 0L
                        candidate.retestReason = ""
                        if (sample.nodeKey == snapshot.activeNodeKey) {
                            updateActiveRef(snapshot, sample.speedMbps, nowMs, ActiveRefSource.CONFIRM)
                        }
                    }
                }
                refreshCandidateQuality(candidate, nowMs)
                finishSlot(snapshot, liveSlot, nowMs, jitterMs)
                return SampleCommitResult(
                    committed = true,
                    updated = true,
                    nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
                    reason = if (ok) "confirm committed" else "confirm failure committed",
                )
            }
        }

        // ACTIVE_CALIBRATION legacy path (relative path returned earlier without touching candidate state).
        if (sample.downloadSuccess) {
            commitSuccess(
                candidate, sample, liveSlot, nowMs, nowElapsedMs,
                environmentBaselineMbps(
                    snapshot,
                    nowMs = nowMs,
                    updatedNodeKey = sample.nodeKey,
                    updatedSpeedMbps = sample.speedMbps,
                ),
            )
        }
        finishSlot(snapshot, liveSlot, nowMs, jitterMs)
        return SampleCommitResult(
            committed = true,
            updated = sample.downloadSuccess,
            nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
            reason = "active calibration committed",
        )
    }

    /**
     * Cancelled/aborted slots must not leave previous CONFIRM evidence behind; otherwise a later
     * tick could still promote the candidate through cached-confirmed deferred switching.
     */
    fun invalidateConfirm(snapshot: SchedulerSnapshot, nodeKey: String) {
        val candidate = snapshot.candidates[nodeKey] ?: return
        candidate.confirmSpeedMbps = null
        candidate.confirmScore = null
        candidate.confirmEligible = false
        candidate.provisional = false
        candidate.retestAfterMs = 0L
        candidate.retestReason = ""
        candidate.recheckPriority = false
        candidate.validSamples.removeAll { it.testKind == SampleKind.CONFIRM }
        refreshCandidateQuality(candidate, snapshot.lastUpdatedAtMs)
        if (candidate.lastDecisionKind == SampleKind.CONFIRM) {
            candidate.lastDecisionKind = null
            candidate.lastDecisionAtMs = 0L
            candidate.lastDecisionSpeedMbps = 0.0
            candidate.lastDecisionScore = 0.0
            candidate.lastScore = 0.0
            candidate.lastEligible = false
            candidate.lastLabel = ""
            candidate.lastStable = false
        }
    }

    /** Ends an open slot (e.g. platform decided not to run CONFIRM or aborted before second stage). */
    fun completeSlot(snapshot: SchedulerSnapshot, nowMs: Long, jitterMs: Long = 0L): SampleCommitResult {
        val slot = snapshot.inFlight ?: return SampleCommitResult(false, false, reason = "no active slot")
        finishSlot(snapshot, slot, nowMs, jitterMs)
        return SampleCommitResult(
            committed = true,
            updated = false,
            nextSlotDueAtMs = snapshot.nextSlotDueAtMs,
            reason = "slot completed",
        )
    }

    /** True when a confirmed eligible candidate exists but the current node's stale score blocks it. */
    fun hasConfirmedCandidateBlockedByCurrent(
        snapshot: SchedulerSnapshot,
        activeKey: String?,
        nowMs: Long,
        autoSelect: Boolean,
        scopeKeys: Set<String>? = null,
    ): Boolean {
        if (activeKey == null) return false
        return snapshot.candidates.values.any { c ->
            if (c.nodeKey == activeKey || c.confirmScore == null || c.confirmSpeedMbps == null ||
                !c.confirmEligible || c.isQuarantined(nowMs)
            ) return@any false
            val decision = decideSwitch(snapshot, c.nodeKey, true, autoSelect, nowMs, scopeKeys)
            !decision.accepted && decision.decisionCode in setOf(
                DecisionCode.REJECT_MARGIN,
                DecisionCode.REJECT_NOT_STABLE,
                DecisionCode.REJECT_NOT_ELIGIBLE,
            )
        }
    }

    fun decideSwitch(
        snapshot: SchedulerSnapshot,
        candidateKey: String,
        currentHealthy: Boolean,
        autoSelect: Boolean,
        nowMs: Long,
        scopeKeys: Set<String>? = null,
        enqueuePendingRelativeRecheck: Boolean = true,
    ): SwitchDecision {
        val candidate = snapshot.candidates[candidateKey]
            ?: return SwitchDecision(false, DecisionCode.REJECT_NOT_ELIGIBLE, "candidate missing")
        val activeKey = snapshot.activeNodeKey
        val activeState = activeKey?.let { snapshot.candidates[it] }
        val source = when {
            activeState == null -> CurrentScoreSource.NONE
            activeState.lastDecisionAtMs > 0L && activeState.lastDecisionScore > 0.0 -> CurrentScoreSource.ACTIVE_HISTORY
            activeState.source == NodeSource.SEED -> CurrentScoreSource.SEED
            activeState.source == NodeSource.LEGACY -> CurrentScoreSource.LEGACY
            activeState.lastScore > 0.0 -> CurrentScoreSource.LEGACY
            else -> CurrentScoreSource.NONE
        }
        val ageMs = if (activeState?.lastDecisionAtMs ?: 0L > 0L) {
            (nowMs - activeState!!.lastDecisionAtMs).coerceAtLeast(0L)
        } else if (activeState?.lastTestedAtMs ?: 0L > 0L) {
            (nowMs - activeState!!.lastTestedAtMs).coerceAtLeast(0L)
        } else Long.MAX_VALUE
        val lastScore = when {
            activeState == null -> 0.0
            activeState.lastDecisionAtMs > 0L -> activeState.lastDecisionScore
            else -> activeState.lastScore
        }
        val lastSpeed = when {
            activeState == null -> 0.0
            activeState.lastDecisionAtMs > 0L -> activeState.lastDecisionSpeedMbps
            else -> activeState.lastDecisionSpeedMbps
        }
        val lastEligible = activeState?.lastEligible ?: false
        val lastStable = activeState?.lastStable ?: false
        val manualLocked = !autoSelect && snapshot.manualNodeKey != null && snapshot.manualNodeKey == activeKey
        val inDwell = (activeState?.lastSwitchSuccessAtMs ?: 0L) > 0L &&
            nowMs - activeState!!.lastSwitchSuccessAtMs < policy.minDwellMs
        val inCooldown = candidate.switchCooldownUntilMs > nowMs
        if (policy.relativeTop8Enabled) {
            val degraded = degradedMode(snapshot, nowMs, scopeKeys)
            val candidateQuality = isQualityUsable(candidate, nowMs) ||
                (degraded && isDegradedUsable(candidate, nowMs))
            val confirmSample = candidate.validSamples
                .lastOrNull { it.testKind == SampleKind.CONFIRM && it.validSample }
            val confirmCacheFresh = hasUsableConfirmCache(snapshot, candidate, nowMs)
            if (!confirmCacheFresh &&
                (candidate.confirmSpeedMbps != null || candidate.confirmScore != null || candidate.confirmEligible)
            ) {
                clearConfirmCache(candidate)
            }
            val confirmLatency = confirmSample?.latencyMs
            val maxConfirmLatency = if (degraded) policy.degradedMaxLatencyMs else policy.qualityMaxLatencyMs
            val confirmLatencyOk = confirmSample != null && confirmLatency in 1L..maxConfirmLatency
            val confirmValid = candidate.confirmSpeedMbps != null &&
                candidate.confirmScore != null && confirmCacheFresh
            val attempts = candidate.recentOutcomes.filter { it != AttemptOutcome.DEGRADED }
            val lastTwoCommitted = attempts.size >= 2 &&
                attempts.takeLast(2).all { it == AttemptOutcome.COMMITTED }
            val switchQualityRule = candidate.successRateRecent >= policy.qualitySwitchMinSuccessRate ||
                (lastTwoCommitted && candidate.lastStable && candidate.failStreak == 0 && confirmValid)
            val confirmQualityOk = candidateQuality && confirmLatencyOk && switchQualityRule
            val decision = switchPolicy.decideRelative(
                currentHealthy = currentHealthy,
                autoSelect = autoSelect,
                manualLocked = manualLocked || (!autoSelect && snapshot.manualNodeKey != null),
                inDwell = inDwell,
                inCooldown = inCooldown,
                confirmValid = confirmValid,
                confirmSpeedMbps = candidate.confirmSpeedMbps,
                confirmQualityOk = confirmQualityOk,
                temporalStable = candidate.lastStable,
                activeRefSpeedMbps = snapshot.activeRefSpeedMbps,
                activeRefMeasuredAtMs = snapshot.activeRefMeasuredAtMs,
                activeRefSource = snapshot.activeRefSource,
                nowMs = nowMs,
            )
            candidate.lastDecisionCode = decision.decisionCode.name
            if (enqueuePendingRelativeRecheck && !decision.accepted &&
                decision.decisionCode == DecisionCode.REJECT_ACTIVE_REF_STALE
            ) {
                enqueuePendingRelativeRecheck(snapshot, candidate, "ACTIVE_REF_STALE", nowMs)
            }
            return decision
        }
        val baseline = environmentBaselineMbps(snapshot, nowMs)
        return switchPolicy.decide(
            currentLastScore = lastScore,
            currentLastSpeedMbps = lastSpeed,
            scoreAgeMs = ageMs,
            source = source,
            currentHealthy = currentHealthy,
            currentLastEligible = lastEligible,
            currentLastStable = lastStable,
            candidateRoutineScore = candidate.routineScore,
            candidateRoutineEligible = candidate.routineEligible,
            candidateConfirmScore = candidate.confirmScore,
            candidateConfirmSpeedMbps = candidate.confirmSpeedMbps,
            confirmValid = candidate.confirmSpeedMbps != null && candidate.confirmScore != null,
            confirmEligible = candidate.confirmEligible,
            temporalStable = candidate.lastStable,
            manualLocked = manualLocked || !autoSelect && snapshot.manualNodeKey != null,
            autoSelect = autoSelect,
            inDwell = inDwell,
            inCooldown = inCooldown,
            lowBaselineEnvironment = baseline > 0.0 && baseline < 2.0,
            candidateQualityUsable = candidate.provisional || candidate.confirmEligible,
        )
    }

    fun recordSwitchResult(
        snapshot: SchedulerSnapshot,
        candidateKey: String,
        success: Boolean,
        nowMs: Long,
        reason: String = "auto",
    ) {
        val candidate = snapshot.candidates[candidateKey] ?: return
        if (success) {
            val oldKey = snapshot.activeNodeKey
            snapshot.activeNodeKey = candidateKey
            if (snapshot.autoSelectedNodeKey == oldKey || snapshot.autoSelectedNodeKey == null) {
                snapshot.autoSelectedNodeKey = candidateKey
            }
            snapshot.lastGoodNodeKey = candidateKey
            candidate.lastSwitchSuccessAtMs = nowMs
            candidate.lastSwitchFailureAtMs = 0L
            candidate.switchFailureCount = 0
            candidate.switchCooldownUntilMs = 0L
            candidate.retestAfterMs = 0L
            candidate.retestReason = ""
            candidate.recheckPriority = false
            if (policy.relativeTop8Enabled) {
                val speed = candidate.confirmSpeedMbps?.takeIf { it > 0.0 }
                    ?: candidate.lastDecisionSpeedMbps.takeIf { it > 0.0 }
                    ?: candidate.routineMedianSpeedMbps
                if (speed > 0.0) {
                    updateActiveRef(
                        snapshot,
                        speed,
                        nowMs,
                        if (candidate.confirmSpeedMbps != null) ActiveRefSource.CONFIRM else ActiveRefSource.ROUTINE,
                    )
                }
            }
            snapshot.admittedKeys.remove(candidateKey)
            snapshot.screenedPending.remove(candidateKey)
            candidate.admittedInCycle = false
            if (policy.warmupAccelerationEnabled) {
                snapshot.warmupSlotsRemaining = policy.warmupSlotCount
            }
            if (oldKey != null && oldKey != candidateKey) {
                snapshot.candidates[oldKey]?.let { old ->
                    old.retestAfterMs = nowMs + 15 * 60_000L
                    if (reason.contains("health", ignoreCase = true) || reason.contains("failover", ignoreCase = true)) {
                        if (!old.isQuarantined(nowMs)) {
                            old.quarantineUntilMs = max(old.quarantineUntilMs, nowMs + policy.quarantineInitialMs)
                            old.quarantineCount += 1
                            old.lastQuarantineReason = "health_failover"
                            old.lastQuarantineLowStreak = old.lowStreak
                            old.lastQuarantineFailStreak = old.failStreak
                        }
                    }
                }
                snapshot.admittedKeys.remove(oldKey)
                snapshot.screenedPending.remove(oldKey)
                snapshot.candidates[oldKey]?.admittedInCycle = false
            }
        } else {
            candidate.lastSwitchFailureAtMs = nowMs
            candidate.switchFailureCount += 1
            val cd = when (candidate.switchFailureCount) {
                1 -> policy.switchFailCooldownMs
                2 -> max(policy.switchFailCooldownMs, 300_000L)
                else -> policy.switchFailCooldownMaxMs
            }
            candidate.switchCooldownUntilMs = nowMs + cd
        }
        snapshot.lastUpdatedAtMs = nowMs
    }

    /** Records an ordered-pool emergency failover (no CONFIRM required). */
    fun recordFailoverResult(
        snapshot: SchedulerSnapshot,
        candidateKey: String,
        success: Boolean,
        nowMs: Long,
    ) {
        recordSwitchResult(snapshot, candidateKey, success, nowMs, reason = "health_failover")
    }

    fun updateState(
        snapshot: SchedulerSnapshot,
        state: SchedulerState,
        holdReason: HoldReason? = null,
        nowMs: Long = snapshot.lastUpdatedAtMs,
    ) {
        snapshot.state = state
        snapshot.holdReason = if (state == SchedulerState.PAUSED) holdReason else null
        snapshot.lastUpdatedAtMs = nowMs
    }

    /** Ensures the daily budget state has a well-formed day and applies monotonic rollover rules. */
    fun ensureBudgetDay(
        snapshot: SchedulerSnapshot,
        nowWallMs: Long,
        nowElapsedMs: Long,
        localDayKey: String,
        bootId: String = snapshot.budget.bootId,
    ): Boolean {
        val budget = snapshot.budget
        if (budget.dayKey.isEmpty()) {
            budget.dayKey = localDayKey
            budget.dayStartWallMs = nowWallMs
            budget.dayStartElapsedMs = nowElapsedMs
            budget.usedBytes = 0L
            budget.bootId = bootId
            return true
        }
        if (budget.bootId != bootId) {
            // Device/process reboot: monotonic clock reset; re-anchor elapsed baseline but keep
            // the day's used bytes unless the local day itself changed.
            budget.bootId = bootId
            budget.dayStartElapsedMs = nowElapsedMs
            if (localDayKey != budget.dayKey && nowWallMs >= budget.dayStartWallMs) {
                budget.dayKey = localDayKey
                budget.dayStartWallMs = nowWallMs
                budget.usedBytes = 0L
                return true
            } else {
                budget.dayStartWallMs = nowWallMs
            }
            return false
        }
        if (localDayKey == budget.dayKey) return false
        val wallAdvance = nowWallMs - budget.dayStartWallMs
        val elapsedAdvance = nowElapsedMs - budget.dayStartElapsedMs
        // Only monotonic (elapsedRealtime) progression >= 20h with a forward wall clock and a
        // changed local date may roll the budget day. Wall-clock forward jumps alone never reset.
        if (elapsedAdvance >= 20L * 3_600_000L && wallAdvance >= 0L) {
            budget.dayKey = localDayKey
            budget.dayStartWallMs = nowWallMs
            budget.dayStartElapsedMs = nowElapsedMs
            budget.usedBytes = 0L
            return true
        }
        return false
    }

    fun canAfford(
        snapshot: SchedulerSnapshot,
        quotaLimited: Boolean,
        dailyBudgetMb: Int,
        reserveBytes: Long,
        nowWallMs: Long,
        nowElapsedMs: Long,
        localDayKey: String,
        bootId: String = snapshot.budget.bootId,
    ): Boolean {
        ensureBudgetDay(snapshot, nowWallMs, nowElapsedMs, localDayKey, bootId)
        if (!quotaLimited) return true
        val budgetBytes = dailyBudgetMb.coerceAtLeast(0).toLong() * 1024L * 1024L
        if (budgetBytes <= 0L) return false
        return snapshot.budget.usedBytes + reserveBytes <= budgetBytes
    }

    fun chargeBudget(
        snapshot: SchedulerSnapshot,
        bytesRead: Long,
        wasRequestSent: Boolean = true,
        nowWallMs: Long? = null,
        nowElapsedMs: Long = 0L,
        localDayKey: String? = null,
        bootId: String = snapshot.budget.bootId,
    ): Long {
        if (nowWallMs != null && localDayKey != null) {
            ensureBudgetDay(snapshot, nowWallMs, nowElapsedMs, localDayKey, bootId)
        }
        if (!wasRequestSent) return snapshot.budget.usedBytes
        val charge = bytesRead.coerceAtLeast(0L) + policy.requestOverheadBytes
        snapshot.budget.usedBytes += charge
        return snapshot.budget.usedBytes
    }

    fun slotIntervalFor(snapshot: SchedulerSnapshot, isMetered: Boolean): Long = when {
        snapshot.warmupSlotsRemaining > 0 && policy.warmupAccelerationEnabled -> policy.warmupSlotIntervalMs
        isMetered && policy.meteredMode == "REDUCE" -> policy.meteredSlotIntervalMs
        else -> policy.slotIntervalMs
    }

    // ---------- internal helpers ----------

    fun shouldRequestConfirmNow(
        snapshot: SchedulerSnapshot,
        candidateKey: String,
        nowMs: Long,
        canAffordConfirm: Boolean = true,
        currentHealthy: Boolean = true,
        autoSelect: Boolean = true,
        scopeKeys: Set<String>? = null,
    ): ConfirmTriggerDecision? {
        val candidate = snapshot.candidates[candidateKey] ?: return null
        return confirmTrigger(snapshot, candidate, nowMs, canAffordConfirm, currentHealthy, autoSelect, scopeKeys)
    }

    private fun confirmTrigger(
        snapshot: SchedulerSnapshot,
        candidate: NodeCandidateState,
        nowMs: Long,
        canAffordConfirm: Boolean,
        currentHealthy: Boolean,
        autoSelect: Boolean,
        scopeKeys: Set<String>? = null,
    ): ConfirmTriggerDecision {
        val activeKey = snapshot.activeNodeKey
        val activeState = activeKey?.let { snapshot.candidates[it] }
        val source = when {
            activeState == null -> CurrentScoreSource.NONE
            activeState.lastDecisionAtMs > 0L && activeState.lastDecisionScore > 0.0 -> CurrentScoreSource.ACTIVE_HISTORY
            activeState.source == NodeSource.SEED -> CurrentScoreSource.SEED
            activeState.source == NodeSource.LEGACY -> CurrentScoreSource.LEGACY
            activeState.lastScore > 0.0 -> CurrentScoreSource.LEGACY
            else -> CurrentScoreSource.NONE
        }
        val ageMs = if (activeState?.lastDecisionAtMs ?: 0L > 0L) {
            (nowMs - activeState!!.lastDecisionAtMs).coerceAtLeast(0L)
        } else if (activeState?.lastTestedAtMs ?: 0L > 0L) {
            (nowMs - activeState!!.lastTestedAtMs).coerceAtLeast(0L)
        } else Long.MAX_VALUE
        val lastScore = when {
            activeState == null -> 0.0
            activeState.lastDecisionAtMs > 0L -> activeState.lastDecisionScore
            else -> activeState.lastScore
        }
        val lastSpeed = activeState?.lastDecisionSpeedMbps ?: 0.0
        val manualLocked = !autoSelect && snapshot.manualNodeKey != null && snapshot.manualNodeKey == activeKey
        val sample = freshValidRoutineSample(candidate, nowMs)
            ?: candidate.validSamples.lastOrNull { it.testKind == SampleKind.ROUTINE && it.validSample }
        val speed = sample?.speedMbps ?: 0.0
        val score = sample?.let { candidate.routineScore } ?: 0.0
        if (policy.relativeTop8Enabled) {
            val degraded = degradedMode(snapshot, nowMs, scopeKeys)
            val trigger = switchPolicy.shouldRequestConfirmRelative(
                routineSpeedMbps = speed,
                routineQualityUsable = isQualityUsable(candidate, nowMs),
                routineDegradedUsable = isDegradedUsable(candidate, nowMs),
                degradedMode = degraded,
                activeRefSpeedMbps = snapshot.activeRefSpeedMbps,
                activeRefMeasuredAtMs = snapshot.activeRefMeasuredAtMs,
                activeRefSource = snapshot.activeRefSource,
                nowMs = nowMs,
                currentHealthy = currentHealthy,
                manualLocked = manualLocked || (!autoSelect && snapshot.manualNodeKey != null),
                autoSelect = autoSelect,
                canAffordConfirm = canAffordConfirm,
                confirmAttempts = candidate.confirmAttempts,
                confirmAttemptsFirstAtMs = candidate.confirmAttemptsFirstAtMs,
            )
            candidate.lastDecisionCode = trigger.decisionCode.name
            candidate.lastConfirmDecisionAtMs = nowMs
            candidate.lastConfirmTriggerCode = trigger.decisionCode.name
            candidate.lastConfirmTriggerAtMs = nowMs
            return trigger
        }
        val baseline = environmentBaselineMbps(snapshot, nowMs)
        return switchPolicy.shouldRequestConfirm(
            routineSpeedMbps = speed,
            routineScore = score,
            routineEligible = candidate.routineEligible,
            currentLastScore = lastScore,
            currentLastSpeedMbps = lastSpeed,
            scoreAgeMs = ageMs,
            source = source,
            currentHealthy = currentHealthy,
            manualLocked = manualLocked,
            autoSelect = autoSelect,
            canAffordConfirm = canAffordConfirm,
            lowBaselineEnvironment = baseline > 0.0 && baseline < 2.0,
            candidateQualityUsable = candidate.provisional || candidate.routineEligible,
        )
    }

    private fun commitSuccess(
        candidate: NodeCandidateState,
        sample: NodeSample,
        slot: InFlightSlot,
        nowMs: Long,
        nowElapsedMs: Long,
        environmentBaselineMbps: Double,
    ) {
        candidate.lastTestedAtMs = nowMs
        candidate.lastTestedElapsedMs = nowElapsedMs
        candidate.recentOutcomes.add(AttemptOutcome.COMMITTED)
        candidate.recentOutcomes = candidate.recentOutcomes.takeLast(policy.recentOutcomesWindow).toMutableList()
        candidate.failStreak = 0
        candidate.failStreakSlots.clear()
        if (sample.testKind == SampleKind.ROUTINE || sample.testKind == SampleKind.CONFIRM) {
            candidate.validSamples.removeAll { it.slotId == sample.slotId && it.testKind == sample.testKind }
            candidate.validSamples.add(sample)
            // Keep up to MAX_VALID_SAMPLES routine samples plus the latest CONFIRM; a CONFIRM
            // sample must not evict the routine history used for temporal stability/medians.
            val routines = candidate.validSamples.filter { it.testKind == SampleKind.ROUTINE }
                .takeLast(policy.maxValidSamples)
            val confirms = candidate.validSamples.filter { it.testKind == SampleKind.CONFIRM }.takeLast(1)
            candidate.validSamples = (routines + confirms).sortedBy { it.timestampMs }.toMutableList()
        }
        val score = scoreSample(sample, candidate)
        if (sample.testKind == SampleKind.ACTIVE_CALIBRATION) {
            // Calibration refreshes the active score/age only; it must not feed elimination
            // streaks, provisional flags or quarantine decisions.
            candidate.lastScore = score.score
            candidate.lastDecisionScore = score.score
            candidate.lastDecisionSpeedMbps = sample.speedMbps
            candidate.lastDecisionAtMs = nowMs
            candidate.lastDecisionKind = sample.testKind
            candidate.lastLabel = score.label
            candidate.lastEligible = score.eligible
            candidate.lastStable = computeTemporalStable(candidate)
            return
        }
        when (sample.testKind) {
            SampleKind.ROUTINE -> {
                val routines = candidate.validSamples.filter { it.testKind == SampleKind.ROUTINE && it.speedSampleValid }
                candidate.routineMedianSpeedMbps = medianDouble(routines.map { it.speedMbps })
                candidate.routineMedianLatencyMs = medianLong(routines.map { it.latencyMs }) ?: -1L
                candidate.routineScore = score.score
                candidate.routineEligible = score.eligible
            }
            SampleKind.CONFIRM -> {
                candidate.confirmSpeedMbps = sample.speedMbps
                candidate.confirmScore = score.score
                candidate.confirmEligible = score.eligible
            }
            else -> Unit
        }
        candidate.lastScore = score.score
        candidate.lastDecisionScore = score.score
        candidate.lastDecisionSpeedMbps = sample.speedMbps
        candidate.lastDecisionAtMs = nowMs
        candidate.lastDecisionKind = sample.testKind
        candidate.lastLabel = score.label
        candidate.lastEligible = score.eligible
        candidate.source = NodeSource.ACTIVE
        // Provisional only for first-connection slow-but-usable nodes in [1.0, 2.0) Mbps with
        // sane latency and a successful complete sample. Fast-but-ineligible nodes are NOT provisional.
        candidate.provisional = !score.eligible &&
            sample.speedMbps >= policy.bootstrapMinSpeedMbps &&
            sample.speedMbps < 2.0 &&
            sample.latencyMs in 1L..2000L &&
            candidate.successRateRecent >= 0.80 &&
            sample.complete &&
            !sample.truncatedByServer
        if (!policy.relativeTop8Enabled &&
            sample.testKind == SampleKind.ROUTINE && !score.eligible && !candidate.provisional
        ) {
            // A fresh but quality-ineligible routine sample invalidates any older confirmation.
            candidate.confirmSpeedMbps = null
            candidate.confirmScore = null
            candidate.confirmEligible = false
        }
        // A successfully downloaded but slow sample is not evidence that the node itself is bad
        // when the whole profile/network baseline is below 2 Mbps. Only demote below the C line
        // when this profile has demonstrated a normal (>= 2 Mbps) baseline; connection failures
        // are still handled by failStreak above. Relative Top 8 only demotes real failures.
        val normalBaseline = environmentBaselineMbps >= 2.0
        val low = !policy.relativeTop8Enabled && sample.speedMbps < 2.0 && normalBaseline
        val retryingQuarantine = candidate.quarantineUntilMs in 1L..nowMs
        if (low) {
            if (candidate.lowStreakSlots.addDistinct(slot.slotId)) candidate.lowStreak += 1
            if (candidate.lowStreak >= policy.lowSpeedStreakDemote || retryingQuarantine) {
                quarantine(candidate, nowMs, if (retryingQuarantine) "quarantine_retry_low" else "low_speed")
                candidate.lowStreak = 0
                candidate.lowStreakSlots.clear()
            }
        } else {
            candidate.lowStreak = 0
            candidate.lowStreakSlots.clear()
            candidate.quarantineUntilMs = 0L
            candidate.quarantineCount = 0
        }
        candidate.lastStable = computeTemporalStable(candidate)
        refreshCandidateQuality(candidate, nowMs)
    }

    // ---------- relative Top 8 helpers ----------

    fun freshValidRoutineSample(candidate: NodeCandidateState, nowMs: Long): NodeSample? {
        val minTs = nowMs - policy.nodeSampleTtlMs
        return candidate.validSamples
            .filter { it.testKind == SampleKind.ROUTINE && it.validSample && it.timestampMs >= minTs }
            .maxByOrNull { it.timestampMs }
    }

    fun activeRefStatus(snapshot: SchedulerSnapshot, nowMs: Long): ActiveRefStatus =
        switchPolicy.activeRefStatus(
            snapshot.activeRefSpeedMbps,
            snapshot.activeRefMeasuredAtMs,
            snapshot.activeRefSource,
            nowMs,
        )

    fun hasUsableConfirmCache(
        snapshot: SchedulerSnapshot,
        candidate: NodeCandidateState,
        nowMs: Long,
    ): Boolean {
        val confirm = candidate.validSamples
            .filter { it.testKind == SampleKind.CONFIRM && it.validSample }
            .maxByOrNull { it.timestampMs }
            ?: return false
        if (nowMs - confirm.timestampMs > policy.nodeSampleTtlMs) return false
        if (confirm.generation != snapshot.profileGeneration) return false
        if (confirm.configVersion != snapshot.configVersion) return false
        return true
    }

    fun clearConfirmCache(candidate: NodeCandidateState) {
        candidate.confirmSpeedMbps = null
        candidate.confirmScore = null
        candidate.confirmEligible = false
        candidate.validSamples.removeAll { it.testKind == SampleKind.CONFIRM }
    }

    fun pruneExpiredConfirmCache(snapshot: SchedulerSnapshot, nowMs: Long) {
        for (c in snapshot.candidates.values) {
            if (c.confirmSpeedMbps != null || c.confirmScore != null || c.confirmEligible ||
                c.validSamples.any { it.testKind == SampleKind.CONFIRM }
            ) {
                if (!hasUsableConfirmCache(snapshot, c, nowMs)) {
                    clearConfirmCache(c)
                    if (c.retestReason == RetestReason.DWELL || c.retestReason == RetestReason.SWITCH_COOLDOWN) {
                        c.retestReason = ""
                        c.retestAfterMs = 0L
                    }
                }
            }
        }
    }

    fun successRule(candidate: NodeCandidateState): Boolean {
        if (candidate.successRateRecent >= policy.qualityPoolMinSuccessRate) return true
        val attempts = candidate.recentOutcomes.filter { it != AttemptOutcome.DEGRADED }
        return attempts.lastOrNull() == AttemptOutcome.COMMITTED && candidate.failStreak == 0
    }

    private fun hasActiveQuarantineMarker(candidate: NodeCandidateState): Boolean =
        candidate.quarantineUntilMs != 0L

    fun isQualityUsable(candidate: NodeCandidateState, nowMs: Long): Boolean {
        // Quarantine marker only clears after a successful retest; expiry alone is not admission.
        if (hasActiveQuarantineMarker(candidate) || candidate.isQuarantined(nowMs)) return false
        val latest = freshValidRoutineSample(candidate, nowMs) ?: return false
        if (latest.latencyMs !in 1L..policy.qualityMaxLatencyMs) return false
        return successRule(candidate)
    }

    fun isDegradedUsable(candidate: NodeCandidateState, nowMs: Long): Boolean {
        if (hasActiveQuarantineMarker(candidate) || candidate.isQuarantined(nowMs)) return false
        val latest = freshValidRoutineSample(candidate, nowMs) ?: return false
        if (latest.latencyMs !in 1L..policy.degradedMaxLatencyMs) return false
        return successRule(candidate)
    }

    fun degradedMode(snapshot: SchedulerSnapshot, nowMs: Long, scopeKeys: Set<String>? = null): Boolean {
        var quality = 0
        var degraded = 0
        for (c in snapshot.candidates.values) {
            if (scopeKeys != null && c.nodeKey !in scopeKeys) continue
            if (hasActiveQuarantineMarker(c) || c.isQuarantined(nowMs)) continue
            if (freshValidRoutineSample(c, nowMs) == null) continue
            val q = isQualityUsable(c, nowMs)
            val d = isDegradedUsable(c, nowMs)
            if (q) quality++
            if (d) degraded++
        }
        return quality == 0 && degraded > 0
    }

    fun refreshCandidateQuality(candidate: NodeCandidateState, nowMs: Long) {
        val minTs = nowMs - policy.nodeSampleTtlMs
        val routines = candidate.validSamples
            .filter { it.testKind == SampleKind.ROUTINE && it.validSample && it.timestampMs >= minTs }
            .takeLast(policy.maxValidSamples)
        candidate.rankingSampleCount = routines.size
        candidate.rankingSpeedMbps = if (routines.isEmpty()) 0.0 else medianDouble(routines.map { it.speedMbps })
        candidate.qualityUsable = isQualityUsable(candidate, nowMs)
        candidate.degradedUsable = isDegradedUsable(candidate, nowMs)
    }

    private fun markConfirmFailure(candidate: NodeCandidateState, nowMs: Long, reason: String) {
        if (candidate.confirmAttemptsFirstAtMs <= 0L ||
            nowMs - candidate.confirmAttemptsFirstAtMs >= policy.nodeSampleTtlMs
        ) {
            candidate.confirmAttemptsFirstAtMs = nowMs
            candidate.confirmAttempts = 0
        }
        candidate.confirmAttempts += 1
        candidate.confirmSpeedMbps = null
        candidate.confirmScore = null
        candidate.confirmEligible = false
        candidate.retestAfterMs = nowMs + policy.confirmFailureCooldownMs
        candidate.retestReason = RetestReason.CONFIRM_FAILED
        candidate.lastDecisionCode = reason
        candidate.lastConfirmDecisionAtMs = nowMs
        candidate.validSamples.removeAll { it.testKind == SampleKind.CONFIRM }
    }

    fun updateActiveRef(
        snapshot: SchedulerSnapshot,
        speedMbps: Double,
        measuredAtMs: Long,
        source: ActiveRefSource,
    ) {
        if (speedMbps <= 0.0) return
        snapshot.activeRefSpeedMbps = speedMbps
        snapshot.activeRefMeasuredAtMs = measuredAtMs
        snapshot.activeRefSource = source
    }

    fun enqueuePendingRelativeRecheck(
        snapshot: SchedulerSnapshot,
        candidate: NodeCandidateState,
        reason: String,
        nowMs: Long,
    ) {
        val sample = freshValidRoutineSample(candidate, nowMs)
        val existing = snapshot.pendingRelativeRecheck.firstOrNull { it.nodeKey == candidate.nodeKey }
        val keepWindow = existing != null && existing.expiresAtMs > nowMs
        snapshot.pendingRelativeRecheck.removeAll { it.nodeKey == candidate.nodeKey }
        snapshot.pendingRelativeRecheck.add(
            PendingRelativeRecheck(
                nodeKey = candidate.nodeKey,
                routineSampleAtMs = sample?.timestampMs ?: 0L,
                speedMbps = sample?.speedMbps ?: candidate.rankingSpeedMbps,
                latencyMs = sample?.latencyMs ?: -1L,
                reason = reason,
                queuedAtMs = if (keepWindow) existing!!.queuedAtMs else nowMs,
                expiresAtMs = if (keepWindow) existing!!.expiresAtMs else nowMs + policy.activeRefRecheckTtlMs,
            ),
        )
        while (snapshot.pendingRelativeRecheck.size > MAX_PENDING_RELATIVE_RECHECK) {
            snapshot.pendingRelativeRecheck.removeAt(0)
        }
    }

    /**
     * Typical recent speed across sampled candidates in this profile, used to distinguish a slow
     * node from a globally slow network path. Uses the median of the latest recent samples (and
     * the lower sample for 1-2 candidates) so one old/one-off fast outlier cannot mask a slow
     * path, while a normal network with many fast samples stays in absolute-threshold mode.
     */
    private fun environmentBaselineMbps(
        snapshot: SchedulerSnapshot,
        nowMs: Long,
        updatedNodeKey: String? = null,
        updatedSpeedMbps: Double = 0.0,
    ): Double {
        val minTs = nowMs - policy.nodeSampleTtlMs
        val speeds = ArrayList<Double>()
        for (c in snapshot.candidates.values) {
            if (c.isQuarantined(nowMs)) continue
            if (c.nodeKey == updatedNodeKey && updatedSpeedMbps > 0.0) {
                // The just-measured value replaces this candidate's older sample for baseline
                // purposes; otherwise an in-TTL fast historical sample masks a slow regression.
                speeds.add(updatedSpeedMbps)
                continue
            }
            val latest = c.validSamples
                .filter { it.speedSampleValid && it.timestampMs >= minTs }
                .maxByOrNull { it.timestampMs }
            if (latest != null) {
                // Use the latest valid sample per candidate so stale high values in the short
                // rolling history cannot keep a degraded network labeled "fast".
                speeds.add(latest.speedMbps)
            } else if (c.lastDecisionAtMs >= minTs && c.lastDecisionSpeedMbps > 0.0) {
                speeds.add(c.lastDecisionSpeedMbps)
            }
        }
        if (speeds.isEmpty()) return 0.0
        val sorted = speeds.sorted()
        // Median for >=3 candidates rejects a single fast outlier; with 1-2 candidates use the
        // lower sample so one historical fast outlier cannot mask a slow single-node profile.
        return if (sorted.size <= 2) sorted.first() else medianDouble(sorted)
    }

    private fun quarantine(candidate: NodeCandidateState, nowMs: Long, reason: String) {
        val base = if (candidate.quarantineCount <= 0) policy.quarantineInitialMs
        else min(policy.quarantineMaxMs, policy.quarantineInitialMs * (1L shl candidate.quarantineCount.coerceAtMost(3)))
        candidate.lastQuarantineReason = reason
        candidate.lastQuarantineLowStreak = candidate.lowStreak
        candidate.lastQuarantineFailStreak = candidate.failStreak
        candidate.quarantineCount += 1
        candidate.quarantineUntilMs = nowMs + base
    }

    private fun finishSlot(snapshot: SchedulerSnapshot, slot: InFlightSlot, nowMs: Long, jitterMs: Long) {
        snapshot.inFlight = null
        if (snapshot.warmupSlotsRemaining > 0) snapshot.warmupSlotsRemaining -= 1
        if (snapshot.state == SchedulerState.WARMUP && snapshot.warmupSlotsRemaining == 0) {
            snapshot.state = SchedulerState.PROBING
        }
        if (snapshot.state == SchedulerState.IDLE_NO_CANDIDATES) snapshot.state = SchedulerState.PROBING
        val base = max(slot.startedAtMs + slot.slotIntervalMs, nowMs + policy.slotOverflowGuardMs)
        snapshot.nextSlotDueAtMs = base + jitterMs.coerceIn(-policy.slotJitterMs, policy.slotJitterMs)
        snapshot.lastUpdatedAtMs = nowMs
    }

    private fun removeTestedFromQueues(snapshot: SchedulerSnapshot, key: String) {
        snapshot.admittedKeys.remove(key)
        snapshot.screenedPending.remove(key)
        snapshot.candidates[key]?.admittedInCycle = false
    }

    private fun scoreSample(sample: NodeSample, candidate: NodeCandidateState) =
        if (!sample.downloadSuccess) {
            ScoringEngine.score(
                NodeTestMetrics(
                    handshakeMs = sample.latencyMs,
                    ttfbMs = sample.latencyMs,
                    downloadBytes = 0L,
                    downloadDurationMs = 0L,
                    successes = 0,
                    failures = 1,
                )
            )
        } else {
            val duration = if (sample.downloadDurationMs > 0L) sample.downloadDurationMs else {
                ((sample.bytesRead * 8.0) / (sample.speedMbps.coerceAtLeast(0.001) * 1000.0)).toLong().coerceAtLeast(1L)
            }
            val outcomes = candidate.recentOutcomes.filter { it != AttemptOutcome.DEGRADED }
            val successes = outcomes.count { it == AttemptOutcome.COMMITTED }.coerceAtLeast(1)
            val failures = outcomes.count { it == AttemptOutcome.FAILED }
            ScoringEngine.score(
                NodeTestMetrics(
                    handshakeMs = sample.latencyMs,
                    ttfbMs = sample.latencyMs,
                    downloadBytes = sample.bytesRead,
                    downloadDurationMs = duration,
                    successes = successes,
                    failures = failures,
                )
            )
        }

    private fun computeTemporalStable(candidate: NodeCandidateState): Boolean {
        val routines = candidate.validSamples
            .filter { it.testKind == SampleKind.ROUTINE && it.speedSampleValid }
            .takeLast(policy.maxValidSamples)
        // At least two distinct slots are required; duplicate sampleIds/slots must not fake rounds.
        if (routines.map { it.slotId }.distinct().size < 2) return false
        val successRate = candidate.successRateRecent
        val latencies = routines.map { it.latencyMs }.sorted()
        val speeds = routines.map { it.speedMbps }.sorted()
        val medianLatency = medianLong(latencies) ?: return false
        val latencyJitter = (latencies.last() - latencies.first()).toDouble() / max(1L, medianLatency)
        val speedRetention = if (speeds.last() <= 0.0) 0.0 else speeds.first() / speeds.last()
        return successRate >= 0.60 && medianLatency <= 2000L && latencyJitter <= 0.80 && speedRetention >= 0.40
    }

    private fun MutableList<String>.addDistinct(slotId: String): Boolean {
        if (slotId in this) return false
        add(slotId)
        if (size > policy.recentOutcomesWindow) removeAt(0)
        return true
    }

    private fun medianDouble(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    private fun medianLong(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2L
    }

    private fun stableHash(value: String): Int = value.hashCode() and Int.MAX_VALUE

    companion object {
        const val MAX_PENDING_RELATIVE_RECHECK = 16
    }
}
