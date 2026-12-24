package com.vapk.core.subscription

import com.vapk.core.model.ClashSubscription
import com.vapk.core.model.ProxyNode
import com.vapk.core.model.RuleMode
import com.vapk.core.model.RoutingRule
import com.vapk.core.model.SubscriptionConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SubscriptionMergerTest {

    private fun node(server: String, port: Int = 443) = ProxyNode(
        name = "n-$server-$port",
        type = "vless",
        server = server,
        port = port,
        uuid = "uuid",
        tls = true,
        network = "ws",
        wsPath = "/ws",
    )

    private fun config(
        refreshCount: Int = 3,
        quota: Boolean = false,
        updateIntervalHours: Int = 12,
    ) = SubscriptionConfig(
        id = "s1",
        name = "test",
        url = "https://example.com/sub",
        refreshCount = refreshCount,
        quotaLimited = quota,
        updateIntervalHours = updateIntervalHours,
        ruleMode = RuleMode.EDGETUNNEL_BUILTIN,
    )

    @Test
    fun mergesThreeRefreshResultsAndRemovesDuplicates() {
        val s1 = ClashSubscription(nodes = listOf(node("a"), node("b")), rules = listOf(RoutingRule.parse("MATCH,DIRECT")!!))
        val s2 = ClashSubscription(nodes = listOf(node("b"), node("c")))
        val s3 = ClashSubscription(nodes = listOf(node("a"), node("d"), node("c")))
        val pool = SubscriptionMerger.merge(listOf(s1, s2, s3))
        assertEquals(listOf("a", "b", "c", "d"), pool.nodes.map { it.server })
        assertEquals(3, pool.duplicatesRemoved)
        assertEquals(1, pool.rules.size)
    }

    @Test
    fun refreshServiceFetchesThreeTimesAndMergesUniqueNodes() {
        val calls = AtomicInteger(0)
        val fetcher = object : SubscriptionFetcher {
            override fun fetch(url: String, headers: Map<String, String>): String {
                val call = calls.incrementAndGet()
                assertTrue(headers["User-Agent"]!!.contains("mihomo"))
                assertTrue(headers["Cache-Control"]!!.contains("no-cache"))
                val host = when (call) { 1 -> "a"; 2 -> "b"; else -> "c" }
                return """
                    proxies:
                      - {name: $host, type: vless, server: $host.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}
                      - {name: dup, type: vless, server: a.example.com, port: 443, uuid: u, tls: true, network: ws, ws-opts: {path: /ws}}
                """.trimIndent()
            }
        }
        val result = SubscriptionRefreshService(fetcher).refresh(config())
        assertEquals(3, calls.get())
        assertEquals(3, result.attempts)
        assertEquals(3, result.pool.nodes.size)
        assertEquals(3, result.pool.duplicatesRemoved)
    }

    @Test
    fun fastRefreshReturnsFirstSuccessfulAttemptWithoutWaitingForSlowOnes() {
        val fetcher = object : SubscriptionFetcher {
            override fun fetch(url: String, headers: Map<String, String>): String {
                return when (headers["X-Vapk-Refresh"]!!.substringBefore("-")) {
                    "1" -> {
                        Thread.sleep(3000)
                        "proxies: [{name: slow, type: vless, server: slow.example.com, port: 443, uuid: u, tls: true, network: ws}]"
                    }
                    "2" -> "proxies: [{name: fast, type: vless, server: fast.example.com, port: 443, uuid: u, tls: true, network: ws}]"
                    else -> throw RuntimeException("temporary error")
                }
            }
        }
        val started = System.currentTimeMillis()
        val result = SubscriptionRefreshService(fetcher).refreshFastFirst(config())
        val elapsed = System.currentTimeMillis() - started
        assertEquals(listOf("fast.example.com"), result.pool.nodes.map { it.server })
        assertTrue("fast refresh should not wait for slow attempt, took ${elapsed}ms", elapsed < 2000)
    }

    @Test
    fun refreshToleratesPartialFailure() {
        val calls = AtomicInteger(0)
        val fetcher = object : SubscriptionFetcher {
            override fun fetch(url: String, headers: Map<String, String>): String {
                val call = calls.incrementAndGet()
                if (call == 2) throw RuntimeException("network error")
                return "proxies: [{name: n$call, type: vless, server: ok$call.example.com, port: 443, uuid: u, tls: true, network: ws}]"
            }
        }
        val result = SubscriptionRefreshService(fetcher).refresh(config())
        assertEquals(2, result.pool.nodes.size)
        assertEquals(1, result.failures.size)
        assertTrue(result.failures[0].contains("network error"))
    }

    @Test
    fun refreshFailsWhenAllAttemptsFail() {
        val fetcher = object : SubscriptionFetcher {
            override fun fetch(url: String, headers: Map<String, String>): String = throw RuntimeException("down")
        }
        assertThrows(SubscriptionRefreshException::class.java) {
            SubscriptionRefreshService(fetcher).refresh(config())
        }
    }

    @Test
    fun quotaGuardLimitsRefreshesForCachedQuotaSubscription() {
        val quota = config(refreshCount = 3, quota = true, updateIntervalHours = 12)
        val now = 1_000_000_000L
        assertEquals(1, QuotaGuard.effectiveRefreshCount(quota, hasCachedNodes = true, now = now, lastUpdatedAt = now - 1000))
        assertEquals(3, QuotaGuard.effectiveRefreshCount(quota, hasCachedNodes = true, now = now, lastUpdatedAt = now - 24 * 3_600_000L))
        assertEquals(3, QuotaGuard.effectiveRefreshCount(quota, hasCachedNodes = false, now = now, lastUpdatedAt = null))
        assertEquals(3, QuotaGuard.effectiveRefreshCount(config(quota = false), true, now, now))
    }

    @Test
    fun quotaGuardEnforcesDailyTestBudget() {
        val quota = config(quota = true).copy(dailyTestBudgetMb = 10)
        val tenMb = 10L * 1024 * 1024
        assertTrue(QuotaGuard.canRunSpeedTest(quota, usedBytesToday = 0, plannedBytes = tenMb / 2))
        assertTrue(!QuotaGuard.canRunSpeedTest(quota, usedBytesToday = tenMb / 2, plannedBytes = tenMb))
        assertTrue(QuotaGuard.canRunSpeedTest(config(quota = false).copy(dailyTestBudgetMb = 1), 0, tenMb))
    }
}
