package com.layeredmidwest.hubsatellite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.layeredmidwest.hubsatellite.HubState
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

/**
 * Dim clock + weather on black, drifting around the screen so nothing burns into the OLED.
 * It moves once a second, by about a dp, so there's no animation keeping the GPU busy.
 */
@Composable
internal fun Screensaver(state: HubState) {
    val now by rememberNow()
    val timeFmt = remember(state.settings.use24h) { clockFormat(state.settings.use24h) }
    val dateFmt = remember { DateTimeFormatter.ofPattern("EEEE, MMMM d") }

    Box(
        Modifier.fillMaxSize().background(Color.Black).padding(24.dp),
        // Different periods, so the path takes hours to repeat
        contentAlignment = BiasAlignment(drift(now, 23 * 60), drift(now, 17 * 60)),
    ) {
        Column(Modifier.alpha(0.65f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(now.format(timeFmt), color = Color.White, fontSize = 112.sp, fontWeight = FontWeight.Light, lineHeight = 112.sp)
            Text(now.format(dateFmt), color = Color.White, fontSize = 22.sp)
            state.weather?.let {
                Spacer(Modifier.height(12.dp))
                WeatherBlock(it)
            }
            StatusChip(state, Modifier.padding(top = 8.dp))
        }
    }
}

/** Moves steadily between -1 and 1 and back, once per [periodSec]. */
private fun drift(now: LocalDateTime, periodSec: Int): Float {
    val epoch = now.toEpochSecond(java.time.ZoneOffset.UTC)
    val t = (epoch % periodSec).toFloat() / periodSec
    return abs(t * 4 - 2) - 1
}
