package com.vapk.tv.xray

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Copies Xray data files bundled inside the AndroidLibXrayLite AAR (geosite.dat / geoip.dat)
 * into app-private filesDir, because Xray reads them from the configured asset path.
 * Existing updated copies are preserved; only missing or suspiciously small files are replaced.
 */
object XrayAssets {
    @Volatile
    private var ensured = false

    @Synchronized
    fun ensure(context: Context) {
        if (ensured) return
        val app = context.applicationContext
        for (name in listOf("geosite.dat", "geoip.dat")) {
            val target = File(app.filesDir, name)
            if (target.exists() && target.length() >= MIN_VALID_SIZE) continue
            copyAssetAtomic(app, name, target)
        }
        ensured = true
    }

    fun invalidate() {
        ensured = false
    }

    private fun copyAssetAtomic(context: Context, name: String, target: File) {
        val temp = File(target.parentFile, "$name.tmp")
        try {
            context.assets.open(name).use { input ->
                FileOutputStream(temp).use { output -> input.copyTo(output, 64 * 1024) }
            }
            if (temp.length() < MIN_VALID_SIZE) {
                throw IOException("Bundled asset $name is too small (${temp.length()} bytes)")
            }
            if (target.exists() && !target.delete()) throw IOException("Cannot replace ${target.name}")
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    private const val MIN_VALID_SIZE = 1024L
}
