package com.vapk.core.scheduler

import com.vapk.core.config.SimpleJson
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds a redacted diagnostics zip from the local diagnostics directory. */
object DiagnosticsExporter {
    fun exportZip(
        diagnosticsDir: File,
        outFile: File,
        redactEndpoints: Boolean = true,
        platform: String = "",
        appVersion: String = "",
        clock: () -> Long = { System.currentTimeMillis() },
    ): Boolean {
        var success = false
        try {
            outFile.parentFile?.mkdirs()
            val files = diagnosticsDir.listFiles { f -> f.isFile && (f.name.endsWith(".jsonl") || f.name == "meta.json") }
                ?.sortedBy { it.name }
                .orEmpty()
            if (files.isEmpty()) return false
            val hasDeepWindow = files.any { f ->
                f.name.endsWith(".jsonl") && runCatching {
                    f.useLines { lines -> lines.any { it.contains("\"event\":\"deep_window_started\"") } }
                }.getOrDefault(false)
            }
            ZipOutputStream(FileOutputStream(outFile)).use { zip ->
            val manifest = LinkedHashMap<String, Any?>()
            manifest["schemaVersion"] = 1
            manifest["exportedAt"] = clock()
            manifest["appVersion"] = appVersion
            manifest["platform"] = platform
            manifest["redactionApplied"] = redactEndpoints
            manifest["redactEndpoints"] = redactEndpoints
            manifest["xrayIncluded"] = false
            manifest["deepWindowIncluded"] = hasDeepWindow
            manifest["buildInfo"] = "vapk-core"
            manifest["files"] = files.map { it.name }
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(JsonlDiagnosticsSink.toJson(manifest).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (file in files) {
                zip.putNextEntry(ZipEntry(file.name))
                if (file.name.endsWith(".jsonl")) {
                    file.useLines { lines ->
                        lines.forEach { line ->
                            val map = SimpleJson.parseObject(line) ?: return@forEach
                            val sanitized = DiagnosticsPrivacy.sanitize(map, redactEndpoints)
                            zip.write(JsonlDiagnosticsSink.toJson(sanitized).toByteArray(Charsets.UTF_8))
                            zip.write("\n".toByteArray(Charsets.UTF_8))
                        }
                    }
                } else {
                    // meta.json is rebuilt from the whitelist instead of copying arbitrary fields.
                    val safeMeta = DiagnosticsMeta.readSanitized(diagnosticsDir)
                    val payload = LinkedHashMap<String, Any?>()
                    payload.putAll(safeMeta ?: emptyMap())
                    payload["redactionApplied"] = redactEndpoints
                    payload["xrayIncluded"] = false
                    zip.write(JsonlDiagnosticsSink.toJson(payload).toByteArray(Charsets.UTF_8))
                }
                zip.closeEntry()
            }
            }
            success = outFile.isFile && outFile.length() > 0L
        } catch (_: Throwable) {
            success = false
        } finally {
            if (!success) runCatching { outFile.delete() }
        }
        return success
    }

    fun clearAll(diagnosticsDir: File): Boolean = runCatching {
        diagnosticsDir.listFiles()?.forEach { f ->
            if (f.isFile) f.delete() else if (f.isDirectory) f.deleteRecursively()
        }
        true
    }.getOrDefault(false)
}
