package com.vapk.core.scheduler

import com.vapk.core.config.SimpleJson
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds a redacted diagnostics zip from the local diagnostics directory. */
object DiagnosticsExporter {
    fun exportZip(
        diagnosticsDir: File,
        outFile: File,
        redactEndpoints: Boolean = true,
        clock: () -> Long = { System.currentTimeMillis() },
    ): Boolean = runCatching {
        outFile.parentFile?.mkdirs()
        val files = diagnosticsDir.listFiles { f -> f.isFile && (f.name.endsWith(".jsonl") || f.name == "meta.json") }
            ?.sortedBy { it.name }
            .orEmpty()
        ZipOutputStream(FileOutputStream(outFile)).use { zip ->
            val manifest = LinkedHashMap<String, Any?>()
            manifest["exportedAt"] = clock()
            manifest["redactEndpoints"] = redactEndpoints
            manifest["files"] = files.map { it.name }
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(JsonlDiagnosticsSink.toJson(manifest).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (file in files) {
                zip.putNextEntry(ZipEntry(file.name))
                if (file.name.endsWith(".jsonl")) {
                    val redacted = file.useLines { lines ->
                        lines.mapNotNull { line ->
                            val map = SimpleJson.parseObject(line) ?: return@mapNotNull null
                            val sanitized = DiagnosticsPrivacy.sanitize(map, redactEndpoints)
                            JsonlDiagnosticsSink.toJson(sanitized)
                        }.toList()
                    }
                    redacted.forEach { line ->
                        zip.write(line.toByteArray(Charsets.UTF_8))
                        zip.write("\n".toByteArray(Charsets.UTF_8))
                    }
                } else {
                    zip.write(file.readBytes())
                }
                zip.closeEntry()
            }
        }
        outFile.isFile && outFile.length() > 0L
    }.getOrDefault(false)

    fun clearAll(diagnosticsDir: File): Boolean = runCatching {
        diagnosticsDir.listFiles()?.forEach { f ->
            if (f.isFile) f.delete() else if (f.isDirectory) f.deleteRecursively()
        }
        true
    }.getOrDefault(false)
}
