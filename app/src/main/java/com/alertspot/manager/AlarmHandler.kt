package com.alertspot.manager

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.alertspot.AlertSpotApp
import com.alertspot.MainActivity
import com.alertspot.R
import com.alertspot.service.AlarmActionReceiver

class AlarmHandler(private val context: Context) {

    companion object {
        private const val TAG = "AlarmHandler"
        private const val NOTIFICATION_ID = 1001
    }

    private var mediaPlayer: MediaPlayer? = null
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private val preferences = PreferencesManager(context)

    private val alarmAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /** Starts the alarm sound and/or vibration according to the user's alarm mode. */
    fun startAlarm() {
        // Only reset the previous player/vibration; a full stopAlarm() would cancel
        // the alarm notification and clear the location name that callers set first.
        releasePlayer()
        vibrator?.cancel()

        val mode = preferences.getAlarmMode()
        if (mode.playsSound) playSound()
        if (mode.vibrates) startVibration()

        (context.applicationContext as? AlertSpotApp)?.isAlarmPlaying?.value = true
        Log.d(TAG, "Alarm started (mode: $mode)")
    }

    /** Plays the chosen tone, falling back to the default alarm sound if it can't be played. */
    private fun playSound() {
        val customTone = preferences.getAlarmToneUri()?.let(Uri::parse)
        val candidates = listOfNotNull(customTone) + defaultToneUris()
        mediaPlayer = candidates.firstNotNullOfOrNull(::createPlayer)
        mediaPlayer?.start() ?: Log.e(TAG, "No playable alarm tone found")
    }

    private fun defaultToneUris(): List<Uri> = buildList {
        // Bundled res/raw/alarm, if the app ships one
        @Suppress("DiscouragedApi")
        val resId = context.resources.getIdentifier("alarm", "raw", context.packageName)
        if (resId != 0) add(Uri.parse("android.resource://${context.packageName}/$resId"))
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)?.let(::add)
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)?.let(::add)
    }

    private fun createPlayer(uri: Uri): MediaPlayer? {
        val player = MediaPlayer()
        return try {
            player.setAudioAttributes(alarmAudioAttributes)  // must be set before prepare()
            player.setDataSource(context, uri)
            player.isLooping = true
            player.prepare()
            player
        } catch (e: Exception) {
            Log.w(TAG, "Can't play alarm tone $uri", e)
            player.release()
            null
        }
    }

    private fun startVibration() {
        val v = vibrator ?: return
        // Repeat (from index 1) until stopAlarm() cancels the vibrator
        val effect = VibrationEffect.createWaveform(longArrayOf(0, 800, 400), 1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(effect, alarmAudioAttributes)
        }
    }

    private fun releasePlayer() {
        mediaPlayer?.let {
            if (it.isPlaying) it.stop()
            it.release()
        }
        mediaPlayer = null
    }

    fun stopAlarm() {
        releasePlayer()
        vibrator?.cancel()

        // Clear notifications
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIFICATION_ID)

        (context.applicationContext as? AlertSpotApp)?.apply {
            isAlarmPlaying.value = false
            alarmLocationName.value = null
        }
        Log.d(TAG, "Alarm stopped")
    }

    fun sendNotification(locationName: String, message: String?) {
        // Full-screen intent to launch the app over lock screen
        val fullScreenIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("from_alarm", true)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            context, 0, fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // "Stop Alarm" action — a broadcast intent handled without opening the app
        val stopIntent = Intent(context, AlarmActionReceiver::class.java).apply {
            action = AlarmActionReceiver.ACTION_STOP_ALARM
        }
        val stopPendingIntent = PendingIntent.getBroadcast(
            context, 100, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val body = if (!message.isNullOrBlank()) message else "You have arrived at $locationName"

        val notification = NotificationCompat.Builder(context, AlertSpotApp.CHANNEL_ALARM)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Location Alert!")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(false)
            .setOngoing(true) // keep it visible until stopped
            .setContentIntent(fullScreenPendingIntent)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .addAction(
                R.drawable.ic_notification,
                "Stop Alarm",
                stopPendingIntent
            )
            .build()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, notification)

        // Wake the screen so the user sees the alarm on lock screen
        wakeScreen()
    }

    private fun wakeScreen() {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = pm.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "alertspot:alarm_wake"
            )
            wakeLock.acquire(10_000L) // 10 seconds is enough to light the screen
        } catch (e: Exception) {
            Log.e(TAG, "Failed to wake screen", e)
        }
    }
}
