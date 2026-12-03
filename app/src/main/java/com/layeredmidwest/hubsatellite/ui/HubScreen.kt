package com.layeredmidwest.hubsatellite.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.layeredmidwest.hubsatellite.HubState
import com.layeredmidwest.hubsatellite.Phase
import com.layeredmidwest.hubsatellite.VoiceState
import com.layeredmidwest.hubsatellite.WeatherState
import kotlinx.coroutines.delay
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Composable
fun HubScreen(state: HubState, onTap: () -> Unit, onLongPress: () -> Unit) {
    val idle = state.voice.phase == Phase.IDLE
    val saverMinutes = state.settings.screensaverMinutes
    var idleTooLong by remember { mutableStateOf(false) }
    var wakeTaps by remember { mutableIntStateOf(0) }
    LaunchedEffect(idle, saverMinutes, wakeTaps) {
        idleTooLong = false
        if (idle && saverMinutes > 0) {
            delay(saverMinutes * 60_000L)
            idleTooLong = true
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { 
                detectTapGestures(
                    // The first tap only wakes the screen; it doesn't start Assist
                    onTap = { if (idleTooLong) wakeTaps++ else onTap() },
                    onLongPress = { onLongPress() },
                )
            }
    ) {
        // The background isn't composed under the screensaver, so photos and video stop too
        Crossfade(targetState = idle && idleTooLong, animationSpec = tween(800), label = "saver") { saver ->
            if (saver) Screensaver(state) else AmbientScreen(state)
        }

        AnimatedVisibility(
            visible = state.voice.phase != Phase.IDLE,
            enter = slideInVertically(tween(350, easing = FastOutSlowInEasing)) { it } + fadeIn(),
            exit = slideOutVertically(tween(300)) { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            VoicePanel(state.voice)
        }
    }
}

@Composable
private fun AmbientScreen(state: HubState) {
    Box(Modifier.fillMaxSize()) {
        Background(state)

        // Soft scrim so text stays readable over photos
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(0.45f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.7f))
            )
        )

        AmbientInfo(state, Modifier.align(Alignment.BottomStart).padding(start = 40.dp, bottom = 32.dp))

        StatusChip(state, Modifier.align(Alignment.TopEnd).padding(20.dp))
    }
}

// ---------------- Background ----------------

@Composable
private fun Background(state: HubState) {
    state.froggy?.let { FroggyBackground(it, state.settings.haToken); return }
    if (state.photos.isEmpty()) {
        GradientBackground()
        return
    }
    // Random start, or every return from the screensaver would show the same photo
    var index by remember(state.photos) { mutableIntStateOf(state.photos.indices.random()) }
    LaunchedEffect(state.photos) {
        while (true) {
            delay(30_000)
            index = (index + 1) % state.photos.size
        }
    }
    val context = LocalContext.current
    val key = state.settings.immichKey
    Crossfade(targetState = state.photos[index % state.photos.size], animationSpec = tween(1500), label = "photo") { url ->
        AsyncImage(
            model = ImageRequest.Builder(context).data(url).addHeader("x-api-key", key).build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * froggy-weather-card scene served by HA: loops "{name}_landscape.webm", cropped to fill the screen.
 * If the video can't play, shows the card's still background + frog instead.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun FroggyBackground(name: String, token: String) {
    val context = LocalContext.current
    var failed by remember(name) { mutableStateOf(false) }
    GradientBackground()
    if (failed) {
        val auth = "Bearer $token"
        listOf("bg", "frog").forEach { part ->
            AsyncImage(
                model = ImageRequest.Builder(context).data("${name}_$part.webp").addHeader("Authorization", auth).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        return
    }
    val player = remember(name) {
        val http = DefaultHttpDataSource.Factory().setDefaultRequestProperties(mapOf("Authorization" to "Bearer $token"))
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(http))
            .build().apply {
                volume = 0f
                repeatMode = Player.REPEAT_MODE_ONE
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) { failed = true }
                })
                setMediaItem(MediaItem.fromUri("${name}_landscape.webm"))
                prepare()
                playWhenReady = true
            }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
            }
        },
        update = { it.player = player },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun GradientBackground() {
    val t by rememberInfiniteTransition(label = "bg").animateFloat(
        0f, 1f, infiniteRepeatable(tween(24_000, easing = LinearEasing), RepeatMode.Reverse), label = "t"
    )
    val a = lerp(Color(0xFF16324F), Color(0xFF2B1D4E), t)
    val b = lerp(Color(0xFF0E5E6F), Color(0xFF7A3E5C), t)
    val c = lerp(Color(0xFF3A2F5B), Color(0xFF1C4A5A), t)
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(a, b, c))))
}

// ---------------- Clock + weather ----------------

@Composable
internal fun rememberNow() = produceState(LocalDateTime.now()) {
    while (true) { value = LocalDateTime.now(); delay(1000) }
}

internal fun clockFormat(use24h: Boolean): DateTimeFormatter = DateTimeFormatter.ofPattern(if (use24h) "HH:mm" else "h:mm")

@Composable
private fun AmbientInfo(state: HubState, modifier: Modifier) {
    val now by rememberNow()
    val timeFmt = remember(state.settings.use24h) { clockFormat(state.settings.use24h) }
    val dateFmt = remember { DateTimeFormatter.ofPattern("EEEE, MMMM d") }

    Row(modifier, verticalAlignment = Alignment.Bottom) {
        Column {
            Text(now.format(timeFmt), color = Color.White, fontSize = 88.sp, fontWeight = FontWeight.Light, lineHeight = 88.sp)
            Text(now.format(dateFmt), color = Color.White.copy(alpha = 0.85f), fontSize = 22.sp)
        }
        state.weather?.let { w ->
            Spacer(Modifier.width(36.dp))
            Box(Modifier.width(1.dp).height(72.dp).background(Color.White.copy(alpha = 0.35f)))
            Spacer(Modifier.width(36.dp))
            WeatherBlock(w)
        }
    }
}

@Composable
internal fun WeatherBlock(w: WeatherState) {
    Column(Modifier.padding(bottom = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(weatherEmoji(w.condition), fontSize = 44.sp)
            Spacer(Modifier.width(12.dp))
            Text("${w.temperature}°", color = Color.White, fontSize = 52.sp, fontWeight = FontWeight.Light)
        }
        val hiLo = if (w.high.isNotBlank()) "  ·  ${w.high}° / ${w.low}°" else ""
        Text(prettyCondition(w.condition) + hiLo, color = Color.White.copy(alpha = 0.85f), fontSize = 20.sp)
    }
}

private fun weatherEmoji(c: String) = when (c) {
    "sunny" -> "☀️"
    "clear-night" -> "🌙"
    "partlycloudy" -> "⛅"
    "cloudy" -> "☁️"
    "rainy", "pouring" -> "🌧️"
    "lightning" -> "⚡"
    "lightning-rainy" -> "⛈️"
    "snowy" -> "❄️"
    "snowy-rainy", "hail" -> "🌨️"
    "fog" -> "🌫️"
    "windy", "windy-variant" -> "💨"
    else -> "🌡️"
}

private fun prettyCondition(c: String) = when (c) {
    "partlycloudy" -> "Partly cloudy"
    "clear-night" -> "Clear"
    "lightning-rainy" -> "Thunderstorms"
    "snowy-rainy" -> "Sleet"
    "windy-variant" -> "Windy"
    "" -> ""
    else -> c.replace('-', ' ').replaceFirstChar { it.uppercase() }
}

@Composable
internal fun StatusChip(state: HubState, modifier: Modifier) {
    val (dot, label) = when {
        !state.settings.isConfigured -> HubColors.Amber to "Long-press to set up"
        !state.micReady -> HubColors.Error to "Microphone permission needed"
        !state.connected -> HubColors.Error to (state.connectionError ?: "Connecting…")
        state.espHint != null -> HubColors.Amber to state.espHint
        state.photoError != null -> HubColors.Amber to state.photoError
        else -> return
    }
    Row(
        modifier.clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(8.dp))
        Text(label, color = Color.White, fontSize = 14.sp)
    }
}

// ---------------- Voice panel ----------------

@Composable
private fun VoicePanel(v: VoiceState) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val maxH = maxHeight
        Surface(
            color = HubColors.Panel.copy(alpha = 0.97f),
            shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = if (maxH.value.isFinite()) maxH * 0.8f else 600.dp),
        ) {
            val scroll = rememberScrollState()
            LaunchedEffect(v.reply) { scroll.animateScrollTo(scroll.maxValue) }
            Row(Modifier.padding(horizontal = 40.dp, vertical = 28.dp)) {
                Column(Modifier.weight(1f).verticalScroll(scroll)) {
                    when {
                        v.phase == Phase.LISTENING && v.heard.isBlank() ->
                            Text("Listening…", color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Light)
                        v.heard.isNotBlank() ->
                            Text(v.heard, color = HubColors.TextDim, fontSize = 24.sp)
                    }
                    if (v.reply.isNotBlank()) {
                        Spacer(Modifier.height(14.dp))
                        Text(v.reply, color = Color.White, fontSize = 32.sp, lineHeight = 40.sp)
                    }
                    v.error?.let {
                        Spacer(Modifier.height(14.dp))
                        Text(it, color = HubColors.Error, fontSize = 26.sp)
                    }
                }
                Spacer(Modifier.width(24.dp))
                Box(Modifier.fillMaxHeight(), contentAlignment = Alignment.TopEnd) {
                    VoiceDots(v.phase)
                }
            }
        }
    }
}

@Composable
private fun VoiceDots(phase: Phase) {
    val colors = listOf(HubColors.Teal, HubColors.Coral, HubColors.Amber, HubColors.Violet)
    val transition = rememberInfiniteTransition(label = "dots")
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(48.dp)) {
        colors.forEachIndexed { i, color ->
            val p by transition.animateFloat(
                0f, 1f,
                infiniteRepeatable(tween(if (phase == Phase.LISTENING) 600 else 900, delayMillis = 0, easing = FastOutSlowInEasing), RepeatMode.Reverse,
                    initialStartOffset = androidx.compose.animation.core.StartOffset(i * 120)),
                label = "dot$i",
            )
            val mod = when (phase) {
                Phase.LISTENING -> Modifier.offset(y = (-10 * p).dp)
                Phase.THINKING -> Modifier.scale(0.7f + 0.5f * p)
                else -> Modifier
            }
            Box(mod.size(16.dp).clip(CircleShape).background(color))
        }
    }
}
