package com.vapk.tv.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.vapk.tv.data.AppRepository

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = AppRepository.loadPreferences()
        if (!prefs.autoStart || !prefs.autoConnect) return
        if (AppRepository.activeSubscription() == null) return
        val start = Intent(context, VapkVpnService::class.java).setAction(VapkVpnService.ACTION_START)
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(start)
            } else {
                context.startService(start)
            }
        }
    }
}
