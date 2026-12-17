package dev.jarvis.wear

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.delay
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Speaker playback for the wrist.
 *
 * The 0.2.1 implementation built ONE static AudioTrack sized to the whole reply. A long answer
 * (the relay sends up to 1200 characters, ~3 MB of 22 kHz PCM) is more than a static track will
 * take, and `write()` then returns a partial count without any error — so the front of the answer
 * played and the rest was silently missing ("skipping/missing text"). The tiny watch speaker also
 * clips at full scale, which is the distortion.
 *
 * This plays the clip in short segments, each pre-buffered in its own static track, at 85 % volume
 * with 3 ms edge ramps. Every segment logs frames written/played so truncation is visible in
 * logcat instead of being guessed at.
 */
object WatchAudio {

    private const val TAG = "WatchAudio"

    /** ~12 s at 22.05 kHz per segment; comfortable for a static track on Wear OS. */
    private const val MAX_SEGMENT_SAMPLES = 22_050 * 12
    private const val FADE_SAMPLES = 64
    private const val VOLUME = 0.85f

    suspend fun play(wav: ByteArray): Boolean {
        val (samples, rate) = parseWav(wav)
        if (samples.isEmpty()) {
            Log.w(TAG, "no PCM in ${wav.size} byte clip")
            return false
        }
        val seconds = samples.size.toDouble() / rate
        Log.i(
            TAG,
            "clip ${wav.size} bytes, ${samples.size} samples @ ${rate}Hz " +
                "(${"%.2f".format(seconds)}s), ${(samples.size + MAX_SEGMENT_SAMPLES - 1) / MAX_SEGMENT_SAMPLES} segment(s)",
        )
        applyFade(samples, 0, minOf(FADE_SAMPLES, samples.size), rising = true)
        applyFade(
            samples,
            maxOf(0, samples.size - FADE_SAMPLES),
            minOf(FADE_SAMPLES, samples.size),
            rising = false,
        )
        var offset = 0
        while (offset < samples.size) {
            val end = minOf(offset + MAX_SEGMENT_SAMPLES, samples.size)
            if (!playSegment(samples, offset, end - offset, rate)) return false
            offset = end
        }
        return true
    }

    private suspend fun playSegment(
        samples: ShortArray,
        offset: Int,
        count: Int,
        rate: Int,
    ): Boolean {
        val player = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        // Media path, not the assistant/voice path: the watch's assistant route
                        // applies voice processing that clips and distorts Piper speech.
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(count * 2)
                .build()
        } catch (t: Throwable) {
            Log.e(TAG, "could not build AudioTrack: ${t.message}")
            return false
        }

        if (player.state == AudioTrack.STATE_UNINITIALIZED) {
            Log.e(TAG, "AudioTrack uninitialized; dropping segment")
            runCatching { player.release() }
            return false
        }

        return try {
            player.setVolume(VOLUME)
            val written = player.write(samples, offset, count)
            if (written <= 0) {
                Log.w(TAG, "static write returned $written of $count")
                return false
            }
            if (written < count) Log.w(TAG, "short write: $written of $count frames")
            player.play()
            val started = SystemClock.elapsedRealtime()
            val deadline = started + written * 1000L / rate + 1500
            var head = 0
            while (true) {
                head = player.playbackHeadPosition
                if (head >= written) break
                if (SystemClock.elapsedRealtime() > deadline) {
                    Log.w(TAG, "playback stalled at $head/$written frames")
                    break
                }
                delay(20)
            }
            Log.i(
                TAG,
                "played $head/$written frames @ ${rate}Hz in ${SystemClock.elapsedRealtime() - started}ms",
            )
            head >= written
        } catch (t: Throwable) {
            Log.e(TAG, "playback failed: ${t.message}")
            false
        } finally {
            runCatching { player.stop() }
            runCatching { player.release() }
        }
    }

    private fun applyFade(samples: ShortArray, start: Int, count: Int, rising: Boolean) {
        if (count <= 0 || start < 0 || start + count > samples.size) return
        for (i in 0 until count) {
            val gain = if (rising) (i + 1).toFloat() / count else (count - i).toFloat() / count
            samples[start + i] = (samples[start + i] * gain).toInt().toShort()
        }
    }

    private fun parseWav(bytes: ByteArray): Pair<ShortArray, Int> {
        if (bytes.size < 44) return ShortArray(0) to 22050
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        var sampleRate = 22050
        var bits = 16
        var dataStart = -1
        var dataLength = 0
        var pos = 12

        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            if (size < 0) break
            when (id) {
                "fmt " -> if (pos + 8 + 16 <= bytes.size) {
                    sampleRate = buf.getInt(pos + 8 + 4)
                    bits = buf.getShort(pos + 8 + 14).toInt()
                }
                "data" -> {
                    dataStart = pos + 8
                    dataLength = minOf(size, bytes.size - dataStart)
                    break
                }
            }
            pos += 8 + size + (size % 2)
        }

        if (dataStart < 0 || dataLength <= 0 || bits != 16) return ShortArray(0) to sampleRate

        val count = dataLength / 2
        val samples = ShortArray(count)
        for (i in 0 until count) samples[i] = buf.getShort(dataStart + i * 2)
        return samples to sampleRate
    }
}
