package com.example.tvproximity

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val serviceIntent = Intent(this, ProximityMonitorService::class.java).apply {
            if (intent.hasExtra(ProximityMonitorService.EXTRA_THRESHOLD)) {
                putExtra(
                    ProximityMonitorService.EXTRA_THRESHOLD,
                    intent.getFloatExtra(
                        ProximityMonitorService.EXTRA_THRESHOLD,
                        ProximityMonitorService.DEFAULT_PROXIMITY_THRESHOLD
                    )
                )
            }
        }

        Log.d(TAG, "Starting ProximityMonitorService from MainActivity")
        ContextCompat.startForegroundService(this, serviceIntent)
        finish()
    }

    companion object {
        private const val TAG = "TvProximity"
    }
}
