package com.example.tvproximity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == ACTION_QUICKBOOT_POWERON
        ) {
            Log.d(TAG, "Received $action, starting ProximityMonitorService")
            val serviceIntent = Intent(context, ProximityMonitorService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context, serviceIntent)
            }.onFailure { e ->
                Log.e(TAG, "Failed to start ProximityMonitorService on $action", e)
            }
        }
    }

    companion object {
        private const val TAG = "TvProximity"
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
    }
}
