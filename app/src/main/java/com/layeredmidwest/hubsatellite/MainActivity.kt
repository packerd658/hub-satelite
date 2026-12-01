package com.layeredmidwest.hubsatellite

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.layeredmidwest.hubsatellite.ui.HubScreen
import com.layeredmidwest.hubsatellite.ui.HubTheme
import com.layeredmidwest.hubsatellite.ui.SettingsScreen

class MainActivity : ComponentActivity() {

    private val vm: HubViewModel by viewModels()

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        vm.onMicPermission(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            vm.onMicPermission(true)
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        setContent {
            HubTheme {
                val state by vm.state.collectAsStateWithLifecycle()
                var showSettings by remember { mutableStateOf(!state.settings.isConfigured) }
                if (showSettings) {
                    BackHandler { showSettings = false }
                    SettingsScreen(
                        initial = state.settings,
                        onSave = { vm.saveSettings(it); showSettings = false },
                        onCancel = { showSettings = false },
                    )
                } else {
                    HubScreen(
                        state = state,
                        onTap = vm::onTap,
                        onLongPress = { showSettings = true },
                    )
                }
            }
        }
    }
}
