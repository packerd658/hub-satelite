package com.layeredmidwest.hubsatellite

import android.content.Context

data class Settings(
    val haUrl: String = "",
    val haToken: String = "",
    val pipelineId: String = "",
    val weatherEntity: String = "weather.forecast_home",
    val wakeWord: String = "hey_jarvis",
    val threshold: Float = 0.5f,
    val use24h: Boolean = false,
    val immichUrl: String = "",
    val immichKey: String = "",
    val immichAlbumId: String = "",
) {
    val isConfigured get() = haUrl.isNotBlank() && haToken.isNotBlank()
    /** Accepts a bare "192.168.1.50" or "homeassistant.local" and assumes http on HA's default port. */
    val baseUrl get() = haUrl.trim().trimEnd('/').let { u ->
        when {
            u.isEmpty() || u.contains("://") -> u
            u.substringAfterLast(']').contains(':') -> "http://$u"
            else -> "http://$u:8123"
        }
    }
    val immichBase get() = immichUrl.trim().trimEnd('/')
    val hasImmich get() = immichUrl.isNotBlank() && immichKey.isNotBlank() && immichAlbumId.isNotBlank()

    companion object {
        val WAKE_WORDS = linkedMapOf(
            "hey_jarvis" to "Hey Jarvis",
            "alexa" to "Alexa",
            "hey_mycroft" to "Hey Mycroft",
            "hey_rhasspy" to "Hey Rhasspy",
        )
    }
}

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("hub_settings", Context.MODE_PRIVATE)

    fun load() = Settings(
        haUrl = prefs.getString("haUrl", "") ?: "",
        haToken = prefs.getString("haToken", "") ?: "",
        pipelineId = prefs.getString("pipelineId", "") ?: "",
        weatherEntity = prefs.getString("weatherEntity", "weather.forecast_home") ?: "",
        wakeWord = prefs.getString("wakeWord", "hey_jarvis") ?: "hey_jarvis",
        threshold = prefs.getFloat("threshold", 0.5f),
        use24h = prefs.getBoolean("use24h", false),
        immichUrl = prefs.getString("immichUrl", "") ?: "",
        immichKey = prefs.getString("immichKey", "") ?: "",
        immichAlbumId = prefs.getString("immichAlbumId", "") ?: "",
    )

    fun save(s: Settings) {
        prefs.edit()
            .putString("haUrl", s.haUrl.trim())
            .putString("haToken", s.haToken.trim())
            .putString("pipelineId", s.pipelineId.trim())
            .putString("weatherEntity", s.weatherEntity.trim())
            .putString("wakeWord", s.wakeWord)
            .putFloat("threshold", s.threshold)
            .putBoolean("use24h", s.use24h)
            .putString("immichUrl", s.immichUrl.trim())
            .putString("immichKey", s.immichKey.trim())
            .putString("immichAlbumId", s.immichAlbumId.trim())
            .apply()
    }
}
