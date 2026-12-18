package com.alertspot.ui.component

import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.alertspot.model.RADIUS_OPTIONS_METERS
import com.alertspot.model.nearestRadiusIndex
import com.alertspot.ui.theme.Blue
import kotlin.math.roundToInt

/** Slider that snaps to [RADIUS_OPTIONS_METERS] (100–500 m, then 1–10 km). */
@Composable
fun RadiusSlider(
    radius: Float,
    onRadiusChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val lastIndex = RADIUS_OPTIONS_METERS.lastIndex
    Slider(
        value = nearestRadiusIndex(radius).toFloat(),
        onValueChange = { index ->
            val newRadius = RADIUS_OPTIONS_METERS[index.roundToInt().coerceIn(0, lastIndex)]
            if (newRadius != radius) onRadiusChange(newRadius)
        },
        valueRange = 0f..lastIndex.toFloat(),
        steps = lastIndex - 1,  // one stop per option
        colors = SliderDefaults.colors(thumbColor = Blue, activeTrackColor = Blue),
        modifier = modifier
    )
}
