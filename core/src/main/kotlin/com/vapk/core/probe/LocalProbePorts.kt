package com.vapk.core.probe

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** Shared helpers for temporary per-node SOCKS probe cores on Android and Windows. */
object LocalProbePorts {
    fun allocate(
        count: Int,
        minPort: Int = 24_000,
        maxPort: Int = 60_000,
    ): Int {
        require(count in 1..(maxPort - minPort)) { "invalid probe port count: $count" }
        val slots = maxPort - minPort - count + 1
        val first = ((System.nanoTime() ushr 8) % slots).toInt()
        val attempts = minOf(slots, 400)
        for (attempt in 0 until attempts) {
            val base = minPort + ((first + attempt * count) % slots)
            var ok = true
            for (port in base until base + count) {
                try {
                    ServerSocket(port).close()
                } catch (_: Throwable) {
                    ok = false
                    break
                }
            }
            if (ok) return base
        }
        throw IOException("找不到可用的本地测速端口")
    }

    fun awaitListening(
        ports: Collection<Int>,
        timeoutMs: Long = 8_000,
        aliveCheck: (() -> Boolean)? = null,
    ) {
        if (ports.isEmpty()) return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (aliveCheck != null && !aliveCheck()) throw IOException("测速核心已退出")
            var ready = true
            for (port in ports) {
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress("127.0.0.1", port), 250)
                    }
                } catch (_: Throwable) {
                    ready = false
                    break
                }
            }
            if (ready) return
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("测速核心启动等待被中断")
            }
        }
        throw IOException("测速核心启动超时")
    }
}
