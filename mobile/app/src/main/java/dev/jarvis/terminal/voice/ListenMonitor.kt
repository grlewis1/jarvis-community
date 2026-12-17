package dev.jarvis.terminal.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * A cheap level meter that runs while JARVIS is speaking.
 *
 * The phone has no wake word yet, and pressing the orb mid-sentence is a deliberate act. This
 * makes talking over it work: with the mic opened as VOICE_COMMUNICATION the system applies echo
 * cancellation, so the phone's own speech is largely subtracted and what is left above the
 * baseline is a person. Three consecutive loud frames (~150 ms) count as speech — long enough not
 * to trigger on a door slam, short enough to feel immediate.
 */
class ListenMonitor(
    private val context: Context,
    private val onSpeech: () -> Unit,
    private val onLevel: (Float) -> Unit = {},
) {
    private val scope = CoroutineScope(Dispatchers.Default)
    private var job: Job? = null
    private var record: AudioRecord? = null

    /** Frames above this are speech. Normalised 0..1, set from the room's own baseline. */
    @Volatile private var threshold = 0.22f
    @Volatile private var armed = false

    private fun canRecord(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun arm() {
        if (armed || !canRecord()) return
        armed = true
        job = scope.launch {
            val rate = 16_000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val buffer = maxOf(min, rate / 5)      // ~200 ms
            val r = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buffer
                )
            } catch (e: Exception) {
                armed = false
                return@launch
            }
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); armed = false; return@launch }
            record = r
            try {
                r.startRecording()
                val frame = ShortArray(rate / 20)  // 50 ms
                var loud = 0
                var baseline = 0f
                var frames = 0
                while (isActive && armed) {
                    val n = r.read(frame, 0, frame.size)
                    if (n <= 0) continue
                    var sum = 0.0
                    for (i in 0 until n) { val v = frame[i] / 32768.0; sum += v * v }
                    val rms = sqrt(sum / n).toFloat()
                    val db = if (rms > 0.000001f) 20 * log10(rms.toDouble()).toFloat() else -120f
                    // Normalise roughly the way the orb's rays already do.
                    val level = ((db + 2f) / 12f).coerceIn(0f, 1f)
                    onLevel(level)
                    frames++
                    if (frames < 8) baseline = maxOf(baseline, level)   // learn the room in the first 400 ms
                    val cut = maxOf(threshold, baseline + 0.12f)
                    if (level > cut) loud++ else loud = 0
                    if (loud >= 3) {
                        loud = 0
                        armed = false
                        // Logged because a false barge-in is otherwise invisible: the reply just
                        // stops. It cut every phone reply on 2026-12-03 after hearing JARVIS itself.
                        Log.i(
                            "ListenMonitor",
                            "barge-in: level=%.2f cut=%.2f baseline=%.2f frames=%d"
                                .format(level, cut, baseline, frames),
                        )
                        onSpeech()
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { r.stop() } catch (_: Exception) {}
                try { r.release() } catch (_: Exception) {}
                record = null
            }
        }
    }

    fun disarm() {
        armed = false
        job?.cancel()
        job = null
        record?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        record = null
    }

    val isArmed: Boolean get() = armed
}
