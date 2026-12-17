package dev.jarvis.terminal.voice

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The hub's speech-to-text: a WAV body in, a transcript out (`POST /api/stt`).
 *
 * Recognition happens on the hub (which may use a local engine or a configured provider), so
 * the phone only has to reach the hub. The phone does not need its own speech credentials.
 *
 * Failure is returned, never thrown: the caller has a fallback (the in-app SpeechRecognizer) and
 * a crash here would take the whole foreground service with it.
 */
class HubStt(
    private val baseUrls: List<String>,
    private val token: String,
) {
    data class Result(
        val text: String,
        val provider: String,
        val serverMs: Long,
        val clientMs: Long,
    )

    private val wavType = "audio/wav".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        // Local speech recognition is quick, but a cold model on the hub host can take a while.
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Last hub address that answered, so a dead one is not retried first every time. */
    @Volatile
    private var preferredUrl: String? = null

    val isConfigured: Boolean = baseUrls.any { it.isNotBlank() }

    /** Returns null when no configured hub answered with a transcript. */
    suspend fun transcribe(wav: ByteArray): Result? = withContext(Dispatchers.IO) {
        if (!isConfigured) return@withContext null
        if (wav.isEmpty()) return@withContext null

        val preferred = preferredUrl
        val ordered = if (preferred != null) listOf(preferred) + baseUrls.filter { it != preferred } else baseUrls
        var lastError: String? = null

        for (base in ordered) {
            if (base.isBlank()) continue
            val started = System.currentTimeMillis()
            try {
                val request = Request.Builder()
                    .url(base.trimEnd('/') + "/api/stt")
                    .addHeader("Authorization", "Bearer $token")
                    .post(wav.toRequestBody(wavType))
                    .build()

                http.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        lastError = "HTTP ${response.code}: ${body.take(160)}"
                        return@use
                    }
                    val json = JSONObject(body)
                    val text = json.optString("text").trim()
                    if (text.isEmpty()) {
                        lastError = "empty transcript"
                        return@use
                    }
                    preferredUrl = base
                    return@withContext Result(
                        text = text,
                        provider = json.optString("provider", "hub"),
                        serverMs = json.optLong("ms", -1),
                        clientMs = System.currentTimeMillis() - started,
                    )
                }
            } catch (t: Throwable) {
                preferredUrl = null
                lastError = "${t.javaClass.simpleName}: ${t.message}"
            }
        }

        Log.w(TAG, "stt failed: $lastError")
        null
    }

    private companion object {
        const val TAG = "JarvisWake"
    }
}
