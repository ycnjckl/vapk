package com.vapk.core.scheduler

import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared local JSONL diagnostics writer: single daemon worker, bounded queue, per-schema files
 * (scheduler-events/probe-samples/decisions/network-events/health/events), 4MiB segments, strict
 * total-size cap and keep-days pruning. Never blocks callers or propagates write failures.
 * Quiet when [enabled] returns false so a default-off switch creates no directory/files.
 */
class DiagnosticsFileWriter(
    private val dir: File,
    private val maxTotalBytes: Long = 20_971_520L,
    private val segmentBytes: Long = 4_194_304L,
    private val keepDays: Int = 7,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val redactEndpoints: Boolean = false,
    private val enabled: () -> Boolean = { true },
    private val metaFields: Map<String, Any?> = emptyMap(),
    private val onWriteError: ((Throwable) -> Unit)? = null,
) : DiagnosticsSink, Closeable {
    private data class PendingEvent(
        val schema: String,
        val line: String,
        val epoch: Long,
        val barrier: java.util.concurrent.CountDownLatch? = null,
    )

    private class StreamState {
        var day: String = ""
        var segment: Int = 0
        var size: Long = 0L
        var writer: BufferedWriter? = null
        var currentFile: File? = null
    }

    private val queue = ArrayBlockingQueue<PendingEvent>(1024)
    private val dropped = AtomicLong(0L)
    private val droppedTotal = AtomicLong(0L)
    private val writeErrors = AtomicLong(0L)
    private val clearEpoch = AtomicLong(0L)
    private val running = AtomicBoolean(true)
    private val started = AtomicBoolean(false)
    private var worker: Thread? = null
    private val writeLock = Any()
    private val streams = HashMap<String, StreamState>()
    private var metaWritten = false
    private var lastPruneAtMs = 0L
    private var lastErrorReportAtMs = 0L

    override fun emit(schema: String, event: String, fields: Map<String, Any?>) {
        if (!running.get() || !enabled()) return
        val line = formatLine(schema, event, fields)
        ensureWorker()
        if (!queue.offer(PendingEvent(schema, line, clearEpoch.get()))) {
            dropped.incrementAndGet()
            droppedTotal.incrementAndGet()
        }
    }

    /** Flush queued events and open writers before export; safe while the worker is active. */
    fun flush() {
        synchronized(writeLock) {
            streams.values.forEach { runCatching { it.writer?.flush() } }
        }
    }

    /** Waits (bounded) for events already queued before flushing, so exports include them. */
    fun flushPending(timeoutMs: Long = 1500L) {
        if (running.get() && started.get()) {
            val latch = java.util.concurrent.CountDownLatch(1)
            val barrier = PendingEvent("", "", clearEpoch.get(), latch)
            if (queue.offer(barrier)) {
                runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
            }
        }
        flush()
    }

    /** Clears every diagnostics file and resets open handles/queues; writer remains usable. */
    fun clearAll(): Boolean {
        clearEpoch.incrementAndGet()
        queue.clear()
        dropped.set(0L)
        synchronized(writeLock) {
            streams.values.forEach { runCatching { it.writer?.close() } }
            streams.clear()
            dir.listFiles()?.forEach { f -> runCatching { if (f.isFile) f.delete() else f.deleteRecursively() } }
            metaWritten = false
            lastPruneAtMs = clock()
        }
        return true
    }

    /** Total events dropped because the bounded queue was full (for tests/status). */
    fun droppedCount(): Long = droppedTotal.get()

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        val w = worker
        if (w != null && w !== Thread.currentThread()) {
            runCatching { w.join(3000L) }
        }
        synchronized(writeLock) {
            streams.values.forEach { st ->
                runCatching { st.writer?.flush() }
                runCatching { st.writer?.close() }
                st.writer = null
            }
            streams.clear()
            pruneLocked()
        }
    }

    private fun ensureWorker() {
        if (!started.compareAndSet(false, true)) return
        worker = Thread({ workerLoop() }, "vapk-diagnostics").apply {
            isDaemon = true
            start()
        }
    }

    private fun workerLoop() {
        var lastFlush = System.currentTimeMillis()
        writeMetaIfNeeded()
        while (running.get() || !queue.isEmpty()) {
            try {
                val pending = queue.poll(250L, TimeUnit.MILLISECONDS)
                if (pending != null) writePending(pending)
                val drops = dropped.getAndSet(0L)
                if (drops > 0L) {
                    writePending(
                        PendingEvent(
                            "scheduler-events/1",
                            formatLine(
                                "scheduler-events/1", "diagnostics_dropped",
                                mapOf("droppedCount" to drops, "droppedTotal" to droppedTotal.get()),
                            ),
                            clearEpoch.get(),
                        ),
                    )
                }
                val now = clock()
                if (now - lastFlush >= 1000L) {
                    synchronized(writeLock) { streams.values.forEach { runCatching { it.writer?.flush() } } }
                    lastFlush = now
                }
                if (now - lastPruneAtMs >= 30_000L) {
                    synchronized(writeLock) { pruneLocked() }
                    lastPruneAtMs = now
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                reportWriteError(t)
            }
        }
        runCatching { writerLoopClose() }
    }

    private fun writerLoopClose() {
        while (true) {
            val pending = queue.poll() ?: break
            writePending(pending)
        }
        val drops = dropped.getAndSet(0L)
        if (drops > 0L) {
            writePending(
                PendingEvent(
                    "scheduler-events/1",
                    formatLine(
                        "scheduler-events/1", "diagnostics_dropped",
                        mapOf("droppedCount" to drops, "droppedTotal" to droppedTotal.get()),
                    ),
                    clearEpoch.get(),
                ),
            )
        }
        synchronized(writeLock) {
            streams.values.forEach { st ->
                runCatching { st.writer?.flush() }
                runCatching { st.writer?.close() }
                st.writer = null
            }
        }
    }

    private fun writePending(pending: PendingEvent) {
        if (pending.barrier != null) {
            pending.barrier.countDown()
            return
        }
        val bytes = pending.line.toByteArray(Charsets.UTF_8).size + 1
        synchronized(writeLock) {
            if (pending.epoch != clearEpoch.get()) return
            if (!metaWritten) writeMetaIfNeeded()
            val prefix = prefixForSchema(pending.schema)
            val state = streams.getOrPut(prefix) { StreamState() }
            val day = dayKey(clock())
            val effectiveSegmentBytes = maxOf(1L, minOf(segmentBytes, maxTotalBytes))
            if (state.writer == null || day != state.day || (state.size > 0L && state.size + bytes > effectiveSegmentBytes)) {
                runCatching { state.writer?.close() }
                state.writer = null
                openNext(prefix, state, day, effectiveSegmentBytes)
            }
            val w = state.writer
            if (w == null) {
                reportWriteError(IOException("diagnostics writer unavailable"))
                return
            }
            try {
                w.write(pending.line)
                w.newLine()
                state.size += bytes
                if (totalBytesLocked() > maxTotalBytes) pruneLocked()
            } catch (t: Throwable) {
                reportWriteError(t)
                runCatching { state.writer?.close() }
                state.writer = null
            }
        }
    }

    private fun openNext(prefix: String, state: StreamState, day: String, effectiveSegmentBytes: Long) {
        runCatching { dir.mkdirs() }
        if (day != state.day) {
            state.day = day
            state.segment = 0
        } else {
            state.segment += 1
        }
        var file = File(dir, "$prefix-$day-${String.format(Locale.US, "%02d", state.segment)}.jsonl")
        while (file.exists() && file.length() >= effectiveSegmentBytes) {
            state.segment += 1
            file = File(dir, "$prefix-$day-${String.format(Locale.US, "%02d", state.segment)}.jsonl")
        }
        state.size = if (file.exists()) file.length() else 0L
        state.currentFile = file
        val fos = FileOutputStream(file, true)
        state.writer = BufferedWriter(OutputStreamWriter(fos, Charsets.UTF_8))
        pruneLocked()
    }

    private fun totalBytesLocked(): Long =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }?.sumOf { it.length() } ?: 0L

    private fun pruneLocked() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            ?.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name }) ?: return
        val currentNames = streams.values.mapNotNull { it.currentFile?.name }.toSet()
        val cutoff = clock() - keepDays.coerceAtLeast(1) * 24L * 3_600_000L
        for (f in files) {
            if (f.name !in currentNames && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
        fun allFiles(): List<File> =
            dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }?.toList().orEmpty()
        var total = allFiles().sumOf { it.length() }
        if (total <= maxTotalBytes) return
        val remaining = allFiles().sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (f in remaining) {
            if (total <= maxTotalBytes) break
            if (f.name in currentNames) continue
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) total -= len
        }
        if (total <= maxTotalBytes) return
        // Hard cap: even active streams may be rotated out when total exceeds the configured cap.
        val activeFiles = allFiles().sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (f in activeFiles) {
            if (total <= maxTotalBytes) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                total -= len
                streams.values.forEach { st ->
                    if (st.currentFile?.name == f.name) {
                        runCatching { st.writer?.close() }
                        st.writer = null
                        st.currentFile = null
                        st.size = 0L
                    }
                }
            }
        }
    }

    private fun writeMetaIfNeeded() {
        if (metaWritten) return
        synchronized(writeLock) {
            if (metaWritten) return
            runCatching {
                dir.mkdirs()
                val fields = LinkedHashMap<String, Any?>()
                fields.putAll(metaFields)
                fields["schemaVersion"] = 1
                fields["createdAt"] = clock()
                DiagnosticsMeta.write(dir, fields)
            }.onFailure { reportWriteError(it) }
            metaWritten = true
            lastPruneAtMs = clock()
        }
    }

    private fun prefixForSchema(schema: String): String {
        val lower = schema.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("scheduler-events") -> "scheduler-events"
            lower.startsWith("probe-samples") -> "probe-samples"
            lower.startsWith("decisions") -> "decisions"
            lower.startsWith("network-events") -> "network-events"
            lower.startsWith("health") -> "health"
            else -> "events"
        }
    }

    private fun formatLine(schema: String, event: String, fields: Map<String, Any?>): String {
        val sanitized = DiagnosticsPrivacy.sanitize(fields, redactEndpoints) as? Map<String, Any?> ?: emptyMap()
        val payload = LinkedHashMap<String, Any?>()
        payload.putAll(sanitized.filterKeys { it !in headerKeys })
        payload["v"] = 1
        payload["schema"] = schema
        payload["event"] = event
        payload["ts"] = clock()
        var line = JsonlDiagnosticsSink.toJson(payload)
        if (line.toByteArray(Charsets.UTF_8).size > DiagnosticsPrivacy.MAX_EVENT_BYTES) {
            val compact = LinkedHashMap(payload)
            compact.entries
                .filter { it.key !in headerKeys && it.value is String && (it.value as String).length > 64 }
                .sortedByDescending { (it.value as String).length }
                .forEach { (k, v) -> compact[k] = (v as String).take(64) + "..." }
            line = JsonlDiagnosticsSink.toJson(compact)
        }
        if (line.toByteArray(Charsets.UTF_8).size > DiagnosticsPrivacy.MAX_EVENT_BYTES) {
            val minimal = LinkedHashMap<String, Any?>()
            minimal["v"] = 1
            minimal["schema"] = schema
            minimal["event"] = event
            minimal["ts"] = clock()
            minimal["truncated"] = true
            minimal["originalBytes"] = line.length
            line = JsonlDiagnosticsSink.toJson(minimal)
        }
        return line
    }

    private fun reportWriteError(t: Throwable) {
        val count = writeErrors.incrementAndGet()
        val now = clock()
        if (now - lastErrorReportAtMs >= 10 * 60_000L) {
            lastErrorReportAtMs = now
            runCatching { onWriteError?.invoke(t) }
            runCatching { System.err.println("vapk diagnostics write error ($count): ${t.javaClass.simpleName}") }
        }
    }

    private fun dayKey(ts: Long): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ts))

    companion object {
        private val headerKeys = setOf("v", "schema", "event", "ts")
    }
}

/** Safe local meta whitelist writer/reader. Never exports raw unknown or sensitive fields. */
object DiagnosticsMeta {
    private val allowedKeys = setOf(
        "schemaVersion", "createdAt", "updatedAt", "generatedAt", "platform", "appVersion",
        "osApi", "deviceModel", "configVersion", "sessionId", "diagnosticsDeepEnabled",
        "deepWindowIncluded", "speedUrlKey", "latencyUrlKey", "redactionApplied", "redaction", "xrayIncluded",
    )

    fun write(dir: File, fields: Map<String, Any?>): Boolean = runCatching {
        dir.mkdirs()
        val safe = sanitizeMeta(fields)
        val file = File(dir, "meta.json")
        val tmp = File(dir, "meta.json.tmp")
        tmp.writeText(JsonlDiagnosticsSink.toJson(safe))
        try {
            java.nio.file.Files.move(
                tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Throwable) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }.isSuccess

    fun readSanitized(dir: File): Map<String, Any?>? = runCatching {
        val file = File(dir, "meta.json")
        if (!file.isFile) return null
        val parsed = com.vapk.core.config.SimpleJson.parseObject(file.readText()) ?: return null
        sanitizeMeta(parsed)
    }.getOrNull()

    private fun sanitizeMeta(fields: Map<*, *>): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((rawKey, rawValue) in fields) {
            val key = rawKey?.toString() ?: continue
            if (key !in allowedKeys) continue
            val safe = DiagnosticsPrivacy.sanitize(rawValue, redactEndpoints = false) as? String
            out[key] = safe ?: rawValue?.let { DiagnosticsPrivacy.sanitize(it, redactEndpoints = false) }
        }
        return out
    }
}
