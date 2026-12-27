package com.vapk.core.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread

class SocksHttpClientTest {
    private fun serveOnce(bodyBytes: Int, contentLength: Long, block: (HttpProbeResult) -> Unit) {
        val server = ServerSocket(0)
        val worker = thread(name = "socks-http-test-server") {
            runCatching {
                server.use { ss ->
                    ss.accept().use { client ->
                        client.soTimeout = 3000
                        val inp = BufferedInputStream(client.getInputStream())
                        val out = client.getOutputStream()
                        // SOCKS5 greeting.
                        val greeting = ByteArray(3)
                        var got = 0
                        while (got < 3) {
                            val n = inp.read(greeting, got, 3 - got)
                            if (n < 0) return@use
                            got += n
                        }
                        out.write(byteArrayOf(5, 0))
                        out.flush()
                        // SOCKS5 CONNECT request: 4 header + domain length + domain + port.
                        val head = ByteArray(5)
                        got = 0
                        while (got < 5) {
                            val n = inp.read(head, got, 5 - got)
                            if (n < 0) return@use
                            got += n
                        }
                        val hostLen = head[4].toInt() and 0xFF
                        val rest = ByteArray(hostLen + 2)
                        got = 0
                        while (got < rest.size) {
                            val n = inp.read(rest, got, rest.size - got)
                            if (n < 0) return@use
                            got += n
                        }
                        out.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
                        out.flush()
                        // Consume HTTP request headers.
                        var state = 0
                        while (state < 4) {
                            val b = inp.read()
                            if (b < 0) return@use
                            state = when {
                                state == 0 && b == '\r'.code -> 1
                                state == 1 && b == '\n'.code -> 2
                                state == 2 && b == '\r'.code -> 3
                                state == 3 && b == '\n'.code -> 4
                                b == '\r'.code -> 1
                                else -> 0
                            }
                        }
                        val headers = "HTTP/1.1 200 OK\r\nContent-Length: $contentLength\r\nConnection: close\r\n\r\n"
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        var remaining = bodyBytes
                        val chunk = ByteArray(16 * 1024) { 'x'.code.toByte() }
                        while (remaining > 0) {
                            val n = minOf(remaining, chunk.size)
                            out.write(chunk, 0, n)
                            remaining -= n
                        }
                        out.flush()
                        client.shutdownOutput()
                    }
                }
            }
        }
        val result = SocksHttpClient.request(
            socksPort = server.localPort,
            url = "http://example.com/body",
            readBody = true,
            maxBodyBytes = 2_000,
            timeoutMs = 3_000,
        )
        server.close()
        runCatching { worker.join(1500) }
        block(result)
    }

    @Test
    fun serverEndingBeforeContentLengthIsFlaggedAsTruncated() {
        serveOnce(bodyBytes = 500, contentLength = 1_000L) { res ->
            assertEquals(200, res.status)
            assertEquals(500L, res.bytesRead)
            assertEquals(1_000L, res.contentLength)
            assertTrue(res.truncatedByServer)
        }
    }

    @Test
    fun reachingClientSampleLimitBeforeContentLengthIsNotServerTruncation() {
        // Server declares a 1MB body but client only asks for a 256KB sample.
        serveOnce(bodyBytes = 1_000_000, contentLength = 1_000_000L) { res ->
            assertEquals(200, res.status)
            assertEquals(2_000L, res.bytesRead)
            assertEquals(1_000_000L, res.contentLength)
            assertFalse(res.truncatedByServer)
        }
    }
}
