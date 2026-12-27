package com.vapk.core.scheduler

import com.vapk.core.config.SimpleJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class DiagnosticsFileWriterTest {

    private fun tempDir(): File = Files.createTempDirectory("vapk-diag-test").toFile()

    @Test
    fun writerSanitizesRedactsRotatesAndFlushesOnClose() {
        val dir = tempDir()
        val now = 1_760_000_000_000L
        val writer = DiagnosticsFileWriter(
            dir = dir,
            maxTotalBytes = 4_194_304L,
            segmentBytes = 220L,
            keepDays = 7,
            clock = { now },
            redactEndpoints = true,
        )
        repeat(12) { i ->
            writer.emit(
                schema = "probe-samples/1",
                event = "probe_sample",
                fields = mapOf(
                    "url" to "https://secret.example.sub?token=abc123",
                    "token" to "abc123",
                    "nodeName" to "JP-Node-$i",
                    "slotId" to "slot-$i",
                    "speedMbps" to 12.5,
                    "ts" to 999L,
                ),
            )
        }
        writer.close()

        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }.orEmpty().sortedBy { it.name }
        assertTrue("expected rotation into multiple segments, got ${files.size}", files.size > 1)
        val text = files.joinToString("\n") { it.readText() }
        assertFalse(text.contains("secret.example.sub"))
        assertFalse(text.contains("abc123"))
        assertTrue(text.contains("redacted:"))
        val lines = text.lines().filter { it.isNotBlank() }
        assertEquals(12, lines.size)
        for (line in lines) {
            val parsed = SimpleJson.parseObject(line)
            assertNotNull(parsed)
            // Header fields are written last and cannot be overwritten by caller fields.
            assertEquals(1L, (parsed!!["v"] as Number).toLong())
            assertEquals("probe-samples/1", parsed["schema"])
            assertEquals("probe_sample", parsed["event"])
            assertEquals(now, (parsed["ts"] as Number).toLong())
            assertFalse(parsed.containsKey("url"))
            assertFalse(parsed.containsKey("token"))
        }
    }

    @Test
    fun writerPrunesExpiredSegments() {
        val dir = tempDir()
        val old = File(dir, "events-20200101-00.jsonl")
        old.writeText("{\"v\":1}\n")
        old.setLastModified(1_000L)
        val now = 1_760_000_000_000L
        val writer = DiagnosticsFileWriter(dir = dir, keepDays = 7, clock = { now })
        writer.emit("s", "e", mapOf("k" to "v"))
        writer.close()
        assertFalse(old.exists())
        assertTrue(dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }!!.any { it.name != old.name })
    }

    @Test
    fun exporterWritesRedactedZipAndClearAllRemovesFiles() {
        val dir = tempDir()
        val writer = DiagnosticsFileWriter(dir, clock = { 1_760_000_000_000L }, redactEndpoints = true)
        writer.emit(
            "scheduler-events/1",
            "slot_scheduled",
            mapOf("nodeName" to "HK Premium", "url" to "https://sub.example/token", "slotId" to "s1"),
        )
        writer.close()
        val out = File(dir.parentFile, "export-${System.nanoTime()}.zip")
        try {
            assertTrue(DiagnosticsExporter.exportZip(dir, out, redactEndpoints = true))
            ZipFile(out).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toList()
                assertTrue(names.contains("manifest.json"))
                val eventName = names.first { it.endsWith(".jsonl") }
                val content = zip.getInputStream(zip.getEntry(eventName)).bufferedReader().readText()
                assertTrue(content.contains("slot_scheduled"))
                assertFalse(content.contains("HK Premium"))
                assertFalse(content.contains("sub.example"))
                assertTrue(content.contains("redacted:"))
            }
        } finally {
            out.delete()
        }
        assertTrue(DiagnosticsExporter.clearAll(dir))
        assertEquals(0, dir.listFiles()?.size ?: 0)
    }
}
