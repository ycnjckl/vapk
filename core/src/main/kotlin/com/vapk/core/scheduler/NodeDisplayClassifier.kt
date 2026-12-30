package com.vapk.core.scheduler

import com.vapk.core.config.AppDefaults
import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode

enum class NodeDisplayGroup(val title: String) {
    POOL("进池（优选池）"),
    ADMITTED("待测队列"),
    PENDING_SCREEN("待筛选"),
    TESTED("已测候选（未进池）"),
    UNTESTED("未测候选"),
}

data class NodeDisplayItem(
    val node: ProxyNode,
    val nodeKey: String,
    val group: NodeDisplayGroup,
    val poolRank: Int? = null,
    val active: Boolean = false,
    val manualLocked: Boolean = false,
    val inFlight: Boolean = false,
    val inFlightKind: SampleKind? = null,
    val status: String,
    val detail: String,
    val label: String,
    val speedMbps: Double,
    val latencyMs: Long,
    val scoreValue: Double,
    val eligible: Boolean,
    val provisional: Boolean,
    val stable: Boolean,
    val confirmEligible: Boolean,
    val sampledAtMs: Long,
    val lastTestedAtMs: Long,
    val screenedLatencyMs: Long?,
    val quarantineUntilMs: Long,
    val retestAfterMs: Long,
    val source: NodeSource?,
    val rankingSpeedMbps: Double = 0.0,
    val rankingSampleCount: Int = 0,
    val qualityUsable: Boolean = false,
    val degradedUsable: Boolean = false,
    val validSample: Boolean = false,
    val rankingUpdatedAtMs: Long = 0L,
    val routineMedianLatencyMs: Long = -1L,
    val lastDecisionSpeedMbps: Double = 0.0,
    val lastDecisionLatencyMs: Long = -1L,
    val lastDecisionLabel: String = "",
    val lastDecisionScore: Double = 0.0,
    val lastDecisionKind: SampleKind? = null,
    val lastDecisionAtMs: Long = 0L,
    val lastDecisionSampleBytes: Long = 0L,
    val lastDecisionStale: Boolean = false,
    val activeRefSpeedMbps: Double? = null,
    val activeRefMeasuredAtMs: Long = 0L,
    val activeRefSource: ActiveRefSource? = null,
)

data class NodeDisplaySection(
    val group: NodeDisplayGroup,
    val items: List<NodeDisplayItem>,
)

data class NodeDisplaySummary(
    val totalCandidates: Int,
    val poolCount: Int,
    val admittedCount: Int,
    val pendingCount: Int,
    val testedCount: Int,
    val untestedCount: Int,
)

data class NodeDisplayCatalog(
    val sections: List<NodeDisplaySection>,
    val summary: NodeDisplaySummary,
) {
    fun items(group: NodeDisplayGroup): List<NodeDisplayItem> =
        sections.firstOrNull { it.group == group }?.items.orEmpty()
}

/** Shared display helpers so Android and Windows render the same node-card text. */
object NodeDisplayText {
    private val primaryMetricPrefixes = listOf(
        "排名速度",
        "历史速度",
        "当前基准",
        "绝对评分参考",
        "优选池排名",
    )

    /**
     * Returns the non-duplicated portion of [NodeDisplayItem.detail]. Primary metrics are rendered
     * explicitly from dedicated fields by both clients; keeping only extra status reasons avoids
     * duplicating them on cards.
     */
    fun detailExtra(item: NodeDisplayItem): String =
        item.detail.split(" · ").filter { segment ->
            val s = segment.trim()
            s.isNotEmpty() && primaryMetricPrefixes.none { s.startsWith(it) }
        }.joinToString(" · ")
}

/**
 * Shared pure classifier for the "节点与评分" page so Android and Windows show the same
 * scheduler categories, status reasons, and test timestamps.
 */
object NodeDisplayClassifier {
    fun classify(
        snapshot: SchedulerSnapshot?,
        pool: CandidatePool?,
        scores: List<NodeScoreRecord>,
        activeKey: String?,
        manualKey: String?,
        autoSelect: Boolean,
        nowMs: Long,
    ): NodeDisplayCatalog {
        val candidates = snapshot?.candidates.orEmpty()
        val scoreByKey = scores.associateBy { it.nodeKey }
        val poolNodes = pool?.nodes.orEmpty()
        val poolKeys = poolNodes.map { it.uniqueKey() }.toMutableSet()
        val visiblePoolNodes = ArrayList<ProxyNode>()
        val activePoolNode = activeKey?.let { candidates[it]?.node }
        if (activePoolNode != null && activeKey !in poolKeys) {
            visiblePoolNodes.add(activePoolNode)
            poolKeys.add(activeKey)
        }
        visiblePoolNodes.addAll(poolNodes)
        val uniquePoolNodes = visiblePoolNodes.distinctBy { it.uniqueKey() }
        val assigned = HashSet<String>()

        fun rankingSpeedFor(key: String): Double {
            val candidate = candidates[key]
            val record = scoreByKey[key]
            return candidate?.rankingSpeedMbps?.takeIf { it > 0.0 }
                ?: candidate?.routineMedianSpeedMbps?.takeIf { it > 0.0 }
                ?: record?.speedMbps?.takeIf { it > 0.0 }
                ?: 0.0
        }

        fun buildItem(
            node: ProxyNode,
            key: String,
            group: NodeDisplayGroup,
            poolRank: Int?,
        ): NodeDisplayItem {
            val candidate = candidates[key]
            val record = scoreByKey[key]
            val active = key == activeKey
            val manual = !autoSelect && key == manualKey
            val inFlight = snapshot?.inFlight?.nodeKey == key
            val inFlightKind = if (inFlight) snapshot?.inFlight?.kind else null
            val label = candidate?.lastLabel?.takeIf { it.isNotBlank() } ?: record?.label.orEmpty()
            val speed = candidate?.lastDecisionSpeedMbps ?: record?.speedMbps ?: 0.0
            val scoreValue = candidate?.lastDecisionScore ?: record?.score ?: 0.0
            // Locate the concrete sample behind the latest decision so dependent fields stay
            // same-source. Legacy record fallback / hydrated candidates (kind == null) have no
            // matching sample and fall back to routine median / record latency.
            val decisionSample: NodeSample? = candidate?.let { c ->
                val kind = c.lastDecisionKind
                val at = c.lastDecisionAtMs
                if (kind != null) {
                    val ofKind = c.validSamples.filter { it.testKind == kind }
                    ofKind.firstOrNull { at > 0L && it.timestampMs == at }
                        ?: ofKind.maxByOrNull { it.timestampMs }
                } else if (at > 0L) {
                    c.validSamples.firstOrNull { it.timestampMs == at }
                } else {
                    null
                }
            }
            val routineMedianLatency = candidate?.routineMedianLatencyMs?.takeIf { it > 0L } ?: -1L
            val lastDecisionLatency = decisionSample?.latencyMs?.takeIf { it > 0L }
                ?: routineMedianLatency.takeIf { it > 0L }
                ?: record?.latencyMs
                ?: -1L
            val lastDecisionSampleBytes = decisionSample?.sampleBytes ?: 0L
            val lastDecisionKind = candidate?.lastDecisionKind
            val lastDecisionAt = candidate?.lastDecisionAtMs?.takeIf { it > 0L }
                ?: record?.timestamp?.takeIf { it > 0L }
                ?: 0L
            val lastDecisionStale = lastDecisionAt > 0L &&
                nowMs - lastDecisionAt > AppDefaults.NODE_SAMPLE_TTL_MS
            // Displayed title/speed/score/latency all come from the latest decision sample.
            val latency = lastDecisionLatency
            val eligible = candidate?.lastEligible ?: record?.eligible ?: false
            val provisional = candidate?.provisional ?: false
            val stable = candidate?.lastStable ?: record?.stable ?: false
            val confirmEligible = candidate?.confirmEligible ?: false
            val freshRoutine = candidate?.validSamples
                ?.filter {
                    it.testKind == SampleKind.ROUTINE && it.validSample &&
                        nowMs - it.timestampMs in 0..AppDefaults.NODE_SAMPLE_TTL_MS
                }
                ?.maxByOrNull { it.timestampMs }
            val quarantineClear = candidate != null && candidate.quarantineUntilMs == 0L
            val qualityUsable = candidate != null && candidate.qualityUsable &&
                freshRoutine != null && quarantineClear
            val degradedUsable = candidate != null && candidate.degradedUsable &&
                freshRoutine != null && quarantineClear
            val rankingSpeed = rankingSpeedFor(key)
            val rankingSamples = candidate?.rankingSampleCount?.takeIf { it > 0 }
                ?: candidate?.validSamples?.count {
                    it.testKind == SampleKind.ROUTINE && it.validSample &&
                        nowMs - it.timestampMs in 0..AppDefaults.NODE_SAMPLE_TTL_MS
                }
                ?: 0
            val validSample = freshRoutine != null || (record != null && record.timestamp > 0L)
            val lastTested = candidate?.lastTestedAtMs ?: record?.timestamp ?: 0L
            val sampledAt = candidate?.lastDecisionAtMs?.takeIf { it > 0L }
                ?: lastTested.takeIf { it > 0L }
                ?: record?.timestamp?.takeIf { it > 0L }
                ?: 0L
            val quarantineUntil = candidate?.quarantineUntilMs ?: 0L
            val retestAfter = candidate?.retestAfterMs ?: 0L
            val screenedLatency = candidate?.screenedLatencyMs
            val source = candidate?.source ?: if (group == NodeDisplayGroup.POOL) NodeSource.LEGACY else null
            val quarantined = quarantineUntil > nowMs
            val rankingUpdatedAt = freshRoutine?.timestampMs ?: 0L
            val rankText = rankingSpeed.takeIf { it > 0.0 }?.let {
                if (rankingSamples > 0) {
                    "排名速度 ${fmtSpeed(it)} Mbps（$rankingSamples 样本）"
                } else {
                    "历史速度 ${fmtSpeed(it)} Mbps（无有效排名样本）"
                }
            }.orEmpty()
            val snapshotForRef = snapshot?.takeIf { active }
            val activeRefSpeed = snapshotForRef?.activeRefSpeedMbps
            val activeRefMeasuredAt = snapshotForRef?.activeRefMeasuredAtMs ?: 0L
            val activeRefSource = snapshotForRef?.activeRefSource
            val activeRefText = activeRefSpeed?.let {
                "当前基准 ${fmtSpeed(it)} Mbps（${(activeRefSource ?: ActiveRefSource.UNKNOWN).name}）"
            }
            val absText = if (label.isNotBlank() || scoreValue > 0.0) {
                "绝对评分参考 ${if (label.isBlank()) "-" else label} ${fmtScore(scoreValue)}"
            } else ""

            val status: String
            val detail: String
            when {
                quarantined -> {
                    status = "隔离中"
                    detail = quarantineReason(candidate?.lastQuarantineReason)
                }
                group == NodeDisplayGroup.POOL -> {
                    status = when {
                        active && manual -> "当前节点（手动锁定）"
                        active && autoSelect -> "当前节点（自动）"
                        active -> "当前节点"
                        manual -> "优选池（手动锁定）"
                        else -> "优选池"
                    }
                    detail = listOfNotNull(
                        poolRank?.let { "优选池排名 #$it" },
                        rankText.ifBlank { null },
                        activeRefText,
                        when {
                            qualityUsable -> "质量可用"
                            degradedUsable -> "高延迟兜底可用"
                            else -> if (source == NodeSource.SEED || source == NodeSource.LEGACY) "旧网络配置缓存/待复测" else null
                        },
                        absText.ifBlank { null },
                    ).joinToString(" · ").ifBlank { "当前优选池" }
                }
                group == NodeDisplayGroup.ADMITTED -> {
                    if (inFlight) {
                        status = when (inFlightKind) {
                            SampleKind.CONFIRM -> "正在确认"
                            SampleKind.ACTIVE_CALIBRATION -> "正在校准"
                            else -> "正在测速"
                        }
                        detail = "调度槽位执行中"
                    } else {
                        status = "待测队列"
                        detail = if (retestAfter > nowMs) "等待复测" else "等待测速"
                    }
                }
                group == NodeDisplayGroup.PENDING_SCREEN -> {
                    status = "待筛选"
                    detail = screenedLatency?.let { "延迟筛选通过 ${it} ms，等待测速" } ?: "等待延迟筛选"
                }
                group == NodeDisplayGroup.TESTED -> {
                    when {
                        qualityUsable -> {
                            status = if (speed in 0.01..1.99) "可用（低速）" else "质量可用"
                            detail = listOfNotNull(
                                rankText.ifBlank { null },
                                if (rankingSamples < 2) "单样本待稳定" else null,
                                "等待进入 Top 8/确认",
                                absText.ifBlank { null },
                            ).joinToString(" · ")
                        }
                        degradedUsable -> {
                            status = "高延迟兜底可用"
                            detail = listOfNotNull(
                                "完整可用但延迟较高，仅在无质量候选时兜底",
                                rankText.ifBlank { null },
                                absText.ifBlank { null },
                            ).joinToString(" · ")
                        }
                        confirmEligible -> {
                            status = "已确认候选"
                            detail = listOfNotNull(
                                "已有 CONFIRM 证据，等待切换条件满足",
                                rankText.ifBlank { null },
                                absText.ifBlank { null },
                            ).joinToString(" · ")
                        }
                        eligible -> {
                            status = "已测合格（绝对评分参考）"
                            detail = listOfNotNull(
                                "调度资格与绝对评分解耦，等待相对排名/复测",
                                rankText.ifBlank { null },
                                absText.ifBlank { null },
                            ).joinToString(" · ")
                        }
                        provisional -> {
                            status = "临时可用"
                            detail = listOfNotNull(
                                "低速临时可用（绝对评分低于 C 线），等待相对排名/复测",
                                rankText.ifBlank { null },
                                absText.ifBlank { null },
                            ).joinToString(" · ")
                        }
                        else -> {
                            status = "已测未达标"
                            detail = failureReason(candidate, record, speed, latency, rankingSamples)
                        }
                    }
                }
                else -> {
                    status = "未测候选"
                    detail = when {
                        screenedLatency != null -> "已通过延迟筛选 ${screenedLatency} ms，等待测速"
                        source == NodeSource.FRESH -> "新订阅候选，等待筛选"
                        else -> "等待筛选/测速"
                    }
                }
            }
            return NodeDisplayItem(
                node = node,
                nodeKey = key,
                group = group,
                poolRank = poolRank,
                active = active,
                manualLocked = manual,
                inFlight = inFlight,
                inFlightKind = inFlightKind,
                status = status,
                detail = detail,
                label = label,
                speedMbps = speed,
                latencyMs = latency,
                scoreValue = scoreValue,
                eligible = eligible,
                provisional = provisional,
                stable = stable,
                confirmEligible = confirmEligible,
                sampledAtMs = sampledAt,
                lastTestedAtMs = lastTested,
                screenedLatencyMs = screenedLatency,
                quarantineUntilMs = quarantineUntil,
                retestAfterMs = retestAfter,
                source = source,
                rankingSpeedMbps = rankingSpeed,
                rankingSampleCount = rankingSamples,
                qualityUsable = qualityUsable,
                degradedUsable = degradedUsable,
                validSample = validSample,
                rankingUpdatedAtMs = rankingUpdatedAt,
                routineMedianLatencyMs = routineMedianLatency,
                lastDecisionSpeedMbps = speed,
                lastDecisionLatencyMs = lastDecisionLatency,
                lastDecisionLabel = label,
                lastDecisionScore = scoreValue,
                lastDecisionKind = lastDecisionKind,
                lastDecisionAtMs = lastDecisionAt,
                lastDecisionSampleBytes = lastDecisionSampleBytes,
                lastDecisionStale = lastDecisionStale,
                activeRefSpeedMbps = activeRefSpeed,
                activeRefMeasuredAtMs = activeRefMeasuredAt,
                activeRefSource = activeRefSource,
            )
        }

        // Pool file order is a build-time snapshot; the UI pins the active node first and shows
        // the remaining members by current effective ranking speed, keeping original pool order
        // as the deterministic tie-breaker. poolRank follows the final display order.
        val orderedPoolNodes = uniquePoolNodes.withIndex().sortedWith(
            compareBy<IndexedValue<ProxyNode>> { it.value.uniqueKey() != activeKey }
                .thenByDescending { rankingSpeedFor(it.value.uniqueKey()) }
                .thenBy { it.index }
                .thenBy { it.value.name }
                .thenBy { "${it.value.server}:${it.value.port}" },
        )
        val poolItems = orderedPoolNodes.mapIndexed { index, indexed ->
            val node = indexed.value
            val key = node.uniqueKey()
            assigned.add(key)
            buildItem(node, key, NodeDisplayGroup.POOL, index + 1)
        }

        val admittedItems = ArrayList<NodeDisplayItem>()
        for (key in snapshot?.admittedKeys.orEmpty()) {
            if (key in assigned) continue
            val candidate = candidates[key] ?: continue
            assigned.add(key)
            admittedItems.add(buildItem(candidate.node, key, NodeDisplayGroup.ADMITTED, null))
        }

        val pendingItems = ArrayList<NodeDisplayItem>()
        for (key in snapshot?.screenedPending.orEmpty()) {
            if (key in assigned) continue
            val candidate = candidates[key] ?: continue
            assigned.add(key)
            pendingItems.add(buildItem(candidate.node, key, NodeDisplayGroup.PENDING_SCREEN, null))
        }

        val testedItems = ArrayList<NodeDisplayItem>()
        val untestedItems = ArrayList<NodeDisplayItem>()
        for (candidate in candidates.values) {
            val key = candidate.nodeKey
            if (key in assigned) continue
            assigned.add(key)
            val tested = candidate.lastTestedAtMs > 0L || candidate.lastDecisionAtMs > 0L
            if (tested) {
                testedItems.add(buildItem(candidate.node, key, NodeDisplayGroup.TESTED, null))
            } else {
                untestedItems.add(buildItem(candidate.node, key, NodeDisplayGroup.UNTESTED, null))
            }
        }
        testedItems.sortWith(
            compareByDescending<NodeDisplayItem> { it.qualityUsable }
                .thenByDescending { it.degradedUsable }
                .thenByDescending { it.rankingSpeedMbps }
                .thenByDescending { it.eligible }
                .thenByDescending { it.provisional }
                .thenByDescending { it.scoreValue }
                .thenByDescending { it.sampledAtMs }
                .thenBy { it.node.name }
                .thenBy { "${it.node.server}:${it.node.port}" },
        )
        untestedItems.sortWith(
            compareBy<NodeDisplayItem> { it.screenedLatencyMs == null }
                .thenBy { it.screenedLatencyMs ?: Long.MAX_VALUE }
                .thenBy { it.node.name }
                .thenBy { "${it.node.server}:${it.node.port}" },
        )

        val sections = listOf(
            NodeDisplaySection(NodeDisplayGroup.POOL, poolItems),
            NodeDisplaySection(NodeDisplayGroup.ADMITTED, admittedItems),
            NodeDisplaySection(NodeDisplayGroup.PENDING_SCREEN, pendingItems),
            NodeDisplaySection(NodeDisplayGroup.TESTED, testedItems),
            NodeDisplaySection(NodeDisplayGroup.UNTESTED, untestedItems),
        )
        val summary = NodeDisplaySummary(
            totalCandidates = maxOf(candidates.size, poolItems.size),
            poolCount = poolItems.size,
            admittedCount = admittedItems.size,
            pendingCount = pendingItems.size,
            testedCount = testedItems.size,
            untestedCount = untestedItems.size,
        )
        return NodeDisplayCatalog(sections, summary)
    }

    private fun quarantineReason(raw: String?): String = when (raw) {
        "probe_failure" -> "连续测速失败，等待隔离结束后复测"
        "low_speed" -> "连续低速，等待隔离结束后复测"
        "quarantine_retry_low" -> "隔离复测仍低速"
        "health_failover" -> "健康检查失败触发回退"
        null, "" -> "节点暂时不可用，等待隔离结束后复测"
        else -> raw
    }

    private fun failureReason(
        candidate: NodeCandidateState?,
        record: NodeScoreRecord?,
        speedMbps: Double,
        latencyMs: Long,
        rankingSamples: Int,
    ): String {
        if (candidate != null) {
            val latestValid = candidate.validSamples
                .filter { it.testKind == SampleKind.ROUTINE && it.validSample }
                .maxByOrNull { it.timestampMs }
            if (latestValid == null) {
                if (candidate.validSamples.any { it.testKind == SampleKind.ROUTINE && !it.validSample }) {
                    return "无有效下载样本（不完整/未提交/被服务端截断）"
                }
                if (speedMbps <= 0.0) return "无有效下载样本"
            }
            val ratio = candidate.successRateRecent
            val attempts = candidate.recentOutcomes.filter { it != AttemptOutcome.DEGRADED }
            val recovery = attempts.lastOrNull() == AttemptOutcome.COMMITTED && candidate.failStreak == 0
            if (ratio > 0.0 && ratio < 0.60 && !recovery) {
                return "成功率不足 60% 且未满足单次成功恢复"
            }
            if (latestValid != null) {
                if (latestValid.latencyMs > 8_000L) return "延迟超过 8000 ms 兜底上限"
                if (latestValid.latencyMs > 2_000L) return "延迟超过 2000 ms（仅高延迟兜底模式可用）"
            }
            if (rankingSamples == 0 && candidate.lastTestedAtMs > 0L) {
                return "缺少有效 ROUTINE 排名样本"
            }
        }
        val raw = record?.reason.orEmpty().trim()
        if (raw.isNotEmpty() && raw != "ok" && raw != "quarantined") return translateReason(raw)
        if (speedMbps <= 0.0) return "无有效下载样本"
        if (latencyMs <= 0L) return "延迟样本缺失"
        if (latencyMs > 8_000L) return "延迟超过 8000 ms 兜底上限"
        if (latencyMs > 2_000L) return "延迟超过 2000 ms（仅高延迟兜底模式可用）"
        return "质量条件未满足，等待复测"
    }

    private fun fmtSpeed(value: Double): String = String.format(java.util.Locale.US, "%.2f", value)
    private fun fmtScore(value: Double): String = String.format(java.util.Locale.US, "%.1f", value)

    private fun translateReason(raw: String): String =
        raw.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("；") { part ->
                when (part) {
                    "no download sample" -> "无有效下载样本"
                    "speed below minimum" -> "速度低于最低要求"
                    "latency exceeds limit or missing" -> "延迟超限或缺失"
                    "success rate below minimum" -> "成功率低于最低阈值"
                    "ok" -> "正常"
                    else -> part
                }
            }
}
