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
    /** ESPHome mode: how HA can reach the hub, shown until HA connects. Null once connected or in direct mode. */
    val espHint: String? = null,
)

class HubViewModel(app: Application) : AndroidViewModel(app) {

    private val store = SettingsStore(app)
    private val _state = MutableStateFlow(HubState(settings = store.load()))
    val state: StateFlow<HubState> = _state.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private var ha: HaClient? = null
    private var esp: EspHomeServer? = null
    /** Whichever connection runs Assist pipelines in the current voice mode. */
    private val voice: VoiceLink? get() = if (_state.value.settings.useEspHome) esp else ha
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

        loadDetector(s.wakeWord)
        applyVoiceMode(s)

        if (!s.isConfigured) return

        ha = HaClient(
            s,
            onConnection = { ok, err ->
                _state.update { it.copy(connected = ok, connectionError = err) }
                if (!ok && !s.useEspHome) main.post {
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

    private fun loadDetector(wakeWord: String) {
        viewModelScope.launch(Dispatchers.Default) {
            synchronized(detectorLock) {
                detector?.close()
                detector = null
            }
            try {
                val d = WakeWordDetector(getApplication(), wakeWord)
                synchronized(detectorLock) { detector = d }
                _state.update { it.copy(wakeWordLabel = Settings.WAKE_WORDS[d.modelName] ?: d.modelName) }
            } catch (e: Exception) {
                Log.e("Hub", "wake word load failed", e)
                _state.update { it.copy(wakeWordLabel = "Wake word unavailable") }
            }
        }
    }

    // ---------------- ESPHome satellite mode ----------------

    /** Starts or stops the ESPHome API server. It keeps running across other settings changes so HA stays connected. */
    private fun applyVoiceMode(s: Settings) {
        if (!s.useEspHome) {
            esp?.stop(); esp = null
            _state.update { it.copy(espHint = null) }
            return
        }
        if (esp != null) return
        val mac = store.deviceMac()
        val name = "hub-satellite-" + mac.replace(":", "").takeLast(6).lowercase()
        esp = EspHomeServer(
            getApplication(),
            EspHomeServer.Identity(name, "Hub Satellite", mac) { _state.value.settings.wakeWord },
            object : EspHomeServer.Listener {
                override fun onReadyChanged(ready: Boolean) {
                    _state.update { it.copy(espHint = if (ready) null else espHint()) }
                }
                override fun onPipelineEvent(runId: Int, type: String, data: JSONObject) {
                    main.post { this@HubViewModel.onPipelineEvent(runId, type, data) }
                }
                override fun onAnnounce(mediaId: String, text: String, preannounceId: String, startConversation: Boolean) {
                    main.post { announce(mediaId, text, preannounceId, startConversation) }
                }
                override fun onSetWakeWord(id: String) {
                    main.post { setWakeWord(id) }
                }
            },
        ).also { it.start() }
        _state.update { it.copy(espHint = espHint()) }
    }

    private fun espHint(): String {
        val ips = try {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<java.net.Inet4Address>()
                .map { it.hostAddress.orEmpty() }
        } catch (e: Exception) { emptyList() }
        val where = ips.joinToString(" or ").ifEmpty { "this phone's IP" }
        return "Add in HA → ESPHome: $where, port ${EspHomeServer.PORT}"
    }

    /** HA changed the wake word from its device page. */
    private fun setWakeWord(id: String) {
        if (id !in Settings.WAKE_WORDS || id == _state.value.settings.wakeWord) return
        val s = _state.value.settings.copy(wakeWord = id)
        store.save(s)
        _state.update { it.copy(settings = s) }
        loadDetector(id)
    }

    /** HA announcement (assist_satellite.announce / start_conversation). */
    private fun announce(mediaId: String, text: String, preannounceId: String, startConversation: Boolean) {
        if (phase == Phase.LISTENING || phase == Phase.THINKING) voice?.abort()
        listenTimeout?.let { main.removeCallbacks(it) }
        main.removeCallbacks(watchdog)
        finishJob?.cancel()
        synchronized(audioLock) { streaming = false; pending.clear() }
        runId = -1
        continueConversation = false
        conversationId = null
        phase = Phase.RESPONDING
        _state.update { it.copy(voice = VoiceState(Phase.RESPONDING, reply = text)) }
        val urls = listOf(preannounceId, mediaId).filter { it.isNotBlank() }.map(::absoluteUrl)
        if (urls.isEmpty()) {
            esp?.announceFinished(true)
            finish(4000)
            return
        }
        play(urls) { ok ->
            esp?.announceFinished(ok)
            continueConversation = ok && startConversation
            finish(if (continueConversation) 0 else 4000)
        }
    }

    /**
     * HA hands out media URLs built from its own configured URL, which may not be reachable
     * from the phone (e.g. homeassistant.local). Re-point HA paths at the URL the hub uses.
     */
    private fun absoluteUrl(url: String): String {
        val base = _state.value.settings.baseUrl
        if (base.isEmpty()) return url
        if (!url.contains("://")) return base + (if (url.startsWith("/")) url else "/$url")
        val pathStart = url.indexOf('/', url.indexOf("://") + 3)
        return if (pathStart > 0 && url.startsWith("/api/", pathStart)) base + url.substring(pathStart) else url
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
                else if (streaming) voice?.sendAudio(h, chunk)
            }
            else -> Unit
        }
    }

    // ---------------- Pipeline (main thread) ----------------

    /** Tap on the screen. */
    fun onTap() {
        when (phase) {
            Phase.IDLE -> startListening(beep = true)
            Phase.RESPONDING, Phase.THINKING -> { voice?.abort(); continueConversation = false; finish(0) }
            Phase.LISTENING -> stopStreaming()
        }
    }

    private fun startListening(beep: Boolean) {
        if (phase != Phase.IDLE) return
        finishJob?.cancel()
        val settings = _state.value.settings
        val client = voice
        if (client == null || !client.ready) {
            showError(when {
                settings.useEspHome -> "Home Assistant hasn't connected to this hub yet"
                settings.isConfigured -> "Not connected to Home Assistant"
                else -> "Long-press to set up Home Assistant"
            })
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
        runId = client.startPipeline(conversationId, _state.value.wakeWordLabel.ifBlank { null })
        if (runId < 0) { showError("Couldn't start Assist"); return }
        kickWatchdog()
        // Safety net in case HA never detects the end of speech
        listenTimeout = Runnable { stopStreaming() }.also { main.postDelayed(it, 15_000) }
    }

    /**
     * Stops sending mic audio. [signalEnd] tells HA the audio is over; in ESPHome mode we skip it once
     * HA has detected the end of speech itself, because there a stop from the device can cancel the run.
     */
    private fun stopStreaming(signalEnd: Boolean = true) {
        listenTimeout?.let { main.removeCallbacks(it) }
        synchronized(audioLock) {
            if (!streaming) return
            streaming = false
            if (signalEnd) handlerId?.let { voice?.endAudio(it) }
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
                    if (streaming) pending.forEach { voice?.sendAudio(h, it) }
                    else voice?.endAudio(h)
                    pending.clear()
                }
            }
            "stt-vad-end" -> stopStreaming(signalEnd = !_state.value.settings.useEspHome)
            "stt-end" -> {
                stopStreaming(signalEnd = !_state.value.settings.useEspHome)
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
            // ESPHome mode: the reply text arrives with TTS start rather than as streamed deltas
            "tts-start" -> {
                val text = data.optString("tts_input")
                if (text.isNotBlank()) {
                    phase = Phase.RESPONDING
                    _state.update { it.copy(voice = it.voice.copy(phase = Phase.RESPONDING, reply = it.voice.reply.ifBlank { text })) }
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
                if (url.isNotBlank()) {
                    ttsStarted = true
                    play(listOf(absoluteUrl(url))) { ok -> finish(if (ok && continueConversation) 0 else 4000) }
                }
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

    /** Plays [urls] one after another, then calls [onDone] with false if any failed. */
    private fun play(urls: List<String>, onDone: (Boolean) -> Unit) {
        player?.release()
        player = null
        if (urls.isEmpty()) { ttsPlaying = false; onDone(true); return }
        ttsPlaying = true // keep the wake word paused while preparing too
        player = MediaPlayer().apply {
            setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            setOnPreparedListener { it.start() }
            setOnCompletionListener {
                if (urls.size > 1) play(urls.drop(1), onDone) else { ttsPlaying = false; onDone(true) }
            }
            setOnErrorListener { _, _, _ -> ttsPlaying = false; onDone(false); true }
            try { setDataSource(urls.first()); prepareAsync() } catch (e: Exception) { ttsPlaying = false; onDone(false) }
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
        esp?.stop()
        mic.stop()
        ha?.close()
        player?.release()
        tone?.release()
        synchronized(detectorLock) { detector?.close(); detector = null }
    }
}
