package com.layeredmidwest.hubsatellite

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.Closeable
import java.nio.FloatBuffer

/**
 * On-device openWakeWord, mirroring the reference Python streaming pipeline:
 * 80 ms (1280-sample) chunks -> melspectrogram model -> embedding model (76 mel frames)
 * -> wake word model (16 embeddings) -> score 0..1.
 */
class WakeWordDetector(context: Context, wakeWord: String) : Closeable {

    companion object {
        const val CHUNK = 1280
        private const val OVERLAP = 160 * 3
        private const val MEL_BINS = 32
        private const val MEL_WINDOW = 76
        private const val EMB_DIM = 96
        private const val EMB_WINDOW = 16
    }

    private val env = OrtEnvironment.getEnvironment()
    private val melSession: OrtSession
    private val embSession: OrtSession
    private val wakeSession: OrtSession

    private val melFrames = ArrayDeque<FloatArray>()
    private val embeddings = ArrayDeque<FloatArray>()
    private var tail = FloatArray(OVERLAP)
    private var predictions = 0

    val modelName: String

    init {
        val assets = context.assets
        val available = assets.list("models")?.toSet() ?: emptySet()
        val wanted = "${wakeWord}_v0.1.onnx"
        val file = if (wanted in available) wanted else "hey_jarvis_v0.1.onnx"
        modelName = file.removeSuffix("_v0.1.onnx")
        fun load(name: String) = env.createSession(assets.open("models/$name").use { it.readBytes() }, OrtSession.SessionOptions())
        melSession = load("melspectrogram.onnx")
        embSession = load("embedding_model.onnx")
        wakeSession = load(file)
        reset()
    }

    fun reset() {
        melFrames.clear()
        repeat(MEL_WINDOW) { melFrames.addLast(FloatArray(MEL_BINS) { 1f }) }
        embeddings.clear()
        repeat(EMB_WINDOW) { embeddings.addLast(FloatArray(EMB_DIM)) }
        tail = FloatArray(OVERLAP)
        predictions = 0
    }

    /** Feed exactly 1280 samples of 16 kHz mono PCM. Returns the wake word score. */
    fun process(chunk: ShortArray): Float {
        // 1. Melspectrogram over the new chunk plus 480 samples of overlap (raw int16 values as float)
        val input = FloatArray(OVERLAP + chunk.size)
        System.arraycopy(tail, 0, input, 0, OVERLAP)
        for (i in chunk.indices) input[OVERLAP + i] = chunk[i].toFloat()
        tail = input.copyOfRange(input.size - OVERLAP, input.size)

        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, input.size.toLong())).use { t ->
            melSession.run(mapOf(melSession.inputNames.first() to t)).use { res ->
                val fb = (res.get(0) as OnnxTensor).floatBuffer
                val frames = fb.remaining() / MEL_BINS
                repeat(frames) {
                    melFrames.addLast(FloatArray(MEL_BINS) { fb.get() / 10f + 2f })
                }
            }
        }
        while (melFrames.size > MEL_WINDOW) melFrames.removeFirst()

        // 2. Embedding from the last 76 mel frames, shape [1, 76, 32, 1]
        val melFlat = FloatArray(MEL_WINDOW * MEL_BINS)
        melFrames.forEachIndexed { i, f -> System.arraycopy(f, 0, melFlat, i * MEL_BINS, MEL_BINS) }
        val emb = OnnxTensor.createTensor(env, FloatBuffer.wrap(melFlat), longArrayOf(1, MEL_WINDOW.toLong(), MEL_BINS.toLong(), 1)).use { t ->
            embSession.run(mapOf(embSession.inputNames.first() to t)).use { res ->
                val fb = (res.get(0) as OnnxTensor).floatBuffer
                FloatArray(EMB_DIM) { fb.get() }
            }
        }
        embeddings.addLast(emb)
        while (embeddings.size > EMB_WINDOW) embeddings.removeFirst()

        // 3. Wake word score from the last 16 embeddings, shape [1, 16, 96]
        val featFlat = FloatArray(EMB_WINDOW * EMB_DIM)
        embeddings.forEachIndexed { i, e -> System.arraycopy(e, 0, featFlat, i * EMB_DIM, EMB_DIM) }
        val score = OnnxTensor.createTensor(env, FloatBuffer.wrap(featFlat), longArrayOf(1, EMB_WINDOW.toLong(), EMB_DIM.toLong())).use { t ->
            wakeSession.run(mapOf(wakeSession.inputNames.first() to t)).use { res ->
                (res.get(0) as OnnxTensor).floatBuffer.get()
            }
        }

        // Like openWakeWord, ignore the first few predictions while buffers fill with real audio
        predictions++
        return if (predictions < 20) 0f else score
    }

    override fun close() {
        melSession.close(); embSession.close(); wakeSession.close()
    }
}
