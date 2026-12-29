package com.vapk.core.scheduler

import com.vapk.core.model.CandidatePool
import com.vapk.core.model.NodeScoreRecord
import com.vapk.core.model.ProxyNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
