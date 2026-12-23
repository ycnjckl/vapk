package com.vapk.tv.update

import android.content.Context
import com.vapk.core.rules.GfwListParser
import com.vapk.tv.data.AppRepository
import com.vapk.tv.net.HttpSubscriptionFetcher
import com.vapk.tv.xray.XrayAssets
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class RuleUpdateResult(
    val gfwlistUpdated: Boolean,
    val geositeUpdated: Boolean,
    val message: String,
)

/**
 * Downloads gfwlist and geosite resources into app-private storage using temp-file + rename.
 * Existing files remain untouched on any validation or network failure; bundled AAR assets are
 * copied on first run as a fallback.
 */
object RuleUpdater {
    fun update(context: Context): RuleUpdateResult {
        runCatching { XrayAssets.ensure(context) }
        val prefs = AppRepository.loadPreferences()
        val messages = ArrayList<String>()
        var gfwOk = false
        var geositeOk = false

        try {
            val body = HttpSubscriptionFetcher().fetch(
                prefs.gfwlistUrl,
                mapOf(
                    "User-Agent" to "vapk/0.1",
                    "Cache-Control" to "no-cache",
                ),
            )
            val parsed = GfwListParser.parse(body)
            if (parsed.isEmpty() || parsed.none { it.pattern.contains('.') }) {
                throw IOException("gfwlist response did not contain valid rules")
            }
            atomicWriteText(AppRepository.gfwlistFile(), body)
            gfwOk = true
            messages.add("gfwlist: ${parsed.size} rules")
        } catch (e: Exception) {
            messages.add("gfwlist update failed: ${e.message ?: e.javaClass.simpleName}")
        }

        val geoTarget = AppRepository.geositeFile()
        val geoTemp = File(geoTarget.parentFile, "${geoTarget.name}.download")
        try {
            val size = downloadToFile(prefs.geositeUrl, geoTemp, maxBytes = 100L * 1024 * 1024)
            if (size < 10 * 1024) throw IOException("geosite file too small ($size bytes)")
            val headerBuf = ByteArray(64)
            val headerLen = geoTemp.inputStream().use { input ->
                var total = 0
                while (total < headerBuf.size) {
                    val n = input.read(headerBuf, total, headerBuf.size - total)
                    if (n < 0) break
                    total += n
                }
                total
            }
            val textHeader = String(headerBuf, 0, headerLen, Charsets.US_ASCII).trimStart()
            if (textHeader.startsWith("<")) throw IOException("geosite response looks like HTML, not dat")
            if (geoTarget.exists() && !geoTarget.delete()) throw IOException("cannot replace geosite.dat")
            if (!geoTemp.renameTo(geoTarget)) {
                geoTemp.copyTo(geoTarget, overwrite = true)
                geoTemp.delete()
            }
            geositeOk = true
            messages.add("geosite: ${size / 1024} KB")
        } catch (e: Exception) {
            geoTemp.delete()
            messages.add("geosite update failed: ${e.message ?: e.javaClass.simpleName}")
        }

        if (gfwOk || geositeOk) AppRepository.setRuleUpdatedAt(System.currentTimeMillis())
        return RuleUpdateResult(gfwOk, geositeOk, messages.joinToString("; "))
    }

    private fun downloadToFile(url: String, target: File, maxBytes: Long): Long {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", "vapk/0.1")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            target.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) throw IOException("response exceeds ${maxBytes / 1024 / 1024} MB limit")
                        out.write(buf, 0, read)
                    }
                    out.fd.sync()
                    return total
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    @Synchronized
    private fun atomicWriteText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeText(text)
        // On POSIX rename over an existing path is atomic and avoids a delete-then-write window.
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }
}
