package com.vapk.core.probe

import com.vapk.core.config.AppDefaults
import com.vapk.core.model.ProxyNode
import com.vapk.core.net.HttpProbeResult
import com.vapk.core.refresh.RefreshPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class SharedProbeSessionTest {
    private val node = ProxyNode(
        name = "test-node",
        type = "vless",
        server = "104.19.168.203",
        port = 443,
        uuid = "11111111-1111-1111-1111-111111111111",
        tls = true,
        servername = "example.com",
        network = "ws",
        wsPath = "/",
    )
    private val prefs = RefreshPreferences(
        autoSelect = true,
        latencyTestUrl = "http://cp.cloudflare.com/generate_204",
        speedTestUrl = "https://proof.ovh.net/files/1Mb.dat",
        speedTestBytes = 1_048_576,
    )

    @Test
    fun quickProbeUsesSharedRequestResponseDurationAndActualBytes() {
        val diagnostics = ArrayList<ProbeDiagnostic>()
        val session = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39000),
            preferences = prefs,
            onDiagnostic = { diagnostics.add(it) },
            clock = { 1234L },
            request = { _, url, readBody, _, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 2500, responseDurationMs = 220)
                } else {
                    assertEquals(AppDefaults.QUICK_SPEED_URL, url)
                    HttpProbeResult(
                        status = 200,
                        bytesRead = 65_324,
                        totalMs = 3_000,
                        bodyDurationMs = 2,
                        responseDurationMs = 500,
                    )
                }
            },
        )

        val result = session.probeQuick(node)
        assertEquals(220, result.metrics.latencyMs)
        assertEquals(500, result.metrics.downloadDurationMs)
        assertEquals(65_324, result.metrics.downloadBytes)
        assertEquals(1.045184, result.score.speedMbps, 0.0001)
        assertEquals(1, diagnostics.size)
        val d = diagnostics.single()
        assertEquals(1234L, d.timestamp)
        assertEquals(220, d.latencyMs)
        assertEquals(200, d.status)
        assertEquals(65_324, d.bytesRead)
        assertTrue(d.formatLine().contains("node=test-node"))
    }

    @Test
    fun sustainedProbeUsesBodyDurationForLargeFileAndDoesNotSubtractLatency() {
        val session = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39001),
            preferences = prefs,
            request = { _, url, readBody, maxBytes, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 2500, responseDurationMs = 220)
                } else {
                    assertEquals(prefs.speedTestUrl, url)
                    assertEquals(1_048_576L, maxBytes)
                    HttpProbeResult(
                        status = 200,
                        bytesRead = 1_048_576,
                        totalMs = 4_500,
                        bodyDurationMs = 4_000,
                        responseDurationMs = 4_300,
                    )
                }
            },
        )

        val result = session.probeSustained(node)
        assertEquals(220, result.metrics.latencyMs)
        assertEquals(4_000, result.metrics.downloadDurationMs)
        assertEquals(1_048_576, result.metrics.downloadBytes)
        assertEquals(2.097152, result.score.speedMbps, 0.0001)
        assertFalse(result.metrics.speedMbps < 2.0)
    }

    @Test
    fun latencyFailureSkipsDownloadAndReportsError() {
        var speedCalls = 0
        val diagnostics = ArrayList<ProbeDiagnostic>()
        val session = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39002),
            preferences = prefs,
            onDiagnostic = { diagnostics.add(it) },
            request = { _, _, readBody, _, _ ->
                if (!readBody) throw SocketTimeoutException("timeout")
                speedCalls++
                throw AssertionError("speed probe should not run")
            },
        )

        val result = session.probeQuick(node)
        assertEquals(0, speedCalls)
        assertEquals(0, result.metrics.successes)
        assertEquals(1, result.metrics.failures)
        assertFalse(result.score.eligible)
        assertEquals("latency timeout", diagnostics.single().error)
    }

    @Test
    fun transientSpeedFailureRetriesOnceButSocketTimeoutDoesNot() {
        var speedCalls = 0
        val retrySession = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39003),
            preferences = prefs,
            request = { _, _, readBody, _, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 2000, responseDurationMs = 200)
                } else {
                    speedCalls++
                    if (speedCalls == 1) throw IOException("connection reset")
                    HttpProbeResult(
                        status = 200,
                        bytesRead = 1_048_576,
                        totalMs = 4_300,
                        bodyDurationMs = 4_000,
                        responseDurationMs = 4_200,
                    )
                }
            },
        )
        val retryResult = retrySession.probeSustained(node)
        assertEquals(2, speedCalls)
        assertEquals(2.097152, retryResult.score.speedMbps, 0.0001)
        assertEquals(0, retryResult.metrics.failures)

        var timeoutCalls = 0
        val timeoutSession = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39004),
            preferences = prefs,
            request = { _, _, readBody, _, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 2000, responseDurationMs = 200)
                } else {
                    timeoutCalls++
                    throw SocketTimeoutException("read timeout")
                }
            },
        )
        val timeoutResult = timeoutSession.probeQuick(node)
        assertEquals(1, timeoutCalls)
        assertEquals(1, timeoutResult.metrics.failures)
        assertNotNull(timeoutResult.score.speedGrade)
        assertEquals(0.0, timeoutResult.score.speedMbps, 0.0001)
    }
}
