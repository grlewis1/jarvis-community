package dev.jarvis.terminal.wake

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A test harness for the detector: run a WAV file through the same code the microphone feeds and
 * log what the classifier made of it. This exists because "does the port work" cannot be answered
 * by watching it in a kitchen — it needs a known utterance and a number.
 *
 *   adb shell am startservice -n dev.jarvis.terminal/.wake.WakeWordProbeService \
 *       --es wav /sdcard/hey.wav
 */
class WakeWordProbeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val dir = intent?.getStringExtra("dir")
        if (dir != null) {
            Thread { runTensors(File(dir)); stopSelf() }.start()
            return START_NOT_STICKY
        }
        // `--ez detect true` runs the detector's own loop — quiet chunks dropped, ring reset on the
        // first loud one — because "the models work" and "the detector fires" are different claims.
        val detect = intent?.getBooleanExtra("detect", false) == true
        val path = intent?.getStringExtra("wav") ?: "/sdcard/hey.wav"
        Thread {
            try {
                val f = File(path)
                if (!f.exists()) { Log.w(TAG, "no file at $path"); stopSelf(); return@Thread }
                val pcm = readWav(f)
                Log.i(TAG, "samples=${pcm.size} (${"%.1f".format(pcm.size / 16000f)} s)")

                val features = AudioFeatures(this, economy = intent?.getBooleanExtra("economy", false) == true)
                val classifier = WakeWord(this)
                // Calls 8..13 straddle the end of the silence padding and the first speech, which is
                // where a value mismatch shows up rather than being hidden by the log-mel floor.
                val melIn = ArrayList<FloatArray>()
                val melOuts = ArrayList<FloatArray>()
                var melCall = 0
                features.onMel = { input, output ->
                    melIn.add(input.copyOf()); melOuts.add(output.copyOf())
                    melCall++
                }
                val embIn = ArrayList<FloatArray>()
                features.onEmbInput = { flat -> embIn.add(flat.copyOf()) }
                var maxScore = 0f
                var fired = 0
                var embeddings = 0
                var predictions = 0
                val computed = ArrayList<FloatArray>()
                val scores = ArrayList<Float>()
                val chunk = ShortArray(AudioFeatures.SAMPLES_PER_CHUNK)
                var i = 0
                var quiet = false
                var skipped = 0
                while (i < pcm.size) {
                    val n = minOf(chunk.size, pcm.size - i)
                    java.util.Arrays.fill(chunk, 0)
                    System.arraycopy(pcm, i, chunk, 0, n)
                    i += n
                    if (detect) {
                        var peak = 0
                        for (j in 0 until n) peak = maxOf(peak, Math.abs(chunk[j].toInt()))
                        if (peak < 300) {
                            // Exactly what WakeWordDetector does: an empty room costs nothing, and
                            // the ring starts again when sound returns.
                            if (!quiet) { quiet = true }
                            skipped++
                            continue
                        }
                        if (quiet) { quiet = false; features.reset(); classifier.reset() }
                    }
                    for (embedding in features.process(chunk)) {
                        embeddings++
                        computed.add(embedding.copyOf())
                        val before = classifier.lastScore
                        if (classifier.accept(embedding)) fired++
                        if (classifier.lastScore != before || classifier.lastScore > 0f) predictions++
                        if (classifier.lastScore > maxScore) maxScore = classifier.lastScore
                        scores.add(classifier.lastScore)
                    }
                }
                Log.i(TAG, "RESULT maxScore=${"%.3f".format(maxScore)} fired=$fired embeddings=$embeddings predictions=$predictions" +
                    if (detect) " skippedChunks=$skipped of ${(pcm.size + 1279) / 1280}" else "")
                Log.i(TAG, "WAV scores=" + scores.joinToString(",") { "%.4f".format(it) })
                dump(computed, "embeddings.json")
                dump(melIn, "mel-input.json")
                dump(melOuts, "mel-out.json")
                dump(embIn, "emb-input.json")
                dump(features.ring().toList(), "ring.json")
                Log.i(TAG, "dumped ${computed.size} embeddings, ${melIn.size} mel calls, ${embIn.size} emb inputs")
                classifier.close()
                features.close()
            } catch (e: Exception) {
                Log.e(TAG, "probe failed", e)
            } finally {
                stopSelf()
            }
        }.start()
        return START_NOT_STICKY
    }

    /**
     * Reference-comparison mode (`--es dir /data/data/dev.jarvis.terminal/files/wake`), reading the
     * two matrices that `tmp/wake-dumpwin.py` writes from the same utterance:
     *
     *   window.json      the 16x96 window Python scored 0.9964
     *   embeddings.json  all 25 embeddings, in order
     *
     * Two questions, kept apart on purpose:
     *   WINDOW — that exact tensor through this classifier. 0.996 means the classifier is right and
     *            the audio streaming is wrong; ~0 means the model, asset or runtime differs.
     *   SEQ    — Python's own embeddings through this ring. A high SEQ with a low WAV score puts the
     *            fault in the feature extractor, not the classifier.
     *
     * It also prints the SHA-256 of each bundled model, so "the asset on the phone is a different
     * file" is settled by evidence rather than by rebuilding.
     */
    private fun runTensors(dir: File) {
        try {
            val windowFile = File(dir, "window.json")
            val embFile = File(dir, "embeddings.json")
            if (!windowFile.exists() || !embFile.exists()) {
                Log.w(TAG, "tensor mode needs window.json and embeddings.json in $dir")
                return
            }
            for (asset in listOf("wake/melspectrogram.onnx", "wake/embedding_model.onnx", "wake/hey_jarvis_v0.1.onnx")) {
                val bytes = assetBytes(this, asset)
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                Log.i(TAG, "asset $asset ${bytes.size}B " + digest.joinToString("") { "%02x".format(it) })
            }

            val window = readMatrix(windowFile)
            val emb = readMatrix(embFile)
            Log.i(TAG, "tensors: window=${window.size}x${window[0].size} embeddings=${emb.size}x${emb[0].size}")
            Log.i(TAG, "window row0[0..4]=" + window[0].take(5).map { Math.round(it * 10000f) / 10000f })

            val classifier = WakeWord(this)
            try {
                val flat = FloatArray(window.size * window[0].size)
                for (r in window.indices) System.arraycopy(window[r], 0, flat, r * window[r].size, window[r].size)
                val raw = classifier.scoreWindow(flat)
                Log.i(TAG, "WINDOW score=${"%.6f".format(raw)} (Python reference 0.9964)")

                var fired = 0
                val scores = ArrayList<Float>(emb.size)
                for (row in emb) {
                    if (classifier.accept(row)) fired++
                    scores.add(classifier.lastScore)
                }
                Log.i(TAG, "SEQ scores=" + scores.joinToString(",") { "%.4f".format(it) })
                Log.i(TAG, "SEQ max=${"%.4f".format(scores.maxOrNull() ?: 0f)} fired=$fired of ${emb.size}")
            } finally {
                classifier.close()
            }
        } catch (e: Exception) {
            Log.e(TAG, "tensor probe failed", e)
        }
    }

    private fun readMatrix(f: File): Array<FloatArray> {
        val arr = org.json.JSONArray(f.readText())
        require(arr.length() > 0) { "${f.name} is empty" }
        return Array(arr.length()) { r ->
            val row = arr.getJSONArray(r)
            FloatArray(row.length()) { c -> row.getDouble(c).toFloat() }
        }
    }

    /** Write a matrix where `run-as` can read it back: floats at full string precision. */
    private fun dump(rows: List<FloatArray>, name: String) {
        val sb = StringBuilder("[")
        rows.forEachIndexed { r, row ->
            if (r > 0) sb.append(',')
            sb.append('[')
            row.forEachIndexed { c, v ->
                if (c > 0) sb.append(',')
                sb.append(v.toString())
            }
            sb.append(']')
        }
        sb.append(']')
        val dir = File(filesDir, "wake-phone").apply { mkdirs() }
        File(dir, name).writeText(sb.toString())
    }

    /** Minimal 16-bit PCM WAV reader; anything else is rejected rather than silently misread. */
    private fun readWav(f: File): ShortArray {
        val bytes = f.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF") { "not a RIFF file" }
        var pos = 12
        var channels = 1
        var rate = 16000
        var bits = 16
        var dataOffset = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            if (id == "fmt ") {
                channels = buf.getShort(pos + 10).toInt()
                rate = buf.getInt(pos + 12)
                bits = buf.getShort(pos + 22).toInt()
            } else if (id == "data") {
                dataOffset = pos + 8
                dataLen = minOf(size, bytes.size - dataOffset)
                break
            }
            pos += 8 + size + (size and 1)
        }
        require(dataOffset > 0) { "no data chunk" }
        require(bits == 16) { "expected 16-bit, got $bits" }
        Log.i(TAG, "wav: ${rate}Hz ${channels}ch ${bits}bit")
        val samples = dataLen / 2
        val out = ShortArray(samples)
        for (i in 0 until samples) out[i] = buf.getShort(dataOffset + i * 2)
        // Down-mix if it is stereo; the models want mono.
        return if (channels == 1) out else ShortArray(samples / channels) { out[it * channels] }
    }

    companion object {
        private const val TAG = "JarvisWake"
    }
}
