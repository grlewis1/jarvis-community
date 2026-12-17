package dev.jarvis.terminal.voice

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Voice via the JARVIS hub's Piper endpoint (`POST /api/tts`, returns audio/wav).
 *
 * Measured at ~72 ms to first byte for a short sentence, against ~1200 ms for
 * on-device Kokoro, and it produces a deeper voice (F0 ~98 Hz vs ~150 Hz).
 * The trade-off is that it needs the hub, so [onFallback] hands the text back
 * to the offline engine when the network is unavailable.
 *
 * PLAYBACK (2026-12-03). Three hand-rolled AudioTrack designs were tried and all failed audibly on
 * this S24, so this uses MediaPlayer - the same path every music/podcast app uses:
 *
 *  - one MODE_STREAM track per reply: underruns in the seconds-long gaps between streamed
 *    sentences; AudioFlinger disables the track; `write()` returns 0 then throws
 *    "Unable to retrieve AudioTrack pointer" ("one word, then silence").
 *  - per-sentence MODE_STATIC tracks: the audio path is re-opened for every sentence (crackle), and
 *    a reused static buffer plays a broken first syllable at each clip boundary.
 *  - one continuous MODE_STREAM with silence filling the gaps: wrong after the first sentence, then
 *    dead after ~25 s with `write()` = -3 (ERROR_INVALID_OPERATION), dropping the rest.
 *
 * MediaPlayer is handed each sentence's WAV bytes directly (no temp files, no storage permission),
 * waits for its real completion callback instead of guessing a duration, and stops cleanly when a
 * reply is interrupted. Sentences play in order; the Piper gap between them is natural silence.
 */
class HubTts(
    private val baseUrls: List<String>,
    private val token: String,
    private val onSpeechStart: () -> Unit,
    private val onSpeechFinish: () -> Unit,
    private val onSpeechError: (String) -> Unit,
    private val onFallback: (String) -> Unit,
) {
    private val json = "application/json".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var job: Job? = null

    // Streaming speech: sentences arrive as the model writes them, and are spoken in order.
    private var streamJob: Job? = null
    private var streamQueue: Channel<String>? = null

    /** The player currently speaking one sentence; [stop]/[releasePlayer] ends it early. */
    @Volatile
    private var player: MediaPlayer? = null

    /** Last hub address that worked, so we stop retrying a dead one. */
    @Volatile
    private var preferredUrl: String? = null

    val isConfigured: Boolean = baseUrls.any { it.isNotBlank() } && token.isNotBlank()

    fun speak(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || !isConfigured) return

        job?.cancel()
        job = scope.launch {
            var producedAudio = false
            try {
                onSpeechStart()
                for (chunk in splitChunks(clean)) {
                    if (chunk.isBlank()) continue
                    val started = System.currentTimeMillis()
                    val wav = fetchWithRetry(chunk)
                    if (wav == null) {
                        if (!producedAudio) {
                            Log.w(TAG, "hub TTS unavailable before any audio; falling back")
                            job = null
                            onFallback(clean)
                            return@launch
                        }
                        Log.w(TAG, "chunk failed after retries; skipping: ${excerpt(chunk)}")
                        continue
                    }
                    producedAudio = true
                    Log.i(
                        TAG,
                        "tts chunk: ${wav.size} bytes in ${System.currentTimeMillis() - started}ms " +
                            "(${chunk.length} chars) \"${excerpt(chunk)}\"",
                    )
                    play(wav)
                }
                onSpeechFinish()
            } catch (c: CancellationException) {
                releasePlayer()
                throw c
            } catch (t: Throwable) {
                releasePlayer()
                Log.e(TAG, "hub tts failed", t)
                if (!producedAudio) {
                    onFallback(clean)
                } else {
                    onSpeechError(t.message ?: "Speech failed.")
                }
            }
        }
    }

    /**
     * Streaming speech. Call [beginStreaming] when a reply starts arriving, [enqueue] for
     * each complete sentence, and [endStreaming] when the model stops. The first sentence is
     * synthesised and played while the second is still being written - that is the whole
     * point: audio starts after the first full stop, not after the last one.
     */
    fun beginStreaming() {
        if (!isConfigured) return
        job?.cancel()
        streamJob?.cancel()
        val queue = Channel<String>(Channel.UNLIMITED)
        streamQueue = queue
        streamJob = scope.launch {
            val produced = java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                onSpeechStart()
                // Synthesise sentence N+1 while sentence N is being spoken. The hub's Piper can
                // take 4-13 s per sentence under load; fetching inline made every sentence gap a
                // long silence, which sounds like the reply has broken up.
                val wavs = Channel<ByteArray>(2)
                val fetcher = launch {
                    try {
                        for (sentence in queue) {
                            if (sentence.isBlank()) continue
                            val started = System.currentTimeMillis()
                            val wav = fetchWithRetry(sentence)
                            if (wav == null) {
                                // One sentence lost is bad; losing the rest of the reply is worse.
                                Log.w(TAG, "sentence failed after retries; skipping: ${excerpt(sentence)}")
                                continue
                            }
                            produced.set(true)
                            Log.i(
                                TAG,
                                "streamed sentence: ${wav.size} bytes in " +
                                    "${System.currentTimeMillis() - started}ms (${sentence.length} chars) " +
                                    "\"${excerpt(sentence)}\"",
                            )
                            wavs.send(wav)
                        }
                    } finally {
                        wavs.close()
                    }
                }
                for (wav in wavs) play(wav)
                fetcher.join()
                onSpeechFinish()
            } catch (c: CancellationException) {
                releasePlayer()
                throw c
            } catch (t: Throwable) {
                releasePlayer()
                Log.e(TAG, "hub tts stream failed", t)
                if (!produced.get()) onFallback("") else onSpeechError(t.message ?: "Speech failed.")
            }
        }
    }

    fun enqueue(sentence: String) {
        if (sentence.isBlank()) return
        // First sentence opens the audio queue; the caller only has to feed sentences.
        if (streamQueue == null) beginStreaming()
        streamQueue?.trySend(sentence)
    }

    fun endStreaming() {
        val queue = streamQueue
        streamQueue = null
        if (queue == null) {
            // No sentence ever reached the voice (empty answer or no audio): close SPEAKING now
            // instead of leaving the orb spinning for ever.
            if (streamJob == null) onSpeechFinish()
        } else {
            queue.close()
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        streamJob?.cancel()
        streamJob = null
        streamQueue?.close()
        streamQueue = null
        releasePlayer()
    }

    fun shutdown() {
        stop()
    }

    // ------------------------------------------------------------- audio

    /**
     * Plays one sentence's WAV and suspends until it has actually finished, so the next sentence
     * starts exactly when this one ends (a completion callback, not a guessed duration).
     */
    private suspend fun play(wav: ByteArray) {
        val mp = MediaPlayer()
        player = mp
        val done = CompletableDeferred<Unit>()
        try {
            Log.d(TAG, "player: created on ${Thread.currentThread().name}")
            // Listeners go in BEFORE start: a short clip can otherwise finish before the listener
            // is attached and the reply would hang waiting for a callback that already happened.
            mp.setOnCompletionListener { done.complete(Unit) }
            mp.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "MediaPlayer error what=$what extra=$extra")
                done.complete(Unit)
                true
            }
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mp.setDataSource(ByteArraySource(wav))
            mp.setVolume(VOLUME, VOLUME)
            Log.d(TAG, "player: data source set, preparing")
            mp.prepare()
            Log.d(TAG, "player: prepared, starting")
            mp.start()
            Log.d(TAG, "player: started")
            // Watchdog: a focus loss or a stalled decoder must not freeze the rest of the reply.
            val finished = withTimeoutOrNull(wavDurationMs(wav) + 5_000) { done.await() }
            if (finished == null) Log.w(TAG, "playback timed out; continuing")
            Log.i(TAG, "played ${wav.size} bytes")
        } catch (c: CancellationException) {
            runCatching { mp.stop() }
            throw c
        } catch (t: Throwable) {
            Log.e(TAG, "playback failed: ${t.message}")
        } finally {
            if (player === mp) player = null
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
    }

    /** Length of the WAV's data chunk, for the completion watchdog. */
    private fun wavDurationMs(bytes: ByteArray): Long {
        if (bytes.size < 44) return 30_000
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var sampleRate = 22050
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            if (size < 0) break
            when (id) {
                "fmt " -> if (pos + 8 + 16 <= bytes.size) sampleRate = buf.getInt(pos + 8 + 4)
                "data" -> {
                    val dataLength = minOf(size, bytes.size - (pos + 8))
                    val frames = dataLength / 2
                    return frames * 1000L / sampleRate.coerceAtLeast(1)
                }
            }
            pos += 8 + size + (size % 2)
        }
        return 30_000
    }

    private fun releasePlayer() {
        val mp = player
        player = null
        if (mp != null) {
            runCatching { mp.stop() }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
    }

    /** In-memory WAV source, so no temporary files and no storage permission. */
    private class ByteArraySource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0 || position >= data.size) return -1
            val n = minOf(size.toLong(), data.size - position).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, n)
            return n
        }

        override fun getSize(): Long = data.size.toLong()

        override fun close() = Unit
    }

    // ------------------------------------------------------------- network

    private suspend fun fetchWithRetry(text: String): ByteArray? {
        repeat(FETCH_ATTEMPTS) { attempt ->
            val wav = fetch(text)
            if (wav != null) return wav
            if (attempt < FETCH_ATTEMPTS - 1) delay(FETCH_RETRY_MS)
        }
        return null
    }

    private fun excerpt(text: String) = text.take(70).replace('\n', ' ')

    private fun speakable(text: String): String = SpeechText.speakable(text)

    /**
     * Tries each known hub address in turn (LAN first, then Tailscale) and
     * remembers whichever answered. Returns null only when all are unreachable.
     */
    private fun fetch(text: String): ByteArray? {
        val preferred = preferredUrl
        val ordered = if (preferred != null) {
            listOf(preferred) + baseUrls.filter { it != preferred }
        } else {
            baseUrls
        }

        for (base in ordered) {
            if (base.isBlank()) continue
            val bytes = tryFetch(base, text)
            if (bytes != null) {
                preferredUrl = base
                return bytes
            }
        }
        return null
    }

    private fun tryFetch(base: String, text: String): ByteArray? {
        // The model writes markdown ("**Disks** - cache pool...", "- disk1 **93%**"). Sending the
        // asterisks to Piper makes it stumble over them - heard as a glitch right at "Disks" - and
        // list bullets as "- ". Strip the markup instead of asking Piper to speak it.
        val payload = JSONObject().put("text", speakable(text)).toString()
        val request = Request.Builder()
            .url(base.trimEnd('/') + "/api/tts")
            .addHeader("Authorization", "Bearer $token")
            .post(payload.toRequestBody(json))
            .build()

        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "hub tts HTTP ${response.code} from $base")
                    return null
                }
                response.body?.bytes()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "hub tts failed on $base: ${t.message}")
            null
        }
    }

    private fun splitChunks(text: String, maxChars: Int = 140): List<String> =
        SpeechText.chunks(text, maxChars)

    private companion object {
        const val TAG = "HubTts"
        const val VOLUME = 0.9f
        const val FETCH_ATTEMPTS = 3
        const val FETCH_RETRY_MS = 400L
    }
}
