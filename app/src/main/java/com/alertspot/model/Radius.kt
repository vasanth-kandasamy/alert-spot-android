package com.alertspot.model

import kotlin.math.abs

/** Selectable alert radii: 100–500 m in 100 m steps, then 1–10 km in 1 km steps. */
val RADIUS_OPTIONS_METERS: List<Float> =
    listOf(100f, 200f, 300f, 400f, 500f) + (1..10).map { it * 1000f }

/** Index of the option closest to [meters] (older alerts may use values like 700 m). */
fun nearestRadiusIndex(meters: Float): Int =
    RADIUS_OPTIONS_METERS.indices.minBy { abs(RADIUS_OPTIONS_METERS[it] - meters) }

/** "500 m", "2 km", or "1.5 km" for older non-whole values. */
fun formatRadius(meters: Double): String = when {
    meters < 1000 -> "${meters.toInt()} m"
    meters % 1000 == 0.0 -> "${(meters / 1000).toInt()} km"
    else -> String.format("%.1f km", meters / 1000)
}
