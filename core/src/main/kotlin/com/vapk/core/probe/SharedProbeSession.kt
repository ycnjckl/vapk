package com.vapk.core.probe

import com.vapk.core.config.AppDefaults
import com.vapk.core.model.NodeTestMetrics
import com.vapk.core.model.ProxyNode
import com.vapk.core.net.HttpProbeResult
import com.vapk.core.net.SocksHttpClient
import com.vapk.core.refresh.ProbeSession
import com.vapk.core.refresh.RefreshPreferences
import com.vapk.core.scheduler.ErrorClass
import com.vapk.core.scheduler.SampleEnvironment
import com.vapk.core.scoring.ScoringEngine
import java.net.SocketTimeoutException

/**
 * Shared probe implementation used by both Android and Windows. Platforms only start a temporary
 * Xray core exposing one local SOCKS port per candidate node; latency/download timing, retries,
 * throughput math and diagnostics live here so the two clients cannot drift again.
 */
class SharedProbeSession(
    private val portsByKey: Map<String, Int>,
    private val preferences: RefreshPreferences,
    private val onDiagnostic: ((ProbeDiagnostic) -> Unit)? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val request: (socksPort: Int, url: String, readBody: Boolean, maxBodyBytes: Long, timeoutMs: Int, signal: CancellationSignal?) -> HttpProbeResult =
        { port, url, readBody, maxBodyBytes, timeoutMs, signal ->
            SocksHttpClient.request(
                socksPort = port,
                url = url,
                readBody = readBody,
                maxBodyBytes = maxBodyBytes,
                timeoutMs = timeoutMs,
                signal = signal,
            )
        },
) : ProbeSession {
    override fun probeQuick(node: ProxyNode): ProbeResult = probeWith(
        node = node,
        speedUrl = AppDefaults.QUICK_SPEED_URL,
        downloadBytes = AppDefaults.QUICK_SPEED_BYTES,
        timeoutMs = AppDefaults.QUICK_PROBE_TIMEOUT_MS,
        retryTimeoutMs = AppDefaults.PROBE_RETRY_TIMEOUT_MS,
        signal = null,
    )

    override fun probeSustained(node: ProxyNode): ProbeResult = probeWith(
        node = node,
        speedUrl = preferences.speedTestUrl,
        downloadBytes = preferences.speedTestBytes.toLong(),
        timeoutMs = AppDefaults.SUSTAINED_PROBE_TIMEOUT_MS,
        retryTimeoutMs = AppDefaults.PROBE_RETRY_TIMEOUT_MS,
        signal = null,
    )

    override fun probeRoutine(node: ProxyNode, signal: CancellationSignal?): ProbeResult = probeWith(
        node = node,
        speedUrl = preferences.speedTestUrl,
        downloadBytes = preferences.routineSampleBytes,
        timeoutMs = clampTimeoutMs(preferences.routineTimeoutMs),
        retryTimeoutMs = clampTimeoutMs(preferences.routineRetryTimeoutMs),
        signal = signal,
    )

    override fun probeRoutineBootstrap(
        node: ProxyNode,
        signal: CancellationSignal?,
        timeoutMs: Long,
    ): ProbeResult = probeWith(
        node = node,
        speedUrl = preferences.speedTestUrl,
        downloadBytes = preferences.routineSampleBytes,
        timeoutMs = clampTimeoutMs(timeoutMs),
        retryTimeoutMs = null,
        signal = signal,
    )

    override fun probeConfirm(node: ProxyNode, signal: CancellationSignal?): ProbeResult = probeWith(
        node = node,
        speedUrl = preferences.speedTestUrl,
        downloadBytes = preferences.confirmSampleBytes,
        timeoutMs = clampTimeoutMs(preferences.confirmTimeoutMs),
        retryTimeoutMs = null,
        signal = signal,
    )

    override fun probeDeep(node: ProxyNode, signal: CancellationSignal?): ProbeResult = probeWith(
        node = node,
        speedUrl = preferences.speedTestUrl,
        downloadBytes = preferences.deepSampleBytes,
        timeoutMs = clampTimeoutMs(preferences.deepSampleTimeoutMs),
        retryTimeoutMs = null,
        signal = signal,
    )

    private fun clampTimeoutMs(value: Long): Int =
        value.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    override fun probeLatency(node: ProxyNode, signal: CancellationSignal?): Long {
        val port = portsByKey[node.uniqueKey()] ?: return -1L
        return probeLatency(port, signal, preferences.latencySlotTimeoutMs)
    }

    override fun probeLatencyForScreen(
        node: ProxyNode,
        signal: CancellationSignal?,
        timeoutMs: Long,
    ): Long {
        val port = portsByKey[node.uniqueKey()] ?: return -1L
        return probeLatency(port, signal, timeoutMs)
    }

    private fun probeWith(
        node: ProxyNode,
        speedUrl: String,
        downloadBytes: Long,
        timeoutMs: Int,
        retryTimeoutMs: Int?,
        signal: CancellationSignal?,
    ): ProbeResult {
        val port = portsByKey[node.uniqueKey()]
        if (port == null) {
            val metrics = ProbeCalculator.fromTransferResult(-1L, 0L, false, 0L)
            val score = ScoringEngine.score(metrics)
            emitDiagnostic(
                node, -1L, -1, 0L, 0L, 0L, 0L, "节点未在测速池中", score.label, score.eligible, score.speedMbps,
            )
            return ProbeResult(node, metrics, score, status = -1, errorClass = ErrorClass.OTHER, complete = false)
        }

        val latencyMs = probeLatency(port, signal, preferences.latencySlotTimeoutMs)
        var status = -1
        var bytesRead = 0L
        var totalMs = 0L
        var bodyMs = 0L
        var responseMs = 0L
        var contentLength = -1L
        var truncatedByServer = false
        var truncatedByLimit = false
        var attemptsUsed = 1
        var redirects = 0
        var errorClass = ErrorClass.NONE
        var error: String? = null
        val metrics: NodeTestMetrics
        if (latencyMs < 0L) {
            error = if (signal?.isCancelled == true) "cancelled" else "latency timeout"
            errorClass = if (signal?.isCancelled == true) ErrorClass.CANCELLED else ErrorClass.TIMEOUT_LATENCY
            metrics = ProbeCalculator.fromTransferResult(-1L, 0L, false, 0L)
        } else {
            var speedOk = false
            var measuredDurationMs = 0L
            val attempts = if (retryTimeoutMs != null) 2 else 1
            for (attempt in 0 until attempts) {
                attemptsUsed = attempt + 1
                try {
                    val attemptTimeout = if (attempt == 0) timeoutMs else minOf(timeoutMs, retryTimeoutMs ?: timeoutMs)
                    val res = request(
                        port,
                        speedUrl,
                        true,
                        downloadBytes,
                        attemptTimeout,
                        signal,
                    )
                    status = res.status
                    bytesRead = res.bytesRead
                    totalMs = res.totalMs
                    bodyMs = res.bodyDurationMs
                    responseMs = res.responseDurationMs
                    contentLength = res.contentLength
                    truncatedByServer = res.truncatedByServer
                    truncatedByLimit = res.truncatedByLimit
                    redirects += res.redirectCount.coerceAtLeast(0)
                    if (res.status in 200..299 && res.bytesRead > 0L && !res.truncatedByServer) {
                        measuredDurationMs = ProbeCalculator.transferDurationMs(
                            bytesRead = res.bytesRead,
                            bodyDurationMs = res.bodyDurationMs,
                            responseDurationMs = res.responseDurationMs,
                        )
                        speedOk = true
                        errorClass = ErrorClass.NONE
                        error = null
                        break
                    }
                    errorClass = when {
                        res.status !in 200..299 -> ErrorClass.PROXY_HTTP_STATUS
                        res.truncatedByServer -> ErrorClass.TRUNCATED_BODY
                        else -> ErrorClass.TRUNCATED_BODY
                    }
                    error = "speed status=$status bytes=$bytesRead contentLength=$contentLength " +
                        "truncated=$truncatedByServer bodyMs=$bodyMs responseMs=$responseMs"
                    // A truncated body is a definitive server response; retrying wastes budget.
                    if (res.truncatedByServer) break
                } catch (t: Throwable) {
                    status = -1
                    bytesRead = 0L
                    totalMs = 0L
                    bodyMs = 0L
                    responseMs = 0L
                    contentLength = -1L
                    truncatedByServer = false
                    truncatedByLimit = false
                    errorClass = when {
                        t is ProbeCancelledException || signal?.isCancelled == true -> ErrorClass.CANCELLED
                        t is SocketTimeoutException -> ErrorClass.TIMEOUT_TRANSFER
                        else -> ErrorClass.CONNECTION_RESET
                    }
                    error = "${t.javaClass.simpleName}: ${t.message ?: ""}"
                    // A real timeout usually repeats; don't double the wait. Cancellation stops immediately.
                    if (t is SocketTimeoutException || t is ProbeCancelledException || signal?.isCancelled == true) break
                }
            }
            metrics = if (speedOk) {
                ProbeCalculator.fromTransferResult(latencyMs, measuredDurationMs, true, bytesRead)
            } else {
                ProbeCalculator.fromTransferResult(latencyMs, 0L, false, 0L)
            }
        }
        val score = ScoringEngine.score(metrics)
        emitDiagnostic(
            node, latencyMs, status, bytesRead, totalMs, bodyMs, responseMs,
            error, score.label, score.eligible, score.speedMbps,
        )
        val complete = status in 200..299 && bytesRead > 0L && errorClass == ErrorClass.NONE && !truncatedByServer
        return ProbeResult(
            node = node,
            metrics = metrics,
            score = score,
            status = status,
            bytesRead = bytesRead,
            totalMs = totalMs,
            bodyDurationMs = bodyMs,
            responseDurationMs = responseMs,
            errorClass = errorClass,
            environment = SampleEnvironment.OK,
            complete = complete,
            expectedBytes = downloadBytes,
            contentLength = contentLength,
            truncatedByServer = truncatedByServer,
            truncatedByLimit = truncatedByLimit,
            attempts = attemptsUsed,
            redirectCount = redirects,
        )
    }

    /**
     * Measures application-level response latency (HTTP request sent -> headers received).
     * Excludes the temporary SOCKS/WS/TLS handshake, matching how users perceive node latency
     * and keeping Android/Windows comparable across different handshake speeds.
     */
    private fun probeLatency(port: Int, signal: CancellationSignal?, timeoutMs: Long): Long {
        return try {
            val res = request(
                port,
                preferences.latencyTestUrl,
                false,
                0L,
                clampTimeoutMs(timeoutMs),
                signal,
            )
            if (res.status in 200..399) res.responseDurationMs.coerceAtLeast(1L) else -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun emitDiagnostic(
        node: ProxyNode,
        latencyMs: Long,
        status: Int,
        bytesRead: Long,
        totalMs: Long,
        bodyMs: Long,
        responseMs: Long,
        error: String?,
        label: String,
        eligible: Boolean,
        speedMbps: Double,
    ) {
        val callback = onDiagnostic ?: return
        runCatching {
            callback(
                ProbeDiagnostic(
                    timestamp = clock(),
                    node = node,
                    latencyMs = latencyMs,
                    status = status,
                    bytesRead = bytesRead,
                    totalMs = totalMs,
                    bodyDurationMs = bodyMs,
                    responseDurationMs = responseMs,
                    error = error,
                    label = label,
                    eligible = eligible,
                    speedMbps = speedMbps,
                ),
            )
        }
    }
}
