package com.alertspot.manager

import android.content.Context
import android.util.Log
import com.alertspot.AlertSpotApp
import com.alertspot.model.AlertHistoryEntry

/**
 * Single entry point for firing an alert, shared by the system geofence receiver
 * and the in-app distance check. Saved preferences are the source of truth, so an
 * alert that was already fired (and disabled) by one path is skipped by the other.
 */
object AlertTrigger {

    private const val TAG = "AlertTrigger"

    /** Returns false if the alert no longer exists or was already fired. */
    @Synchronized
    fun fire(context: Context, locationId: String): Boolean {
        val app = context.applicationContext as? AlertSpotApp ?: return false
        val prefs = PreferencesManager(app)
        val locations = prefs.loadLocations()
        val location = locations.find { it.id == locationId && it.isEnabled } ?: return false

        Log.d(TAG, "🔔 Firing alert: ${location.name}")

        // Auto-disable so it fires only once
        prefs.saveLocations(locations.map {
            if (it.id == locationId) it.copy(isEnabled = false) else it
        })
        prefs.saveHistory(
            listOf(
                AlertHistoryEntry(
                    locationName = location.name,
                    latitude = location.latitude,
                    longitude = location.longitude,
                    radius = location.radius
                )
            ) + prefs.loadHistory()
        )
        GeofenceManager.remove(app, listOf(locationId))

        app.alarmLocationName.value = location.name
        app.alarmHandler.sendNotification(location.name, location.notificationMessage)
        app.alarmHandler.playAlarm()
        app.alarmHandler.triggerVibration()
        return true
    }
}
