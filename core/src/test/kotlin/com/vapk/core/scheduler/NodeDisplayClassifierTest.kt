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
        assertEquals("已测合格", tested.first().status)
        val failed = tested.first { it.nodeKey == testedFailed.uniqueKey() }
        assertEquals("已测未达标", failed.status)
        assertTrue(failed.detail.contains("速度低于 2 Mbps"))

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
}
