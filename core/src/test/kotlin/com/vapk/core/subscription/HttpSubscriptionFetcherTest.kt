package com.vapk.core.subscription

import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.URI
import kotlin.concurrent.thread

class HttpSubscriptionFetcherTest {
    @Test
    fun ignoresSystemHttpProxyAndConnectsDirect() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val body = "proxies:\n  - {name: direct, type: ss, server: 127.0.0.1, port: 1, cipher: aes-128-gcm, password: p}\n"
        val responder = thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val buf = ByteArray(1024)
                var seen = 0
                while (seen < 4) {
                    val n = input.read(buf)
                    if (n < 0) break
                    seen += n
                    if (String(buf, 0, seen).contains("\r\n\r\n")) break
                }
                val bytes = body.toByteArray(Charsets.UTF_8)
                val header = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().write(bytes)
                socket.getOutputStream().flush()
            }
        }
        val original = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI?): MutableList<Proxy> =
                mutableListOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)))
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) {}
        })
        try {
            val fetcher = HttpSubscriptionFetcher(connectTimeoutMs = 1500, readTimeoutMs = 1500, maxAttempts = 1)
            val result = fetcher.fetch("http://127.0.0.1:${server.localPort}/sub.yaml", emptyMap())
            assertTrue(result.contains("name: direct"))
        } finally {
            ProxySelector.setDefault(original)
            runCatching { server.close() }
            responder.join(1000)
        }
    }

    @Test
    fun retriesOnceAfterReadTimeout() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val body = "proxies:\n  - {name: a, type: ss, server: 127.0.0.1, port: 1, cipher: aes-128-gcm, password: p}\n"
        val responder = thread(isDaemon = true) {
            val first = server.accept()
            Thread.sleep(700)
            runCatching { first.close() }
            val second = server.accept()
            second.use { socket ->
                val input = socket.getInputStream()
                val buf = ByteArray(1024)
                var seen = 0
                while (seen < 4) {
                    val n = input.read(buf)
                    if (n < 0) break
                    seen += n
                    if (String(buf, 0, seen).contains("\r\n\r\n")) break
                }
                val bytes = body.toByteArray(Charsets.UTF_8)
                val header = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().write(bytes)
                socket.getOutputStream().flush()
            }
        }
        try {
            val fetcher = HttpSubscriptionFetcher(
                connectTimeoutMs = 500,
                readTimeoutMs = 500,
                maxAttempts = 2,
            )
            val result = fetcher.fetch("http://127.0.0.1:${server.localPort}/sub.yaml", emptyMap())
            assertTrue(result.contains("name: a"))
        } finally {
            runCatching { server.close() }
            responder.join(1000)
        }
    }
}
