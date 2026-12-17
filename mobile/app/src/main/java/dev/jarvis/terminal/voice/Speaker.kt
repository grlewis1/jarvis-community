package dev.jarvis.terminal.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Text-to-speech. This is the system engine for now; the engine seam is where the
 * on-device Kokoro model will slot in without touching the UI.
 *
 * Note the deliberately non-clashing callback names: an anonymous
 * UtteranceProgressListener declares onStart/onDone/onError, which would otherwise
 * shadow same-named properties and make the overrides call themselves.
 */
class Speaker(
    context: Context,
    private val onSpeechStart: () -> Unit,
    private val onSpeechFinish: () -> Unit,
    private val onSpeechError: (String) -> Unit,
) {
    private var engine: TextToSpeech? = null
    private var ready = false
    private val pending = ArrayDeque<String>()
    private var counter = 0

    init {
        engine = TextToSpeech(context.applicationContext) { status ->
            val tts = engine
            if (status == TextToSpeech.SUCCESS && tts != null) {
                configure(tts)
                ready = true
                while (pending.isNotEmpty()) {
                    utter(tts, pending.removeFirst())
                }
            } else {
                onSpeechError("Text-to-speech is unavailable on this device.")
            }
        }
    }

    private fun configure(tts: TextToSpeech) {
        runCatching {
            tts.language = Locale.UK

            // Prefer an explicitly male en-GB voice when the engine exposes one.
            val voices = tts.voices
            if (voices != null) {
                val british = voices.filter { voice ->
                    val locale: Locale = voice.locale
                    locale.language == "en" && locale.country.equals("GB", ignoreCase = true)
                }
                val male = british.firstOrNull { voice ->
                    val name: String = voice.name.lowercase(Locale.ROOT)
                    name.contains("male") && !name.contains("female")
                }
                val chosen: android.speech.tts.Voice? = male ?: british.firstOrNull()
                if (chosen != null) tts.voice = chosen
            }

            // JARVIS sits slightly below and slower than a stock assistant.
            tts.setSpeechRate(0.94f)
            tts.setPitch(0.95f)

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    onSpeechStart()
                }

                override fun onDone(utteranceId: String?) {
                    onSpeechFinish()
                }

                @Suppress("OVERRIDE_DEPRECATION")
                override fun onError(utteranceId: String?) {
                    onSpeechError("Speech synthesis failed.")
                }
            })
        }.onFailure { failure ->
            onSpeechError(failure.message ?: "Could not configure speech.")
        }
    }

    private fun utter(tts: TextToSpeech, text: String) {
        counter += 1
        tts.speak(text, TextToSpeech.QUEUE_ADD, null, "jarvis-$counter")
    }

    fun speak(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val tts = engine
        if (ready && tts != null) utter(tts, clean) else pending.addLast(clean)
    }

    fun stop() {
        pending.clear()
        engine?.stop()
    }

    fun shutdown() {
        pending.clear()
        runCatching {
            engine?.stop()
            engine?.shutdown()
        }
        engine = null
    }
}
