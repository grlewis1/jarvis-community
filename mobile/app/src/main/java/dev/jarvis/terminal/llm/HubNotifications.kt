package dev.jarvis.terminal.llm

import android.content.Context
import dev.jarvis.terminal.BuildConfig
import dev.jarvis.terminal.HubConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * The notification side of the hub: a long-lived SSE stream, plus the calls that answer one.
 *
 * Addresses and token are read from [HubConfig] on every connection, so saving a new hub in
 * Settings takes effect as soon as the service reconnects.
 */
object HubNotifications {

    data class Action(val id: String, val label: String)
    data class Item(
        val id: String,
        val title: String,
        val message: String,
        val open: String?,
        val actions: List<Action>,
        val kind: String,
        /** The hub's stable key: `agent:<taskId>` for a job, `agent:control` for the pause switch. */
        val key: String,
        val taskId: String?,
    )

    private fun connection(context: Context, path: String): HttpURLConnection {
        val addresses = HubConfig.hubUrls(context)
        val token = HubConfig.token(context)
        if (addresses.isEmpty() || token.isBlank()) {
            throw IllegalStateException("Hub is not configured")
        }
        var last: Exception? = null
        for (base in addresses) {
            try {
                android.util.Log.i("JarvisNotify", "trying $base$path")
                val c = URL("$base$path").openConnection() as HttpURLConnection
                c.setRequestProperty("Authorization", "Bearer $token")
                c.setRequestProperty("Accept", "text/event-stream")
                c.setRequestProperty("X-Jarvis-Client", "android/${BuildConfig.VERSION_NAME}")
                c.connectTimeout = 5000
                // The hub pings every 25 s; if three pings pass with nothing, the stream is dead.
                c.readTimeout = 90000
                // Touch the response: this is the call that actually connects, so a dead address
                // throws here and the loop moves on to the next one.
                if (c.responseCode == 200) return c
                last = IllegalStateException("hub said ${c.responseCode}")
                c.disconnect()
            } catch (e: Exception) {
                last = e
                android.util.Log.w("JarvisNotify", "no joy at $base: ${e.message}")
            }
        }
        throw last ?: IllegalStateException("no hub address")
    }

    /** Blocks on the stream for as long as the connection lives; callers reconnect. */
    suspend fun stream(context: Context, onItem: (Item) -> Unit) = withContext(Dispatchers.IO) {
        val c = connection(context.applicationContext, "/api/notifications/stream")
        try {
            BufferedReader(InputStreamReader(c.inputStream)).use { reader ->
                var data: StringBuilder? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    when {
                        line.startsWith("data:") -> {
                            data = (data ?: StringBuilder()).append(line.removePrefix("data:").trim())
                        }
                        line.isBlank() -> {
                            val payload = data?.toString()
                            data = null
                            if (!payload.isNullOrBlank()) parse(payload)?.let(onItem)
                        }
                        else -> Unit      // ": ping" keepalives
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }

    private fun parse(json: String): Item? = try {
        val o = JSONObject(json)
        val actions = o.optJSONArray("actions") ?: org.json.JSONArray()
        Item(
            id = o.optString("id"),
            title = o.optString("title", "JARVIS"),
            message = o.optString("message", ""),
            open = o.optString("open", "").ifBlank { null },
            actions = (0 until actions.length()).mapNotNull { i ->
                val a = actions.optJSONObject(i) ?: return@mapNotNull null
                Action(a.optString("id"), a.optString("label"))
            },
            kind = o.optString("kind", "info"),
            key = o.optString("key"),
            taskId = o.optString("taskId").ifBlank { null },
        )
    } catch (_: Exception) {
        null
    }

    /** What the hub said when the button was pressed, so the phone can show it. */
    data class Outcome(val ok: Boolean, val text: String)

    suspend fun runAction(
        context: Context,
        notificationId: String,
        actionId: String,
    ): Outcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val addresses = HubConfig.hubUrls(app)
        val token = HubConfig.token(app)
        if (addresses.isEmpty() || token.isBlank()) {
            return@withContext Outcome(false, "Hub is not configured.")
        }
        var lastError: Exception? = null
        for (base in addresses) {
            try {
                val url = URL("$base/api/notification/$notificationId/action/$actionId")
                val c = url.openConnection() as HttpURLConnection
                // A dedicated connection: connection() validates reachability with a GET, and a
                // GET already on the wire cannot be turned into a POST afterwards.
                c.requestMethod = "POST"
                c.setRequestProperty("Authorization", "Bearer $token")
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("X-Jarvis-Client", "android/${BuildConfig.VERSION_NAME}")
                c.connectTimeout = 5000
                c.readTimeout = 15000
                c.doOutput = true
                c.outputStream.use { it.write("{}".toByteArray()) }
                val code = c.responseCode
                val body = (if (code in 200..299) c.inputStream else c.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                c.disconnect()
                val text = try {
                    org.json.JSONObject(body).optString("text", body)
                } catch (_: Exception) {
                    body
                }
                return@withContext Outcome(code in 200..299, text.ifBlank {
                    if (code in 200..299) "Done." else "The hub said $code."
                })
            } catch (e: Exception) {
                lastError = e
            }
        }
        Outcome(false, "Could not reach the hub: ${lastError?.message ?: "no address answered"}")
    }
}
