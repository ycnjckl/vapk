package com.vapk.core.probe

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** Shared helpers for temporary per-node SOCKS probe cores on Android and Windows. */
object LocalProbePorts {
    /**
     * Allocates a contiguous free local port block away from common ephemeral ranges
     * (Linux/Android 32768-60999, Windows 49152-65535) and Windows reserved/excluded ranges.
     */
    fun allocate(
        count: Int,
        minPort: Int = 20_000,
        maxPort: Int = 32_000,
        reservedRanges: List<IntRange> = emptyList(),
        excludeBases: Set<Int> = emptySet(),
    ): Int {
        require(count in 1..(maxPort - minPort)) { "invalid probe port count: $count" }
        val slots = maxPort - minPort - count + 1
        val first = ((System.nanoTime() ushr 8) % slots).toInt()
        // Bounded scan: typical systems find a free block immediately; worst-case scan still
        // covers a large fraction of the safe 12000-port range before reporting exhaustion.
        val attempts = minOf(slots, 4_000)
        for (attempt in 0 until attempts) {
            val base = minPort + ((first + attempt * count) % slots)
            if (base in excludeBases) continue
            if ((base until base + count).any { port -> reservedRanges.any { port in it } }) continue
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
