package dev.jarvis.terminal

import android.content.Context
import java.net.URI

/**
 * Runtime configuration for the community edition.
 *
 * Nothing here is compiled into the APK: the hub address and access token are entered by the user
 * (or delivered by a `jarvis://pair` link) and kept in private app preferences. Every client reads
 * these values through this object, so changing them does not require a rebuild.
 */
object HubConfig {

    private const val PREFS = "jarvis_config"
    private const val KEY_TOKEN = "hub_token"
    private const val KEY_HUB = "hub_url"
    private const val KEY_HUB_ALT = "hub_url_alt"
    private const val KEY_WAKE_SCREEN_OFF = "wake_screen_off_charging"
    private const val KEY_VERSION = "config_version"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun token(context: Context): String =
        prefs(context).getString(KEY_TOKEN, "").orEmpty().trim()

    fun hubUrl(context: Context): String =
        prefs(context).getString(KEY_HUB, "").orEmpty().trim()

    fun hubUrlAlt(context: Context): String =
        prefs(context).getString(KEY_HUB_ALT, "").orEmpty().trim()

    /** True once a hub address and an access token are both present. */
    fun isConfigured(context: Context): Boolean =
        hubUrl(context).isNotBlank() && token(context).isNotBlank()

    /**
     * The hub addresses to try, in order. The primary address comes first; the optional backup
     * address is only used when the primary cannot be reached.
     */
    fun hubUrls(context: Context): List<String> =
        listOf(hubUrl(context), hubUrlAlt(context)).filter { it.isNotBlank() }.distinct()

    fun chatUrls(context: Context): List<String> =
        hubUrls(context).map { it.trimEnd('/') + "/v1" }

    /** Monotonic revision, bumped whenever the connection settings change. */
    fun configVersion(context: Context): Long = prefs(context).getLong(KEY_VERSION, 0L)

    /**
     * Normalises a user-entered hub address. A bare host gets `http://` (typical for a LAN hub);
     * an explicit `https://` is preserved and preferred wherever the hub supports it.
     * Returns null when the result is not a usable HTTP(S) URL.
     */
    fun normalizeHubUrl(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val candidate = if (text.contains("://")) text else "http://$text"
        return try {
            val uri = URI(candidate)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return null
            if (uri.host.isNullOrBlank()) return null
            candidate.trimEnd('/')
        } catch (_: Exception) {
            null
        }
    }

    fun save(context: Context, hubUrl: String?, hubUrlAlt: String?, token: String?) {
        val editor = prefs(context).edit().apply {
            if (hubUrl != null) putString(KEY_HUB, hubUrl.trim())
            if (hubUrlAlt != null) putString(KEY_HUB_ALT, hubUrlAlt.trim())
            if (token != null) putString(KEY_TOKEN, token.trim())
            putLong(KEY_VERSION, configVersion(context) + 1)
        }
        editor.apply()
    }

    /** Saves the result of a pairing exchange: one primary hub and its access token. */
    fun savePairing(context: Context, hubUrl: String, token: String) {
        prefs(context).edit().apply {
            putString(KEY_HUB, hubUrl.trim())
            remove(KEY_HUB_ALT)
            putString(KEY_TOKEN, token.trim())
            putLong(KEY_VERSION, configVersion(context) + 1)
        }.apply()
    }

    /**
     * Kept for the settings sheet: arm the screen-off detector only while charging.
     * Default true so a plugged-in phone can still answer; it is off when not charging.
     */
    fun wakeScreenOffWhileCharging(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WAKE_SCREEN_OFF, true)

    fun setWakeScreenOffWhileCharging(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WAKE_SCREEN_OFF, enabled).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().putLong(KEY_VERSION, configVersion(context) + 1).apply()
    }
}
