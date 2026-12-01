package com.layeredmidwest.hubsatellite

import android.os.Handler
import android.os.Looper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Talks to Home Assistant: websocket for Assist pipelines, REST for states and forecasts. */
class HaClient(
    private val settings: Settings,
    private val onConnection: (Boolean, String?) -> Unit,
    private val onPipelineEvent: (runId: Int, type: String, data: JSONObject) -> Unit,
) : VoiceLink {
    private val http = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val main = Handler(Looper.getMainLooper())
    private val nextId = AtomicInteger(1)
    private var ws: WebSocket? = null
    @Volatile var connected = false
        private set
    @Volatile private var closed = false
    override val ready: Boolean get() = connected

    fun connect() {
        if (closed || !settings.isConfigured) return
        val wsUrl = settings.baseUrl
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") + "/api/websocket"
        val req = try {
            Request.Builder().url(wsUrl).build()
        } catch (e: IllegalArgumentException) {
            onConnection(false, "Bad Home Assistant URL"); return
        }
        ws = http.newWebSocket(req, object : WebSocketListener() {
            // A replaced client must not report on the new one's behalf (applySettings closes the old one).
            override fun onMessage(webSocket: WebSocket, text: String) { if (!closed) handle(text) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed) return
                connected = false
                onConnection(false, t.message ?: "Connection failed")
                scheduleReconnect()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (closed) return
                connected = false
                onConnection(false, "Disconnected")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (closed) return
        main.postDelayed({ if (!connected && !closed) connect() }, 5000)
    }

    private fun handle(text: String) {
        val msg = try { JSONObject(text) } catch (e: Exception) { return }
        when (msg.optString("type")) {
            "auth_required" -> ws?.send(JSONObject().put("type", "auth").put("access_token", settings.haToken).toString())
            "auth_ok" -> { connected = true; onConnection(true, null) }
            "auth_invalid" -> {
                connected = false
                onConnection(false, "Token rejected by Home Assistant")
                closed = true
                ws?.close(1000, null)
            }
            "result" -> if (!msg.optBoolean("success", true)) {
                val err = msg.optJSONObject("error")
                onPipelineEvent(msg.optInt("id"), "error", JSONObject()
                    .put("code", err?.optString("code") ?: "error")
                    .put("message", err?.optString("message") ?: "Request failed"))
            }
            "event" -> {
                val ev = msg.optJSONObject("event") ?: return
                onPipelineEvent(msg.optInt("id"), ev.optString("type"), ev.optJSONObject("data") ?: JSONObject())
            }
        }
    }

    /** Starts an Assist pipeline from speech-to-text through text-to-speech. Returns the run id, or -1. */
    override fun startPipeline(conversationId: String?, wakeWordPhrase: String?): Int {
        val socket = ws
        if (!connected || socket == null) return -1
        val id = nextId.getAndIncrement()
        val msg = JSONObject()
            .put("id", id)
            .put("type", "assist_pipeline/run")
            .put("start_stage", "stt")
            .put("end_stage", "tts")
            .put("input", JSONObject().put("sample_rate", 16000))
        if (settings.pipelineId.isNotBlank()) msg.put("pipeline", settings.pipelineId)
        if (!conversationId.isNullOrBlank()) msg.put("conversation_id", conversationId)
        return if (socket.send(msg.toString())) id else -1
    }

    /** Audio is sent as binary frames: 1 byte handler id + 16-bit little-endian PCM. */
    override fun sendAudio(handlerId: Int, pcm: ShortArray) {
        val buf = ByteBuffer.allocate(1 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(handlerId.toByte())
        for (s in pcm) buf.putShort(s)
        ws?.send(buf.array().toByteString())
    }

    override fun endAudio(handlerId: Int) {
        ws?.send(ByteString.of(handlerId.toByte()))
    }

    fun absoluteUrl(path: String) = if (path.startsWith("http")) path else settings.baseUrl + path

    // ---------- REST (call from a background dispatcher) ----------

    fun getState(entityId: String): JSONObject? {
        val req = Request.Builder()
            .url("${settings.baseUrl}/api/states/$entityId")
            .header("Authorization", "Bearer ${settings.haToken}")
            .build()
        return http.newCall(req).execute().use { r ->
            if (r.isSuccessful) JSONObject(r.body!!.string()) else null
        }
    }

    /** Daily forecast list via weather.get_forecasts, or null if unsupported. */
    fun getDailyForecast(entityId: String): JSONArray? {
        val body = JSONObject().put("entity_id", entityId).put("type", "daily").toString()
            .toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("${settings.baseUrl}/api/services/weather/get_forecasts?return_response")
            .header("Authorization", "Bearer ${settings.haToken}")
            .post(body)
            .build()
        return http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            JSONObject(r.body!!.string())
                .optJSONObject("service_response")
                ?.optJSONObject(entityId)
                ?.optJSONArray("forecast")
        }
    }

    /**
     * Image asset ids from an Immich album. Newer Immich no longer lists assets in
     * GET /albums/{id}, so search by album first and fall back to the album response.
     * Throws with a readable message when Immich refuses.
     */
    fun getImmichAlbum(): List<String> {
        val base = settings.immichBase
        val ids = ArrayList<String>()
        var page = 1
        var searchFailed: String? = null
        while (page <= 20) {
            val body = JSONObject()
                .put("albumIds", JSONArray().put(settings.immichAlbumId))
                .put("type", "IMAGE")
                .put("size", 250)
                .put("page", page)
                .toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("$base/api/search/metadata")
                .header("x-api-key", settings.immichKey)
                .header("Accept", "application/json")
                .post(body)
                .build()
            val next = http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) { searchFailed = "HTTP ${r.code}"; return@use null }
                val assets = JSONObject(r.body!!.string()).optJSONObject("assets") ?: return@use null
                val items = assets.optJSONArray("items") ?: JSONArray()
                for (k in 0 until items.length()) items.getJSONObject(k).optString("id").takeIf { it.isNotBlank() }?.let(ids::add)
                if (assets.isNull("nextPage")) null else assets.optString("nextPage").toIntOrNull()
            } ?: break
            page = next
        }
        if (ids.isNotEmpty()) return ids

        val req = Request.Builder()
            .url("$base/api/albums/${settings.immichAlbumId}")
            .header("x-api-key", settings.immichKey)
            .header("Accept", "application/json")
            .build()
        return http.newCall(req).execute().use { r ->
            when (r.code) {
                401 -> throw java.io.IOException("Immich rejected the API key")
                403 -> throw java.io.IOException("Immich API key lacks album/asset permissions")
                400, 404 -> throw java.io.IOException("Immich album not found")
            }
            if (!r.isSuccessful) throw java.io.IOException("Immich error ${r.code}" + (searchFailed?.let { " (search $it)" } ?: ""))
            val assets = JSONObject(r.body!!.string()).optJSONArray("assets") ?: JSONArray()
            (0 until assets.length()).mapNotNull { i ->
                val a = assets.getJSONObject(i)
                if (a.optString("type") == "IMAGE") a.optString("id") else null
            }
        }
    }

    fun close() {
        closed = true
        main.removeCallbacksAndMessages(null)
        ws?.close(1000, null)
        ws = null
        connected = false
    }
}
