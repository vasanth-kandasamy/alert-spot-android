package com.alertspot.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.alertspot.manager.GeofenceManager
import com.alertspot.manager.PreferencesManager

/** Re-registers geofences after device reboot, since Android clears them. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        Log.d("BootReceiver", "Device rebooted — re-registering geofences")
        val pendingResult = goAsync()
        val task = GeofenceManager.register(context, PreferencesManager(context).loadLocations())
        if (task == null) {
            pendingResult.finish()
        } else {
            task.addOnCompleteListener { pendingResult.finish() }
        }
    }
}
