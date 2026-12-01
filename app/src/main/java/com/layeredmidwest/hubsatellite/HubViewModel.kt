package com.layeredmidwest.hubsatellite

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

enum class Phase { IDLE, LISTENING, THINKING, RESPONDING }

data class VoiceState(
    val phase: Phase = Phase.IDLE,
    val heard: String = "",
    val reply: String = "",
    val error: String? = null,
)

data class WeatherState(
    val condition: String = "",
    val temperature: String = "",
    val unit: String = "",
    val high: String = "",
    val low: String = "",
)

data class HubState(
    val settings: Settings = Settings(),
    val connected: Boolean = false,
    val connectionError: String? = null,
    val voice: VoiceState = VoiceState(),
    val weather: WeatherState? = null,
    val photos: List<String> = emptyList(),
    val photoError: String? = null,
    /** froggy-weather-card scene base URL (without suffix), when the froggy background is on. */
    val froggy: String? = null,
    val wakeWordLabel: String = "",
    val micReady: Boolean = false,
)

class HubViewModel(app: Application) : AndroidViewModel(app) {

    private val store = SettingsStore(app)
    private val _state = MutableStateFlow(HubState(settings = store.load()))
    val state: StateFlow<HubState> = _state.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private var ha: HaClient? = null
    private var detector: WakeWordDetector? = null
    private val detectorLock = Any()
    @Volatile private var resetDetector = false
    private val mic = MicStream(::onChunk)
    private var player: MediaPlayer? = null
    private val tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 70) } catch (e: Exception) { null }
    private val bgJobs = mutableListOf<Job>()

    // Pipeline bookkeeping (touched from mic + main threads)
    @Volatile private var phase = Phase.IDLE
    @Volatile private var runId = -1
    private val audioLock = Any()
    private var handlerId: Int? = null
    private var streaming = false
    private val pending = ArrayList<ShortArray>()
    private var conversationId: String? = null
    private var continueConversation = false
    private var ttsStarted = false
    @Volatile private var ttsPlaying = false
    private var lastWake = 0L
    private var listenTimeout: Runnable? = null
    // If HA goes quiet mid-run (dropped socket, stuck agent) we'd sit in THINKING with the
    // wake word off until someone taps. Each pipeline event pushes this back.
    private val watchdog = Runnable {
        if (phase != Phase.IDLE && !ttsPlaying) {
            continueConversation = false
            showError("Home Assistant didn't respond")
        }
    }
    private var finishJob: Job? = null

    init { applySettings(store.load()) }

    fun saveSettings(s: Settings) {
        store.save(s)
        applySettings(s)
    }

    private fun applySettings(s: Settings) {
        ha?.close()
        bgJobs.forEach { it.cancel() }
        bgJobs.clear()
        _state.update { it.copy(settings = s, connected = false, connectionError = null, photos = emptyList(), photoError = null, froggy = null, weather = null) }

        viewModelScope.launch(Dispatchers.Default) {
            synchronized(detectorLock) {
                detector?.close()
                detector = null
            }
            try {
                val d = WakeWordDetector(getApplication(), s.wakeWord)
                synchronized(detectorLock) { detector = d }
                _state.update { it.copy(wakeWordLabel = Settings.WAKE_WORDS[d.modelName] ?: d.modelName) }
            } catch (e: Exception) {
                Log.e("Hub", "wake word load failed", e)
                _state.update { it.copy(wakeWordLabel = "Wake word unavailable") }
            }
        }

        if (!s.isConfigured) return
        ha = HaClient(
            s,
            onConnection = { ok, err ->
                _state.update { it.copy(connected = ok, connectionError = err) }
                if (!ok) main.post {
                    if (phase != Phase.IDLE && phase != Phase.RESPONDING) {
                        continueConversation = false
                        showError("Lost connection to Home Assistant")
                    }
                }
            },
            onPipelineEvent = { id, type, data -> main.post { onPipelineEvent(id, type, data) } },
        ).also { it.connect() }

        if (s.weatherEntity.isNotBlank()) bgJobs += viewModelScope.launch(Dispatchers.IO) {
            while (isActive) { refreshWeather(s); delay(10 * 60_000L) }
        }
        if (s.useFroggy) bgJobs += viewModelScope.launch(Dispatchers.IO) {
            var scene: String? = null
            var key: String? = null
            while (isActive) {
                val sun = try { ha?.getState("sun.sun") } catch (e: Exception) { null }
                val part = Froggy.dayPart(sun)
                val cond = Froggy.condition(_state.value.weather?.condition.orEmpty())
                // Like the card, only re-roll a random scene when the time of day or weather changes
                if (key != "${part}_$cond") { key = "${part}_$cond"; scene = Froggy.sceneFor(s.froggyScene, null) }
                _state.update { it.copy(froggy = "${s.froggyBase}/${scene}_${part}_$cond") }
                delay(60_000L)
            }
        }
        if (!s.useFroggy && s.hasImmich) bgJobs += viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                val ok = try {
                    val ids = ha?.getImmichAlbum().orEmpty().shuffled()
                    _state.update { st ->
                        st.copy(
                            photos = ids.map { "${s.immichBase}/api/assets/$it/thumbnail?size=preview" },
                            photoError = if (ids.isEmpty()) "Immich album has no photos" else null,
                        )
                    }
                    ids.isNotEmpty()
                } catch (e: Exception) {
                    Log.w("Hub", "immich", e)
                    _state.update { it.copy(photoError = e.message ?: "Can't reach Immich") }
                    false
                }
                // Retry soon after a failure, otherwise refresh the album every 30 minutes
                delay(if (ok) 30 * 60_000L else 60_000L)
            }
        }
    }

    private fun refreshWeather(s: Settings) {
        val client = ha ?: return
        try {
            val st = client.getState(s.weatherEntity) ?: return
            val attrs = st.optJSONObject("attributes") ?: JSONObject()
            var high = ""; var low = ""
            try {
                client.getDailyForecast(s.weatherEntity)?.optJSONObject(0)?.let { f ->
                    high = f.optString("temperature").toTempString()
                    low = f.optString("templow").toTempString()
                }
            } catch (_: Exception) { }
            _state.update {
                it.copy(weather = WeatherState(
                    condition = st.optString("state"),
                    temperature = attrs.optString("temperature").toTempString(),
                    unit = attrs.optString("temperature_unit", "°"),
                    high = high, low = low,
                ))
            }
        } catch (e: Exception) { Log.w("Hub", "weather", e) }
    }

    private fun String.toTempString() = toDoubleOrNull()?.let { Math.round(it).toString() } ?: ""

    // ---------------- Mic ----------------

    fun onMicPermission(granted: Boolean) {
        if (granted) mic.start()
        _state.update { it.copy(micReady = granted) }
    }

    private fun onChunk(chunk: ShortArray) {
        when (phase) {
            Phase.IDLE -> {
                if (ttsPlaying) return
                val score = synchronized(detectorLock) {
                    val d = detector ?: return
                    if (resetDetector) { d.reset(); resetDetector = false }
                    d.process(chunk)
                }
                val now = SystemClock.elapsedRealtime()
                if (score >= _state.value.settings.threshold && now - lastWake > 2000) {
                    lastWake = now
                    main.post { startListening(beep = true) }
                }
            }
            Phase.LISTENING -> synchronized(audioLock) {
                val h = handlerId
                if (h == null) pending.add(chunk)
                else if (streaming) ha?.sendAudio(h, chunk)
            }
            else -> Unit
        }
    }

    // ---------------- Pipeline (main thread) ----------------

    /** Tap on the screen. */
    fun onTap() {
        when (phase) {
            Phase.IDLE -> startListening(beep = true)
            Phase.RESPONDING, Phase.THINKING -> { continueConversation = false; finish(0) }
            Phase.LISTENING -> stopStreaming()
        }
    }

    private fun startListening(beep: Boolean) {
        if (phase != Phase.IDLE) return
        finishJob?.cancel()
        val client = ha
        if (client == null || !client.connected) {
            showError(if (_state.value.settings.isConfigured) "Not connected to Home Assistant" else "Long-press to set up Home Assistant")
            return
        }
        if (beep) tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
        synchronized(audioLock) {
            handlerId = null
            streaming = true
            pending.clear()
        }
        ttsStarted = false
        continueConversation = false
        phase = Phase.LISTENING
        _state.update { it.copy(voice = VoiceState(Phase.LISTENING)) }
        runId = client.startPipeline(conversationId)
        if (runId < 0) { showError("Couldn't start Assist"); return }
        kickWatchdog()
        // Safety net in case HA never detects the end of speech
        listenTimeout = Runnable { stopStreaming() }.also { main.postDelayed(it, 15_000) }
    }

    private fun stopStreaming() {
        listenTimeout?.let { main.removeCallbacks(it) }
        synchronized(audioLock) {
            if (!streaming) return
            streaming = false
            handlerId?.let { ha?.endAudio(it) }
        }
        if (phase == Phase.LISTENING) setPhase(Phase.THINKING)
    }

    private fun onPipelineEvent(id: Int, type: String, data: JSONObject) {
        if (id != runId) return
        kickWatchdog()
        when (type) {
            "run-start" -> {
                val h = data.optJSONObject("runner_data")?.optInt("stt_binary_handler_id", -1) ?: -1
                if (h < 0) return
                synchronized(audioLock) {
                    handlerId = h
                    if (streaming) pending.forEach { ha?.sendAudio(h, it) }
                    else ha?.endAudio(h)
                    pending.clear()
                }
            }
            "stt-vad-end" -> stopStreaming()
            "stt-end" -> {
                stopStreaming()
                val text = data.optJSONObject("stt_output")?.optString("text").orEmpty()
                _state.update { it.copy(voice = it.voice.copy(phase = Phase.THINKING, heard = text)) }
                phase = Phase.THINKING
            }
            "intent-progress" -> {
                val delta = data.optJSONObject("chat_log_delta")?.optString("content", "").orEmpty()
                if (delta.isNotEmpty()) {
                    phase = Phase.RESPONDING
                    _state.update { it.copy(voice = it.voice.copy(phase = Phase.RESPONDING, reply = it.voice.reply + delta)) }
                }
            }
            "intent-end" -> {
                val out = data.optJSONObject("intent_output") ?: JSONObject()
                val speech = out.optJSONObject("response")?.optJSONObject("speech")
                    ?.optJSONObject("plain")?.optString("speech").orEmpty()
                conversationId = out.optString("conversation_id").ifBlank { null }
                continueConversation = out.optBoolean("continue_conversation", false)
                phase = Phase.RESPONDING
                _state.update { it.copy(voice = it.voice.copy(phase = Phase.RESPONDING, reply = speech.ifBlank { it.voice.reply })) }
            }
            "tts-end" -> {
                val url = data.optJSONObject("tts_output")?.optString("url").orEmpty()
                if (url.isNotBlank()) { ttsStarted = true; play(ha!!.absoluteUrl(url)) }
            }
            "run-end" -> if (!ttsStarted) finish(4000)
            "error" -> {
                val code = data.optString("code")
                val msg = when (code) {
                    "stt-no-text-recognized" -> "Sorry, I didn't catch that"
                    else -> data.optString("message", "Something went wrong")
                }
                stopStreaming()
                continueConversation = false
                showError(msg)
            }
        }
    }

    private fun play(url: String) {
        player?.release()
        player = MediaPlayer().apply {
            setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            setOnPreparedListener { ttsPlaying = true; it.start() }
            setOnCompletionListener { ttsPlaying = false; finish(if (continueConversation) 0 else 4000) }
            setOnErrorListener { _, _, _ -> ttsPlaying = false; finish(4000); true }
            try { setDataSource(url); prepareAsync() } catch (e: Exception) { finish(4000) }
        }
    }

    private fun kickWatchdog() {
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 60_000)
    }

    private fun finish(delayMs: Long) {
        main.removeCallbacks(watchdog)
        finishJob?.cancel()
        finishJob = viewModelScope.launch {
            if (continueConversation) {
                ttsPlaying = false
                delay(300)
                phase = Phase.IDLE
                startListening(beep = false)
                return@launch
            }
            delay(delayMs)
            player?.release()
            player = null
            ttsPlaying = false
            runId = -1
            conversationId = null
            resetDetector = true
            phase = Phase.IDLE
            _state.update { it.copy(voice = VoiceState()) }
        }
    }

    private fun showError(msg: String) {
        phase = Phase.RESPONDING
        _state.update { it.copy(voice = it.voice.copy(phase = Phase.RESPONDING, error = msg)) }
        finish(3500)
    }

    private fun setPhase(p: Phase) {
        phase = p
        _state.update { it.copy(voice = it.voice.copy(phase = p)) }
    }

    override fun onCleared() {
        main.removeCallbacksAndMessages(null)
        mic.stop()
        ha?.close()
        player?.release()
        tone?.release()
        synchronized(detectorLock) { detector?.close(); detector = null }
    }
}
