package com.alertspot.viewmodel

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.IntentSender
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.Location
import android.media.RingtoneManager
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alertspot.AlertSpotApp
import com.alertspot.BuildConfig
import com.alertspot.manager.AlertTrigger
import com.alertspot.manager.GeofenceManager
import com.alertspot.manager.PreferencesManager
import com.alertspot.model.AlarmMode
import com.alertspot.model.AlertHistoryEntry
import com.alertspot.model.GeofenceLocation
import com.alertspot.model.SearchResult
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.*
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class AlertViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "AlertViewModel"
        private const val NOMINATIM_PAUSE_MS = 600L
        private const val NOMINATIM_MIN_INTERVAL_MS = 1_000L
        private const val USER_AGENT = "AlertSpot-Android/${BuildConfig.VERSION_NAME}"
    }

    // MARK: - Published State

    private val _locations = MutableStateFlow<List<GeofenceLocation>>(emptyList())
    val locations: StateFlow<List<GeofenceLocation>> = _locations.asStateFlow()

    private val _currentLocation = MutableStateFlow<Location?>(null)
    val currentLocation: StateFlow<Location?> = _currentLocation.asStateFlow()

    // Non-null when the device's location toggle (e.g. GPS) is off and needs
    // the user to confirm the system "turn on location" prompt.
    private val _locationSettingsIssue = MutableStateFlow<IntentSender?>(null)
    val locationSettingsIssue: StateFlow<IntentSender?> = _locationSettingsIssue.asStateFlow()

    private val _alertHistory = MutableStateFlow<List<AlertHistoryEntry>>(emptyList())
    val alertHistory: StateFlow<List<AlertHistoryEntry>> = _alertHistory.asStateFlow()

    private val _isDarkMode = MutableStateFlow(false)
    val isDarkMode: StateFlow<Boolean> = _isDarkMode.asStateFlow()

    private val _alarmMode = MutableStateFlow(AlarmMode.SOUND_AND_VIBRATE)
    val alarmMode: StateFlow<AlarmMode> = _alarmMode.asStateFlow()

    // Null = default alarm sound
    private val _alarmToneUri = MutableStateFlow<String?>(null)
    val alarmToneUri: StateFlow<String?> = _alarmToneUri.asStateFlow()

    private val _alarmToneName = MutableStateFlow<String?>(null)
    val alarmToneName: StateFlow<String?> = _alarmToneName.asStateFlow()

    private val _searchResults = MutableStateFlow<List<SearchResult>>(emptyList())
    val searchResults: StateFlow<List<SearchResult>> = _searchResults.asStateFlow()

    val isAlarmPlaying: StateFlow<Boolean> =
        (application as AlertSpotApp).isAlarmPlaying.asStateFlow()

    val alarmLocationName: StateFlow<String?> =
        (application as AlertSpotApp).alarmLocationName.asStateFlow()

    // MARK: - Private

    private val preferencesManager = PreferencesManager(application)
    private val fusedLocationClient = LocationServices.getFusedLocationProviderClient(application)
    private val app = application as AlertSpotApp
    private val triggeredAlerts = mutableSetOf<String>()
    // Null until the first distance check, so the initial high-accuracy request
    // always gets replaced by the right tier (even when that tier is FAR).
    private var currentProximityTier: ProximityTier? = null
    private var geofenceCheckJob: Job? = null
    private var searchJob: Job? = null
    @Volatile private var lastNominatimRequestAt = 0L
    private val nominatimCache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 50
        }
    )
    private var locationCallback: LocationCallback? = null
    private var isMonitoring = false

    // MARK: - Proximity Tiers (mirrors iOS)

    enum class ProximityTier(
        val priority: Int,
        val checkIntervalMs: Long,
        val distanceFilterMeters: Float
    ) {
        CLOSE(Priority.PRIORITY_HIGH_ACCURACY, 5_000L, 10f),
        MEDIUM(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 15_000L, 100f),
        FAR(Priority.PRIORITY_LOW_POWER, 60_000L, 500f)
    }

    // MARK: - Init

    // Keeps in-memory state in sync when alerts are fired outside the ViewModel
    // (e.g. by GeofenceBroadcastReceiver). Held as a field: prefs keeps weak refs.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            PreferencesManager.KEY_LOCATIONS -> _locations.value = preferencesManager.loadLocations()
            PreferencesManager.KEY_HISTORY -> _alertHistory.value = preferencesManager.loadHistory()
        }
    }

    init {
        preferencesManager.registerChangeListener(prefsListener)
        _locations.value = preferencesManager.loadLocations()
        _alertHistory.value = preferencesManager.loadHistory()
        _isDarkMode.value = preferencesManager.isDarkMode()
        _alarmMode.value = preferencesManager.getAlarmMode()
        _alarmToneUri.value = preferencesManager.getAlarmToneUri()
        _alarmToneName.value = preferencesManager.getAlarmToneName()
        startMonitoring()
    }

    override fun onCleared() {
        super.onCleared()
        preferencesManager.unregisterChangeListener(prefsListener)
        stopMonitoring()
    }

    /** Actively requests a fresh fix (used by the "current location" button so it
     *  doesn't just sit on a null/stale cached value while waiting for the next
     *  periodic update). */
    fun requestCurrentLocation() {
        if (!hasLocationPermission()) {
            Log.d(TAG, "⚠️ requestCurrentLocation: permission not granted")
            return
        }
        try {
            fusedLocationClient.getCurrentLocation(
                Priority.PRIORITY_HIGH_ACCURACY,
                CancellationTokenSource().token
            ).addOnSuccessListener { location ->
                if (location != null) {
                    Log.d(TAG, "📍 Fresh current location: ${location.latitude}, ${location.longitude}")
                    _currentLocation.value = location
                } else {
                    Log.d(TAG, "⚠️ getCurrentLocation returned null")
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException getting current location", e)
        }
    }

    // MARK: - Monitoring

    fun startMonitoring() {
        if (!hasLocationPermission()) {
            Log.d(TAG, "⚠️ Location permission not granted — monitoring deferred")
            return
        }

        if (isMonitoring) {
            Log.d(TAG, "ℹ️ Already monitoring — refreshing geofences")
            refreshMonitoredGeofences()
            return
        }

        isMonitoring = true

        Log.d(TAG, "▶️ Starting location monitoring (tier: $currentProximityTier)")

        // Seed location immediately from last known position
        try {
            fusedLocationClient.lastLocation.addOnSuccessListener { location ->
                if (location != null) {
                    Log.d(TAG, "📍 Last known location: ${location.latitude}, ${location.longitude}")
                    _currentLocation.value = location
                    // Immediately check geofences with this location
                    checkGeofenceBoundaries()
                } else {
                    Log.d(TAG, "⚠️ No last known location available")
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException getting last location", e)
        }

        // Request continuous location updates — start with high accuracy
        // to get a fast initial fix, then adapt via proximity tiers
        val request = LocationRequest.Builder(5_000L)
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setMinUpdateDistanceMeters(0f) // get every update initially
            .setMaxUpdateDelayMillis(10_000L)
            .build()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.lastLocation?.let { location ->
                    Log.d(TAG, "📍 Location update: ${location.latitude}, ${location.longitude} (accuracy: ${location.accuracy}m)")
                    _currentLocation.value = location
                    // Check geofences on every location update
                    checkGeofenceBoundaries()
                }
            }
        }

        checkLocationSettings(request)

        try {
            fusedLocationClient.requestLocationUpdates(
                request, locationCallback!!, Looper.getMainLooper()
            )
        } catch (e: SecurityException) {
            Log.e(TAG, "Location permission missing", e)
        }

        refreshMonitoredGeofences()
        startGeofenceCheckLoop()
    }

    /** Detects a disabled location toggle (GPS off) so the caller can prompt the system dialog to enable it. */
    private fun checkLocationSettings(request: LocationRequest) {
        val settingsRequest = LocationSettingsRequest.Builder().addLocationRequest(request).build()
        LocationServices.getSettingsClient(getApplication<Application>())
            .checkLocationSettings(settingsRequest)
            .addOnFailureListener { e ->
                if (e is ResolvableApiException) {
                    Log.w(TAG, "⚠️ Location is off on this device — requesting user to enable it")
                    _locationSettingsIssue.value = e.resolution.intentSender
                } else {
                    Log.e(TAG, "Location settings check failed", e)
                }
            }
    }

    fun onLocationSettingsPromptHandled() {
        _locationSettingsIssue.value = null
    }

    /** Stops in-app location tracking. System geofences stay registered so
     *  alerts still fire after the UI is gone. */
    fun stopMonitoring() {
        isMonitoring = false
        locationCallback?.let { fusedLocationClient.removeLocationUpdates(it) }
        locationCallback = null
        geofenceCheckJob?.cancel()
        geofenceCheckJob = null
        currentProximityTier = null
    }

    private fun startGeofenceCheckLoop() {
        geofenceCheckJob?.cancel()
        geofenceCheckJob = viewModelScope.launch {
            while (isActive) {
                delay((currentProximityTier ?: ProximityTier.CLOSE).checkIntervalMs)
                checkGeofenceBoundaries()
            }
        }
    }

    private fun checkGeofenceBoundaries() {
        val userLocation = _currentLocation.value
        if (userLocation == null) {
            Log.d(TAG, "⚠️ checkGeofenceBoundaries: no current location yet")
            return
        }
        var nearestDistance = Double.MAX_VALUE

        for (location in _locations.value) {
            if (!location.isEnabled) continue

            val results = FloatArray(1)
            Location.distanceBetween(
                userLocation.latitude, userLocation.longitude,
                location.latitude, location.longitude,
                results
            )
            val distance = results[0].toDouble()

            Log.d(TAG, "📏 ${location.name}: distance=${distance.toInt()}m, radius=${location.radius.toInt()}m, triggered=${location.id in triggeredAlerts}")

            val distanceToEdge = distance - location.radius
            if (distanceToEdge < nearestDistance) {
                nearestDistance = distanceToEdge
            }

            // User entered geofence
            if (distance <= location.radius && location.id !in triggeredAlerts) {
                Log.d(TAG, "🔔 Entered geofence: ${location.name} (distance: ${distance.toInt()}m, radius: ${location.radius.toInt()}m)")
                triggeredAlerts.add(location.id)
                triggerAlarm(location)
            }
            // User exited geofence — reset
            else if (distance > location.radius) {
                triggeredAlerts.remove(location.id)
            }
        }

        updateProximityTier(nearestDistance)
    }

    private fun updateProximityTier(nearestDistance: Double) {
        val newTier = when {
            nearestDistance < 1_000 -> ProximityTier.CLOSE
            nearestDistance < 5_000 -> ProximityTier.MEDIUM
            else -> ProximityTier.FAR
        }

        if (newTier == currentProximityTier) return

        val oldTier = currentProximityTier
        currentProximityTier = newTier

        // Restart location updates with new accuracy
        locationCallback?.let { fusedLocationClient.removeLocationUpdates(it) }
        val request = LocationRequest.Builder(newTier.checkIntervalMs)
            .setPriority(newTier.priority)
            .setMinUpdateDistanceMeters(newTier.distanceFilterMeters)
            .build()

        try {
            locationCallback?.let {
                fusedLocationClient.requestLocationUpdates(request, it, Looper.getMainLooper())
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Location permission missing", e)
        }

        // Restart geofence check loop
        startGeofenceCheckLoop()

        Log.d(TAG, "📡 Proximity tier: $oldTier → $newTier")
    }

    // MARK: - Geofence Registration

    private fun refreshMonitoredGeofences() {
        GeofenceManager.register(getApplication(), _locations.value)
    }

    // MARK: - Alarm

    private fun triggerAlarm(location: GeofenceLocation) {
        // State (locations/history) is refreshed via prefsListener
        AlertTrigger.fire(getApplication(), location.id)
    }

    /** Plays the alarm with the current tone/mode settings (Settings → Test Alarm). */
    fun testAlarm() {
        app.alarmHandler.startAlarm()
    }

    fun stopAlarm() {
        app.alarmHandler.stopAlarm()
    }

    // MARK: - CRUD

    fun addLocation(location: GeofenceLocation) {
        val updated = _locations.value + location
        _locations.value = updated
        preferencesManager.saveLocations(updated)

        if (location.isEnabled) {
            refreshMonitoredGeofences()

            // Check if already inside geofence
            _currentLocation.value?.let { userLocation ->
                val results = FloatArray(1)
                Location.distanceBetween(
                    userLocation.latitude, userLocation.longitude,
                    location.latitude, location.longitude,
                    results
                )
                if (results[0] <= location.radius) {
                    triggeredAlerts.add(location.id)
                    triggerAlarm(location)
                }
            }
        }

        // Async reverse-geocode to get a better name if saved with a generic one
        if (location.name == "Alert") {
            viewModelScope.launch {
                val geocodedName = reverseGeocode(location.latitude, location.longitude)
                if (geocodedName != null) {
                    // Rename the current entry only: copying the original `location`
                    // would re-enable an alert that already fired in the meantime.
                    val newList = _locations.value.map {
                        if (it.id == location.id) it.copy(name = geocodedName) else it
                    }
                    _locations.value = newList
                    preferencesManager.saveLocations(newList)
                }
            }
        }
    }

    fun deleteLocation(location: GeofenceLocation) {
        triggeredAlerts.remove(location.id)
        val updated = _locations.value.filter { it.id != location.id }
        _locations.value = updated
        preferencesManager.saveLocations(updated)
        refreshMonitoredGeofences()
    }

    fun deleteLocations(indices: Set<Int>) {
        val current = _locations.value.toMutableList()
        indices.sortedDescending().forEach { index ->
            if (index in current.indices) {
                triggeredAlerts.remove(current[index].id)
                current.removeAt(index)
            }
        }
        _locations.value = current
        preferencesManager.saveLocations(current)
        refreshMonitoredGeofences()
    }

    fun updateLocation(updated: GeofenceLocation) {
        val list = _locations.value.toMutableList()
        val index = list.indexOfFirst { it.id == updated.id }
        if (index == -1) return

        triggeredAlerts.remove(updated.id)
        list[index] = updated
        _locations.value = list
        preferencesManager.saveLocations(list)
        refreshMonitoredGeofences()
    }

    fun toggleLocation(location: GeofenceLocation) {
        val toggled = location.copy(isEnabled = !location.isEnabled)
        updateLocation(toggled)

        if (toggled.isEnabled) {
            triggeredAlerts.remove(toggled.id)
            // Check if already inside
            _currentLocation.value?.let { userLocation ->
                val results = FloatArray(1)
                Location.distanceBetween(
                    userLocation.latitude, userLocation.longitude,
                    toggled.latitude, toggled.longitude,
                    results
                )
                if (results[0] <= toggled.radius) {
                    triggeredAlerts.add(toggled.id)
                    triggerAlarm(toggled)
                }
            }
        }
    }

    // MARK: - Alert History

    fun clearHistory() {
        _alertHistory.value = emptyList()
        preferencesManager.saveHistory(emptyList())
    }

    fun deleteHistoryEntry(entry: AlertHistoryEntry) {
        val updated = _alertHistory.value.filter { it.id != entry.id }
        _alertHistory.value = updated
        preferencesManager.saveHistory(updated)
    }

    // MARK: - Distance & ETA

    fun distanceTo(location: GeofenceLocation): Float? {
        val current = _currentLocation.value ?: return null
        val results = FloatArray(1)
        Location.distanceBetween(
            current.latitude, current.longitude,
            location.latitude, location.longitude,
            results
        )
        return results[0]
    }

    fun formattedDistance(location: GeofenceLocation): String? {
        val distance = distanceTo(location) ?: return null
        return if (distance >= 1000) {
            String.format("%.1f km", distance / 1000)
        } else {
            "${distance.toInt()} m"
        }
    }

    /** ETA estimated from straight-line distance at ~40 km/h average. */
    fun formattedETA(location: GeofenceLocation): String? {
        val distance = distanceTo(location) ?: return null
        val etaSeconds = distance / 11.1f  // 40 km/h ≈ 11.1 m/s
        val minutes = (etaSeconds / 60).toInt()
        return when {
            minutes < 1 -> "< 1 min"
            minutes < 60 -> "~$minutes min"
            else -> {
                val hours = minutes / 60
                val remainingMins = minutes % 60
                if (remainingMins == 0) "~$hours hr" else "~$hours hr $remainingMins min"
            }
        }
    }

    // MARK: - Location Search (Photon autocomplete + Nominatim fallback)

    /**
     * Photon results show as the user types; Nominatim results are merged in once
     * typing pauses. Nominatim is rate-limited to 1 request/second and cached, per
     * its usage policy. [submitted] (keyboard search action) skips the delays.
     */
    fun search(query: String, submitted: Boolean = false) {
        searchJob?.cancel()
        if (query.length < 2) {
            _searchResults.value = emptyList()
            return
        }
        searchJob = viewModelScope.launch {
            if (!submitted) delay(300)  // debounce type-ahead

            val photonResults = mutableListOf<SearchResult>()
            val seen = mutableSetOf<String>()

            // ── Phase 1: Photon (instant autocomplete) — show results ASAP ──
            withContext(Dispatchers.IO) {
                try {
                    val encoded = URLEncoder.encode(query, "UTF-8")
                    val loc = _currentLocation.value
                    // Bias toward the user's position only when it's known
                    val bias = loc?.let { "&lat=${it.latitude}&lon=${it.longitude}" } ?: ""
                    val photonUrl = "https://photon.komoot.io/api/?q=$encoded&limit=8$bias&lang=en"
                    val photonJson = httpGet(photonUrl)
                    val root = JSONObject(photonJson)
                    val features = root.getJSONArray("features")
                    for (i in 0 until features.length()) {
                        val feature = features.getJSONObject(i)
                        val geometry = feature.getJSONObject("geometry")
                        val coords = geometry.getJSONArray("coordinates")
                        val lng = coords.getDouble(0)
                        val lat = coords.getDouble(1)
                        val props = feature.getJSONObject("properties")
                        val name = props.optString("name", "")
                        val city = props.optString("city", "")
                        val state = props.optString("state", "")
                        val country = props.optString("country", "")
                        val title = name.ifBlank {
                            listOf(city, state, country).filter { it.isNotBlank() }.joinToString(", ")
                        }
                        val subtitle = listOf(city, state, country)
                            .filter { it.isNotBlank() && it != title }
                            .joinToString(", ")
                        if (title.isNotBlank() && seen.add(title.lowercase())) {
                            photonResults.add(SearchResult(title, subtitle, lat, lng))
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Photon search failed", e)
                }
            }

            // Show Photon results immediately (don't wait for Nominatim)
            _searchResults.value = photonResults.take(10)

            // ── Phase 2: Nominatim (better POI coverage) — merge in ──
            // Wait for a pause in typing; a new keystroke cancels this job.
            if (!submitted) delay(NOMINATIM_PAUSE_MS)
            withContext(Dispatchers.IO) {
                try {
                    val encoded = URLEncoder.encode(query, "UTF-8")
                    val loc = _currentLocation.value
                    val nominatimUrl = buildString {
                        append("https://nominatim.openstreetmap.org/search?q=$encoded")
                        append("&format=json&addressdetails=1&limit=6")
                        if (loc != null) {
                            val lat = loc.latitude
                            val lon = loc.longitude
                            append("&viewbox=${lon - 2},${lat + 2},${lon + 2},${lat - 2}")
                            append("&bounded=0")
                        }
                        append("&accept-language=en")
                    }
                    val json = nominatimGet(nominatimUrl)

                    val arr = org.json.JSONArray(json)
                    val merged = photonResults.toMutableList()
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val lat = obj.getDouble("lat")
                        val lng = obj.getDouble("lon")
                        val displayName = obj.getString("display_name")
                        val addr = obj.optJSONObject("address")
                        val name = obj.optString("name", "").ifBlank {
                            addr?.let {
                                it.optString("amenity", "")
                                    .ifBlank { it.optString("road", "") }
                                    .ifBlank { it.optString("village", "") }
                                    .ifBlank { it.optString("town", "") }
                                    .ifBlank { it.optString("city", "") }
                            } ?: ""
                        }
                        val city = addr?.optString("city", "")
                            ?: addr?.optString("town", "")
                            ?: addr?.optString("village", "")
                            ?: ""
                        val state = addr?.optString("state", "") ?: ""
                        val title = name.ifBlank {
                            displayName.split(",").firstOrNull()?.trim() ?: displayName
                        }
                        val subtitle = listOf(city, state)
                            .filter { it.isNotBlank() && it != title }
                            .joinToString(", ")
                        if (title.isNotBlank() && seen.add(title.lowercase())) {
                            merged.add(SearchResult(title, subtitle, lat, lng))
                        }
                    }
                    _searchResults.value = merged.take(12)
                } catch (e: CancellationException) {
                    throw e  // superseded by a newer keystroke
                } catch (e: Exception) {
                    Log.e(TAG, "Nominatim search failed", e)
                }
            }
        }
    }

    /** Nominatim GET with an in-memory cache and a 1 request/second limit. */
    private suspend fun nominatimGet(url: String): String {
        nominatimCache[url]?.let { return it }
        val wait = lastNominatimRequestAt + NOMINATIM_MIN_INTERVAL_MS - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        lastNominatimRequestAt = System.currentTimeMillis()
        val json = httpGet(url)
        nominatimCache[url] = json
        return json
    }

    fun clearSearchResults() {
        _searchResults.value = emptyList()
    }

    /** Reverse geocode a coordinate using Nominatim (OpenStreetMap). */
    suspend fun reverseGeocode(lat: Double, lng: Double): String? = withContext(Dispatchers.IO) {
        try {
            val url = "https://nominatim.openstreetmap.org/reverse?lat=$lat&lon=$lng&format=json&zoom=18&addressdetails=1"
            val json = httpGet(url)
            val root = JSONObject(json)
            val displayName = root.optString("display_name", "")
            val address = root.optJSONObject("address")
            // Try to get a short, meaningful name
            val name = address?.optString("amenity", "")
                ?.ifBlank { address.optString("building", "") }
                ?.ifBlank { address.optString("road", "") }
                ?.ifBlank { address.optString("suburb", "") }
                ?.ifBlank { address.optString("city", "") }
                ?.ifBlank { null }
            name ?: displayName.split(",").firstOrNull()?.trim()
        } catch (e: Exception) {
            Log.e(TAG, "Reverse geocoding failed", e)
            null
        }
    }

    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        return try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    // MARK: - Dark Mode

    fun setDarkMode(enabled: Boolean) {
        _isDarkMode.value = enabled
        preferencesManager.setDarkMode(enabled)
    }

    // MARK: - Alarm Sound Settings

    fun setAlarmMode(mode: AlarmMode) {
        _alarmMode.value = mode
        preferencesManager.setAlarmMode(mode)
    }

    /** Result of the system ringtone picker; null or the "Default" entry resets to default. */
    fun setAlarmToneFromPicker(uri: Uri?) {
        val ctx: Application = getApplication()
        if (uri == null || uri == Settings.System.DEFAULT_ALARM_ALERT_URI) {
            setAlarmTone(null, null)
            return
        }
        // stop() releases the player Ringtone allocates internally
        val title = runCatching {
            RingtoneManager.getRingtone(ctx, uri)?.let { r -> r.getTitle(ctx).also { r.stop() } }
        }.getOrNull()
        setAlarmTone(uri, title ?: "Custom tone")
    }

    /** Audio file chosen with the document picker; keeps read access across restarts. */
    fun setAlarmToneFromFile(uri: Uri) {
        val ctx: Application = getApplication()
        try {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            Log.w(TAG, "Couldn't persist access to $uri", e)
        }
        val name = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        setAlarmTone(uri, name?.substringBeforeLast('.') ?: "Custom tone")
    }

    fun resetAlarmTone() = setAlarmTone(null, null)

    private fun setAlarmTone(uri: Uri?, name: String?) {
        val ctx: Application = getApplication()
        // Release access to a previously picked file that's no longer used
        _alarmToneUri.value?.takeIf { it != uri?.toString() }?.let { old ->
            runCatching {
                ctx.contentResolver.releasePersistableUriPermission(
                    Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        _alarmToneUri.value = uri?.toString()
        _alarmToneName.value = name
        preferencesManager.setAlarmTone(uri?.toString(), name)
    }

    // MARK: - Helpers

    private fun hasLocationPermission(): Boolean {
        val ctx: Application = getApplication()
        val fineGranted = ActivityCompat.checkSelfPermission(
            ctx, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ActivityCompat.checkSelfPermission(
            ctx, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        // Coarse-only ("Approximate location") still lets FusedLocationProviderClient
        // return updates -- required so current-location/blue-dot doesn't stay stuck forever.
        return fineGranted || coarseGranted
    }

    val activeAlertCount: Int
        get() = _locations.value.count { it.isEnabled }
}
