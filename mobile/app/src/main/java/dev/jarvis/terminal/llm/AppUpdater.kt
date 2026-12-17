package dev.jarvis.terminal.llm

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * The latest android build the hub has published (GET /update/android.json).
 *
 * The channel is public and read-only: the hub serves a signed debug APK under a fixed name, and
 * this is only the metadata. [sha256] is optional because an older hub may not publish it.
 */
data class AppUpdate(
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val sha256: String?,
    val apkUrl: String,
    val notes: String?,
)

/**
 * Checks the hub for a newer build and hands the downloaded APK to the system installer.
 *
 * Deliberately plain: OkHttp is already a dependency, the download is a single file, and the
 * installed APK is opened through a FileProvider so Android's own installer (with its own
 * "allow from this source" gate) does the install. There is no silent self-update and no
 * download from anywhere but the configured hub.
 */
class AppUpdater(context: Context) {
    private val app = context.applicationContext

    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .build()

    private val main = Handler(Looper.getMainLooper())

    // The hub address that answered the metadata check: the download reuses it so it does not
    // retry address ordering on a large file.
    @Volatile
    private var preferred: String? = null

    val currentVersionName: String = dev.jarvis.terminal.BuildConfig.VERSION_NAME
    val currentVersionCode: Int = dev.jarvis.terminal.BuildConfig.VERSION_CODE

    /** The hub root the update channel is read from (first configured address). */
    val hubRoot: String? = dev.jarvis.terminal.HubConfig.hubUrls(app).firstOrNull()?.trimEnd('/')

    /**
     * The newest published build, or null when the hub has published none. Throws only when the
     * hub is unreachable; a 404 (nothing published) is a valid null, not an error.
     */
    suspend fun latest(): AppUpdate? = withContext(Dispatchers.IO) {
        for (base in dev.jarvis.terminal.HubConfig.hubUrls(app)) {
            if (base.isBlank()) continue
            val request = Request.Builder()
                .url(base.trimEnd('/') + "/update/android.json")
                .addHeader("Accept", "application/json")
                .get()
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    if (response.code == 404) continue
                    if (!response.isSuccessful) continue
                    val json = JSONObject(response.body?.string().orEmpty())
                    val name = json.optString("versionName", "").takeIf { it.isNotBlank() } ?: continue
                    preferred = base.trimEnd('/')
                    return@withContext AppUpdate(
                        versionCode = json.optInt("versionCode", 0),
                        versionName = name,
                        size = json.optLong("size", 0L),
                        sha256 = json.optString("sha256", "").takeIf { it.isNotBlank() },
                        apkUrl = json.optString("apkUrl", "/update/JARVIS-latest.apk"),
                        notes = json.optString("notes", "").takeIf { it.isNotBlank() },
                    )
                }
            } catch (io: java.io.IOException) {
                // Try the next configured address before giving up.
                android.util.Log.w("AppUpdater", "update check via $base: ${io.message}")
            }
        }
        null
    }

    /**
     * Downloads the APK into the app cache, reporting integer progress on the main thread. Verifies
     * the published size and SHA-256 before returning; a bad download deletes itself and throws.
     */
    suspend fun download(update: AppUpdate, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val base = preferred ?: hubRoot ?: throw IllegalStateException("No hub URL is configured")
        val url = if (update.apkUrl.startsWith("http")) update.apkUrl else base + update.apkUrl
        val dir = File(app.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, "JARVIS-${update.versionName}.apk")
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("Update download HTTP ${response.code}")
            val body = response.body ?: throw IllegalStateException("Update download had no body")
            val total = body.contentLength().takeIf { it > 0 } ?: update.size
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        written += read
                        if (total > 0) notifyProgress(onProgress, ((written * 100) / total).toInt())
                    }
                }
            }
            if (update.size > 0 && written != update.size) {
                out.delete()
                throw IllegalStateException("Update download incomplete ($written of ${update.size} bytes)")
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (update.sha256 != null && !sha.equals(update.sha256, ignoreCase = true)) {
                out.delete()
                throw IllegalStateException("Downloaded update failed its SHA-256 check")
            }
        }
        notifyProgress(onProgress, 100)
        out
    }

    /** True when Android will let this app hand an APK to the installer. */
    fun canInstall(): Boolean = runCatching { app.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** Opens the per-app "install unknown apps" settings screen; the user returns and taps again. */
    fun openInstallPermission(): Boolean = runCatching {
        app.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)

    /** Hands the downloaded APK to the system installer through the app's FileProvider. */
    fun install(file: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        // SideQuest (or another APK handler) may be installed and would otherwise win an "Open
        // with" chooser on every update. Prefer Android's own package installer explicitly; if it
        // cannot be resolved, fall back to the normal chooser rather than failing the update.
        val installer = app.packageManager.queryIntentActivities(intent, 0)
            .firstOrNull { it.activityInfo.packageName.contains("packageinstaller", ignoreCase = true) }
        if (installer != null) {
            intent.component = ComponentName(installer.activityInfo.packageName, installer.activityInfo.name)
        }
        app.startActivity(intent)
        true
    }.getOrDefault(false)

    private fun notifyProgress(onProgress: (Int) -> Unit, percent: Int) {
        val pct = percent.coerceIn(0, 100)
        main.post { onProgress(pct) }
    }
}
