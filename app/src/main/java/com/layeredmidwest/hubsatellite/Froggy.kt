package com.layeredmidwest.hubsatellite

import org.json.JSONObject
import java.time.Duration
import java.time.LocalTime
import java.time.OffsetDateTime

/**
 * Picks a froggy-weather-card scene: "{scene}_{morning|day|sunset|night}_{sunny|cloudy|hazy|rainy|snowy}".
 * Mirrors the card's rules so the hub shows the same frog as the dashboard.
 */
object Froggy {
    private val SCENES = listOf("fields", "hill", "mushroom")

    fun condition(haState: String): String = when (haState) {
        "clear-night", "sunny" -> "sunny"
        "fog" -> "hazy"
        "rainy", "pouring", "lightning", "lightning-rainy", "hail" -> "rainy"
        "snowy", "snowy-rainy" -> "snowy"
        else -> "cloudy"
    }

    /** [sun] is the sun.sun state object, or null if unavailable. */
    fun dayPart(sun: JSONObject?, now: OffsetDateTime = OffsetDateTime.now()): String {
        val attrs = sun?.optJSONObject("attributes")
        val rising = attrs?.optString("next_rising")?.let(::parse)
        val setting = attrs?.optString("next_setting")?.let(::parse)
        if (rising == null || setting == null) {
            return when (LocalTime.now().hour) {
                in 6..8 -> "morning"
                in 9..16 -> "day"
                in 17..18 -> "sunset"
                else -> "night"
            }
        }
        return if (sun?.optString("state") == "above_horizon") {
            val sunrise = rising.minusHours(24)
            when {
                now.isBefore(sunrise.plus(Duration.ofMinutes(150))) -> "morning"
                now.isBefore(setting.minusHours(1)) -> "day"
                else -> "sunset"
            }
        } else {
            if (now.isBefore(setting.minusHours(24).plusMinutes(30))) "sunset" else "night"
        }
    }

    fun sceneFor(setting: String, previous: String?): String =
        if (setting in SCENES) setting else previous?.takeIf { it in SCENES } ?: SCENES.random()

    private fun parse(s: String) = try { OffsetDateTime.parse(s) } catch (_: Exception) { null }
}
