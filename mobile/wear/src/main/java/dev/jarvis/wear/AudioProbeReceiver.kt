package dev.jarvis.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * DEBUG ONLY. Plays a WAV through the exact path a relayed reply uses, so the wrist speaker can be
 * checked without speaking at the watch:
 *
 *   adb push clip.wav /sdcard/Android/data/dev.jarvis.terminal/files/clip.wav
 *   adb shell am broadcast -a dev.jarvis.wear.TEST_AUDIO \
 *       --es path /sdcard/Android/data/dev.jarvis.terminal/files/clip.wav
 *
 * The receiver does nothing in a release build.
 */
class AudioProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        // Preferred: a clip bundled in the debug APK, so no storage permission or push dance.
        val bytes = readAsset(context) ?: readFile(intent.getStringExtra("path"))
        if (bytes == null) {
            Log.w(TAG, "no probe clip: put probe.wav in src/debug/assets, or pass path=")
            return
        }
        Log.i(TAG, "probe: playing ${bytes.size} bytes")
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val ok = WatchAudio.play(bytes)
                Log.i(TAG, "probe: finished ok=$ok")
            } finally {
                pending.finish()
            }
        }
    }

    private fun readAsset(context: Context): ByteArray? = runCatching {
        context.assets.open("probe.wav").use { it.readBytes() }
    }.onFailure { Log.w(TAG, "no bundled probe.wav: ${it.message}") }.getOrNull()

    private fun readFile(path: String?): ByteArray? {
        if (path == null) return null
        val file = File(path)
        if (!file.exists()) {
            Log.w(TAG, "no file at $path")
            return null
        }
        return runCatching { file.readBytes() }.getOrNull()
    }

    private companion object {
        const val TAG = "WatchAudioProbe"
    }
}
