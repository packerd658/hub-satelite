package com.layeredmidwest.hubsatellite.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object HubColors {
    val Panel = Color(0xFF1E2126)
    val TextDim = Color(0xFFB4B8BF)
    val Teal = Color(0xFF4FD1C5)
    val Coral = Color(0xFFF6886F)
    val Amber = Color(0xFFF6C66F)
    val Violet = Color(0xFFA78BFA)
    val Error = Color(0xFFFF8A80)
}

@Composable
fun HubTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = HubColors.Teal,
            background = Color.Black,
            surface = HubColors.Panel,
        ),
        content = content,
    )
}
