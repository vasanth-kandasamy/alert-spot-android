package com.alertspot.model

/** How an alarm alerts the user. Stored by name in preferences. */
enum class AlarmMode(val label: String) {
    SOUND_AND_VIBRATE("Sound & Vibrate"),
    SOUND_ONLY("Sound Only"),
    VIBRATE_ONLY("Vibrate Only");

    val playsSound: Boolean get() = this != VIBRATE_ONLY
    val vibrates: Boolean get() = this != SOUND_ONLY
}
