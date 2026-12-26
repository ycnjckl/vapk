package com.vapk.tv.xray

import android.content.Context
import android.provider.Settings
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.Libv2ray
import java.util.concurrent.atomic.AtomicBoolean

object XrayNative {
    private val initialized = AtomicBoolean(false)

    /** No-op lifecycle callback for temporary probe cores. */
    val noopCallback: CoreCallbackHandler = object : CoreCallbackHandler {
        override fun startup(): Long = 0L
        override fun shutdown(): Long = 0L
        override fun onEmitStatus(code: Long, message: String?): Long = 0L
    }

    fun ensureInitialized(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        try {
            val app = context.applicationContext
            Seq.setContext(app)
            val androidId = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
                ?: "vapk-device"
            // AndroidLibXrayLite expects a base64url (no padding) key decoded to 32 bytes for XUDP.
            val key = com.vapk.core.config.XudpKey.fromAndroidId(androidId)
            Libv2ray.initCoreEnv(app.filesDir.absolutePath, key)
        } catch (e: Throwable) {
            initialized.set(false)
            throw e
        }
    }

    fun version(): String = runCatching { Libv2ray.checkVersionX() }.getOrDefault("unknown")
}
