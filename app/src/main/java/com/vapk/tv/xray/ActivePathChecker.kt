package com.vapk.tv.xray

import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Checks the active VPN data path through Xray's local SOCKS inbound (127.0.0.1:10808).
 * Used on TV cold start to verify a cached node quickly and trigger fallback if it is dead.
 */
object ActivePathChecker {
    private const val SOCKS_HOST = "127.0.0.1"
    private const val SOCKS_PORT = 10808
    private const val TARGET_HOST = "cp.cloudflare.com"
    private const val TARGET_PORT = 80
    private const val TARGET_PATH = "/generate_204"

    fun check(timeoutMs: Int = 3000): Boolean {
        val socket = Socket()
        return try {
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(SOCKS_HOST, SOCKS_PORT), timeoutMs)
            val out = socket.getOutputStream()
            val input = BufferedInputStream(socket.getInputStream())

            // SOCKS5 no-auth greeting.
            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            val greeting = readExact(input, 2)
            if (greeting[0].toInt() != 5 || greeting[1].toInt() != 0) return false

            // CONNECT target domain.
            val hostBytes = TARGET_HOST.toByteArray(Charsets.US_ASCII)
            val req = ByteArray(4 + 1 + hostBytes.size + 2)
            req[0] = 5
            req[1] = 1
            req[2] = 0
            req[3] = 3
            req[4] = hostBytes.size.toByte()
            hostBytes.copyInto(req, 5)
            req[5 + hostBytes.size] = ((TARGET_PORT shr 8) and 0xFF).toByte()
            req[6 + hostBytes.size] = (TARGET_PORT and 0xFF).toByte()
            out.write(req)
            out.flush()

            val header = readExact(input, 4)
            if (header[0].toInt() != 5 || header[1].toInt() != 0) return false
            val addrType = header[3].toInt()
            when (addrType) {
                1 -> readExact(input, 4 + 2)
                3 -> {
                    val len = readExact(input, 1)[0].toInt() and 0xFF
                    readExact(input, len + 2)
                }
                4 -> readExact(input, 16 + 2)
                else -> return false
            }

            val http = "GET $TARGET_PATH HTTP/1.1\r\nHost: $TARGET_HOST\r\nConnection: close\r\n\r\n"
            out.write(http.toByteArray(Charsets.US_ASCII))
            out.flush()
            val line = readLine(input, 128)
            line.startsWith("HTTP/1.1 204") || line.startsWith("HTTP/1.0 204") ||
                line.startsWith("HTTP/1.1 200") || line.startsWith("HTTP/1.0 200")
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readExact(input: BufferedInputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) throw java.io.EOFException("unexpected EOF")
            offset += n
        }
        return buf
    }

    private fun readLine(input: BufferedInputStream, max: Int): String {
        val sb = StringBuilder()
        var prev = 0
        while (sb.length < max) {
            val b = input.read()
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
