package com.layeredmidwest.hubsatellite.ui

import android.content.Intent
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.layeredmidwest.hubsatellite.Settings

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(initial: Settings, onSave: (Settings) -> Unit, onCancel: () -> Unit) {
    var s by remember { mutableStateOf(initial) }
    val context = LocalContext.current

    Column(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF121417))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 40.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Hub Satellite setup", color = Color.White, fontSize = 30.sp)

        Section("Home Assistant")
        Field("URL (e.g. http://192.168.1.10:8123)", s.haUrl, KeyboardType.Uri) { s = s.copy(haUrl = it) }
        Field("Long-lived access token", s.haToken, secret = true) { s = s.copy(haToken = it) }
        Field("Assist pipeline ID (blank = preferred)", s.pipelineId) { s = s.copy(pipelineId = it) }
        Field("Weather entity", s.weatherEntity) { s = s.copy(weatherEntity = it) }

        Section("Voice")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(selected = !s.useEspHome, onClick = { s = s.copy(voiceMode = "direct") }, label = { Text("Direct (websocket)") })
            FilterChip(selected = s.useEspHome, onClick = { s = s.copy(voiceMode = "esphome") }, label = { Text("ESPHome satellite") })
        }
        Text(
            if (s.useEspHome)
                "HA adds the hub as an ESPHome device (Settings → Devices → Add integration → ESPHome, this phone's IP, port 6053). " +
                    "Enables announcements and HA-started conversations. The pipeline and wake word are then chosen on the device page in HA."
            else "The hub runs Assist over the HA websocket using the pipeline below.",
            color = HubColors.TextDim, fontSize = 14.sp,
        )

        Section("Wake word")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Settings.WAKE_WORDS.forEach { (id, label) ->
                FilterChip(selected = s.wakeWord == id, onClick = { s = s.copy(wakeWord = id) }, label = { Text(label) })
            }
        }
        Text(
            "Sensitivity threshold: ${"%.2f".format(s.threshold)}  (lower = triggers more easily)",
            color = HubColors.TextDim,
        )
        Slider(value = s.threshold, onValueChange = { s = s.copy(threshold = it) }, valueRange = 0.2f..0.9f)

        Section("Display")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("24-hour clock", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = s.use24h, onCheckedChange = { s = s.copy(use24h = it) })
        }

        Section("Screensaver")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Settings.SCREENSAVER_MINUTES.forEach { (min, label) ->
                FilterChip(selected = s.screensaverMinutes == min, onClick = { s = s.copy(screensaverMinutes = min) }, label = { Text(label) })
            }
        }
        Text(
            "After this long idle, shows a dim clock and weather that drift around a black screen. " +
                "The wake word still works; a tap brings the normal screen back.",
            color = HubColors.TextDim, fontSize = 14.sp,
        )

        Section("Background")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(selected = s.background != "froggy", onClick = { s = s.copy(background = "photos") }, label = { Text("Photos / gradient") })
            FilterChip(selected = s.background == "froggy", onClick = { s = s.copy(background = "froggy") }, label = { Text("Froggy weather") })
        }
        if (s.background == "froggy") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Settings.FROGGY_SCENES.forEach { (id, label) ->
                    FilterChip(selected = s.froggyScene == id, onClick = { s = s.copy(froggyScene = id) }, label = { Text(label) })
                }
            }
            Field("froggy-weather-card path on HA", s.froggyPath, KeyboardType.Uri) { s = s.copy(froggyPath = it) }
            Text(
                "Install froggy-weather-card in HA (HACS). Use /local/froggy-weather-card for a manual install.",
                color = HubColors.TextDim, fontSize = 14.sp,
            )
        }

        Section("Photo frame (optional, Immich)")
        Field("Immich URL (e.g. http://192.168.1.20:2283)", s.immichUrl, KeyboardType.Uri) { s = s.copy(immichUrl = it) }
        Field("Immich API key", s.immichKey, secret = true) { s = s.copy(immichKey = it) }
        Field("Album ID", s.immichAlbumId) { s = s.copy(immichAlbumId = it) }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { onSave(s) }) { Text("Save") }
            OutlinedButton(onClick = onCancel) { Text("Cancel") }
            Spacer(Modifier.width(24.dp))
            TextButton(onClick = {
                context.startActivity(Intent(AndroidSettings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("Android settings") }
        }
        Text(
            "Tip: long-press the clock screen anytime to come back here.",
            color = HubColors.TextDim, fontSize = 14.sp,
        )
    }
}

@Composable
private fun Section(title: String) {
    Text(title, color = HubColors.Teal, fontSize = 18.sp, modifier = Modifier.padding(top = 10.dp))
}

@Composable
private fun Field(
    label: String,
    value: String,
    keyboard: KeyboardType = KeyboardType.Text,
    secret: Boolean = false,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = Modifier.fillMaxWidth(),
    )
}
