package com.vapk.tv.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.vapk.tv.data.AppRepository

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: "unknown"
        val prefs = AppRepository.loadPreferences()
        if (!prefs.autoStart || !prefs.autoConnect) {
            Log.i(TAG, "skip $action: autoStart=${prefs.autoStart} autoConnect=${prefs.autoConnect}")
            return
        }
        val sub = AppRepository.activeSubscription()
        if (sub == null) {
            Log.w(TAG, "skip $action: no active subscription")
            return
        }
        val pool = AppRepository.loadPool(sub.id)
        if (pool?.nodes.isNullOrEmpty()) {
            Log.w(TAG, "skip $action: subscription has no cached nodes")
            return
        }
        val start = Intent(context, VapkVpnService::class.java).setAction(VapkVpnService.ACTION_START)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(start)
            } else {
                context.startService(start)
            }
            Log.i(TAG, "started VapkVpnService on $action (sub=${sub.name}, nodes=${pool.nodes.size})")
        } catch (t: Throwable) {
            Log.e(TAG, "failed to start VapkVpnService on $action", t)
        }
    }

    companion object {
        private const val TAG = "VapkBoot"
    }
}
