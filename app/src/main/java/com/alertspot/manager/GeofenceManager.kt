package com.alertspot.manager

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.alertspot.model.GeofenceLocation
import com.alertspot.service.GeofenceBroadcastReceiver
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Task

/** Registers system geofences independently of any UI lifecycle. */
object GeofenceManager {

    private const val TAG = "GeofenceManager"

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, GeofenceBroadcastReceiver::class.java)
        return PendingIntent.getBroadcast(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
    }

    fun remove(context: Context, ids: List<String>) {
        LocationServices.getGeofencingClient(context.applicationContext).removeGeofences(ids)
    }

    /** Replaces all registered geofences with the enabled [locations]. */
    fun register(context: Context, locations: List<GeofenceLocation>): Task<Void>? {
        val appContext = context.applicationContext
        val client = LocationServices.getGeofencingClient(appContext)
        val pendingIntent = pendingIntent(appContext)
        client.removeGeofences(pendingIntent)

        val enabledLocations = locations.filter { it.isEnabled }
        if (enabledLocations.isEmpty()) {
            Log.d(TAG, "No enabled locations — skipping geofence registration")
            return null
        }

        val geofences = enabledLocations.map { location ->
            Geofence.Builder()
                .setRequestId(location.id)
                .setCircularRegion(location.latitude, location.longitude, location.radius.toFloat())
                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
                .setLoiteringDelay(0)
                .build()
        }

        val request = GeofencingRequest.Builder()
            .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_DWELL)
            .addGeofences(geofences)
            .build()

        return try {
            client.addGeofences(request, pendingIntent)
                .addOnSuccessListener { Log.d(TAG, "✅ Registered ${geofences.size} geofences") }
                .addOnFailureListener { e -> Log.e(TAG, "❌ Failed to register geofences: ${e.message}", e) }
        } catch (e: SecurityException) {
            Log.e(TAG, "Location permission missing for geofencing", e)
            null
        }
    }
}
