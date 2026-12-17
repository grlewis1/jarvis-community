package dev.jarvis.terminal.wake

import android.content.Context
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/**
 * A faithful port of openWakeWord's own front end — the same three models the Echo pyramid uses,
 * so "Hey Jarvis" behaves identically on the phone and in the kitchen.
 *
 * The numbers are not guesses; they are taken from pyopen_wakeword/openwakeword.py:
 *
 *   audio ring        10 s (160 000 samples, 16 kHz, int16 → float, no scaling)
 *   mel input         1760 samples, slid by 1280 per chunk
 *   mel transform     (mels / 10) + 2 — what the embedding model expects
 *   embedding input   76 mel frames × 32 (stride 8, i.e. every 80 ms)
 *   classifier input  16 embeddings × 96 (stride 1, on a 1.28 s window)
 *
 * ONNX Runtime rather than TFLite on purpose: the mel model has to be reshaped before its
 * tensors are allocated, which the TFLite Java API cannot do — it allocates in the constructor
 * and dies with "BytesRequired number of elements overflowed". ONNX has no such ordering
 * problem; the graph takes its shape from the tensor you hand it.
 */
internal fun assetBytes(context: Context, asset: String): ByteArray =
    context.assets.open(asset).use { it.readBytes() }

internal val ortEnv: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

/**
 * Small models, one thread, no spin. The default ONNX pool is sized to the core count and spins
 * between runs; with three sessions that is several cores burning while the room is quiet
 * (measured 2026-11-20: ~313 % of one core armed). One thread and no spinning keeps the wake
 * detector at a fraction of a core.
 */
internal fun tinySessionOptions(): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
    setIntraOpNumThreads(1)
    setInterOpNumThreads(1)
    runCatching { addConfigEntry("session.intra_op.allow_spinning", "0") }
    runCatching { addConfigEntry("session.inter_op.allow_spinning", "0") }
}

class AudioFeatures(context: Context, private val autofillSeconds: Int = 0, private val economy: Boolean = false) {

    companion object {
        const val SAMPLE_RATE = 16000
        const val SAMPLES_PER_CHUNK = 1280          // 80 ms
        const val MEL_SAMPLES = 1760
        const val NUM_MELS = 32
        // 8 frames every 80 ms is 100 frames a second, not openWakeWord's nominal 97. The ring has
        // to hold ten seconds of what the model actually emits, or `newMels` saturates at the top
        // and the embedding loop runs its whole length in one go.
        const val MELS_PER_SECOND = 100
        const val MAX_SECONDS = 10
        const val MEL_FRAMES_PER_INFERENCE = 8   // what the model actually emits; see process()
        const val EMB_FEATURES = 76
        const val EMB_STEP = 8
        const val WW_FEATURES = 96
        const val AUTOFILL_SECONDS = 8
    }

    private val mel: OrtSession
    private val emb: OrtSession
    private val melInputName: String
    private val melOutputName: String
    private val embInputName: String
    private val embOutputName: String

    private val audio = FloatArray(MAX_SECONDS * SAMPLE_RATE)
    private val mels = Array(MAX_SECONDS * MELS_PER_SECOND) { FloatArray(NUM_MELS) }
    private var newAudioSamples = autofillSeconds * SAMPLE_RATE
    /** Economy mode: the last 16 quiet embeddings, cycled so the classifier sees a normal ring. */
    private val silenceTemplate = ArrayDeque<FloatArray>()
    private var silenceCursor = 0
    private var newMels = 0
    private var firstMel = true
    private var firstEmb = true

    /** Test hook: the exact 1760-sample window and the 8×32 the mel model returned for it. */
    var onMel: ((input: FloatArray, output: FloatArray) -> Unit)? = null
    /** Test hook: the flat 76×32 window handed to the embedding model. */
    var onEmbInput: ((FloatArray) -> Unit)? = null
    private var melCalls = 0

    /**
     * Forget the last ten seconds.
     *
     * The detector drops quiet chunks rather than paying for a model run on an empty room, which
     * leaves a hole in the audio the next loud chunk would otherwise be stitched onto. Clearing the
     * ring at that boundary means the models see silence-then-speech, never a splice.
     */
    fun reset() {
        java.util.Arrays.fill(audio, 0f)
        for (row in mels) java.util.Arrays.fill(row, 0f)
        newAudioSamples = autofillSeconds * SAMPLE_RATE
        newMels = 0
        melCalls = 0
    }

    init {
        mel = ortEnv.createSession(assetBytes(context, "wake/melspectrogram.onnx"), tinySessionOptions())
        emb = ortEnv.createSession(assetBytes(context, "wake/embedding_model.onnx"), tinySessionOptions())
        melInputName = mel.inputNames.first()
        melOutputName = mel.outputNames.first()
        embInputName = emb.inputNames.first()
        embOutputName = emb.outputNames.first()
        android.util.Log.i("JarvisWake", "mel in=$melInputName out=$melOutputName; emb in=$embInputName out=$embOutputName")
    }

    /** Feed one 1280-sample chunk; returns any embeddings it completed (usually 0 or 1). */
    fun process(chunk: ShortArray): List<FloatArray> {
        val n = minOf(chunk.size, SAMPLES_PER_CHUNK)
        System.arraycopy(audio, n, audio, 0, audio.size - n)
        for (i in 0 until n) audio[audio.size - n + i] = chunk[i].toFloat()
        newAudioSamples = minOf(audio.size, newAudioSamples + n)

        // Economy mode (off by default): while quiet, cycle the last 16 real silence embeddings.
        // They are real embeddings produced during the first quiet stretch, so the classifier's
        // input ring looks like a normal quiet room instead of sixteen copies of one vector.
        var peak = 0
        if (economy) {
            for (i in 0 until n) peak = maxOf(peak, kotlin.math.abs(chunk[i].toInt()))
            if (peak < 300 && silenceTemplate.size >= 16) {
                val e = silenceTemplate[silenceCursor % 16]
                silenceCursor++
                // Do not let a long quiet stretch build a backlog of unprocessed audio: on the
                // next loud chunk process the current window only, not the last ten seconds.
                newAudioSamples = minOf(newAudioSamples, MEL_SAMPLES)
                return listOf(e.copyOf())
            }
        }

        val out = ArrayList<FloatArray>(1)
        while (newAudioSamples >= MEL_SAMPLES) {
            val start = audio.size - newAudioSamples
            val window = FloatArray(MEL_SAMPLES)
            System.arraycopy(audio, start, window, 0, MEL_SAMPLES)
            newAudioSamples = maxOf(0, newAudioSamples - SAMPLES_PER_CHUNK)

            val melOut = runFloat(mel, melInputName, window, longArrayOf(1, MEL_SAMPLES.toLong()))
            melCalls++
            onMel?.invoke(window, melOut)
            if (firstMel) {
                firstMel = false
                var mn = Float.MAX_VALUE; var mx = -Float.MAX_VALUE; var nz = 0
                for (v in melOut) { if (v < mn) mn = v; if (v > mx) mx = v; if (v != 0f) nz++ }
                android.util.Log.i("JarvisWake", "mel[0..4]=" + melOut.take(5) + " min=$mn max=$mx nonzero=$nz of " + melOut.size)
            }
            // Take the frame count from the model, not from a constant: it is 8 here.
            val frames = melOut.size / NUM_MELS
            System.arraycopy(mels, frames, mels, 0, mels.size - frames)
            // Replace the rows rather than writing into them: after the shift above, the last
            // [frames] rows of the ring ARE the rows just copied down (same FloatArray objects),
            // so writing in place would overwrite the previous block too, and every block would
            // be a copy of the newest one. Tiny arrays, 100 a second — the allocation is free
            // next to a model run.
            for (f in 0 until frames) {
                val row = FloatArray(NUM_MELS)
                for (b in 0 until NUM_MELS) {
                    row[b] = melOut[(f * NUM_MELS) + b] / 10f + 2f
                }
                mels[mels.size - frames + f] = row
            }
            newMels = minOf(mels.size, newMels + frames)

            while (newMels >= EMB_FEATURES) {
                val s = mels.size - newMels
                val flat = FloatArray(EMB_FEATURES * NUM_MELS)
                for (f in 0 until EMB_FEATURES) {
                    System.arraycopy(mels[s + f], 0, flat, f * NUM_MELS, NUM_MELS)
                }
                newMels = maxOf(0, newMels - EMB_STEP)
                onEmbInput?.invoke(flat)
                val e = runFloat(emb, embInputName, flat, longArrayOf(1, EMB_FEATURES.toLong(), NUM_MELS.toLong(), 1))
                if (firstEmb) {
                    firstEmb = false
                    var nz = 0; for (v in e) if (v != 0f) nz++
                    android.util.Log.i("JarvisWake", "emb[0..4]=" + e.take(5) + " nonzero=$nz of " + e.size)
                }
                out.add(e)
            }
        }
        if (economy && peak < 300 && out.isNotEmpty()) {
            for (e in out) {
                if (silenceTemplate.size >= 16) silenceTemplate.removeFirst()
                silenceTemplate.addLast(e.copyOf())
            }
        }
        return out
    }

    private fun runFloat(session: OrtSession, input: String, flat: FloatArray, shape: LongArray): FloatArray {
        OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(flat), shape).use { tensor ->
            session.run(mapOf(input to tensor)).use { result ->
                val value = result.get(0) as OnnxTensor
                val fb = value.floatBuffer
                val out = FloatArray(fb.remaining())
                fb.get(out)
                return out
            }
        }
    }

    fun close() {
        try { mel.close() } catch (_: Exception) {}
        try { emb.close() } catch (_: Exception) {}
    }

    /** Test hook: the mel ring as it stands, so the probe can dump it for comparison. */
    fun ring(): Array<FloatArray> = mels
}

/** The classifier half: a ring of embeddings, scored on the last [windows] of them. */
class WakeWord(context: Context, private val windows: Int = 16) {

    companion object {
        const val MAX_EMB = 10 * 8
        private const val THRESHOLD = 0.55f
        // openWakeWord smooths before thresholding; without this a single frame can spike.
        private const val SMOOTHING = 0.6f
    }

    private val session: OrtSession =
        ortEnv.createSession(assetBytes(context, "wake/hey_jarvis_v0.1.onnx"), tinySessionOptions())
    private val inputName: String = session.inputNames.first()

    init {
        // The classifier contract, printed: a wrong dtype or window here yields a detector
        // that runs happily and never fires.
        runCatching {
            for ((name, info) in session.inputInfo) android.util.Log.i("JarvisWake", "ww in " + name + " -> " + info.info)
            for ((name, info) in session.outputInfo) android.util.Log.i("JarvisWake", "ww out " + name + " -> " + info.info)
        }
    }

    private val embeddings = Array(MAX_EMB) { FloatArray(AudioFeatures.WW_FEATURES) }
    private var newEmbeddings = 0
    private var smoothed = 0f
    var lastScore = 0f
        private set
    private var dbg = 0

    fun reset() {
        newEmbeddings = 0
        smoothed = 0f
        lastScore = 0f
        for (row in embeddings) row.fill(0f)
    }

    /** Feed one embedding; returns true when the smoothed score crosses the threshold. */
    fun accept(embedding: FloatArray): Boolean {
        System.arraycopy(embeddings, 1, embeddings, 0, embeddings.size - 1)
        embeddings[embeddings.size - 1] = embedding
        newEmbeddings = minOf(embeddings.size, newEmbeddings + 1)

        var fired = false
        while (newEmbeddings >= windows) {
            val start = embeddings.size - newEmbeddings
            val flat = FloatArray(windows * AudioFeatures.WW_FEATURES)
            for (i in 0 until windows) {
                System.arraycopy(embeddings[start + i], 0, flat, i * AudioFeatures.WW_FEATURES, AudioFeatures.WW_FEATURES)
            }
            newEmbeddings = maxOf(0, newEmbeddings - 1)

            if (dbg < 1) {
                dbg++
                android.util.Log.i("JarvisWake", "ww input[0..7]=" + flat.take(8).map { Math.round(it * 10000f) / 10000f })
            }
            val raw = runRaw(flat)
            lastScore = raw
            smoothed = SMOOTHING * smoothed + (1 - SMOOTHING) * raw
            if (smoothed >= THRESHOLD) {
                fired = true
                smoothed = 0f   // one detection per utterance
            }
        }
        return fired
    }

    /**
     * Score one complete window, bypassing the ring and the smoothing. This is the reference
     * comparison path: the probe feeds the exact 16x96 tensor another implementation scored, so a
     * disagreement is a disagreement about the model, not about how the audio was streamed.
     */
    fun scoreWindow(window: FloatArray): Float {
        val want = windows * AudioFeatures.WW_FEATURES
        require(window.size == want) { "window is ${window.size} values, expected $want" }
        return runRaw(window)
    }

    private fun runRaw(flat: FloatArray): Float {
        OnnxTensor.createTensor(
            ortEnv, FloatBuffer.wrap(flat),
            longArrayOf(1, windows.toLong(), AudioFeatures.WW_FEATURES.toLong())
        ).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val value = result.get(0) as OnnxTensor
                return value.floatBuffer.get(0)
            }
        }
    }

    fun close() {
        try { session.close() } catch (_: Exception) {}
    }
}
