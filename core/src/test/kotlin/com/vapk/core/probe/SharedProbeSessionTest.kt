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
    fun bootstrapProbeUsesExplicitTimeoutAndDoesNotRetry() {
        val speedTimeouts = ArrayList<Int>()
        var speedCalls = 0
        val session = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39007),
            preferences = prefs,
            request = { _, _, readBody, _, timeoutMs, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 500, responseDurationMs = 100)
                } else {
                    speedCalls++
                    speedTimeouts.add(timeoutMs)
                    throw IOException("synthetic reset")
                }
            },
        )
        val result = session.probeRoutineBootstrap(node, null, 4_321L)
        assertEquals(1, speedCalls)
        assertEquals(listOf(4_321), speedTimeouts)
        assertFalse(result.complete)
    }

    @Test
    fun quickProbeUsesSharedRequestResponseDurationAndActualBytes() {
        val diagnostics = ArrayList<ProbeDiagnostic>()
        val session = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39000),
            preferences = prefs,
            onDiagnostic = { diagnostics.add(it) },
            clock = { 1234L },
            request = { _, url, readBody, _, _, _ ->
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
            request = { _, url, readBody, maxBytes, _, _ ->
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
            request = { _, _, readBody, _, _, _ ->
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
            request = { _, _, readBody, _, _, _ ->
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
            request = { _, _, readBody, _, _, _ ->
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

    @Test
    fun routineUses256kSampleAndConfirmUses1MiBWithoutRetry() {
        val requested = ArrayList<Triple<String, Long, Boolean>>()
        val session = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39005),
            preferences = prefs,
            request = { _, _, readBody, maxBytes, _, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 1000, responseDurationMs = 200)
                } else {
                    requested.add(Triple("download", maxBytes, true))
                    HttpProbeResult(
                        status = 200,
                        bytesRead = maxBytes,
                        totalMs = 2_000,
                        bodyDurationMs = 1_000,
                        responseDurationMs = 1_200,
                    )
                }
            },
        )
        val routine = session.probeRoutine(node)
        assertEquals(256_000L, requested.single().second)
        assertEquals(2.048, routine.score.speedMbps, 0.001)
        requested.clear()
        val confirm = session.probeConfirm(node)
        assertEquals(1_048_576L, requested.single().second)
        assertEquals(8.388608, confirm.score.speedMbps, 0.001)

        // CONFIRM does not retry transient failures.
        var confirmCalls = 0
        val noRetry = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39006),
            preferences = prefs,
            request = { _, _, readBody, _, _, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 500, responseDurationMs = 100)
                } else {
                    confirmCalls++
                    throw IOException("reset")
                }
            },
        )
        val failed = noRetry.probeConfirm(node)
        assertEquals(1, confirmCalls)
        assertFalse(failed.score.eligible)

        // Cancellation before start prevents any request.
        val cancelled = CancellationSignal().apply { cancel() }
        val never = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39007),
            preferences = prefs,
            request = { _, _, _, _, _, signal ->
                signal?.throwIfCancelled()
                throw AssertionError("request must not run when cancelled")
            },
        )
        val cancelledResult = never.probeRoutine(node, cancelled)
        assertEquals(0.0, cancelledResult.score.speedMbps, 0.0001)
        assertFalse(cancelledResult.score.eligible)
        assertEquals(1, cancelledResult.metrics.failures)
    }

    @Test
    fun deepProbeUses256kTenSecondSingleAttempt() {
        var calls = 0
        var seenTimeout = -1
        var seenMaxBytes = -1L
        val session = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39010),
            preferences = prefs,
            request = { _, _, readBody, maxBytes, timeoutMs, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 800, responseDurationMs = 150)
                } else {
                    calls++
                    seenTimeout = timeoutMs
                    seenMaxBytes = maxBytes
                    throw IOException("reset")
                }
            },
        )
        val result = session.probeDeep(node)
        assertEquals(1, calls)
        assertEquals(10_000, seenTimeout)
        assertEquals(256_000L, seenMaxBytes)
        assertFalse(result.complete)
        assertEquals(com.vapk.core.scheduler.ErrorClass.CONNECTION_RESET, result.errorClass)
    }

    @Test
    fun serverTruncatedBodyFailsWithoutRetryAndClientCapSucceeds() {
        var calls = 0
        val truncated = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39008),
            preferences = prefs,
            request = { _, _, readBody, _, _, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 1000, responseDurationMs = 200)
                } else {
                    calls++
                    HttpProbeResult(
                        status = 200,
                        bytesRead = 500_000,
                        totalMs = 2_000,
                        bodyDurationMs = 1_500,
                        responseDurationMs = 1_800,
                        contentLength = 1_048_576,
                        truncatedByServer = true,
                    )
                }
            },
        )
        val failed = truncated.probeRoutine(node)
        assertEquals(1, calls)
        assertFalse(failed.complete)
        assertTrue(failed.truncatedByServer)
        assertEquals(com.vapk.core.scheduler.ErrorClass.TRUNCATED_BODY, failed.errorClass)
        assertFalse(failed.score.eligible)
        assertEquals(500_000L, failed.bytesRead)

        val capped = SharedProbeSession(
            portsByKey = mapOf(node.uniqueKey() to 39009),
            preferences = prefs,
            request = { _, _, readBody, _, _, _ ->
                if (!readBody) {
                    HttpProbeResult(status = 204, bytesRead = 0, totalMs = 1000, responseDurationMs = 200)
                } else {
                    HttpProbeResult(
                        status = 200,
                        bytesRead = 256_000,
                        totalMs = 1_500,
                        bodyDurationMs = 1_000,
                        responseDurationMs = 1_200,
                        contentLength = 1_048_576,
                        truncatedByServer = false,
                    )
                }
            },
        )
        val ok = capped.probeRoutine(node)
        assertTrue(ok.complete)
        assertFalse(ok.truncatedByServer)
        assertEquals(1_048_576L, ok.contentLength)
        assertEquals(256_000L, ok.bytesRead)
        assertEquals(2.048, ok.score.speedMbps, 0.001)
    }

    @Test
    fun cancellationSignalRunsListenersOnceAndRejectsAfterCancel() {
        val signal = CancellationSignal()
        var fired = 0
        signal.onCancel { fired++ }
        assertFalse(signal.isCancelled)
        signal.cancel()
        signal.cancel()
        assertTrue(signal.isCancelled)
        assertEquals(1, fired)
        var after = 0
        signal.onCancel { after++ }
        assertEquals(1, after)
        try {
            signal.throwIfCancelled()
            throw AssertionError("expected cancelled exception")
        } catch (_: ProbeCancelledException) {
        }
    }
}
