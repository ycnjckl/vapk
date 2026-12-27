package com.vapk.core.rules

import com.vapk.core.net.SocksHttpClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

data class RuleAssetUpdateResult(
    val gfwlistUpdated: Boolean,
    val geositeUpdated: Boolean,
    val message: String,
)

/**
 * Shared rule asset update implementation: gfwlist text validation, geosite dat validation and
 * temp-file atomic replacement. Platform layers only supply URLs and target paths.
 */
object RuleAssetUpdater {
    private const val MAX_GFWLIST_BYTES = 25 * 1024 * 1024
    private const val MAX_DAT_BYTES = 100L * 1024 * 1024
    private const val MIN_DAT_BYTES = 10L * 1024

    fun update(
        gfwlistUrl: String,
        geositeUrl: String,
        gfwlistFile: File,
        geositeFile: File,
        socksPort: Int,
    ): RuleAssetUpdateResult {
        val messages = ArrayList<String>()
        var gfwOk = false
        var geositeOk = false

        try {
            val bodyOut = ByteArrayOutputStream()
            val res = SocksHttpClient.requestToStream(
                socksPort = socksPort,
                url = gfwlistUrl,
                sink = bodyOut,
                headers = mapOf(
                    "User-Agent" to "vapk/0.1",
                    "Cache-Control" to "no-cache",
                    "Accept-Encoding" to "identity",
                ),
                maxBodyBytes = MAX_GFWLIST_BYTES.toLong(),
                timeoutMs = 30_000,
            )
            if (res.status !in 200..299) throw IOException("HTTP ${res.status}")
            if (res.truncatedByLimit) throw IOException("gfwlist exceeds size limit")
            if (res.truncatedByServer) throw IOException("gfwlist response truncated")
            val body = bodyOut.toByteArray().toString(Charsets.UTF_8)
            val parsed = GfwListParser.parse(body)
            if (parsed.isEmpty() || parsed.none { it.pattern.contains('.') }) {
                throw IOException("gfwlist response did not contain valid rules")
            }
            atomicWriteText(gfwlistFile, body)
            gfwOk = true
            messages.add("gfwlist: ${parsed.size} rules")
        } catch (e: Exception) {
            messages.add("gfwlist update failed: ${e.message ?: e.javaClass.simpleName}")
        }

        try {
            val size = downloadDatFile(geositeUrl, geositeFile, socksPort, MAX_DAT_BYTES)
            geositeOk = true
            messages.add("geosite: ${size / 1024} KB")
        } catch (e: Exception) {
            messages.add("geosite update failed: ${e.message ?: e.javaClass.simpleName}")
        }

        return RuleAssetUpdateResult(gfwOk, geositeOk, messages.joinToString("; "))
    }

    fun downloadDatFile(
        url: String,
        target: File,
        socksPort: Int,
        maxBytes: Long = MAX_DAT_BYTES,
    ): Long {
        val temp = File(target.parentFile, "${target.name}.download")
        return try {
            val size = downloadToFile(url, temp, maxBytes, socksPort)
            if (size < MIN_DAT_BYTES) throw IOException("${target.name} file too small ($size bytes)")
            val headerBuf = ByteArray(64)
            val headerLen = temp.inputStream().use { input ->
                var total = 0
                while (total < headerBuf.size) {
                    val n = input.read(headerBuf, total, headerBuf.size - total)
                    if (n < 0) break
                    total += n
                }
                total
            }
            val textHeader = String(headerBuf, 0, headerLen, Charsets.US_ASCII).trimStart()
            if (textHeader.startsWith("<")) throw IOException("${target.name} response looks like HTML, not dat")
            if (target.exists() && !target.delete()) throw IOException("cannot replace ${target.name}")
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            size
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    fun downloadToFile(url: String, target: File, maxBytes: Long, socksPort: Int): Long {
        target.parentFile?.mkdirs()
        FileOutputStream(target).use { out ->
            val result = SocksHttpClient.requestToStream(
                socksPort = socksPort,
                url = url,
                sink = out,
                headers = mapOf(
                    "User-Agent" to "vapk/0.1",
                    "Accept-Encoding" to "identity",
                ),
                maxBodyBytes = maxBytes,
                timeoutMs = 120_000,
            )
            out.flush()
            runCatching { out.fd.sync() }
            if (result.status !in 200..299) throw IOException("HTTP ${result.status}")
            if (result.truncatedByLimit) throw IOException("response exceeds ${maxBytes / 1024 / 1024} MB limit")
            if (result.truncatedByServer) throw IOException("response truncated")
            return result.bytesRead
        }
    }

    private fun atomicWriteText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }
}
