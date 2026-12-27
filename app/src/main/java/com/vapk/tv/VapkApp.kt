package com.vapk.tv

import android.app.Application
import com.vapk.tv.data.AppRepository
import com.vapk.core.scheduler.DiagnosticsPrivacy
import com.vapk.tv.net.ExitRegionResolver
import com.vapk.tv.net.IpLocationResolver
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.xray.XrayNative

class VapkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // TV boxes often advertise unreachable IPv6 routes; keep JVM HTTP/DNS on IPv4 so
        // subscription fetches do not stall on IPv6 connect/read timeouts.
        runCatching { System.setProperty("java.net.preferIPv4Stack", "true") }
        AppRepository.init(this)
        IpLocationResolver.init(this)
        ExitRegionResolver.init(this)
        VapkRuntime.init(this)
        if (AppRepository.loadPreferences().diagnosticsEnabled) {
            runCatching { DiagnosticsPrivacy.configureInstallSalt(AppRepository.installSalt()) }
        }
        XrayNative.ensureInitialized(this)
        Thread(Runnable {
            runCatching { com.vapk.tv.xray.XrayAssets.ensure(applicationContext) }
        }, "vapk-assets").start()
    }
}
