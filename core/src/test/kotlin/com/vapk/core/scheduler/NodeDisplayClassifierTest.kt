package com.vapk.core.scheduler

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeDisplayClassifierTest {
    private fun node(name: String, server: String = "104.26.15.$name.hashCode()") = ProxyNode(
        name = name,
        type = "vless",
        server = server,
        port = 443,
        uuid = "uuid-$name",
        tls = true,
        servername = "example.com",
        network = "ws",
    )

    private fun poolSnapshot() = SchedulerSnapshot.create("s1", "p", 1_000L)

    private fun sample(
        node: ProxyNode,
        kind: SampleKind,
        speedMbps: Double,
        latencyMs: Long,
        sampleBytes: Long,
        timestampMs: Long,
        valid: Boolean = true,
    ) = NodeSample(
        sampleId = "s-$kind-$timestampMs",
        slotId = "slot-$kind",
        subscriptionId = "s1",
        profileId = "p",
        nodeKey = node.uniqueKey(),
        generation = 1L,
        slotToken = 1L,
        configVersion = 1,
        testKind = kind,
        sampleBytes = sampleBytes,
        latencyMs = latencyMs,
        status = if (valid) 200 else -1,
        bytesRead = if (valid) sampleBytes else sampleBytes / 2,
        speedMbps = speedMbps,
        downloadDurationMs = 100L,
        timestampMs = timestampMs,
        complete = valid,
    )

    @Test
    fun classifiesPoolAdmittedPendingTestedAndUntestedWithoutDuplicates() {
        val active = node("CF移动优选6", "172.64.151.99")
        val backup = node("CF移动优选4", "172.67.67.250")
        val admitted = node("CF移动优选11", "104.26.15.11")
        val pending = node("CF移动优选12", "104.26.15.12")
        val testedEligible = node("CF移动优选14", "172.66.3.214")
        val testedFailed = node("CF移动优选2", "104.26.15.2")
        val untested = node("CF移动优选1", "104.26.15.1")
        val snapshot = poolSnapshot().apply {
            activeNodeKey = active.uniqueKey()
            inFlight = InFlightSlot(
                slotId = "slot-1",
                nodeKey = admitted.uniqueKey(),
                token = 1L,
                kind = SampleKind.ROUTINE,
                role = SlotRole.NEW,
                startedAtMs = 1_000L,
                generation = 1L,
                slotIntervalMs = 300_000L,
                isNewQueue = true,
            )
            admittedKeys = mutableListOf(admitted.uniqueKey(), backup.uniqueKey())
            screenedPending = mutableListOf(pending.uniqueKey(), admitted.uniqueKey())
            candidates[active.uniqueKey()] = NodeCandidateState(
                node = active,
                nodeKey = active.uniqueKey(),
                source = NodeSource.ACTIVE,
                lastLabel = "CC",
                lastDecisionSpeedMbps = 2.4,
                routineMedianLatencyMs = 1321L,
                lastDecisionScore = 26.4,
                lastEligible = true,
                lastStable = true,
                lastTestedAtMs = 9_000L,
                lastDecisionAtMs = 9_000L,
            )
            candidates[backup.uniqueKey()] = NodeCandidateState(
                node = backup,
                nodeKey = backup.uniqueKey(),
                lastLabel = "CC",
                lastDecisionSpeedMbps = 2.16,
                routineMedianLatencyMs = 1665L,
                lastDecisionScore = 25.6,
                lastEligible = true,
                lastTestedAtMs = 8_000L,
                lastDecisionAtMs = 8_000L,
            )
            candidates[admitted.uniqueKey()] = NodeCandidateState(
                node = admitted,
                nodeKey = admitted.uniqueKey(),
                lastScreenedAtMs = 8_000L,
                screenedLatencyMs = 300L,
            )
            candidates[pending.uniqueKey()] = NodeCandidateState(
                node = pending,
                nodeKey = pending.uniqueKey(),
                lastScreenedAtMs = 7_000L,
                screenedLatencyMs = 420L,
            )
            candidates[testedEligible.uniqueKey()] = NodeCandidateState(
                node = testedEligible,
                nodeKey = testedEligible.uniqueKey(),
                lastLabel = "CC",
                lastDecisionSpeedMbps = 2.5,
                routineMedianLatencyMs = 1800L,
                lastDecisionScore = 27.0,
                lastEligible = true,
                lastTestedAtMs = 5_000L,
                lastDecisionAtMs = 5_000L,
            )
            candidates[testedFailed.uniqueKey()] = NodeCandidateState(
                node = testedFailed,
                nodeKey = testedFailed.uniqueKey(),
                lastLabel = "DC",
                lastDecisionSpeedMbps = 1.2,
                routineMedianLatencyMs = 1100L,
                lastDecisionScore = 0.0,
                lastEligible = false,
                lastTestedAtMs = 4_000L,
                lastDecisionAtMs = 4_000L,
            )
            candidates[untested.uniqueKey()] = NodeCandidateState(
                node = untested,
                nodeKey = untested.uniqueKey(),
                source = NodeSource.FRESH,
            )
        }
        val pool = CandidatePool(nodes = listOf(active, backup))
        val catalog = NodeDisplayClassifier.classify(
            snapshot = snapshot,
            pool = pool,
            scores = emptyList(),
            activeKey = active.uniqueKey(),
            manualKey = active.uniqueKey(),
            autoSelect = true,
            nowMs = 10_000L,
        )
        assertEquals(
            listOf(
                NodeDisplayGroup.POOL,
                NodeDisplayGroup.ADMITTED,
                NodeDisplayGroup.PENDING_SCREEN,
                NodeDisplayGroup.TESTED,
                NodeDisplayGroup.UNTESTED,
            ),
            catalog.sections.map { it.group },
        )
        assertEquals(2, catalog.summary.poolCount)
        assertEquals(1, catalog.summary.admittedCount)
        assertEquals(1, catalog.summary.pendingCount)
        assertEquals(2, catalog.summary.testedCount)
        assertEquals(1, catalog.summary.untestedCount)
        assertEquals(7, catalog.summary.totalCandidates)

        val poolSection = catalog.items(NodeDisplayGroup.POOL)
        assertEquals(listOf(backup.uniqueKey(), active.uniqueKey()).toSet(), poolSection.map { it.nodeKey }.toSet())
        val current = poolSection.first { it.active }
        assertTrue(current.status.startsWith("当前节点"))
        assertTrue(current.detail.contains("#1"))
        assertFalse(current.manualLocked)

        val admittedItem = catalog.items(NodeDisplayGroup.ADMITTED).single()
        assertEquals("正在测速", admittedItem.status)
        assertTrue(admittedItem.inFlight)
        assertEquals(admitted.uniqueKey(), admittedItem.nodeKey)

        val pendingItem = catalog.items(NodeDisplayGroup.PENDING_SCREEN).single()
        assertEquals("待筛选", pendingItem.status)
        assertTrue(pendingItem.detail.contains("420 ms"))

        val tested = catalog.items(NodeDisplayGroup.TESTED)
        assertEquals(testedEligible.uniqueKey(), tested.first().nodeKey)
        assertTrue(tested.first().status.startsWith("已测合格"))
        val failed = tested.first { it.nodeKey == testedFailed.uniqueKey() }
        assertEquals("已测未达标", failed.status)
        assertFalse(failed.detail.contains("速度低于 2 Mbps"))

        val untestedItem = catalog.items(NodeDisplayGroup.UNTESTED).single()
        assertEquals("未测候选", untestedItem.status)
        assertEquals(NodeSource.FRESH, untestedItem.source)
    }

    @Test
    fun fallsBackToStoredScoreWhenCandidateIsMissing() {
        val poolNode = node("seed-node", "172.64.1.1")
        val score = NodeScoreRecord(
            nodeKey = poolNode.uniqueKey(),
            nodeName = poolNode.name,
            speedMbps = 3.5,
            latencyMs = 700L,
            successRate = 1.0,
            score = 31.5,
            label = "CC",
            speedGrade = "C",
            latencyGrade = "C",
            eligible = true,
            reason = "ok",
            timestamp = 6_000L,
            stable = true,
        )
        val catalog = NodeDisplayClassifier.classify(
            snapshot = poolSnapshot(),
            pool = CandidatePool(nodes = listOf(poolNode)),
            scores = listOf(score),
            activeKey = poolNode.uniqueKey(),
            manualKey = null,
            autoSelect = true,
            nowMs = 10_000L,
        )
        val item = catalog.items(NodeDisplayGroup.POOL).single()
        assertEquals("CC", item.label)
        assertEquals(3.5, item.speedMbps, 0.0001)
        assertEquals(700L, item.latencyMs)
        assertEquals(31.5, item.scoreValue, 0.0001)
        assertTrue(item.eligible)
        assertTrue(item.stable)
        assertEquals(6_000L, item.sampledAtMs)
    }

    @Test
    fun showsQuarantineReasonAndRetestWait() {
        val quarantined = node("quarantined", "172.64.1.2")
        val retest = node("retest", "172.64.1.3")
        val snapshot = poolSnapshot().apply {
            candidates[quarantined.uniqueKey()] = NodeCandidateState(
                node = quarantined,
                nodeKey = quarantined.uniqueKey(),
                lastTestedAtMs = 5_000L,
                lastDecisionAtMs = 5_000L,
                quarantineUntilMs = 20_000L,
                lastQuarantineReason = "health_failover",
            )
            candidates[retest.uniqueKey()] = NodeCandidateState(
                node = retest,
                nodeKey = retest.uniqueKey(),
                retestAfterMs = 30_000L,
            )
            admittedKeys = mutableListOf(retest.uniqueKey())
        }
        val catalog = NodeDisplayClassifier.classify(
            snapshot = snapshot,
            pool = CandidatePool(nodes = emptyList()),
            scores = emptyList(),
            activeKey = null,
            manualKey = null,
            autoSelect = true,
            nowMs = 10_000L,
        )
        val q = catalog.items(NodeDisplayGroup.TESTED).single()
        assertEquals("隔离中", q.status)
        assertTrue(q.detail.contains("健康检查失败"))
        val wait = catalog.items(NodeDisplayGroup.ADMITTED).single()
        assertEquals("待测队列", wait.status)
        assertEquals("等待复测", wait.detail)
    }

    @Test
    fun displaysLowSpeedUsableAndHighLatencyFallbackWithoutAbsoluteGradeAsOnlyTruth() {
        val lowSpeed = node("low-speed", "172.64.1.4")
        val degraded = node("degraded", "172.64.1.5")
        val failed = node("failed", "172.64.1.6")
        val snapshot = poolSnapshot().apply {
            candidates[lowSpeed.uniqueKey()] = NodeCandidateState(
                node = lowSpeed,
                nodeKey = lowSpeed.uniqueKey(),
                lastLabel = "DD",
                lastDecisionSpeedMbps = 0.9,
                routineMedianLatencyMs = 800L,
                lastDecisionScore = 0.0,
                lastStable = true,
                lastEligible = false,
                qualityUsable = true,
                rankingSpeedMbps = 0.9,
                rankingSampleCount = 2,
                lastTestedAtMs = 9_000L,
                lastDecisionAtMs = 9_000L,
                validSamples = mutableListOf(
                    NodeSample(
                        "s1", "slot-1", "s1", "p", lowSpeed.uniqueKey(), 1L, 1L, 1,
                        SampleKind.ROUTINE, 256_000L, 800L, 200, 256_000L, 0.9, 100L,
                        timestampMs = 9_000L,
                    ),
                ),
            )
            candidates[degraded.uniqueKey()] = NodeCandidateState(
                node = degraded,
                nodeKey = degraded.uniqueKey(),
                lastLabel = "BC",
                lastDecisionSpeedMbps = 2.5,
                routineMedianLatencyMs = 3_200L,
                lastDecisionScore = 20.0,
                lastEligible = false,
                degradedUsable = true,
                rankingSpeedMbps = 2.5,
                rankingSampleCount = 2,
                lastTestedAtMs = 8_000L,
                lastDecisionAtMs = 8_000L,
                validSamples = mutableListOf(
                    NodeSample(
                        "s-deg", "slot-deg", "s1", "p", degraded.uniqueKey(), 1L, 1L, 1,
                        SampleKind.ROUTINE, 256_000L, 3_200L, 200, 256_000L, 2.5, 100L,
                        timestampMs = 8_000L,
                    ),
                ),
            )
            candidates[failed.uniqueKey()] = NodeCandidateState(
                node = failed,
                nodeKey = failed.uniqueKey(),
                lastDecisionSpeedMbps = 0.0,
                routineMedianLatencyMs = 500L,
                lastEligible = false,
                lastTestedAtMs = 7_000L,
                lastDecisionAtMs = 7_000L,
                validSamples = mutableListOf(
                    NodeSample(
                        "s2", "slot-2", "s1", "p", failed.uniqueKey(), 1L, 2L, 1,
                        SampleKind.ROUTINE, 256_000L, 500L, 200, 100_000L, 0.5, 100L,
                        complete = false, timestampMs = 7_000L,
                    ),
                ),
            )
        }
        val catalog = NodeDisplayClassifier.classify(
            snapshot, CandidatePool(nodes = emptyList()), emptyList(),
            activeKey = null, manualKey = null, autoSelect = true, nowMs = 10_000L,
        )
        val low = catalog.items(NodeDisplayGroup.TESTED).first { it.nodeKey == lowSpeed.uniqueKey() }
        assertEquals("可用（低速）", low.status)
        assertTrue(low.detail.contains("排名速度 0.90 Mbps"))
        assertTrue(low.qualityUsable)
        assertEquals(0.9, low.rankingSpeedMbps, 1e-6)
        assertEquals(2, low.rankingSampleCount)
        val deg = catalog.items(NodeDisplayGroup.TESTED).first { it.nodeKey == degraded.uniqueKey() }
        assertEquals("高延迟兜底可用", deg.status)
        assertTrue(deg.detail.contains("高延迟兜底") || deg.detail.contains("延迟较高"))
        val bad = catalog.items(NodeDisplayGroup.TESTED).first { it.nodeKey == failed.uniqueKey() }
        assertEquals("已测未达标", bad.status)
        assertTrue(bad.detail.contains("不完整") || bad.detail.contains("无有效下载样本"))
    }

    @Test
    fun stalePersistedQualityFlagsAreNotShownAsUsableAfterTtl() {
        val staleNode = node("stale-quality", "172.64.1.7")
        val old = 1_000L
        val now = old + com.vapk.core.config.AppDefaults.NODE_SAMPLE_TTL_MS + 1L
        val snapshot = poolSnapshot().apply {
            candidates[staleNode.uniqueKey()] = NodeCandidateState(
                node = staleNode,
                nodeKey = staleNode.uniqueKey(),
                qualityUsable = true,
                degradedUsable = true,
                rankingSpeedMbps = 3.0,
                rankingSampleCount = 1,
                lastDecisionSpeedMbps = 3.0,
                lastLabel = "CC",
                lastTestedAtMs = old,
                lastDecisionAtMs = old,
                validSamples = mutableListOf(
                    NodeSample(
                        "stale-1", "slot-s", "s1", "p", staleNode.uniqueKey(), 1L, 1L, 1,
                        SampleKind.ROUTINE, 256_000L, 500L, 200, 256_000L, 3.0, 100L,
                        timestampMs = old,
                    ),
                ),
            )
        }
        val catalog = NodeDisplayClassifier.classify(
            snapshot, CandidatePool(nodes = emptyList()), emptyList(),
            activeKey = null, manualKey = null, autoSelect = true, nowMs = now,
        )
        val item = catalog.items(NodeDisplayGroup.TESTED).single()
        assertEquals("已测未达标", item.status)
        assertFalse(item.qualityUsable)
        assertFalse(item.degradedUsable)
        assertEquals(1, item.rankingSampleCount)
        assertFalse(item.validSample)
    }

    @Test
    fun sortsPoolMembersByCurrentRankingSpeedWithActivePinnedFirst() {
        val active = node("active", "172.64.2.1")
        val slow = node("slow", "172.64.2.2")
        val fast = node("fast", "172.64.2.3")
        val snapshot = poolSnapshot().apply {
            activeNodeKey = active.uniqueKey()
            candidates[active.uniqueKey()] = NodeCandidateState(
                node = active,
                nodeKey = active.uniqueKey(),
                rankingSpeedMbps = 1.2,
                rankingSampleCount = 2,
            )
            candidates[slow.uniqueKey()] = NodeCandidateState(
                node = slow,
                nodeKey = slow.uniqueKey(),
                rankingSpeedMbps = 0.7,
                rankingSampleCount = 2,
            )
            candidates[fast.uniqueKey()] = NodeCandidateState(
                node = fast,
                nodeKey = fast.uniqueKey(),
                rankingSpeedMbps = 2.9,
                rankingSampleCount = 2,
            )
        }
        val catalog = NodeDisplayClassifier.classify(
            snapshot,
            CandidatePool(nodes = listOf(active, slow, fast)),
            emptyList(),
            activeKey = active.uniqueKey(),
            manualKey = null,
            autoSelect = true,
            nowMs = 10_000L,
        )
        val items = catalog.items(NodeDisplayGroup.POOL)
        assertEquals(
            listOf(active.uniqueKey(), fast.uniqueKey(), slow.uniqueKey()),
            items.map { it.nodeKey },
        )
        assertEquals(listOf(1, 2, 3), items.map { it.poolRank })
        assertTrue(items.first().active)
        assertEquals(2.9, items[1].rankingSpeedMbps, 1e-6)
        assertEquals(0.7, items[2].rankingSpeedMbps, 1e-6)
        assertTrue(items[1].detail.contains("#2"))
        assertTrue(items[2].detail.contains("#3"))
    }

    @Test
    fun sortsPoolMembersByRankingSpeedWhenActiveIsOutsidePool() {
        val active = node("active-outside", "172.64.3.1")
        val slow = node("slow", "172.64.3.2")
        val fast = node("fast", "172.64.3.3")
        val snapshot = poolSnapshot().apply {
            activeNodeKey = active.uniqueKey()
            candidates[active.uniqueKey()] = NodeCandidateState(
                node = active,
                nodeKey = active.uniqueKey(),
                rankingSpeedMbps = 0.5,
                rankingSampleCount = 2,
            )
            candidates[slow.uniqueKey()] = NodeCandidateState(
                node = slow,
                nodeKey = slow.uniqueKey(),
                rankingSpeedMbps = 0.4,
                rankingSampleCount = 2,
            )
            candidates[fast.uniqueKey()] = NodeCandidateState(
                node = fast,
                nodeKey = fast.uniqueKey(),
                rankingSpeedMbps = 3.1,
                rankingSampleCount = 2,
            )
        }
        val catalog = NodeDisplayClassifier.classify(
            snapshot,
            CandidatePool(nodes = listOf(slow, fast)),
            emptyList(),
            activeKey = active.uniqueKey(),
            manualKey = null,
            autoSelect = true,
            nowMs = 10_000L,
        )
        val items = catalog.items(NodeDisplayGroup.POOL)
        assertEquals(
            listOf(active.uniqueKey(), fast.uniqueKey(), slow.uniqueKey()),
            items.map { it.nodeKey },
        )
        assertEquals(listOf(1, 2, 3), items.map { it.poolRank })
        assertTrue(items.first().active)
        assertTrue(items[1].detail.contains("#2"))
        assertTrue(items[2].detail.contains("#3"))
    }

    @Test
    fun separatesRoutineRankingMetricsFromLatestConfirmDecisionSample() {
        val verified = node("CF电信优选9", "104.17.148.153")
        val now = 100_000_000L
        val routineAt = now - 60_000L
        val confirmAt = now - 5_000L
        val snapshot = poolSnapshot().apply {
            activeNodeKey = verified.uniqueKey()
            candidates[verified.uniqueKey()] = NodeCandidateState(
                node = verified,
                nodeKey = verified.uniqueKey(),
                source = NodeSource.ACTIVE,
                lastLabel = "BC",
                lastDecisionSpeedMbps = 10.6,
                lastDecisionScore = 53.3,
                lastDecisionAtMs = confirmAt,
                lastDecisionKind = SampleKind.CONFIRM,
                lastEligible = true,
                lastStable = true,
                lastTestedAtMs = confirmAt,
                routineMedianLatencyMs = 400L,
                routineMedianSpeedMbps = 1.59,
                rankingSpeedMbps = 1.59,
                rankingSampleCount = 1,
                validSamples = mutableListOf(
                    sample(verified, SampleKind.ROUTINE, 1.59, 400L, 256_000L, routineAt),
                    sample(verified, SampleKind.CONFIRM, 10.6, 1044L, 1_048_576L, confirmAt),
                ),
            )
        }
        val catalog = NodeDisplayClassifier.classify(
            snapshot,
            CandidatePool(nodes = listOf(verified)),
            emptyList(),
            activeKey = verified.uniqueKey(),
            manualKey = null,
            autoSelect = true,
            nowMs = now,
        )
        val item = catalog.items(NodeDisplayGroup.POOL).single()

        // Ranking metric stays on the fresh ROUTINE median.
        assertEquals(1.59, item.rankingSpeedMbps, 1e-6)
        assertEquals(1, item.rankingSampleCount)
        assertEquals(routineAt, item.rankingUpdatedAtMs)
        assertTrue(item.detail.contains("排名速度 1.59 Mbps（1 样本）"))

        // Displayed title fields are the latest decision (CONFIRM) sample, all same-source.
        assertEquals("BC", item.label)
        assertEquals(10.6, item.speedMbps, 1e-6)
        assertEquals(53.3, item.scoreValue, 1e-6)
        assertEquals(1044L, item.latencyMs)
        assertEquals(10.6, item.lastDecisionSpeedMbps, 1e-6)
        assertEquals("BC", item.lastDecisionLabel)
        assertEquals(53.3, item.lastDecisionScore, 1e-6)
        assertEquals(1044L, item.lastDecisionLatencyMs)
        assertEquals(SampleKind.CONFIRM, item.lastDecisionKind)
        assertEquals(confirmAt, item.lastDecisionAtMs)
        assertEquals(1_048_576L, item.lastDecisionSampleBytes)
        assertEquals(400L, item.routineMedianLatencyMs)
        assertFalse(item.lastDecisionStale)
    }

    @Test
    fun decisionLatencyIsSameSourceAsDecisionSpeedInsteadOfRoutineMedian() {
        val failed = node("CD-failed", "104.17.149.2")
        val now = 100_000_000L
        val routineAt = now - 60_000L
        val decisionAt = now - 10_000L
        val snapshot = poolSnapshot().apply {
            candidates[failed.uniqueKey()] = NodeCandidateState(
                node = failed,
                nodeKey = failed.uniqueKey(),
                lastLabel = "CD",
                lastDecisionSpeedMbps = 7.8,
                lastDecisionScore = 0.0,
                lastEligible = false,
                lastDecisionAtMs = decisionAt,
                lastDecisionKind = SampleKind.CONFIRM,
                lastTestedAtMs = decisionAt,
                routineMedianLatencyMs = 888L,
                routineMedianSpeedMbps = 4.14,
                rankingSpeedMbps = 4.14,
                rankingSampleCount = 1,
                validSamples = mutableListOf(
                    sample(failed, SampleKind.ROUTINE, 4.14, 888L, 256_000L, routineAt),
                    sample(failed, SampleKind.CONFIRM, 7.8, 2500L, 1_048_576L, decisionAt),
                ),
            )
        }
        val catalog = NodeDisplayClassifier.classify(
            snapshot,
            CandidatePool(nodes = emptyList()),
            emptyList(),
            activeKey = null,
            manualKey = null,
            autoSelect = true,
            nowMs = now,
        )
        val item = catalog.items(NodeDisplayGroup.TESTED).single()

        assertEquals("CD", item.label)
        assertEquals(7.8, item.speedMbps, 1e-6)
        assertEquals(0.0, item.scoreValue, 1e-6)
        // Latency follows the CD decision sample (2500 ms), not the routine median (888 ms).
        assertEquals(2500L, item.latencyMs)
        assertEquals(2500L, item.lastDecisionLatencyMs)
        assertEquals(888L, item.routineMedianLatencyMs)
        assertEquals(SampleKind.CONFIRM, item.lastDecisionKind)
        assertEquals(1_048_576L, item.lastDecisionSampleBytes)
    }

    @Test
    fun legacyRecordFallbackDoesNotForgeRankingSampleCountOrDecisionKind() {
        val poolNode = node("legacy-node", "172.64.9.1")
        val now = 100_000_000L
        val recordedAt = now - 60_000L
        val score = NodeScoreRecord(
            nodeKey = poolNode.uniqueKey(),
            nodeName = poolNode.name,
            speedMbps = 3.5,
            latencyMs = 700L,
            successRate = 1.0,
            score = 31.5,
            label = "CC",
            speedGrade = "C",
            latencyGrade = "C",
            eligible = true,
            reason = "ok",
            timestamp = recordedAt,
            stable = true,
        )
        val catalog = NodeDisplayClassifier.classify(
            snapshot = poolSnapshot(),
            pool = CandidatePool(nodes = listOf(poolNode)),
            scores = listOf(score),
            activeKey = poolNode.uniqueKey(),
            manualKey = null,
            autoSelect = true,
            nowMs = now,
        )
        val item = catalog.items(NodeDisplayGroup.POOL).single()

        assertEquals(3.5, item.rankingSpeedMbps, 1e-6)
        assertEquals(0, item.rankingSampleCount)
        assertEquals(0L, item.rankingUpdatedAtMs)
        assertFalse(item.detail.contains("1 样本"))
        assertTrue(item.detail.contains("历史速度 3.50 Mbps（无有效排名样本）"))
        assertNull(item.lastDecisionKind)
        assertEquals(recordedAt, item.lastDecisionAtMs)
        assertEquals(700L, item.lastDecisionLatencyMs)
        assertEquals(700L, item.latencyMs)
        assertEquals(0L, item.lastDecisionSampleBytes)
        assertEquals(-1L, item.routineMedianLatencyMs)
        assertFalse(item.lastDecisionStale)
    }

    @Test
    fun marksLastDecisionStaleOnlyAfterSampleTtl() {
        val fresh = node("fresh", "172.64.8.1")
        val stale = node("stale", "172.64.8.2")
        val now = 100_000_000L
        val freshAt = now - 1_000L
        val staleAt = now - com.vapk.core.config.AppDefaults.NODE_SAMPLE_TTL_MS - 1L
        val snapshot = poolSnapshot().apply {
            candidates[fresh.uniqueKey()] = NodeCandidateState(
                node = fresh,
                nodeKey = fresh.uniqueKey(),
                lastLabel = "CC",
                lastDecisionSpeedMbps = 2.0,
                lastDecisionScore = 20.0,
                lastDecisionAtMs = freshAt,
                lastDecisionKind = SampleKind.ROUTINE,
                lastTestedAtMs = freshAt,
                validSamples = mutableListOf(
                    sample(fresh, SampleKind.ROUTINE, 2.0, 500L, 256_000L, freshAt),
                ),
            )
            candidates[stale.uniqueKey()] = NodeCandidateState(
                node = stale,
                nodeKey = stale.uniqueKey(),
                lastLabel = "CC",
                lastDecisionSpeedMbps = 2.0,
                lastDecisionScore = 20.0,
                lastDecisionAtMs = staleAt,
                lastDecisionKind = SampleKind.ROUTINE,
                lastTestedAtMs = staleAt,
                validSamples = mutableListOf(
                    sample(stale, SampleKind.ROUTINE, 2.0, 500L, 256_000L, staleAt),
                ),
            )
        }
        val catalog = NodeDisplayClassifier.classify(
            snapshot,
            CandidatePool(nodes = listOf(fresh, stale)),
            emptyList(),
            activeKey = null,
            manualKey = null,
            autoSelect = true,
            nowMs = now,
        )
        val items = catalog.items(NodeDisplayGroup.POOL).associateBy { it.nodeKey }
        assertFalse(items.getValue(fresh.uniqueKey()).lastDecisionStale)
        assertTrue(items.getValue(stale.uniqueKey()).lastDecisionStale)
    }

    @Test
    fun activeItemCarriesActiveRefWhileNonActiveItemsKeepDefaults() {
        val active = node("active-ref", "172.64.7.1")
        val backup = node("backup-ref", "172.64.7.2")
        val snapshot = poolSnapshot().apply {
            activeNodeKey = active.uniqueKey()
            activeRefSpeedMbps = 1.98
            activeRefMeasuredAtMs = 5_000L
            activeRefSource = ActiveRefSource.CALIBRATION
            candidates[active.uniqueKey()] = NodeCandidateState(
                node = active,
                nodeKey = active.uniqueKey(),
                source = NodeSource.ACTIVE,
                lastLabel = "BC",
                lastDecisionSpeedMbps = 2.2,
                lastDecisionScore = 30.0,
                lastDecisionAtMs = 4_000L,
                lastDecisionKind = SampleKind.ROUTINE,
                lastTestedAtMs = 4_000L,
                rankingSpeedMbps = 1.98,
                rankingSampleCount = 2,
                validSamples = mutableListOf(
                    sample(active, SampleKind.ROUTINE, 1.98, 500L, 256_000L, 4_000L),
                ),
            )
            candidates[backup.uniqueKey()] = NodeCandidateState(
                node = backup,
                nodeKey = backup.uniqueKey(),
                lastLabel = "CC",
                lastDecisionSpeedMbps = 2.5,
                lastDecisionScore = 25.0,
                lastDecisionAtMs = 4_000L,
                lastDecisionKind = SampleKind.ROUTINE,
                lastTestedAtMs = 4_000L,
                rankingSpeedMbps = 2.5,
                rankingSampleCount = 1,
            )
        }
        val catalog = NodeDisplayClassifier.classify(
            snapshot,
            CandidatePool(nodes = listOf(backup, active)),
            emptyList(),
            activeKey = active.uniqueKey(),
            manualKey = null,
            autoSelect = true,
            nowMs = 10_000L,
        )
        val items = catalog.items(NodeDisplayGroup.POOL).associateBy { it.nodeKey }
        val activeItem = items.getValue(active.uniqueKey())
        val backupItem = items.getValue(backup.uniqueKey())

        assertEquals(1.98, activeItem.activeRefSpeedMbps!!, 1e-6)
        assertEquals(5_000L, activeItem.activeRefMeasuredAtMs)
        assertEquals(ActiveRefSource.CALIBRATION, activeItem.activeRefSource)
        assertTrue(activeItem.detail.contains("当前基准 1.98 Mbps（CALIBRATION）"))

        assertNull(backupItem.activeRefSpeedMbps)
        assertEquals(0L, backupItem.activeRefMeasuredAtMs)
        assertNull(backupItem.activeRefSource)
        assertFalse(backupItem.detail.contains("当前基准"))
    }

    @Test
    fun detailExtraStripsPrimaryMetricSegmentsSharedByBothClients() {
        val node = node("detail-node", "172.64.5.1")
        val snapshot = poolSnapshot().apply {
            candidates[node.uniqueKey()] = NodeCandidateState(
                node = node,
                nodeKey = node.uniqueKey(),
                lastLabel = "BC",
                lastDecisionSpeedMbps = 4.2,
                lastDecisionScore = 42.0,
                lastDecisionAtMs = 4_000L,
                lastDecisionKind = SampleKind.ROUTINE,
                lastTestedAtMs = 4_000L,
                rankingSpeedMbps = 4.2,
                rankingSampleCount = 1,
                qualityUsable = true,
                validSamples = mutableListOf(
                    sample(node, SampleKind.ROUTINE, 4.2, 500L, 256_000L, 4_000L),
                ),
            )
            activeNodeKey = node.uniqueKey()
        }
        val item = NodeDisplayClassifier.classify(
            snapshot,
            CandidatePool(nodes = listOf(node)),
            emptyList(),
            activeKey = node.uniqueKey(),
            manualKey = null,
            autoSelect = true,
            nowMs = 10_000L,
        ).items(NodeDisplayGroup.POOL).single()

        val extra = NodeDisplayText.detailExtra(item)
        assertFalse(extra.contains("优选池排名"))
        assertFalse(extra.contains("排名速度"))
        assertFalse(extra.contains("当前基准"))
        assertFalse(extra.contains("绝对评分参考"))
        assertTrue(extra.contains("质量可用"))
    }
}
