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
    fun separateSchemaFilesAndMetaWhitelistAvoidSensitiveData() {
        val dir = tempDir()
        val writer = DiagnosticsFileWriter(
            dir = dir,
            clock = { 1_760_000_000_000L },
            metaFields = mapOf(
                "platform" to "android",
                "appVersion" to "1.2.3",
                "url" to "https://secret.example/sub?token=abc",
                "token" to "abc",
            ),
        )
        try {
            writer.emit("scheduler-events/1", "slot_started", mapOf("slotId" to "s1"))
            writer.emit("probe-samples/1", "probe_sample", mapOf("slotId" to "s1", "nodeName" to "HK"))
            writer.emit("decisions/1", "switch_decision", mapOf("decision" to "REJECTED"))
            writer.emit(
                "scheduler-events/1", "secret_probe",
                mapOf(
                    "nodeName" to "Bearer abcdef123456",
                    "raw" to "11111111-2222-3333-4444-555555555555 Authorization: Cookie=xyz",
                ),
            )
        } finally {
            writer.close()
        }
        assertTrue(File(dir, "scheduler-events-20251227-00.jsonl").isFile ||
            dir.listFiles { f -> f.name.startsWith("scheduler-events-") }!!.isNotEmpty())
        assertTrue(dir.listFiles { f -> f.name.startsWith("probe-samples-") }!!.isNotEmpty())
        assertTrue(dir.listFiles { f -> f.name.startsWith("decisions-") }!!.isNotEmpty())
        val meta = File(dir, "meta.json").readText()
        assertTrue(meta.contains("android"))
        assertFalse(meta.contains("secret.example"))
        assertFalse(meta.contains("token"))
        val all = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }!!.joinToString("\n") { it.readText() }
        assertFalse(all.contains("abcdef123456"))
        assertFalse(all.contains("11111111-2222-3333-4444-555555555555"))
        assertFalse(all.contains("Authorization: Cookie"))
    }

    @Test
    fun activeWriterFlushesBeforeExportAndClearResetsHandlesAndFiles() {
        val dir = tempDir()
        val out = File(dir.parentFile, "active-export-${System.nanoTime()}.zip")
        val writer = DiagnosticsFileWriter(dir = dir, clock = { 1_760_000_000_000L })
        try {
            writer.emit("scheduler-events/1", "before_export", mapOf("slotId" to "s1"))
            writer.flushPending()
            assertTrue(DiagnosticsExporter.exportZip(dir, out, platform = "android"))
            ZipFile(out).use { zip ->
                val text = zip.entries().asSequence()
                    .filter { it.name.endsWith(".jsonl") }
                    .joinToString("\n") { e -> zip.getInputStream(e).bufferedReader().readText() }
                assertTrue(text.contains("before_export"))
            }
            assertTrue(writer.clearAll())
            val leftover = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }?.size ?: 0
            assertEquals(0, leftover)
            writer.emit("scheduler-events/1", "after_clear", mapOf("slotId" to "s2"))
            writer.flushPending()
            val newText = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }!!
                .joinToString("\n") { it.readText() }
            assertTrue(newText.contains("after_clear"))
            assertFalse(newText.contains("before_export"))
            assertTrue(File(dir, "meta.json").isFile)
        } finally {
            writer.close()
            out.delete()
        }
    }

    @Test
    fun exporterRefusesEmptyOrMissingDirectory() {
        val dir = tempDir()
        val out = File(dir.parentFile, "empty-export-${System.nanoTime()}.zip")
        try {
            assertFalse(DiagnosticsExporter.exportZip(dir, out))
            assertFalse(out.exists())
        } finally {
            dir.deleteRecursively()
            out.delete()
        }
    }

    @Test
    fun disabledWriterCreatesNoDirectoryOrFilesAndSeesNoEvents() {
        val parent = tempDir()
        val dir = File(parent, "diagnostics")
        val writer = DiagnosticsFileWriter(dir = dir, enabled = { false })
        writer.emit("scheduler-events/1", "fetch_started", mapOf("profileId" to "p"))
        writer.close()
        assertFalse(dir.exists())
        assertEquals(0L, writer.droppedCount())
        parent.deleteRecursively()
    }

    @Test
    fun totalSizeCapIsEnforcedEvenAcrossActiveSegments() {
        val dir = tempDir()
        val writer = DiagnosticsFileWriter(
            dir = dir,
            maxTotalBytes = 420L,
            segmentBytes = 180L,
            clock = { 1_760_000_000_000L },
        )
        try {
            repeat(60) { i ->
                writer.emit("probe-samples/1", "probe_sample", mapOf("slotId" to "slot-$i", "value" to "x".repeat(40)))
            }
        } finally {
            writer.close()
        }
        val total = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }?.sumOf { it.length() } ?: 0L
        assertTrue("diagnostics total bytes $total exceeded cap", total <= 420L)
    }

    @Test
    fun installSaltMakesPseudonymousHashesUnlinkable() {
        try {
            DiagnosticsPrivacy.configureInstallSalt(null)
            val plain = DiagnosticsPrivacy.stableShortHash("node-key")
            DiagnosticsPrivacy.configureInstallSalt("salt-a")
            val a1 = DiagnosticsPrivacy.stableShortHash("node-key")
            val a2 = DiagnosticsPrivacy.stableShortHash("node-key")
            DiagnosticsPrivacy.configureInstallSalt("salt-b")
            val b = DiagnosticsPrivacy.stableShortHash("node-key")
            assertEquals(a1, a2)
            assertTrue(plain != a1)
            assertTrue(a1 != b)
        } finally {
            DiagnosticsPrivacy.configureInstallSalt(null)
        }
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
                assertTrue(names.contains("meta.json"))
                val manifestText = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText()
                assertTrue(manifestText.contains("redactionApplied"))
                assertTrue(manifestText.contains("schemaVersion"))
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
