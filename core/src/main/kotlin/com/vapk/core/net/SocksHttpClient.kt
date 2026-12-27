package com.vapk.core.net

import com.vapk.core.probe.CancellationSignal
import com.vapk.core.probe.ProbeCancelledException
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class HttpProbeResult(
    val status: Int,
    val bytesRead: Long,
    val totalMs: Long,
    val body: String? = null,
    /** Time spent reading the response body only (excludes connect/SOCKS/TLS/TTFB). */
    val bodyDurationMs: Long = 0L,
    /** Time from sending the HTTP request until response body/headers complete. */
    val responseDurationMs: Long = 0L,
    /** Declared Content-Length, or -1 when absent/invalid. */
    val contentLength: Long = -1L,
    /** True when the server ended the body before its declared Content-Length / terminal chunk. */
    val truncatedByServer: Boolean = false,
    /** True when the probe stopped because it reached the requested client sample cap. */
    val truncatedByLimit: Boolean = false,
    /** Number of HTTP redirect hops followed before the final response. */
    val redirectCount: Int = 0,
)

/**
 * Minimal HTTP/1.1 client over a local SOCKS5 proxy. Shared by desktop probing and exit-region
 * detection on both platforms.
 */
object SocksHttpClient {
    private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Vapk/1.0"

    fun request(
        socksPort: Int,
        url: String,
        readBody: Boolean,
        maxBodyBytes: Long,
        timeoutMs: Int,
        captureBody: Boolean = false,
        signal: CancellationSignal? = null,
    ): HttpProbeResult {
        signal?.throwIfCancelled()
        var current = URI(url)
        val deadlineNs = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        repeat(4) { hop ->
            signal?.throwIfCancelled()
            val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) throw SocketTimeoutException("request deadline exceeded")
            val r = requestOnce(socksPort, current, readBody, maxBodyBytes, remainingMs, captureBody, signal)
            val location = r.location
            if (r.status in setOf(301, 302, 303, 307, 308) && location != null) {
                current = current.resolve(location.replace(" ", "%20"))
                if (hop == 3) {
                    return HttpProbeResult(
                        r.status, r.bytesRead, r.totalMs, r.body, r.bodyDurationMs, r.responseDurationMs,
                        r.contentLength, r.truncatedByServer, r.truncatedByLimit, redirectCount = hop,
                    )
                }
            } else {
                return HttpProbeResult(
                    r.status, r.bytesRead, r.totalMs, r.body, r.bodyDurationMs, r.responseDurationMs,
                    r.contentLength, r.truncatedByServer, r.truncatedByLimit, redirectCount = hop,
                )
            }
        }
        throw IOException("too many redirects")
    }

    fun directRequest(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBodyBytes: Long = 25L * 1024L * 1024L,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 20_000,
    ): HttpProbeResult {
        var current = URI(url)
        val timeoutMs = (connectTimeoutMs + readTimeoutMs).coerceAtLeast(1_000)
        val deadlineNs = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        repeat(5) { hop ->
            val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) throw SocketTimeoutException("request deadline exceeded")
            val r = requestOnce(
                socksPort = null,
                uri = current,
                readBody = true,
                maxBodyBytes = maxBodyBytes,
                timeoutMs = remainingMs,
                captureBody = true,
                signal = null,
                headers = headers,
                connectTimeoutMs = connectTimeoutMs,
            )
            val location = r.location
            if (r.status in setOf(301, 302, 303, 307, 308) && location != null) {
                current = current.resolve(location.replace(" ", "%20"))
                if (hop == 4) {
                    return HttpProbeResult(
                        r.status, r.bytesRead, r.totalMs, r.body, r.bodyDurationMs, r.responseDurationMs,
                        r.contentLength, r.truncatedByServer, r.truncatedByLimit, redirectCount = hop,
                    )
                }
            } else {
                return HttpProbeResult(
                    r.status, r.bytesRead, r.totalMs, r.body, r.bodyDurationMs, r.responseDurationMs,
                    r.contentLength, r.truncatedByServer, r.truncatedByLimit, redirectCount = hop,
                )
            }
        }
        throw IOException("too many redirects")
    }

    /** HTTP(S) GET through a local SOCKS5 proxy, streaming body bytes into [sink]. */
    fun requestToStream(
        socksPort: Int,
        url: String,
        sink: java.io.OutputStream,
        headers: Map<String, String> = emptyMap(),
        maxBodyBytes: Long = 25L * 1024L * 1024L,
        timeoutMs: Int = 30_000,
        signal: CancellationSignal? = null,
    ): HttpProbeResult {
        signal?.throwIfCancelled()
        var current = URI(url)
        val deadlineNs = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        repeat(4) { hop ->
            signal?.throwIfCancelled()
            val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) throw SocketTimeoutException("request deadline exceeded")
            val r = requestOnce(
                socksPort = socksPort,
                uri = current,
                readBody = true,
                maxBodyBytes = maxBodyBytes,
                timeoutMs = remainingMs,
                captureBody = false,
                signal = signal,
                headers = headers,
                connectTimeoutMs = remainingMs,
                bodySink = sink,
            )
            val location = r.location
            if (r.status in setOf(301, 302, 303, 307, 308) && location != null) {
                current = current.resolve(location.replace(" ", "%20"))
                if (hop == 3) {
                    return HttpProbeResult(
                        r.status, r.bytesRead, r.totalMs, null, r.bodyDurationMs, r.responseDurationMs,
                        r.contentLength, r.truncatedByServer, r.truncatedByLimit, redirectCount = hop,
                    )
                }
            } else {
                return HttpProbeResult(
                    r.status, r.bytesRead, r.totalMs, null, r.bodyDurationMs, r.responseDurationMs,
                    r.contentLength, r.truncatedByServer, r.truncatedByLimit, redirectCount = hop,
                )
            }
        }
        throw IOException("too many redirects")
    }

    /** Direct IPv4-only GET streaming the response body into [sink]; used for rule assets. */
    fun directDownloadToStream(
        url: String,
        sink: java.io.OutputStream,
        headers: Map<String, String> = emptyMap(),
        maxBodyBytes: Long = 100L * 1024L * 1024L,
        connectTimeoutMs: Int = 20_000,
        readTimeoutMs: Int = 60_000,
    ): HttpProbeResult {
        var current = URI(url)
        val timeoutMs = (connectTimeoutMs + readTimeoutMs).coerceAtLeast(1_000)
        val deadlineNs = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        repeat(5) { hop ->
            val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) throw SocketTimeoutException("request deadline exceeded")
            val r = requestOnce(
                socksPort = null,
                uri = current,
                readBody = true,
                maxBodyBytes = maxBodyBytes,
                timeoutMs = remainingMs,
                captureBody = false,
                signal = null,
                headers = headers,
                connectTimeoutMs = connectTimeoutMs,
                bodySink = sink,
            )
            val location = r.location
            if (r.status in setOf(301, 302, 303, 307, 308) && location != null) {
                current = current.resolve(location.replace(" ", "%20"))
                if (hop == 4) {
                    return HttpProbeResult(
                        r.status, r.bytesRead, r.totalMs, null, r.bodyDurationMs, r.responseDurationMs,
                        r.contentLength, r.truncatedByServer, r.truncatedByLimit, redirectCount = hop,
                    )
                }
            } else {
                return HttpProbeResult(
                    r.status, r.bytesRead, r.totalMs, null, r.bodyDurationMs, r.responseDurationMs,
                    r.contentLength, r.truncatedByServer, r.truncatedByLimit, redirectCount = hop,
                )
            }
        }
        throw IOException("too many redirects")
    }

    private data class RawResult(
        val status: Int,
        val bytesRead: Long,
        val totalMs: Long,
        val location: String?,
        val body: String? = null,
        val bodyDurationMs: Long = 0L,
        val responseDurationMs: Long = 0L,
        val contentLength: Long = -1L,
        val truncatedByServer: Boolean = false,
        val truncatedByLimit: Boolean = false,
    )

    private fun requestOnce(
        socksPort: Int?,
        uri: URI,
        readBody: Boolean,
        maxBodyBytes: Long,
        timeoutMs: Int,
        captureBody: Boolean,
        signal: CancellationSignal?,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = timeoutMs,
        bodySink: java.io.OutputStream? = null,
    ): RawResult {
        val host = uri.host ?: throw IOException("invalid URL host: $uri")
        val https = uri.scheme.equals("https", ignoreCase = true)
        val port = if (uri.port > 0) uri.port else if (https) 443 else 80
        val path = buildString {
            append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
            uri.rawQuery?.let { append('?').append(it) }
        }
        val started = System.nanoTime()
        val deadlineNs = started + timeoutMs.toLong() * 1_000_000L
        fun remainingMs(): Int {
            signal?.throwIfCancelled()
            val remaining = (deadlineNs - System.nanoTime()) / 1_000_000L
            if (remaining <= 0L) throw SocketTimeoutException("request deadline exceeded")
            return remaining.coerceAtMost(timeoutMs.toLong()).toInt().coerceAtLeast(1)
        }
        var raw: Socket? = null
        var socket: Socket? = null
        val closeOnCancel: () -> Unit = {
            runCatching { socket?.close() }
            runCatching { raw?.close() }
            Unit
        }
        signal?.onCancel(closeOnCancel)
        try {
            signal?.throwIfCancelled()
            val baseSocket: Socket = if (socksPort != null) {
                val socks = Socket()
                raw = socks
                if (signal?.isCancelled == true) {
                    socks.close()
                    throw ProbeCancelledException()
                }
                socks.soTimeout = remainingMs()
                socks.tcpNoDelay = true
                socks.connect(InetSocketAddress("127.0.0.1", socksPort), remainingMs().coerceAtMost(5000))
                signal?.throwIfCancelled()
                val out = BufferedOutputStream(socks.getOutputStream())
                val inp = BufferedInputStream(socks.getInputStream())

                // SOCKS5 no-auth greeting.
                out.write(byteArrayOf(5, 1, 0))
                out.flush()
                val greeting = readExact(inp, 2)
                if (greeting[0].toInt() != 5 || greeting[1].toInt() != 0) throw IOException("SOCKS auth rejected")
                // CONNECT target domain.
                val hostBytes = host.toByteArray(StandardCharsets.US_ASCII)
                val connect = ByteArray(4 + 1 + hostBytes.size + 2)
                connect[0] = 5
                connect[1] = 1
                connect[2] = 0
                connect[3] = 3
                connect[4] = hostBytes.size.toByte()
                hostBytes.copyInto(connect, 5)
                connect[5 + hostBytes.size] = ((port shr 8) and 0xFF).toByte()
                connect[6 + hostBytes.size] = (port and 0xFF).toByte()
                out.write(connect)
                out.flush()

                val header = readExact(inp, 4)
                if (header[0].toInt() != 5 || header[1].toInt() != 0) throw IOException("SOCKS connect failed: ${header[1]}")
                when (header[3].toInt()) {
                    1 -> readExact(inp, 4 + 2)
                    3 -> {
                        val len = readExact(inp, 1)[0].toInt() and 0xFF
                        readExact(inp, len + 2)
                    }
                    4 -> readExact(inp, 16 + 2)
                    else -> throw IOException("unsupported SOCKS address type")
                }
                socks
            } else {
                val addresses: List<InetAddress> = InetAddress.getAllByName(host)
                    .filterIsInstance<Inet4Address>()
                if (addresses.isEmpty()) throw IOException("no IPv4 address for $host")
                var connected: Socket? = null
                var lastError: Throwable? = null
                for (addr in addresses) {
                    val remaining = remainingMs()
                    val candidate = Socket()
                    candidate.soTimeout = remaining
                    candidate.tcpNoDelay = true
                    try {
                        val connectBudget = if (connectTimeoutMs > 0) {
                            minOf(connectTimeoutMs.toLong(), remaining.toLong()).toInt().coerceAtLeast(1)
                        } else {
                            remaining
                        }
                        candidate.connect(InetSocketAddress(addr, port), connectBudget)
                        connected = candidate
                        break
                    } catch (e: Throwable) {
                        runCatching { candidate.close() }
                        lastError = e
                    }
                }
                val ok = connected ?: throw IOException("connect failed to $host", lastError)
                raw = ok
                ok
            }
            signal?.throwIfCancelled()
            val dataSocket: Socket = if (https) {
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = sslFactory.createSocket(baseSocket, host, port, true) as SSLSocket
                ssl.soTimeout = remainingMs()
                val params = ssl.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                ssl.sslParameters = params
                ssl.startHandshake()
                ssl
            } else baseSocket
            socket = dataSocket
            dataSocket.soTimeout = remainingMs()
            val dataOut = BufferedOutputStream(socket.getOutputStream())
            val dataIn = BufferedInputStream(socket.getInputStream())
            val hostHeader = if ((https && port != 443) || (!https && port != 80)) "$host:$port" else host
            val provided = headers.keys.map { it.trim().lowercase() }.toSet()
            val reqBuilder = StringBuilder()
            reqBuilder.append("GET ").append(path).append(" HTTP/1.1\r\n")
            reqBuilder.append("Host: ").append(hostHeader).append("\r\n")
            if ("user-agent" !in provided) reqBuilder.append("User-Agent: ").append(USER_AGENT).append("\r\n")
            if ("accept" !in provided) reqBuilder.append("Accept: */*\r\n")
            if ("connection" !in provided) reqBuilder.append("Connection: close\r\n")
            for ((rawName, rawValue) in headers) {
                val name = rawName.trim().replace(":", "").takeIf { it.isNotEmpty() } ?: continue
                val value = rawValue.replace("\r", "").replace("\n", "")
                reqBuilder.append(name).append(": ").append(value).append("\r\n")
            }
            reqBuilder.append("\r\n")
            val req = reqBuilder.toString()
            val requestStarted = System.nanoTime()
            dataOut.write(req.toByteArray(StandardCharsets.US_ASCII))
            dataOut.flush()

            val statusLine = readLine(dataIn)
            val parts = statusLine.split(' ', limit = 3)
            val status = parts.getOrNull(1)?.toIntOrNull() ?: throw IOException("bad HTTP status: $statusLine")
            var contentLength = -1L
            var location: String? = null
            var chunked = false
            while (true) {
                val line = readLine(dataIn)
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val name = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    if (name == "content-length") contentLength = value.toLongOrNull() ?: -1L
                    if (name == "location") location = value
                    if (name == "transfer-encoding" && value.lowercase().contains("chunked")) chunked = true
                }
            }
            if (!readBody) {
                val ended = System.nanoTime()
                val elapsed = (ended - started) / 1_000_000L
                val responseMs = ((ended - requestStarted) / 1_000_000L).coerceAtLeast(1L)
                return RawResult(status, 0, elapsed, location, responseDurationMs = responseMs, contentLength = contentLength)
            }
            if (status !in 200..299) {
                val ended = System.nanoTime()
                val elapsed = (ended - started) / 1_000_000L
                val responseMs = ((ended - requestStarted) / 1_000_000L).coerceAtLeast(1L)
                return RawResult(status, 0, elapsed, location, responseDurationMs = responseMs, contentLength = contentLength)
            }
            val bodyOut = if (captureBody) ByteArrayOutputStream() else null
            val bodyStarted = System.nanoTime()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            var hitClientCap = false
            var truncatedByServer = false
            if (chunked) {
                var finished = false
                var malformed = false
                outer@ while (true) {
                    if (maxBodyBytes > 0 && total >= maxBodyBytes) {
                        hitClientCap = true
                        break
                    }
                    val sizeLine = readLine(dataIn)
                    if (sizeLine.isEmpty()) {
                        truncatedByServer = true
                        break
                    }
                    val chunkSize = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                    if (chunkSize == null || chunkSize < 0L) {
                        malformed = true
                        break
                    }
                    if (chunkSize == 0L) {
                        // Consume optional trailers up to the terminating blank line.
                        while (true) {
                            val trailer = readLine(dataIn)
                            if (trailer.isEmpty()) break
                        }
                        finished = true
                        break
                    }
                    var remainingChunk = chunkSize
                    while (remainingChunk > 0L) {
                        socket.soTimeout = remainingMs()
                        val capRemaining = if (maxBodyBytes > 0) maxBodyBytes - total else Long.MAX_VALUE
                        if (capRemaining <= 0L) {
                            hitClientCap = true
                            break@outer
                        }
                        val want = minOf(buf.size.toLong(), remainingChunk, capRemaining).toInt()
                        val n = dataIn.read(buf, 0, want)
                        if (n < 0) {
                            truncatedByServer = true
                            break@outer
                        }
                        if (bodyOut != null) bodyOut.write(buf, 0, n)
                        bodySink?.write(buf, 0, n)
                        total += n
                        remainingChunk -= n
                    }
                    if (maxBodyBytes > 0 && total >= maxBodyBytes) {
                        hitClientCap = true
                        break
                    }
                    // Consume CRLF after chunk payload; EOF here means truncation.
                    val cr = dataIn.read()
                    val lf = if (cr >= 0) dataIn.read() else -1
                    if (cr != '\r'.code || lf != '\n'.code) {
                        truncatedByServer = true
                        break
                    }
                }
                if (!hitClientCap && !finished) truncatedByServer = true
            } else {
                val limit = when {
                    maxBodyBytes > 0 && contentLength > 0 -> minOf(maxBodyBytes, contentLength)
                    maxBodyBytes > 0 -> maxBodyBytes
                    else -> Long.MAX_VALUE
                }
                while (total < limit) {
                    socket.soTimeout = remainingMs()
                    val want = minOf(buf.size.toLong(), limit - total).toInt()
                    val n = dataIn.read(buf, 0, want)
                    if (n < 0) break
                    if (bodyOut != null) bodyOut.write(buf, 0, n)
                    bodySink?.write(buf, 0, n)
                    total += n
                }
                hitClientCap = maxBodyBytes > 0 && total >= maxBodyBytes
                truncatedByServer = contentLength > 0 && total < contentLength && !hitClientCap
            }
            val ended = System.nanoTime()
            val elapsed = (ended - started) / 1_000_000L
            val bodyMs = if (total > 0L) ((ended - bodyStarted) / 1_000_000L).coerceAtLeast(1L) else 0L
            val responseMs = ((ended - requestStarted) / 1_000_000L).coerceAtLeast(1L)
            val body = bodyOut?.toByteArray()?.toString(StandardCharsets.UTF_8)
            return RawResult(
                status, total, elapsed, location, body, bodyMs, responseMs,
                contentLength = contentLength,
                truncatedByServer = truncatedByServer,
                truncatedByLimit = hitClientCap,
            )
        } catch (e: Throwable) {
            if (signal?.isCancelled == true) throw ProbeCancelledException()
            throw e
        } finally {
            signal?.remove(closeOnCancel)
            runCatching { socket?.close() }
            if (socket !== raw) runCatching { raw?.close() }
        }
    }

    private fun readExact(inp: BufferedInputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = inp.read(buf, offset, count - offset)
            if (n < 0) throw IOException("unexpected EOF")
            offset += n
        }
        return buf
    }

    private fun readLine(inp: BufferedInputStream): String {
        val sb = StringBuilder()
        var prev = -1
        while (sb.length < 8192) {
            val b = inp.read()
            if (b < 0) break
            if (prev == '\r'.code && b == '\n'.code) {
                sb.setLength(sb.length - 1)
                break
            }
            sb.append(b.toChar())
            prev = b
        }
        return sb.toString()
    }
}
