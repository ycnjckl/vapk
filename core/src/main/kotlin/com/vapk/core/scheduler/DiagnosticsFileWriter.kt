package com.vapk.core.scheduler

import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared local JSONL diagnostics writer: single daemon worker, bounded queue, daily/4MiB segment
 * rotation, keep-days/total-size pruning. Never blocks callers or propagates write failures.
 */
class DiagnosticsFileWriter(
    private val dir: File,
    private val maxTotalBytes: Long = 20_971_520L,
    private val segmentBytes: Long = 4_194_304L,
    private val keepDays: Int = 7,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val redactEndpoints: Boolean = false,
) : DiagnosticsSink, Closeable {
    private val queue = ArrayBlockingQueue<String>(1024)
    private val dropped = AtomicLong(0L)
    private val running = AtomicBoolean(true)
    private val started = AtomicBoolean(false)
    private var worker: Thread? = null
    @Volatile
    private var writer: BufferedWriter? = null
    private var currentDay = ""
    private var segmentIndex = 0
    private var currentSize = 0L

    override fun emit(schema: String, event: String, fields: Map<String, Any?>) {
        if (!running.get()) return
        val sanitized = DiagnosticsPrivacy.sanitize(fields, redactEndpoints) as? Map<String, Any?> ?: emptyMap()
        val payload = LinkedHashMap<String, Any?>()
        payload.putAll(sanitized.filterKeys { it !in headerKeys })
        payload["v"] = 1
        payload["schema"] = schema
        payload["event"] = event
        payload["ts"] = clock()
        var line = JsonlDiagnosticsSink.toJson(payload)
        if (line.toByteArray(Charsets.UTF_8).size > DiagnosticsPrivacy.MAX_EVENT_BYTES) {
            val minimal = LinkedHashMap<String, Any?>()
            minimal["v"] = 1
            minimal["schema"] = schema
            minimal["event"] = event
            minimal["ts"] = clock()
            minimal["truncated"] = true
            line = JsonlDiagnosticsSink.toJson(minimal)
        }
        ensureWorker()
        if (!queue.offer(line)) {
            dropped.incrementAndGet()
        }
    }

    /** Best-effort synchronous flush used before export; does not stop the worker. */
    fun flush() {
        val writer = writer ?: return
        runCatching { writer.flush() }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        val w = worker
        if (w != null && w !== Thread.currentThread()) {
            runCatching { w.join(1500L) }
        }
        runCatching { writer?.close() }
        writer = null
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
        while (running.get() || !queue.isEmpty()) {
            try {
                val line = queue.poll(250L, TimeUnit.MILLISECONDS)
                if (line != null) {
                    writeLine(line)
                }
                val now = System.currentTimeMillis()
                if (now - lastFlush >= 1000L) {
                    runCatching { writer?.flush() }
                    lastFlush = now
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) {
                // Diagnostics must never crash the caller; drop and continue.
            }
        }
        runCatching { writer?.flush() }
        runCatching { writer?.close() }
        writer = null
    }

    private fun writeLine(line: String) {
        val bytes = line.toByteArray(Charsets.UTF_8).size + 1
        val day = dayKey(clock())
        if (writer == null || day != currentDay || (currentSize > 0 && currentSize + bytes > segmentBytes)) {
            runCatching { writer?.close() }
            writer = null
            openNext(day)
        }
        val w = writer ?: return
        w.write(line)
        w.newLine()
        currentSize += bytes
    }

    private fun openNext(day: String) {
        runCatching { dir.mkdirs() }
        if (day != currentDay) {
            currentDay = day
            segmentIndex = 0
        } else {
            segmentIndex += 1
        }
        var file = File(dir, "events-$day-${String.format(Locale.US, "%02d", segmentIndex)}.jsonl")
        while (file.exists() && file.length() >= segmentBytes) {
            segmentIndex += 1
            file = File(dir, "events-$day-${String.format(Locale.US, "%02d", segmentIndex)}.jsonl")
        }
        currentSize = if (file.exists()) file.length() else 0L
        val fos = FileOutputStream(file, true)
        writer = BufferedWriter(OutputStreamWriter(fos, Charsets.UTF_8))
        prune()
    }

    private fun prune() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            ?.sortedBy { it.name } ?: return
        val cutoff = clock() - keepDays.coerceAtLeast(1) * 24L * 3_600_000L
        for (f in files) {
            if (f.lastModified() < cutoff && f.absolutePath != File(dir, currentFileGuess()).absolutePath) {
                runCatching { f.delete() }
            }
        }
        var total = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }?.sumOf { it.length() } ?: 0L
        if (total <= maxTotalBytes) return
        val remaining = (dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") } ?: emptyArray())
            .sortedBy { it.name }
        for (f in remaining) {
            if (total <= maxTotalBytes) break
            if (f.name.contains("-${String.format(Locale.US, "%02d", segmentIndex)}.jsonl")) continue
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) total -= len
        }
    }

    private fun currentFileGuess(): String = "events-$currentDay-${String.format(Locale.US, "%02d", segmentIndex)}.jsonl"

    private fun dayKey(ts: Long): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ts))

    companion object {
        private val headerKeys = setOf("v", "schema", "event", "ts")
    }
}
