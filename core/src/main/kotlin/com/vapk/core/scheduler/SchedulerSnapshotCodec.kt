package com.vapk.core.scheduler

import com.vapk.core.config.AppDefaults
import com.vapk.core.config.SimpleJson
import com.vapk.core.model.ProxyNode

/**
 * Pure JSON codec for [SchedulerSnapshot]. Platforms only provide atomic file read/write;
 * the schema lives in core so Android and Windows snapshots stay compatible.
 */
object SchedulerSnapshotCodec {
    const val SCHEMA_VERSION = 2

    fun encode(snapshot: SchedulerSnapshot): String = JsonlDiagnosticsSink.toJson(toMap(snapshot))

    fun decode(text: String): SchedulerSnapshot? = runCatching {
        val map = SimpleJson.parseObject(text) ?: return null
        fromMap(map)
    }.getOrNull()

    private fun toMap(s: SchedulerSnapshot): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        out["schemaVersion"] = SCHEMA_VERSION
        out["subscriptionId"] = s.subscriptionId
        out["profileId"] = s.profileId
        out["coordinatorEpoch"] = s.coordinatorEpoch
        out["subscriptionEpoch"] = s.subscriptionEpoch
        out["profileGeneration"] = s.profileGeneration
        out["configVersion"] = s.configVersion
        out["configFingerprint"] = s.configFingerprint
        out["ownerBootId"] = s.ownerBootId
        out["ownerSessionId"] = s.ownerSessionId
        out["selectionVersion"] = s.selectionVersion
        out["fetchGeneration"] = s.fetchGeneration
        out["state"] = s.state.name
        out["holdReason"] = s.holdReason?.name
        out["activeNodeKey"] = s.activeNodeKey
        out["manualNodeKey"] = s.manualNodeKey
        out["autoSelectedNodeKey"] = s.autoSelectedNodeKey
        out["lastGoodNodeKey"] = s.lastGoodNodeKey
        out["screenedPending"] = s.screenedPending
        out["admittedKeys"] = s.admittedKeys
        out["lastFetchStartedAtMs"] = s.lastFetchStartedAtMs
        out["fetchFailureCount"] = s.fetchFailureCount
        out["fetchBackoffUntilMs"] = s.fetchBackoffUntilMs
        out["lastSlotStartedAtMs"] = s.lastSlotStartedAtMs
        out["nextSlotDueAtMs"] = s.nextSlotDueAtMs
        out["slotCounter"] = s.slotCounter
        out["warmupSlotsRemaining"] = s.warmupSlotsRemaining
        out["lastUpdatedAtMs"] = s.lastUpdatedAtMs
        out["latestFetchedKeys"] = s.latestFetchedKeys
        out["activeRefSpeedMbps"] = s.activeRefSpeedMbps
        out["activeRefMeasuredAtMs"] = s.activeRefMeasuredAtMs
        out["activeRefSource"] = s.activeRefSource.name
        out["preCalibrationRefSpeedMbps"] = s.preCalibrationRefSpeedMbps
        out["activeSevereTriggerSuppressedUntilMs"] = s.activeSevereTriggerSuppressedUntilMs
        out["activeCalibrationBackoffUntilMs"] = s.activeCalibrationBackoffUntilMs
        out["lastDegradedMode"] = s.lastDegradedMode
        out["degradedModeKnown"] = s.degradedModeKnown
        out["pendingRelativeRecheck"] = s.pendingRelativeRecheck.map { p ->
            mapOf(
                "nodeKey" to p.nodeKey,
                "routineSampleAtMs" to p.routineSampleAtMs,
                "speedMbps" to p.speedMbps,
                "latencyMs" to p.latencyMs,
                "reason" to p.reason,
                "queuedAtMs" to p.queuedAtMs,
                "expiresAtMs" to p.expiresAtMs,
            )
        }
        out["budget"] = mapOf(
            "dayKey" to s.budget.dayKey,
            "dayStartWallMs" to s.budget.dayStartWallMs,
            "dayStartElapsedMs" to s.budget.dayStartElapsedMs,
            "usedBytes" to s.budget.usedBytes,
            "bootId" to s.budget.bootId,
        )
        out["inFlight"] = s.inFlight?.let { f ->
            mapOf(
                "slotId" to f.slotId,
                "nodeKey" to f.nodeKey,
                "token" to f.token,
                "kind" to f.kind.name,
                "role" to f.role.name,
                "startedAtMs" to f.startedAtMs,
                "generation" to f.generation,
                "slotIntervalMs" to f.slotIntervalMs,
                "isNewQueue" to f.isNewQueue,
                "routineCommitted" to f.routineCommitted,
                "routineAwaitingConfirm" to f.routineAwaitingConfirm,
            )
        }
        out["candidates"] = s.candidates.values.map { toMap(it) }
        return out
    }

    private fun toMap(c: NodeCandidateState): Map<String, Any?> = mapOf(
        "node" to nodeToMap(c.node),
        "nodeKey" to c.nodeKey,
        "source" to c.source.name,
        "provisional" to c.provisional,
        "validSamples" to c.validSamples.map { sampleToMap(it) },
        "recentOutcomes" to c.recentOutcomes.map { it.name },
        "routineMedianSpeedMbps" to c.routineMedianSpeedMbps,
        "routineMedianLatencyMs" to c.routineMedianLatencyMs,
        "routineScore" to c.routineScore,
        "routineEligible" to c.routineEligible,
        "confirmSpeedMbps" to c.confirmSpeedMbps,
        "confirmScore" to c.confirmScore,
        "confirmEligible" to c.confirmEligible,
        "lastScore" to c.lastScore,
        "lastDecisionSpeedMbps" to c.lastDecisionSpeedMbps,
        "lastDecisionScore" to c.lastDecisionScore,
        "lastDecisionAtMs" to c.lastDecisionAtMs,
        "lastDecisionKind" to c.lastDecisionKind?.name,
        "lastLabel" to c.lastLabel,
        "lastEligible" to c.lastEligible,
        "lastStable" to c.lastStable,
        "lastTestedAtMs" to c.lastTestedAtMs,
        "lastTestedElapsedMs" to c.lastTestedElapsedMs,
        "lowStreak" to c.lowStreak,
        "failStreak" to c.failStreak,
        "lowStreakSlots" to c.lowStreakSlots,
        "failStreakSlots" to c.failStreakSlots,
        "quarantineUntilMs" to c.quarantineUntilMs,
        "quarantineCount" to c.quarantineCount,
        "screenedLatencyMs" to c.screenedLatencyMs,
        "lastScreenedAtMs" to c.lastScreenedAtMs,
        "admittedInCycle" to c.admittedInCycle,
        "lastSwitchFailureAtMs" to c.lastSwitchFailureAtMs,
        "switchFailureCount" to c.switchFailureCount,
        "switchCooldownUntilMs" to c.switchCooldownUntilMs,
        "lastSwitchSuccessAtMs" to c.lastSwitchSuccessAtMs,
        "retestAfterMs" to c.retestAfterMs,
        "rankingSpeedMbps" to c.rankingSpeedMbps,
        "rankingSampleCount" to c.rankingSampleCount,
        "qualityUsable" to c.qualityUsable,
        "degradedUsable" to c.degradedUsable,
        "confirmAttempts" to c.confirmAttempts,
        "confirmAttemptsFirstAtMs" to c.confirmAttemptsFirstAtMs,
        "retestReason" to c.retestReason,
        "lastDecisionCode" to c.lastDecisionCode,
        "lastConfirmDecisionAtMs" to c.lastConfirmDecisionAtMs,
        "lastConfirmTriggerCode" to c.lastConfirmTriggerCode,
        "lastConfirmTriggerAtMs" to c.lastConfirmTriggerAtMs,
        "recheckPriority" to c.recheckPriority,
    )

    private fun nodeToMap(n: ProxyNode): Map<String, Any?> = mapOf(
        "name" to n.name,
        "type" to n.type,
        "server" to n.server,
        "port" to n.port,
        "uuid" to n.uuid,
        "password" to n.password,
        "cipher" to n.cipher,
        "tls" to n.tls,
        "servername" to n.servername,
        "skipCertVerify" to n.skipCertVerify,
        "network" to n.network,
        "wsPath" to n.wsPath,
        "wsHeaders" to n.wsHeaders,
        "flow" to n.flow,
        "realityPublicKey" to n.realityPublicKey,
        "realityShortId" to n.realityShortId,
        "clientFingerprint" to n.clientFingerprint,
        "udp" to n.udp,
        "rawExtra" to n.raw.filterValues { it is String || it is Number || it is Boolean }
            .mapValues { it.value.toString() },
    )

    private fun sampleToMap(s: NodeSample): Map<String, Any?> = mapOf(
        "sampleId" to s.sampleId,
        "slotId" to s.slotId,
        "subscriptionId" to s.subscriptionId,
        "profileId" to s.profileId,
        "nodeKey" to s.nodeKey,
        "generation" to s.generation,
        "slotToken" to s.slotToken,
        "configVersion" to s.configVersion,
        "testKind" to s.testKind.name,
        "sampleBytes" to s.sampleBytes,
        "latencyMs" to s.latencyMs,
        "status" to s.status,
        "bytesRead" to s.bytesRead,
        "speedMbps" to s.speedMbps,
        "downloadDurationMs" to s.downloadDurationMs,
        "bodyDurationMs" to s.bodyDurationMs,
        "responseDurationMs" to s.responseDurationMs,
        "totalMs" to s.totalMs,
        "environment" to s.environment.name,
        "outcome" to s.outcome.name,
        "errorClass" to s.errorClass.name,
        "timestampMs" to s.timestampMs,
        "retries" to s.retries,
        "probeCoreStartMs" to s.probeCoreStartMs,
        "complete" to s.complete,
        "expectedBytes" to s.expectedBytes,
        "truncatedByServer" to s.truncatedByServer,
        "truncatedByLimit" to s.truncatedByLimit,
    )

    private fun fromMap(m: Map<String, Any?>): SchedulerSnapshot {
        val snapshot = SchedulerSnapshot(
            subscriptionId = str(m, "subscriptionId") ?: error("missing subscriptionId"),
            profileId = str(m, "profileId") ?: error("missing profileId"),
            // Reading v1 migrates the in-memory snapshot to current schema so the next save
            // upgrades the persisted file to v2 (old fields remain dual-written).
            schemaVersion = SCHEMA_VERSION,
            coordinatorEpoch = long(m, "coordinatorEpoch") ?: 0L,
            subscriptionEpoch = long(m, "subscriptionEpoch") ?: 0L,
            profileGeneration = long(m, "profileGeneration") ?: 1L,
            configVersion = int(m, "configVersion") ?: 1,
            configFingerprint = str(m, "configFingerprint").orEmpty(),
            ownerBootId = str(m, "ownerBootId").orEmpty(),
            ownerSessionId = str(m, "ownerSessionId").orEmpty(),
            selectionVersion = long(m, "selectionVersion") ?: 0L,
            fetchGeneration = long(m, "fetchGeneration") ?: 0L,
            state = enumOr(m, "state", SchedulerState.IDLE),
            holdReason = str(m, "holdReason")?.let { runCatching { HoldReason.valueOf(it) }.getOrNull() },
            activeNodeKey = str(m, "activeNodeKey"),
            manualNodeKey = str(m, "manualNodeKey"),
            autoSelectedNodeKey = str(m, "autoSelectedNodeKey"),
            lastGoodNodeKey = str(m, "lastGoodNodeKey"),
            screenedPending = strList(m["screenedPending"]).toMutableList(),
            admittedKeys = strList(m["admittedKeys"]).toMutableList(),
            lastFetchStartedAtMs = long(m, "lastFetchStartedAtMs") ?: 0L,
            fetchFailureCount = int(m, "fetchFailureCount") ?: 0,
            fetchBackoffUntilMs = long(m, "fetchBackoffUntilMs") ?: 0L,
            lastSlotStartedAtMs = long(m, "lastSlotStartedAtMs") ?: 0L,
            nextSlotDueAtMs = long(m, "nextSlotDueAtMs") ?: 0L,
            slotCounter = long(m, "slotCounter") ?: 0L,
            warmupSlotsRemaining = int(m, "warmupSlotsRemaining") ?: 0,
            lastUpdatedAtMs = long(m, "lastUpdatedAtMs") ?: 0L,
            latestFetchedKeys = strList(m["latestFetchedKeys"]).toMutableList(),
            activeRefSpeedMbps = asDouble(m["activeRefSpeedMbps"]),
            activeRefMeasuredAtMs = asLong(m["activeRefMeasuredAtMs"]) ?: 0L,
            activeRefSource = m["activeRefSource"]?.toString()?.let {
                runCatching { ActiveRefSource.valueOf(it) }.getOrNull()
            } ?: ActiveRefSource.UNKNOWN,
            preCalibrationRefSpeedMbps = asDouble(m["preCalibrationRefSpeedMbps"]),
            activeSevereTriggerSuppressedUntilMs = asLong(m["activeSevereTriggerSuppressedUntilMs"]) ?: 0L,
            activeCalibrationBackoffUntilMs = asLong(m["activeCalibrationBackoffUntilMs"]) ?: 0L,
            lastDegradedMode = m["lastDegradedMode"] == true,
            degradedModeKnown = m["degradedModeKnown"] == true,
        )
        (m["pendingRelativeRecheck"] as? List<*>)?.forEach { entry ->
            val pm = entry as? Map<*, *> ?: return@forEach
            val nodeKey = pm["nodeKey"]?.toString() ?: return@forEach
            snapshot.pendingRelativeRecheck.add(
                PendingRelativeRecheck(
                    nodeKey = nodeKey,
                    routineSampleAtMs = asLong(pm["routineSampleAtMs"]) ?: 0L,
                    speedMbps = asDouble(pm["speedMbps"]) ?: 0.0,
                    latencyMs = asLong(pm["latencyMs"]) ?: -1L,
                    reason = pm["reason"]?.toString().orEmpty(),
                    queuedAtMs = asLong(pm["queuedAtMs"]) ?: 0L,
                    expiresAtMs = asLong(pm["expiresAtMs"]) ?: 0L,
                ),
            )
        }
        (m["budget"] as? Map<*, *>)?.let { b ->
            snapshot.budget = DailyBudgetState(
                dayKey = b["dayKey"]?.toString().orEmpty(),
                dayStartWallMs = asLong(b["dayStartWallMs"]) ?: 0L,
                dayStartElapsedMs = asLong(b["dayStartElapsedMs"]) ?: 0L,
                usedBytes = asLong(b["usedBytes"]) ?: 0L,
                bootId = b["bootId"]?.toString().orEmpty(),
            )
        }
        val inFlightMap = m["inFlight"] as? Map<*, *>
        if (inFlightMap != null) {
            val slotId = inFlightMap["slotId"]?.toString()
            val nodeKey = inFlightMap["nodeKey"]?.toString()
            val token = asLong(inFlightMap["token"])
            if (slotId != null && nodeKey != null && token != null) {
                snapshot.inFlight = InFlightSlot(
                    slotId = slotId,
                    nodeKey = nodeKey,
                    token = token,
                    kind = inFlightMap["kind"]?.toString()?.let { runCatching { SampleKind.valueOf(it) }.getOrNull() } ?: SampleKind.ROUTINE,
                    role = inFlightMap["role"]?.toString()?.let { runCatching { SlotRole.valueOf(it) }.getOrNull() } ?: SlotRole.NEW,
                    startedAtMs = asLong(inFlightMap["startedAtMs"]) ?: 0L,
                    generation = asLong(inFlightMap["generation"]) ?: 1L,
                    slotIntervalMs = asLong(inFlightMap["slotIntervalMs"]) ?: 300_000L,
                    isNewQueue = inFlightMap["isNewQueue"] == true,
                    routineCommitted = inFlightMap["routineCommitted"] == true,
                    routineAwaitingConfirm = inFlightMap["routineAwaitingConfirm"] == true,
                )
            }
        }
        val candidates = m["candidates"]
        if (candidates is List<*>) {
            for (entry in candidates) {
                val cm = entry as? Map<*, *> ?: continue
                val nodeMap = cm["node"] as? Map<*, *> ?: continue
                val node = nodeFromMap(nodeMap)
                val state = candidateFromMap(cm, node)
                snapshot.candidates[state.nodeKey] = state
            }
        }
        applyV1Fallbacks(snapshot, m)
        return snapshot
    }

    private fun applyV1Fallbacks(snapshot: SchedulerSnapshot, raw: Map<String, Any?>) {
        val hadLatestFetched = raw.containsKey("latestFetchedKeys")
        if (!hadLatestFetched) {
            val derived = LinkedHashSet<String>()
            snapshot.candidates.values.forEach { c ->
                if (c.source == NodeSource.FRESH || c.source == NodeSource.ACTIVE) derived.add(c.nodeKey)
            }
            listOfNotNull(snapshot.activeNodeKey, snapshot.manualNodeKey, snapshot.lastGoodNodeKey)
                .forEach { derived.add(it) }
            snapshot.latestFetchedKeys = derived.toMutableList()
        }
        val active = snapshot.activeNodeKey?.let { snapshot.candidates[it] }
        if ((!raw.containsKey("activeRefSpeedMbps") || !raw.containsKey("activeRefMeasuredAtMs")) && active != null) {
            val speed = active.confirmSpeedMbps?.takeIf { it > 0.0 }
                ?: active.lastDecisionSpeedMbps.takeIf { it > 0.0 }
                ?: active.routineMedianSpeedMbps.takeIf { it > 0.0 }
                ?: 0.0
            if (speed > 0.0) {
                snapshot.activeRefSpeedMbps = speed
                snapshot.activeRefMeasuredAtMs = active.lastDecisionAtMs.takeIf { it > 0L }
                    ?: active.lastTestedAtMs
                snapshot.activeRefSource = ActiveRefSource.LEGACY_STALE
            } else if (!raw.containsKey("activeRefSource")) {
                snapshot.activeRefSource = ActiveRefSource.UNKNOWN
            }
        }
        for (c in snapshot.candidates.values) {
            val routines = c.validSamples.filter { it.testKind == SampleKind.ROUTINE && it.validSample }
            if (!rawHasCandidateField(raw, c.nodeKey, "rankingSpeedMbps")) {
                if (c.rankingSpeedMbps <= 0.0) {
                    c.rankingSpeedMbps = if (c.routineMedianSpeedMbps > 0.0) {
                        c.routineMedianSpeedMbps
                    } else {
                        median(routines.map { it.speedMbps })
                    }
                }
            }
            if (!rawHasCandidateField(raw, c.nodeKey, "rankingSampleCount")) {
                if (c.rankingSampleCount <= 0) {
                    c.rankingSampleCount = routines.size.coerceAtMost(AppDefaults.MAX_VALID_SAMPLES)
                }
            }
            if (!rawHasCandidateField(raw, c.nodeKey, "qualityUsable") ||
                !rawHasCandidateField(raw, c.nodeKey, "degradedUsable")
            ) {
                val latestRoutine = routines.maxByOrNull { it.timestampMs }
                val attempts = c.recentOutcomes.filter { it != AttemptOutcome.DEGRADED }
                val successRate = if (attempts.isEmpty()) 0.0 else
                    attempts.count { it == AttemptOutcome.COMMITTED }.toDouble() / attempts.size
                val lastCommitted = attempts.lastOrNull() == AttemptOutcome.COMMITTED
                val recovery = lastCommitted && c.failStreak == 0
                val successOkQuality = successRate >= AppDefaults.QUALITY_POOL_MIN_SUCCESS_RATE || recovery
                val quarantined = c.quarantineUntilMs != 0L
                if (!rawHasCandidateField(raw, c.nodeKey, "qualityUsable")) {
                    c.qualityUsable = latestRoutine != null &&
                        latestRoutine.latencyMs in 1L..AppDefaults.QUALITY_MAX_LATENCY_MS &&
                        successOkQuality && !quarantined
                }
                if (!rawHasCandidateField(raw, c.nodeKey, "degradedUsable")) {
                    c.degradedUsable = latestRoutine != null &&
                        latestRoutine.latencyMs in 1L..AppDefaults.DEGRADED_MAX_LATENCY_MS &&
                        successOkQuality && !quarantined
                }
            }
        }
    }

    private fun rawHasCandidateField(raw: Map<String, Any?>, nodeKey: String, field: String): Boolean {
        val candidates = raw["candidates"] as? List<*> ?: return false
        val entry = candidates.firstOrNull { e ->
            (e as? Map<*, *>)?.get("nodeKey")?.toString() == nodeKey
        } as? Map<*, *> ?: return false
        return entry.containsKey(field)
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    private fun candidateFromMap(m: Map<*, *>, node: ProxyNode): NodeCandidateState {
        val c = NodeCandidateState(
            node = node,
            nodeKey = m["nodeKey"]?.toString() ?: node.uniqueKey(),
            source = enumOrMap(m, "source", NodeSource.FRESH),
            provisional = m["provisional"] == true,
            routineMedianSpeedMbps = asDouble(m["routineMedianSpeedMbps"]) ?: 0.0,
            routineMedianLatencyMs = asLong(m["routineMedianLatencyMs"]) ?: -1L,
            routineScore = asDouble(m["routineScore"]) ?: 0.0,
            routineEligible = m["routineEligible"] == true,
            confirmSpeedMbps = asDouble(m["confirmSpeedMbps"]),
            confirmScore = asDouble(m["confirmScore"]),
            confirmEligible = m["confirmEligible"] == true,
            lastScore = asDouble(m["lastScore"]) ?: 0.0,
            lastDecisionSpeedMbps = asDouble(m["lastDecisionSpeedMbps"]) ?: 0.0,
            lastDecisionScore = asDouble(m["lastDecisionScore"]) ?: 0.0,
            lastDecisionAtMs = asLong(m["lastDecisionAtMs"]) ?: 0L,
            lastDecisionKind = m["lastDecisionKind"]?.toString()?.let { runCatching { SampleKind.valueOf(it) }.getOrNull() },
            lastLabel = m["lastLabel"]?.toString().orEmpty(),
            lastEligible = m["lastEligible"] == true,
            lastStable = m["lastStable"] == true,
            lastTestedAtMs = asLong(m["lastTestedAtMs"]) ?: 0L,
            lastTestedElapsedMs = asLong(m["lastTestedElapsedMs"]) ?: 0L,
            lowStreak = asInt(m["lowStreak"]) ?: 0,
            failStreak = asInt(m["failStreak"]) ?: 0,
            lowStreakSlots = strList(m["lowStreakSlots"]).toMutableList(),
            failStreakSlots = strList(m["failStreakSlots"]).toMutableList(),
            quarantineUntilMs = asLong(m["quarantineUntilMs"]) ?: 0L,
            quarantineCount = asInt(m["quarantineCount"]) ?: 0,
            screenedLatencyMs = asLong(m["screenedLatencyMs"]),
            lastScreenedAtMs = asLong(m["lastScreenedAtMs"]) ?: 0L,
            admittedInCycle = m["admittedInCycle"] == true,
            lastSwitchFailureAtMs = asLong(m["lastSwitchFailureAtMs"]) ?: 0L,
            switchFailureCount = asInt(m["switchFailureCount"]) ?: 0,
            switchCooldownUntilMs = asLong(m["switchCooldownUntilMs"]) ?: 0L,
            lastSwitchSuccessAtMs = asLong(m["lastSwitchSuccessAtMs"]) ?: 0L,
            retestAfterMs = asLong(m["retestAfterMs"]) ?: 0L,
            rankingSpeedMbps = asDouble(m["rankingSpeedMbps"]) ?: 0.0,
            rankingSampleCount = asInt(m["rankingSampleCount"]) ?: 0,
            qualityUsable = m["qualityUsable"] == true,
            degradedUsable = m["degradedUsable"] == true,
            confirmAttempts = asInt(m["confirmAttempts"]) ?: 0,
            confirmAttemptsFirstAtMs = asLong(m["confirmAttemptsFirstAtMs"]) ?: 0L,
            retestReason = m["retestReason"]?.toString().orEmpty(),
            lastDecisionCode = m["lastDecisionCode"]?.toString().orEmpty(),
            lastConfirmDecisionAtMs = asLong(m["lastConfirmDecisionAtMs"]) ?: 0L,
            lastConfirmTriggerCode = m["lastConfirmTriggerCode"]?.toString().orEmpty(),
            lastConfirmTriggerAtMs = asLong(m["lastConfirmTriggerAtMs"]) ?: 0L,
            recheckPriority = m["recheckPriority"] == true,
        )
        (m["validSamples"] as? List<*>)?.forEach { e ->
            (e as? Map<*, *>)?.let { sampleFromMap(it) }?.let { c.validSamples.add(it) }
        }
        (m["recentOutcomes"] as? List<*>)?.forEach { e ->
            e?.toString()?.let { name -> runCatching { AttemptOutcome.valueOf(name) }.getOrNull() }?.let { c.recentOutcomes.add(it) }
        }
        return c
    }

    private fun sampleFromMap(m: Map<*, *>): NodeSample? {
        val nodeKey = m["nodeKey"]?.toString() ?: return null
        return NodeSample(
            sampleId = m["sampleId"]?.toString().orEmpty(),
            slotId = m["slotId"]?.toString().orEmpty(),
            subscriptionId = m["subscriptionId"]?.toString().orEmpty(),
            profileId = m["profileId"]?.toString().orEmpty(),
            nodeKey = nodeKey,
            generation = asLong(m["generation"]) ?: 1L,
            slotToken = asLong(m["slotToken"]) ?: 0L,
            configVersion = asInt(m["configVersion"]) ?: 1,
            testKind = m["testKind"]?.toString()?.let { runCatching { SampleKind.valueOf(it) }.getOrNull() } ?: SampleKind.ROUTINE,
            sampleBytes = asLong(m["sampleBytes"]) ?: 0L,
            latencyMs = asLong(m["latencyMs"]) ?: -1L,
            status = asInt(m["status"]) ?: -1,
            bytesRead = asLong(m["bytesRead"]) ?: 0L,
            speedMbps = asDouble(m["speedMbps"]) ?: 0.0,
            downloadDurationMs = asLong(m["downloadDurationMs"]) ?: 0L,
            bodyDurationMs = asLong(m["bodyDurationMs"]) ?: 0L,
            responseDurationMs = asLong(m["responseDurationMs"]) ?: 0L,
            totalMs = asLong(m["totalMs"]) ?: 0L,
            environment = enumOrMap(m, "environment", SampleEnvironment.OK),
            outcome = enumOrMap(m, "outcome", SampleOutcome.COMMITTED),
            errorClass = enumOrMap(m, "errorClass", ErrorClass.NONE),
            timestampMs = asLong(m["timestampMs"]) ?: 0L,
            retries = asInt(m["retries"]) ?: 0,
            probeCoreStartMs = asLong(m["probeCoreStartMs"]) ?: 0L,
            complete = m["complete"] != false,
            expectedBytes = asLong(m["expectedBytes"]) ?: 0L,
            truncatedByServer = m["truncatedByServer"] == true,
            truncatedByLimit = m["truncatedByLimit"] == true,
        )
    }

    private fun nodeFromMap(m: Map<*, *>): ProxyNode {
        val headers = LinkedHashMap<String, String>()
        (m["wsHeaders"] as? Map<*, *>)?.forEach { (k, v) -> if (k != null) headers[k.toString()] = v?.toString().orEmpty() }
        val raw = LinkedHashMap<String, Any?>()
        (m["rawExtra"] as? Map<*, *>)?.forEach { (k, v) -> if (k != null && v != null) raw[k.toString()] = v.toString() }
        return ProxyNode(
            name = m["name"]?.toString().orEmpty(),
            type = m["type"]?.toString().orEmpty(),
            server = m["server"]?.toString().orEmpty(),
            port = asInt(m["port"]) ?: 0,
            uuid = m["uuid"]?.toString(),
            password = m["password"]?.toString(),
            cipher = m["cipher"]?.toString(),
            tls = m["tls"] == true,
            servername = m["servername"]?.toString(),
            skipCertVerify = m["skipCertVerify"] == true,
            network = m["network"]?.toString(),
            wsPath = m["wsPath"]?.toString(),
            wsHeaders = headers,
            flow = m["flow"]?.toString(),
            realityPublicKey = m["realityPublicKey"]?.toString(),
            realityShortId = m["realityShortId"]?.toString(),
            clientFingerprint = m["clientFingerprint"]?.toString(),
            udp = m["udp"] == true,
            raw = raw,
        )
    }

    private fun str(m: Map<String, Any?>, key: String): String? = m[key]?.toString()
    private fun int(m: Map<String, Any?>, key: String): Int? = asInt(m[key])
    private fun long(m: Map<String, Any?>, key: String): Long? = asLong(m[key])

    private fun asInt(v: Any?): Int? = when (v) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull()
        else -> null
    }

    private fun asLong(v: Any?): Long? = when (v) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull()
        else -> null
    }

    private fun asDouble(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull()
        else -> null
    }

    private fun strList(v: Any?): List<String> = (v as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()

    private inline fun <reified E : Enum<E>> enumOr(m: Map<String, Any?>, key: String, default: E): E =
        m[key]?.toString()?.let { runCatching { enumValueOf<E>(it) }.getOrNull() } ?: default

    private inline fun <reified E : Enum<E>> enumOrMap(m: Map<*, *>, key: String, default: E): E =
        m[key]?.toString()?.let { runCatching { enumValueOf<E>(it) }.getOrNull() } ?: default
}
