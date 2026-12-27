package com.vapk.desktop

import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Best-effort Windows metered-network detection via NLM (`Get-NetConnectionProfile`).
 * Falls back to unmetered/non-roaming when PowerShell is unavailable or slow. Windows does not
 * expose a reliable roaming flag for Wi-Fi connections, so roaming remains false there.
 */
object WindowsNetworkStatus {
    private const val CACHE_TTL_MS = 5 * 60_000L
    private const val COMMAND_TIMEOUT_MS = 1_500L

    data class Snapshot(val metered: Boolean = false, val roaming: Boolean = false)

    private data class CacheEntry(val snapshot: Snapshot, val atMs: Long)

    private val lock = Any()
    @Volatile private var cache: CacheEntry? = null

    fun current(nowMs: Long = System.currentTimeMillis()): Snapshot {
        val entry = cache
        if (entry != null && nowMs >= entry.atMs && nowMs - entry.atMs <= CACHE_TTL_MS) {
            return entry.snapshot
        }
        synchronized(lock) {
            val existing = cache
            if (existing != null) {
                // A concurrent caller may have finished a slow query while this thread waited for
                // the lock; compare against the later timestamp instead of re-querying.
                val effectiveNow = maxOf(nowMs, existing.atMs)
                if (effectiveNow - existing.atMs <= CACHE_TTL_MS) return existing.snapshot
            }
            val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
            val snap = if (os.contains("win")) queryWindows() else Snapshot()
            val effectiveAt = maxOf(nowMs, existing?.atMs ?: 0L)
            cache = CacheEntry(snap, effectiveAt)
            return snap
        }
    }

    private fun queryWindows(): Snapshot {
        var proc: Process? = null
        try {
            val process = ProcessBuilder(
                "powershell",
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                "(Get-NetConnectionProfile | Select-Object -First 1).NetworkCostType",
            ).redirectErrorStream(true).start()
            proc = process
            val output = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { input ->
                        val buffer = CharArray(512)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            synchronized(output) { output.append(buffer, 0, n) }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = process.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!finished) return Snapshot()
            runCatching { reader.join(200) }
            return parseCostType(synchronized(output) { output.toString() })
        } catch (_: Throwable) {
            return Snapshot()
        } finally {
            proc?.let { process ->
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                if (process.isAlive) {
                    runCatching { process.destroyForcibly() }
                    runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }
                }
            }
        }
    }

    fun parseCostType(value: String): Snapshot {
        val normalized = value.trim().lowercase(Locale.ROOT)
        val metered = normalized == "fixed" || normalized == "variable"
        return Snapshot(metered = metered, roaming = false)
    }
}
