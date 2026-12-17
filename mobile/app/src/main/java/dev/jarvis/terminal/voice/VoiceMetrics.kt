package dev.jarvis.terminal.voice

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * Wake-detector counters, persisted so a 24 h measurement is a file read, not a log dig.
 *
 * Counters are changed in memory and flushed at most every 30 s (and on release), so a noisy room
 * cannot turn the 80 ms audio loop into a flash-write loop. The file lives in the app's private
 * storage and is read with `adb shell run-as dev.jarvis.terminal cat files/voice/metrics.json`.
 *
 *   since            when this measurement window started (delete the file to start a new one)
 *   wakes            times the wake word fired
 *   captures         captures that ended with a command attempt (pre-roll + endpointing)
 *   commands         captures with actual words after the wake phrase
 *   stt_ok / stt_fail / no_speech   what happened after the capture reached /api/stt
 *   false_candidates high scores (>= 0.8) that did not fire - review these by hand
 *   chunks           80 ms audio chunks processed while armed (chunks * 0.08 = armed audio hours)
 */
class VoiceMetrics(context: Context) {
    private val file = File(File(context.filesDir, "voice").apply { mkdirs() }, "metrics.json")
    private val data: JSONObject = try { JSONObject(file.readText()) } catch (t: Throwable) { JSONObject() }
    private var dirty = false
    private var lastFlush = 0L

    init {
        if (!data.has("since")) data.put("since", Instant.now().toString())
    }

    @Synchronized
    fun bump(key: String, by: Long = 1) {
        data.put(key, data.optLong(key, 0L) + by)
        dirty = true
        maybeFlush()
    }

    /** Wall-clock on every counter, so a half-written measurement is still readable. */
    @Synchronized
    fun flush(force: Boolean = false) {
        if (!dirty && !force) return
        val now = System.currentTimeMillis()
        if (!force && now - lastFlush < FLUSH_MS) return
        try {
            data.put("updatedAt", Instant.now().toString())
            file.writeText(data.toString())
            dirty = false
            lastFlush = now
        } catch (t: Throwable) {
            Log.w("JarvisWake", "metrics flush failed: ${t.message}")
        }
    }

    private fun maybeFlush() = flush(false)

    private companion object {
        const val FLUSH_MS = 30_000L
    }
}
