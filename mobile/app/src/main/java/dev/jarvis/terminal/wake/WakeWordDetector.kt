package dev.jarvis.terminal.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The listening loop: microphone → features → classifier.
 *
 * A detection stops the loop and calls [onWake] *after* the microphone is released, because the
 * next thing that happens is the speech recogniser opening the same device; two live AudioRecords
 * is how you get "recogniser busy" or a silently truncated query.
 *
 * The models cost about 7 ms per 80 ms chunk — roughly a tenth of one core while it listens. That
 * is the price of hearing the phrase at all: an earlier version skipped quiet chunks to save it,
 * and a skipped chunk is a hole in the audio the 1.28 s classifier window is built from, so the
 * detector never scored the phrase it had just been reset for. Measure before optimising this one.
 * The place to spend the battery budget is the foreground service, not here: this runs only while
 * the app is in front and idle.
 */
class WakeWordDetector(
    private val context: Context,
    private val onWake: () -> Unit,
    private val onScore: (Float) -> Unit = {},
) {
    private val scope = CoroutineScope(Dispatchers.Default)
    private var job: Job? = null
    private var record: AudioRecord? = null

    // Sessions survive a stop/start cycle: loading the three models costs a few hundred
    // milliseconds and the app toggles this on every status change.
    private var features: AudioFeatures? = null
    private var classifier: WakeWord? = null

    @Volatile private var running = false
    private var lastDetection = 0L
    private var chunks = 0L

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        job = scope.launch {
            val rate = AudioFeatures.SAMPLE_RATE
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val buffer = maxOf(min, AudioFeatures.SAMPLES_PER_CHUNK * 8)
            // The microphone can be briefly busy when this starts right after a recogniser or
            // another detector released it (seen on 2026-12-07: the detector stayed silent for a
            // whole spoken reply). Retry a few times instead of giving up, and say so in the log.
            var opened: AudioRecord? = null
            for (attempt in 1..3) {
                val candidate = try {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer
                    )
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "mic open failed (attempt $attempt): ${e.message}")
                    null
                }
                if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                    opened = candidate
                    break
                }
                candidate?.release()
                if (!running) return@launch
                android.util.Log.w(TAG, "mic not ready (attempt $attempt), retrying")
                kotlinx.coroutines.delay(400)
            }
            val r = opened ?: run {
                android.util.Log.w(TAG, "no microphone for the wake detector")
                running = false
                return@launch
            }
            record = r

            val f = try {
                features ?: AudioFeatures(context).also { features = it }
            } catch (e: Exception) { running = false; r.release(); return@launch }
            val c = try {
                classifier ?: WakeWord(context).also { classifier = it }
            } catch (e: Exception) { running = false; r.release(); return@launch }

            // A new microphone session starts from nothing: whatever was in the rings belongs to
            // the previous conversation.
            f.reset()
            c.reset()

            var detected = false
            try {
                r.startRecording()
                android.util.Log.i(TAG, "listening: ${rate} Hz, chunk ${AudioFeatures.SAMPLES_PER_CHUNK}")
                val chunk = ShortArray(AudioFeatures.SAMPLES_PER_CHUNK)
                while (isActive && running) {
                    val n = r.read(chunk, 0, chunk.size)
                    if (n <= 0) continue
                    chunks++
                    for (embedding in f.process(chunk)) {
                        if (c.accept(embedding)) {
                            val now = System.currentTimeMillis()
                            if (now - lastDetection > 2500) {
                                lastDetection = now
                                detected = true
                                break
                            }
                        }
                        onScore(c.lastScore)
                    }
                    if (detected) break
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "listen loop ended: ${e.javaClass.simpleName}: ${e.message}", e)
            } finally {
                try { r.stop() } catch (_: Exception) {}
                try { r.release() } catch (_: Exception) {}
                record = null
            }
            // Released before the handler runs, so the recogniser that starts next can have the mic.
            if (detected) {
                running = false
                android.util.Log.i(TAG, "fired after $chunks chunks (score ${classifier?.lastScore})")
                onWake()
            } else {
                android.util.Log.i(TAG, "stopped after $chunks chunks")
            }
        }
    }

    fun stop() {
        if (running) android.util.Log.i(TAG, "stop() while listening")
        running = false
        job?.cancel()
        job = null
        record?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        record = null
    }

    /** Release the ONNX sessions too; only for shutdown, not for a pause. */
    fun close() {
        stop()
        features?.close(); features = null
        classifier?.close(); classifier = null
    }

    companion object {
        private const val TAG = "JarvisWake"
    }
}
