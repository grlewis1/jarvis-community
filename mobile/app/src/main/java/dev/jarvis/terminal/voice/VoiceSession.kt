package dev.jarvis.terminal.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import dev.jarvis.terminal.HubConfig
import dev.jarvis.terminal.Markdown
import dev.jarvis.terminal.llm.JarvisPrompt
import dev.jarvis.terminal.wake.AudioFeatures
import dev.jarvis.terminal.wake.WakeWord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import kotlin.coroutines.resume
import kotlin.math.sqrt

/**
 * One owner for the microphone, used while the screen is off.
 *
 * This is the pre-roll path from SURFACES-PLAN §2.3: the same [AudioRecord] that scores the wake
 * word keeps the last 1.5 s of 16 kHz mono audio in a ring buffer. On a detection the ring is not
 * thrown away — it is the start of the command, so "Hey Jarvis, turn the lounge light off" no
 * longer loses the words spoken during a handover to `SpeechRecognizer`. The microphone then
 * stays open across wake → command → reply: the detector stops scoring, but the device is still
 * ours, so nothing races for it.
 *
 * Endpointing is deliberately simple (energy, not a model): after the wake phrase, the command
 * ends after [SILENCE_MS] of quiet or [MAX_CAPTURE_MS] of speech, whichever comes first. The WAV
 * goes to the hub's `/api/stt` (local Whisper first, so it works offline), the transcript goes to
 * the hub's chat endpoint — the same "main" session the app uses — and the reply is spoken with
 * [HubTts]. If STT fails the service falls back to the old in-app recogniser via [onSttFailed];
 * this class never pretends to have heard something it did not.
 *
 * Privacy is the reason the phase is public and shared: the foreground notification reads
 * [phase] and must say "JARVIS is listening" for exactly as long as [isMicOpen] is true.
 */
class VoiceSession(
    private val context: Context,
    /** Sends the transcript through the hub's chat path; throws when the hub cannot be reached. */
    private val chat: suspend (String) -> String,
    /** `/api/stt` did not answer: hand over to the existing `SpeechRecognizer` path. */
    private val onSttFailed: () -> Unit,
    /** Last resort for words that could not be spoken or answered: the user still has to see them. */
    private val onNotice: (title: String, text: String) -> Unit,
) {
    enum class Phase { IDLE, ARMED, HEARD, LISTENING, THINKING, SPEAKING }

    // Dispatchers.IO, not Default: the audio loop spends most of its life blocked inside
    // AudioRecord.read. A blocking JNI call on Default made the scheduler grow worker pools while
    // the screen-off pilot was armed (2026-11-20: ~313 % of a core, 35 worker threads). IO is the
    // dispatcher built for blocking calls.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
    private var pipelineJob: Job? = null
    private var record: AudioRecord? = null

    // The three ONNX sessions cost a few hundred milliseconds to load. They are kept across a
    // policy pause and freed only when the service itself goes away.
    private var features: AudioFeatures? = null
    private var classifier: WakeWord? = null

    private val hubStt = HubStt(HubConfig.hubUrls(context), HubConfig.token(context))

    // Counters for the 24 h quality/drain measurement; see VoiceMetrics.
    private val metrics = VoiceMetrics(context)

    private var speechDone: ((String?) -> Unit)? = null

    private val tts = HubTts(
        baseUrls = HubConfig.hubUrls(context),
        token = HubConfig.token(context),
        onSpeechStart = {},
        onSpeechFinish = { resumeSpeech(null) },
        onSpeechError = { error -> resumeSpeech(error) },
        onFallback = { resumeSpeech("tts-unavailable") },
    )

    // The pre-roll ring: 1.5 s of 16 kHz mono is 24 000 samples / 48 KB, inside the 48–64 KB
    // budget. Only the capture thread mutates it.
    private val ring = ShortArray(PREROLL_SAMPLES)
    private var ringPos = 0
    private var ringFilled = 0

    @Volatile
    private var running = false

    @Volatile
    private var needRearm = false

    @Volatile
    private var isMicOpen = false

    /**
     * Bumped on every start and stop. A loop that is still unwinding after a stop must not clear
     * the state of a loop that has already started again — that is how a toggle flipped twice
     * quickly would leave the microphone open with the notification claiming it is closed.
     */
    @Volatile
    private var generation = 0

    private var lastFireMs = 0L
    private var lastHighScoreLog = 0L
    // A high score that merely precedes a real wake (80-500 ms earlier on the same phrase) is not
    // a false accept. Count it only if no wake follows within this window.
    private var pendingCandidateAt = 0L
    private var lastOpenFailureLog = 0L

    val micOpen: Boolean get() = isMicOpen

    val phaseNow: Phase get() = _phase.value

    /** Open the microphone and start scoring. Harmless when already running. */
    fun start() {
        if (running) return
        running = true
        needRearm = false
        val gen = ++generation
        loopJob = scope.launch { runLoop(gen) }
    }

    /**
     * Release the microphone. Called for every honest reason there is one: the toggle went off,
     * the pilot policy stopped applying, the screen came on, a call or navigation took the audio
     * route, or the service is going away.
     */
    fun stop(reason: String) {
        if (!running && phaseNow == Phase.IDLE && record == null) return
        Log.i(TAG, "released: $reason (threads=${Thread.activeCount()})")
        running = false
        needRearm = false
        ++generation
        loopJob?.cancel()
        loopJob = null
        pipelineJob?.cancel()
        pipelineJob = null
        speechDone = null
        runCatching { tts.stop() }
        record?.let { r ->
            runCatching { r.stop() }
            runCatching { r.release() }
        }
        record = null
        isMicOpen = false
        metrics.flush(true)
        setPhase(Phase.IDLE)
    }

    /** Release the microphone and the ONNX sessions. Only for shutdown, not for a pause. */
    fun close() {
        stop("voice session closed")
        features?.close()
        features = null
        classifier?.close()
        classifier = null
        runCatching { tts.shutdown() }
        scope.cancel()
    }

    // ------------------------------------------------------------------ audio loop

    @SuppressLint("MissingPermission")
    private suspend fun runLoop(gen: Int) {
        // Models first, microphone second: a model that fails to load must not leave the mic open.
        val f = try {
            features ?: AudioFeatures(context, economy = true).also { features = it }
        } catch (t: Throwable) {
            logOpenFailure("wake features unavailable: ${t.message}")
            idleIfCurrent(gen)
            return
        }
        val c = try {
            classifier ?: WakeWord(context).also { classifier = it }
        } catch (t: Throwable) {
            logOpenFailure("wake classifier unavailable: ${t.message}")
            idleIfCurrent(gen)
            return
        }

        val rate = SAMPLE_RATE
        val min = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val buffer = maxOf(min, AudioFeatures.SAMPLES_PER_CHUNK * 8)
        val r = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                buffer,
            )
        } catch (t: Throwable) {
            logOpenFailure("could not open the microphone: ${t.javaClass.simpleName}: ${t.message}")
            idleIfCurrent(gen)
            return
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            logOpenFailure("microphone opened but not initialised (in use?)")
            idleIfCurrent(gen)
            return
        }
        record = r
        isMicOpen = true
        f.reset()
        c.reset()
        clearRing()

        var capture: Capture? = null
        var chunks = 0L

        try {
            r.startRecording()
            setPhase(Phase.ARMED)
            Log.i(
                TAG,
                "armed: screen-off pilot, ${rate}Hz mono, pre-roll ${PREROLL_MS}ms/${ring.size * 2}B, " +
                    "chunk ${AudioFeatures.SAMPLES_PER_CHUNK} samples, threads=${Thread.activeCount()}",
            )
            val chunk = ShortArray(AudioFeatures.SAMPLES_PER_CHUNK)
            while (running && generation == gen && currentCoroutineContext().isActive) {
                Arrays.fill(chunk, 0)
                val n = r.read(chunk, 0, chunk.size)
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_DEAD_OBJECT) {
                        Log.w(TAG, "microphone died (ERROR_DEAD_OBJECT); releasing for a restart")
                        break
                    }
                    delay(20)
                    continue
                }
                chunks++
                // One in-memory increment per 80 ms chunk; VoiceMetrics flushes at most every 30 s.
                metrics.bump("chunks")
                if (pendingCandidateAt > 0 && SystemClock.elapsedRealtime() - pendingCandidateAt > 1_500L) {
                    pendingCandidateAt = 0
                    metrics.bump("false_candidates")
                }
                ringWrite(chunk, n)

                if (needRearm) {
                    needRearm = false
                    clearRing()
                    f.reset()
                    c.reset()
                    setPhase(Phase.ARMED)
                    Log.i(TAG, "re-armed after reply")
                }

                when (phaseNow) {
                    Phase.ARMED -> {
                        // Do NOT gate quiet chunks: the legacy detector's own comment records that
                        // an earlier quiet-skip version "never scored the phrase it had just been
                        // reset for" (probe: embeddings=0, fired=0 on the real recording). The
                        // ~35 % armed cost is the price of hearing the phrase until a cheaper
                        // detector exists.
                        for (embedding in f.process(chunk)) {
                            val now = SystemClock.elapsedRealtime()
                            if (c.accept(embedding)) {
                                if (capture == null && now - lastFireMs >= REFRACTORY_MS) {
                                    lastFireMs = now
                                    pendingCandidateAt = 0
                                    metrics.bump("wakes")
                                    capture = fire(c.lastScore, chunks)
                                } else {
                                    Log.i(TAG, "wake scored again inside the refractory window; ignored")
                                }
                                } else if (c.lastScore > 0.8f && now - lastHighScoreLog >= 1_000L) {
                                // §2.5: log every high score that did not fire. The counter is
                                // deferred: a real wake on the same phrase must not be counted as
                                // a false accept.
                                lastHighScoreLog = now
                                pendingCandidateAt = now
                                Log.i(
                                    TAG,
                                    "high score %.3f without firing (false-accept candidate)".format(c.lastScore),
                                )
                            }
                        }
                    }
                    Phase.LISTENING -> {
                        val cap = capture
                        if (cap == null) {
                            setPhase(Phase.ARMED)
                        } else {
                            val now = SystemClock.elapsedRealtime()
                            val reason = cap.feed(chunk, n, now)
                            if (reason != null) {
                                capture = null
                                finishCapture(cap, reason, now)
                            }
                        }
                    }
                    // THINKING / SPEAKING: the microphone stays open (that is the point of the
                    // pre-roll work) but nothing is scored or kept. IDLE never reaches here.
                    else -> Unit
                }
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.w(TAG, "listen loop ended: ${t.javaClass.simpleName}: ${t.message}", t)
        } finally {
            runCatching { r.stop() }
            runCatching { r.release() }
            if (record === r) record = null
            Log.i(TAG, "released: loop ended after $chunks chunks (generation $gen)")
            idleIfCurrent(gen)
        }
    }

    /** The policy re-tries every couple of seconds; a busy microphone must not fill the log. */
    private fun logOpenFailure(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastOpenFailureLog < 30_000L) return
        lastOpenFailureLog = now
        Log.w(TAG, message)
    }

    /** The loop ended on its own (error, dead microphone): only reset state if it is still current. */
    private fun idleIfCurrent(gen: Int) {
        if (generation != gen) return
        isMicOpen = false
        running = false
        setPhase(Phase.IDLE)
    }

    private fun fire(score: Float, chunkIndex: Long): Capture {
        val preRoll = ringSnapshot()
        setPhase(Phase.HEARD)
        Log.i(
            TAG,
            (
                "wake: score=%.3f chunks=$chunkIndex ringBytes=${preRoll.size * 2} " +
                    "preRollMs=${preRoll.size * 1000L / SAMPLE_RATE} firstPostWakeSample=+${preRoll.size} (t+0ms)"
                ).format(score),
        )
        setPhase(Phase.LISTENING)
        return Capture(preRoll, score)
    }

    private fun finishCapture(cap: Capture, reason: String, now: Long) {
        setPhase(Phase.THINKING)
        val wav = cap.toWav()
        val path = writeWav(wav)
        Log.i(
            TAG,
            "command: ${cap.durationMs(now)}ms/${cap.totalSamples()} samples " +
                "(postWake=${cap.postWakeSamples()}) wav=${wav.size}B reason=\"$reason\" " +
                "score=%.3f voiceChunks=${cap.voiceChunks} peakRms=%.4f file=$path"
                .format(cap.score, cap.peakRms),
        )
        pipelineJob?.cancel()
        metrics.bump("captures")
        pipelineJob = scope.launch(Dispatchers.IO) { pipeline(wav) }
    }

    // ------------------------------------------------------------------ network pipeline

    private suspend fun pipeline(wav: ByteArray) {
        var command = ""
        try {
            val started = SystemClock.elapsedRealtime()
            val result = hubStt.transcribe(wav)
            if (result == null) {
                metrics.bump("stt_fail")
                Log.w(TAG, "stt failed after ${SystemClock.elapsedRealtime() - started}ms; falling back to the in-app recogniser")
                onSttFailed()
                return
            }
            metrics.bump("stt_ok")
            Log.i(
                TAG,
                "stt: provider=${result.provider} serverMs=${result.serverMs} clientMs=${result.clientMs} " +
                    "text=\"${result.text.take(140)}\"",
            )
            command = stripWake(result.text)
            if (command.isBlank()) {
                metrics.bump("no_speech")
                Log.i(TAG, "no command after the wake word: \"${result.text}\"")
                onNotice("JARVIS heard you", "No command after the wake word.")
                return
            }
            metrics.bump("commands")

            val chatStarted = SystemClock.elapsedRealtime()
            val reply = chat(command)
            Log.i(TAG, "reply: ${reply.length} chars in ${SystemClock.elapsedRealtime() - chatStarted}ms")
            val spoken = JarvisPrompt.forSpeech(Markdown.plain(reply))
            if (spoken.isBlank()) {
                Log.w(TAG, "hub reply was empty after speech cleanup")
                onNotice("JARVIS · empty reply", command)
                return
            }
            val error = speakAndWait(spoken)
            when (error) {
                null -> Log.i(TAG, "reply spoken (${spoken.length} chars)")
                "tts-unavailable" -> {
                    Log.w(TAG, "hub tts unavailable; the reply goes to a notification instead")
                    onNotice("JARVIS · reply", spoken)
                }
                else -> {
                    Log.w(TAG, "speech failed: $error")
                    onNotice("JARVIS · reply", spoken)
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "voice pipeline failed: ${t.javaClass.simpleName}: ${t.message}")
            onNotice(
                "JARVIS · no reply",
                if (command.isNotBlank()) "I heard \"$command\" but could not get an answer." else "I could not get an answer.",
            )
        } finally {
            // The audio loop owns the transition back to ARMED: it clears the ring and the model
            // rings on its own thread, so no half-written pre-roll can be scored as a wake word.
            needRearm = true
        }
    }

    /** Speak and return once the audio has actually finished (null), or why it did not. */
    private suspend fun speakAndWait(spoken: String): String? {
        setPhase(Phase.SPEAKING)
        if (!tts.isConfigured) return "tts-unavailable"
        return suspendCancellableCoroutine { cont ->
            speechDone = { why -> if (cont.isActive) cont.resume(why) }
            cont.invokeOnCancellation { speechDone = null }
            tts.speak(spoken)
        }
    }

    private fun resumeSpeech(error: String?) {
        val done = speechDone ?: return
        speechDone = null
        done(error)
    }

    private fun stripWake(text: String): String {
        // The 1.5 s pre-roll deliberately contains the phrase itself, so Whisper's transcript
        // usually starts with it. Drop it before asking the hub, and treat phrase-only as a
        // mis-fire rather than as a question.
        var clean = text.trim().trim('"', '\'', '.', ',', '!', '?', ' ')
        clean = clean.replaceFirst(
            Regex("(?i)^\\s*(?:hey|hi|hay|ok|okay|yo)?[\\s,.:;!?\\-]*jarvis\\b[\\s,.:;!?\\-]*"),
            "",
        )
        return clean.trim()
    }

    // ------------------------------------------------------------------ capture

    private inner class Capture(
        preRoll: ShortArray,
        val score: Float,
    ) {
        private val parts = ArrayList<ShortArray>(80)
        private val preRollSamples = preRoll.size
        private var samples = preRoll.size
        private val startedMs = SystemClock.elapsedRealtime()
        private var lastVoiceMs = startedMs
        private var voiceHeard = false

        var voiceChunks = 0
            private set

        var peakRms = 0f
            private set

        init {
            parts.add(preRoll)
        }

        fun totalSamples(): Int = samples

        fun durationMs(now: Long): Long = now - startedMs

        fun postWakeSamples(): Int = samples - preRollSamples

        /** Feed one live chunk; returns the endpoint reason, or null to keep listening. */
        fun feed(chunk: ShortArray, n: Int, now: Long): String? {
            parts.add(chunk.copyOf(n))
            samples += n

            var sum = 0.0
            for (i in 0 until n) {
                val v = chunk[i] / 32768.0
                sum += v * v
            }
            val rms = sqrt(sum / maxOf(1, n)).toFloat()
            if (rms > peakRms) peakRms = rms
            if (rms >= VOICE_RMS) {
                voiceHeard = true
                voiceChunks++
                lastVoiceMs = now
            }

            val post = now - startedMs
            if (voiceHeard && now - lastVoiceMs >= SILENCE_MS) return "silence ${now - lastVoiceMs}ms"
            if (!voiceHeard && post >= NO_SPEECH_MS) return "no-speech ${post}ms"
            if (post >= MAX_CAPTURE_MS) return "max-length ${post}ms"
            return null
        }

        fun toWav(): ByteArray {
            val total = samples
            val buf = ByteBuffer.allocate(44 + total * 2).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(36 + total * 2)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16)
            buf.putShort(1.toShort())          // PCM
            buf.putShort(1.toShort())          // mono
            buf.putInt(SAMPLE_RATE)            // 16 kHz
            buf.putInt(SAMPLE_RATE * 2)        // byte rate
            buf.putShort(2.toShort())          // block align
            buf.putShort(16.toShort())         // bits per sample
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(total * 2)
            for (part in parts) for (v in part) buf.putShort(v)
            return buf.array()
        }
    }

    private fun writeWav(wav: ByteArray): String = try {
        val dir = File(context.filesDir, "voice").apply { mkdirs() }
        // One file, overwritten every command: enough to listen back to what was captured, not a
        // recording archive.
        val file = File(dir, "last-command.wav")
        file.writeBytes(wav)
        file.absolutePath
    } catch (t: Throwable) {
        Log.w(TAG, "could not write the command wav: ${t.message}")
        "unwritten"
    }

    // ------------------------------------------------------------------ ring buffer

    private fun clearRing() {
        ringPos = 0
        ringFilled = 0
    }

    private fun ringWrite(chunk: ShortArray, n: Int) {
        var offset = 0
        while (offset < n) {
            val take = minOf(ring.size - ringPos, n - offset)
            System.arraycopy(chunk, offset, ring, ringPos, take)
            ringPos = (ringPos + take) % ring.size
            offset += take
        }
        ringFilled = minOf(ring.size, ringFilled + n)
    }

    private fun ringSnapshot(): ShortArray {
        val out = ShortArray(ringFilled)
        if (ringFilled < ring.size) {
            System.arraycopy(ring, 0, out, 0, ringFilled)
        } else {
            val first = ring.size - ringPos
            System.arraycopy(ring, ringPos, out, 0, first)
            System.arraycopy(ring, 0, out, first, ringPos)
        }
        return out
    }

    private fun setPhase(next: Phase) {
        if (_phase.value == next) return
        _phase.value = next
        Log.i(TAG, "phase -> ${next.name}")
    }

    companion object {
        private const val TAG = "JarvisWake"

        const val SAMPLE_RATE = AudioFeatures.SAMPLE_RATE

        /** 1.5 s — the low end of the 1.5–2 s window in SURFACES-PLAN §2.3. */
        const val PREROLL_MS = 1_500

        private const val PREROLL_SAMPLES = SAMPLE_RATE * PREROLL_MS / 1_000

        /** Quiet after the command counts as the end of it. */
        private const val SILENCE_MS = 1_200L

        /** Nothing said at all after the wake word: give up and re-arm. */
        private const val NO_SPEECH_MS = 5_000L

        /** Hard cap on one command, pre-roll included. */
        private const val MAX_CAPTURE_MS = 10_000L

        /** Same 2.5 s guard as the old detector: one phrase, one detection. */
        private const val REFRACTORY_MS = 2_500L

        /** 80 ms RMS that counts as speech for endpointing (~-36 dBFS). */
        private const val VOICE_RMS = 0.015f

        // Process-wide truth, read by the foreground notification and the HUD. There is one
        // microphone owner per process, so one flow is not an approximation.
        private val _phase = MutableStateFlow(Phase.IDLE)
        val phase: StateFlow<Phase> = _phase
    }
}
