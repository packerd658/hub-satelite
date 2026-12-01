package com.layeredmidwest.hubsatellite

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Anything that can run an Assist pipeline for the hub: the HA websocket, or HA connected to us over ESPHome. */
interface VoiceLink {
    val ready: Boolean
    /** Starts a pipeline and returns a run id (matched against onPipelineEvent), or -1. */
    fun startPipeline(conversationId: String?, wakeWordPhrase: String?): Int
    fun sendAudio(handlerId: Int, pcm: ShortArray)
    fun endAudio(handlerId: Int)
    /** Stop the current run (user tapped, or an announcement interrupted it). */
    fun abort() {}
}

/**
 * Device side of the ESPHome native API (plaintext), just enough to be a voice satellite:
 * HA connects to port 6053, sees a device with voice assistant + announce support, and runs
 * Assist pipelines with audio streamed over the API. Pipeline events are translated into the
 * same shapes the HA websocket sends, so HubViewModel handles both the same way.
 */
class EspHomeServer(
    private val context: Context,
    private val identity: Identity,
    private val listener: Listener,
) : VoiceLink {

    data class Identity(val name: String, val friendlyName: String, val mac: String, val activeWakeWord: () -> String)

    interface Listener {
        fun onReadyChanged(ready: Boolean)
        fun onPipelineEvent(runId: Int, type: String, data: JSONObject)
        fun onAnnounce(mediaId: String, text: String, preannounceId: String, startConversation: Boolean)
        fun onSetWakeWord(id: String)
    }

    companion object {
        const val PORT = 6053
        private const val TAG = "EspHome"
        private const val ESPHOME_VERSION = "2025.11.0"

        // Message ids (esphome/components/api/api.proto)
        private const val HELLO_REQ = 1; private const val HELLO_RESP = 2
        private const val AUTH_REQ = 3; private const val AUTH_RESP = 4
        private const val DISCONNECT_REQ = 5; private const val DISCONNECT_RESP = 6
        private const val PING_REQ = 7; private const val PING_RESP = 8
        private const val DEVICE_INFO_REQ = 9; private const val DEVICE_INFO_RESP = 10
        private const val LIST_ENTITIES_REQ = 11; private const val LIST_ENTITIES_DONE = 19
        private const val VA_SUBSCRIBE = 89
        private const val VA_REQUEST = 90
        private const val VA_RESPONSE = 91
        private const val VA_EVENT = 92
        private const val VA_AUDIO = 106
        private const val VA_ANNOUNCE_REQ = 119
        private const val VA_ANNOUNCE_FINISHED = 120
        private const val VA_CONFIG_REQ = 121
        private const val VA_CONFIG_RESP = 122
        private const val VA_SET_CONFIG = 123

        // VoiceAssistantFeature (aioesphomeapi): VOICE_ASSISTANT | API_AUDIO | ANNOUNCE | START_CONVERSATION
        private const val FEATURES = 1 or 4 or 16 or 32
    }

    private val runIds = AtomicInteger(100_000)
    @Volatile private var currentRun = -1
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
    @Volatile private var client: Connection? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    // All socket writes happen here, in order: Android forbids network I/O on the main thread,
    // and the view model calls us from it (start, abort, announce finished).
    private val writer: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "esphome-write").apply { isDaemon = true } }

    override val ready: Boolean get() = client?.subscribed == true

    // ---------------- lifecycle ----------------

    fun start() {
        if (running) return
        running = true
        serverThread = Thread({
            try {
                ServerSocket().use { ss ->
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress(PORT))
                    serverSocket = ss
                    while (running) {
                        val s = ss.accept()
                        s.tcpNoDelay = true
                        // HA keeps one connection; a new one replaces the old (e.g. after HA restarts)
                        client?.close()
                        Connection(s).also { client = it }.start()
                    }
                }
            } catch (e: Exception) {
                if (running) Log.e(TAG, "server stopped", e)
            }
        }, "esphome-api").apply { isDaemon = true; start() }
        registerMdns()
    }

    fun stop() {
        running = false
        writer.shutdown()
        unregisterMdns()
        client?.close()
        client = null
        try { serverSocket?.close() } catch (_: Exception) { }
        serverSocket = null
    }

    private fun registerMdns() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = identity.name
            serviceType = "_esphomelib._tcp"
            port = PORT
            setAttribute("mac", identity.mac.replace(":", "").lowercase())
            setAttribute("friendly_name", identity.friendlyName)
            setAttribute("version", ESPHOME_VERSION)
            setAttribute("platform", "Android")
            setAttribute("network", "wifi")
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) { Log.i(TAG, "mDNS registered ${i.serviceName}") }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w(TAG, "mDNS failed $code") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l); nsdListener = l } catch (e: Exception) { Log.w(TAG, "mDNS", e) }
    }

    private fun unregisterMdns() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdListener?.let { try { nsd.unregisterService(it) } catch (_: Exception) { } }
        nsdListener = null
    }

    // ---------------- VoiceLink ----------------

    override fun startPipeline(conversationId: String?, wakeWordPhrase: String?): Int {
        val c = client
        if (c == null || !c.subscribed) return -1
        val id = runIds.incrementAndGet()
        currentRun = id
        val settings = Pb.Writer().float(3, 1f) // volume_multiplier = 1.0
        c.send(VA_REQUEST, Pb.Writer()
            .bool(1, true)
            .string(2, conversationId)
            .uint(3, 0) // flags: we detect the wake word ourselves and let HA do VAD
            .message(4, settings)
            .string(5, wakeWordPhrase))
        return id
    }

    override fun sendAudio(handlerId: Int, pcm: ShortArray) {
        val bytes = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            bytes[i * 2] = (pcm[i].toInt() and 0xFF).toByte()
            bytes[i * 2 + 1] = (pcm[i].toInt() shr 8 and 0xFF).toByte()
        }
        client?.send(VA_AUDIO, Pb.Writer().bytes(1, bytes))
    }

    override fun endAudio(handlerId: Int) {
        client?.send(VA_AUDIO, Pb.Writer().bool(2, true))
    }

    override fun abort() {
        client?.send(VA_REQUEST, Pb.Writer().bool(1, false))
        currentRun = -1
    }

    fun announceFinished(success: Boolean) {
        client?.send(VA_ANNOUNCE_FINISHED, Pb.Writer().bool(1, success))
    }

    // ---------------- connection ----------------

    private inner class Connection(private val socket: Socket) {
        private val out: OutputStream = socket.getOutputStream()
        @Volatile var subscribed = false
            private set(v) {
                if (field != v) { field = v; listener.onReadyChanged(v) }
            }

        fun start() {
            Thread({ readLoop() }, "esphome-conn").apply { isDaemon = true; start() }
        }

        fun close() {
            subscribed = false
            try { socket.close() } catch (_: Exception) { }
        }

        /** Queues a message; a failed write drops the connection (HA reconnects) and ends any run in progress. */
        fun send(type: Int, msg: Pb.Writer) {
            val payload = msg.toByteArray()
            val frame = Pb.Writer()
            frame.raw(0)
            frame.varint(payload.size.toLong())
            frame.varint(type.toLong())
            frame.rawBytes(payload)
            val bytes = frame.toByteArray()
            try {
                writer.execute {
                    if (socket.isClosed) return@execute
                    try {
                        out.write(bytes); out.flush()
                    } catch (e: Exception) {
                        Log.w(TAG, "send $type failed: ${e.message}")
                        close()
                        if (currentRun != -1) emit("error", JSONObject().put("code", "connection").put("message", "Lost connection to Home Assistant"))
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) { }
        }

        private fun readLoop() {
            try {
                val input = DataInputStream(socket.getInputStream().buffered())
                while (!socket.isClosed) {
                    val preamble = input.read()
                    if (preamble < 0) break
                    if (preamble != 0) {
                        // 0x01 = Noise-encrypted client; we only speak plaintext
                        Log.w(TAG, "client wants encryption (preamble $preamble); remove the encryption key in HA")
                        break
                    }
                    val len = readVarint(input).toInt()
                    val type = readVarint(input).toInt()
                    val payload = ByteArray(len).also { input.readFully(it) }
                    handle(type, Pb.Fields(payload))
                }
            } catch (e: Exception) {
                if (!socket.isClosed) Log.i(TAG, "connection ended: ${e.message}")
            } finally {
                close()
                if (client === this) client = null
            }
        }

        private fun handle(type: Int, m: Pb.Fields) {
            when (type) {
                HELLO_REQ -> send(HELLO_RESP, Pb.Writer()
                    .uint(1, 1).uint(2, 10)
                    .string(3, "Hub Satellite")
                    .string(4, identity.name))
                AUTH_REQ -> send(AUTH_RESP, Pb.Writer()) // invalid_password = false
                DISCONNECT_REQ -> {
                    send(DISCONNECT_RESP, Pb.Writer())
                    // close after the queued response has gone out
                    try { writer.execute { close() } } catch (_: java.util.concurrent.RejectedExecutionException) { close() }
                }
                PING_REQ -> send(PING_RESP, Pb.Writer())
                DEVICE_INFO_REQ -> send(DEVICE_INFO_RESP, Pb.Writer()
                    .string(2, identity.name)
                    .string(3, identity.mac)
                    .string(4, ESPHOME_VERSION)
                    .string(6, android.os.Build.MODEL)
                    .string(12, "Hub Satellite")
                    .string(13, identity.friendlyName)
                    .uint(17, FEATURES.toLong()))
                LIST_ENTITIES_REQ -> send(LIST_ENTITIES_DONE, Pb.Writer())
                VA_SUBSCRIBE -> subscribed = m.bool(1)
                VA_RESPONSE -> if (m.bool(2)) {
                    emit("error", JSONObject().put("code", "pipeline-start").put("message", "Home Assistant couldn't start Assist"))
                }
                VA_EVENT -> onEvent(m.long(1).toInt(), m.messages(2).associate { it.string(1) to it.string(2) })
                VA_ANNOUNCE_REQ -> listener.onAnnounce(m.string(1), m.string(2), m.string(3), m.bool(4))
                VA_CONFIG_REQ -> sendConfig()
                VA_SET_CONFIG -> m.strings(1).firstOrNull()?.let { listener.onSetWakeWord(it) }
                else -> Log.d(TAG, "ignored message $type")
            }
        }

        private fun sendConfig() {
            val w = Pb.Writer()
            Settings.WAKE_WORDS.forEach { (id, label) ->
                w.message(1, Pb.Writer().string(1, id).string(2, label).string(3, "en"))
            }
            w.string(2, identity.activeWakeWord())
            w.uint(3, 1)
            send(VA_CONFIG_RESP, w)
        }
    }

    /** ESPHome VoiceAssistantEvent -> HA websocket-style pipeline event. */
    private fun onEvent(type: Int, d: Map<String, String>) {
        when (type) {
            0 -> emit("error", JSONObject().put("code", d["code"].orEmpty()).put("message", d["message"] ?: "Something went wrong"))
            1 -> emit("run-start", JSONObject().put("runner_data", JSONObject().put("stt_binary_handler_id", 0)))
            2 -> { emit("run-end", JSONObject()); }
            4 -> emit("stt-end", JSONObject().put("stt_output", JSONObject().put("text", d["text"].orEmpty())))
            6 -> emit("intent-end", JSONObject().put("intent_output", JSONObject()
                .put("conversation_id", d["conversation_id"].orEmpty())
                .put("continue_conversation", d["continue_conversation"] == "1")
                .put("response", JSONObject().put("speech", JSONObject().put("plain", JSONObject().put("speech", d["speech"].orEmpty()))))))
            7 -> emit("tts-start", JSONObject().put("tts_input", d["text"].orEmpty()))
            8 -> emit("tts-end", JSONObject().put("tts_output", JSONObject().put("url", d["url"].orEmpty())))
            12 -> emit("stt-vad-end", JSONObject())
            else -> Unit
        }
    }

    private fun emit(type: String, data: JSONObject) = listener.onPipelineEvent(currentRun, type, data)

    private fun readVarint(input: InputStream): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw java.io.EOFException()
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
    }
}

/** Minimal protobuf encoding/decoding for the handful of ESPHome messages we use. */
object Pb {
    class Writer {
        private val out = ByteArrayOutputStream()
        fun raw(b: Int) = apply { out.write(b) }
        fun rawBytes(b: ByteArray) = apply { out.write(b) }
        fun varint(v: Long) = apply {
            var x = v
            while (true) {
                if (x and 0x7FL.inv() == 0L) { out.write(x.toInt()); return@apply }
                out.write(((x and 0x7F) or 0x80).toInt())
                x = x ushr 7
            }
        }
        private fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
        fun uint(field: Int, v: Long) = apply { if (v != 0L) { tag(field, 0); varint(v) } }
        fun bool(field: Int, v: Boolean) = apply { if (v) { tag(field, 0); varint(1) } }
        fun bytes(field: Int, b: ByteArray) = apply { if (b.isNotEmpty()) { tag(field, 2); varint(b.size.toLong()); out.write(b) } }
        fun string(field: Int, s: String?) = apply { if (!s.isNullOrEmpty()) bytes(field, s.toByteArray()) }
        fun message(field: Int, w: Writer) = apply { val b = w.toByteArray(); tag(field, 2); varint(b.size.toLong()); out.write(b) }
        fun float(field: Int, v: Float) = apply {
            if (v != 0f) {
                tag(field, 5)
                val i = java.lang.Float.floatToIntBits(v)
                for (k in 0..3) out.write((i ushr (8 * k)) and 0xFF)
            }
        }
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    class Fields(bytes: ByteArray) {
        private val values = HashMap<Int, MutableList<Any>>()

        init {
            var pos = 0
            fun varint(): Long {
                var r = 0L; var shift = 0
                while (pos < bytes.size) {
                    val b = bytes[pos++].toInt() and 0xFF
                    r = r or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) break
                    shift += 7
                }
                return r
            }
            while (pos < bytes.size) {
                val key = varint()
                val field = (key ushr 3).toInt()
                val v: Any = when ((key and 7).toInt()) {
                    0 -> varint()
                    1 -> { pos += 8; continue }
                    2 -> { val n = varint().toInt(); bytes.copyOfRange(pos, pos + n).also { pos += n } }
                    5 -> { var i = 0; for (k in 0..3) i = i or ((bytes[pos + k].toInt() and 0xFF) shl (8 * k)); pos += 4; i }
                    else -> break
                }
                values.getOrPut(field) { ArrayList() }.add(v)
            }
        }

        fun long(f: Int) = values[f]?.lastOrNull() as? Long ?: 0L
        fun bool(f: Int) = long(f) != 0L
        fun string(f: Int) = (values[f]?.lastOrNull() as? ByteArray)?.toString(Charsets.UTF_8).orEmpty()
        fun strings(f: Int) = values[f].orEmpty().mapNotNull { (it as? ByteArray)?.toString(Charsets.UTF_8) }
        fun messages(f: Int) = values[f].orEmpty().mapNotNull { (it as? ByteArray)?.let(::Fields) }
    }
}
