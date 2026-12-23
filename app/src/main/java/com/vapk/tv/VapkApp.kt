package com.vapk.tv

import android.app.Application
import com.vapk.tv.data.AppRepository
import com.vapk.tv.service.VapkRuntime
import com.vapk.tv.xray.XrayNative

class VapkApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppRepository.init(this)
        VapkRuntime.init(this)
        XrayNative.ensureInitialized(this)
        Thread(Runnable {
            runCatching { com.vapk.tv.xray.XrayAssets.ensure(applicationContext) }
        }, "vapk-assets").start()
    }
}
