package com.vapk.tv.xray

import android.content.Context
import android.provider.Settings
import android.util.Base64
import android.util.Log
import go.Seq
import libv2ray.Libv2ray
import java.util.concurrent.atomic.AtomicBoolean

object XrayNative {
    private val initialized = AtomicBoolean(false)

    fun ensureInitialized(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        try {
            val app = context.applicationContext
            Seq.setContext(app)
            val deviceId = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
                ?: "vapk-device"
            Libv2ray.initCoreEnv(app.filesDir.absolutePath, deviceId)
        } catch (e: Throwable) {
            initialized.set(false)
            throw e
        }
    }

    fun version(): String = runCatching { Libv2ray.checkVersionX() }.getOrDefault("unknown")

    fun measureOutboundDelay(configJson: String, url: String): Long = try {
        Libv2ray.measureOutboundDelay(configJson, url)
    } catch (e: Throwable) {
        Log.e("VapkXray", "measureOutboundDelay failed: ${e.message}", e)
        -1L
    }
}
