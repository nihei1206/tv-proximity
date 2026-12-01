package com.example.tvproximity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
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
            // On Android 11+, starting a camera FGS from BootReceiver lacks while-in-use camera access
            // (CAMERA_DISABLED by policy). When SYSTEM_ALERT_WINDOW is granted, launching the
            // transparent MainActivity grants foreground while-in-use camera permission cleanly.
            if (Settings.canDrawOverlays(context)) {
                val activityIntent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
                val launched = runCatching {
                    context.startActivity(activityIntent)
                    true
                }.onFailure { e ->
                    Log.w(TAG, "MainActivity launch failed on $action, falling back to FGS", e)
                }.getOrDefault(false)
                if (launched) return
            }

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
