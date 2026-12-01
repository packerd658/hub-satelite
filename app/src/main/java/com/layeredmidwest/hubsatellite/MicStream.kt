package com.layeredmidwest.hubsatellite

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log

/** Reads 16 kHz mono PCM from the mic in 80 ms chunks on its own thread. */
class MicStream(private val onChunk: (ShortArray) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        thread = Thread({
            // Reopen the mic if it dies (e.g. the audio server restarts); otherwise a kiosk goes deaf for good.
            while (running) {
                runRecorder()
                if (running) try { Thread.sleep(1000) } catch (_: InterruptedException) { }
            }
        }, "mic").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    @SuppressLint("MissingPermission")
    private fun runRecorder() {
        val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, WakeWordDetector.CHUNK * 2 * 4),
            )
        } catch (e: Exception) {
            Log.e("MicStream", "AudioRecord create failed", e); return
        }
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Log.e("MicStream", "AudioRecord failed to initialize")
                return
            }
            rec.startRecording()
            val chunk = ShortArray(WakeWordDetector.CHUNK)
            while (running) {
                var filled = 0
                while (filled < chunk.size && running) {
                    val n = rec.read(chunk, filled, chunk.size - filled)
                    if (n < 0) { Log.e("MicStream", "read error $n, reopening"); return }
                    filled += n
                }
                if (filled == chunk.size) {
                    try { onChunk(chunk.copyOf()) } catch (e: Exception) { Log.e("MicStream", "chunk error", e) }
                }
            }
        } finally {
            try { rec.stop() } catch (_: Exception) { }
            rec.release()
        }
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }
}
