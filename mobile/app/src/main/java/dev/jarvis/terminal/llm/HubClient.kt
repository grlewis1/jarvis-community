package dev.jarvis.terminal.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * A running agent job, as the phone's header strip shows it.
 *
 * [waiting] is how many more jobs are behind it — the queue is global, so that is every thread's
 * work, not just the one this job came from. [startedAt] and [queued] are carried for the wrist,
 * which renders its own elapsed clock instead of the phone's whole-minute count.
 */
data class AgentTask(
    val id: String,
    val line: String,
    val mins: Int,
    val waiting: Int = 0,
    /** ISO start timestamp, or null for a job that is queued rather than executing. */
    val startedAt: String? = null,
    /** True when this is the first job in the queue, not the one the runner is executing. */
    val queued: Boolean = false,
    /** The model the runner pool says it is on; null when it has not claimed one. */
    val model: String? = null,
    /** That model's context window in tokens, when the hub reports one. */
    val context: Int? = null,
)

/** One decision the hub is blocked on, compacted for the wrist card. */
data class PendingApproval(
    val id: String,
    /** "proposal" answers via /api/proposal, "task" needs its code via /api/task. */
    val kind: String,
    val question: String,
    /** Only a task has a code; it is what turns ALLOW into permission. */
    val code: String?,
    val source: String?,
    val ageSec: Int,
)

/** Everything the wrist needs in one poll: what is blocked, and what is running. */
data class WristSnapshot(
    val pending: Int,
    val approval: PendingApproval?,
    val running: AgentTask?,
    /**
     * The surface the hub expects to answer, when it says so: `wrist`, `browser`, `both` or `auto`.
     * Null on an older hub — the wrist then behaves as it always did (it alerts).
     */
    val route: String? = null,
)

/** What a decision attempt achieved, phrased for the wrist's outcome line. */
data class HubOutcome(
    val ok: Boolean,
    val text: String,
)

/** What a Stop attempt achieved. */
enum class CancelResult {
    /** The hub moved the job to cancelled. */
    STOPPED,

    /**
     * The job was already over (done, failed or cancelled). The strip is showing a line that is
     * a poll behind: Stop did not fail, there is simply nothing left to stop.
     */
    ALREADY_DONE,

    /** The hub could not be reached, so nothing is known. */
    FAILED,
}

/**
 * Blocking hub client used by the watch relay service.
 *
 * [HubChatClient] streams for the phone UI; this one just needs a complete
 * answer plus the hub's speech audio, because the watch gets both after they are done.
 *
 * Addresses are tried in the order the user configured them. A failed address is never kept
 * as preferred.
 */
/** What the hub advertises at GET /api/capabilities. */
data class HubCapabilities(
    val hubVersion: String,
    val api: Int,
    val client: String,
    val features: List<String>,
)

class HubClient(
    private val chatUrls: List<String>,
    private val audioUrls: List<String>,
    private val token: String,
    /**
     * Hub root URLs for the JSON API (the task lane). Not the chat URLs: `/v1` is only for
     * chat completions, so `/api/tasks` under it would 404. Defaults to the audio list, which
     * is already the set of roots.
     */
    private val apiUrls: List<String> = audioUrls,
    /**
     * Sent as `X-Jarvis-Client` on chat turns. The hub only logs it, but that is how a voice turn
     * from the foreground service is told apart from one typed into the app. The session is left
     * alone on purpose: no header means the hub's shared "main" thread, the same conversation the
     * phone app uses.
     */
    private val clientName: String? = null,
) {
    private val json = "application/json".toMediaType()

    /** A5/A8: ask the hub what it supports, so the phone can stay honest about features. */
    suspend fun capabilities(): HubCapabilities? = withContext(Dispatchers.IO) {
        for (base in ordered(apiUrls, preferredApi)) {
            val result = runCatching {
                val request = Request.Builder()
                    .url("$base/api/capabilities")
                    .addHeader("Authorization", "Bearer $token")
                    .addHeader("X-Jarvis-Client", clientName ?: "android/${dev.jarvis.terminal.BuildConfig.VERSION_NAME}")
                    .get()
                    .build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val obj = JSONObject(response.body?.string().orEmpty())
                    if (!obj.optBoolean("ok")) return@use null
                    val arr = obj.optJSONArray("features")
                    val features = ArrayList<String>()
                    if (arr != null) for (i in 0 until arr.length()) features.add(arr.optString(i))
                    HubCapabilities(
                        hubVersion = obj.optString("hubVersion"),
                        api = obj.optInt("api"),
                        client = obj.optString("client"),
                        features = features,
                    )
                }
            }.getOrNull()
            if (result != null) {
                preferredApi = base
                return@withContext result
            }
        }
        null
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var preferredChat: String? = null

    @Volatile
    private var preferredAudio: String? = null

    @Volatile
    private var preferredApi: String? = null

    suspend fun chat(message: String): String = withContext(Dispatchers.IO) {
        // The hub owns the persona and emits the ACTION directive itself. This used to send
        // the phone's own system prompt, which the hub turned into a user turn — two
        // assistants answering the same question differently.
        val messages = JSONArray()
            .put(JSONObject().put("role", "user").put("content", message))

        val payload = JSONObject()
            .put("model", "jarvis")
            .put("stream", false)
            .put("messages", messages)
            .toString()

        var lastError: String? = null
        for (base in ordered(chatUrls, preferredChat)) {
            try {
                val body = post("$base/chat/completions", payload)
                preferredChat = base
                val content = JSONObject(body)
                    .optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                    .orEmpty()
                if (content.isBlank()) throw IllegalStateException("empty reply")
                return@withContext content
            } catch (io: java.io.IOException) {
                preferredChat = null
                lastError = io.message
            }
        }
        throw IllegalStateException(lastError ?: "hub unreachable")
    }

    suspend fun tts(text: String): ByteArray = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("text", text.take(1200)).toString()
        var lastError: String? = null
        // A cold speech engine can fail the first request and succeed immediately after.
        for (attempt in 0..1) {
            for (base in ordered(audioUrls, preferredAudio)) {
                try {
                    val bytes = postBytes("$base/api/tts", payload)
                    if (bytes.isEmpty()) throw IllegalStateException("empty audio")
                    preferredAudio = base
                    return@withContext bytes
                } catch (io: java.io.IOException) {
                    preferredAudio = null
                    lastError = io.message
                } catch (t: Throwable) {
                    // HTTP error from the hub (e.g. speech engine 502) — try once more.
                    if (base == audioUrls.last()) preferredAudio = null
                    lastError = t.message
                }
            }
            if (attempt == 0) kotlinx.coroutines.delay(600)
        }
        throw IllegalStateException(lastError ?: "hub tts unreachable")
    }

    /**
     * The newest agent job, or null when the lane is idle.
     *
     * Reads GET /api/jobs/progress: its `queue` is the running job first and then the jobs behind
     * it, and its `agent` names the model the runner pool is currently on. Any job counts, not
     * just this thread's: the strip answers "what is the house doing?" rather than "what did I ask
     * for?". Throws when no hub answers, so a bad poll keeps the last line on screen instead of
     * blanking the strip.
     */
    suspend fun agentLine(): AgentTask? = withContext(Dispatchers.IO) {
        var lastError: String? = null
        for (base in ordered(apiUrls, preferredApi)) {
            try {
                val body = get("$base/api/jobs/progress")
                preferredApi = base
                val root = JSONObject(body)
                val queue = root.optJSONArray("queue") ?: JSONArray()
                // The hub answered and its queue is empty: the lane really is idle.
                val job = queue.optJSONObject(0) ?: return@withContext null
                val agent = root.optJSONObject("agent")
                val queuedCount = root.optJSONObject("counts")?.optInt("queued", queue.length())
                    ?: queue.length()
                // Whole minutes, and the queued count is global, so "waiting" is what is behind
                // the job shown. A job the runner has not claimed yet is not "running".
                val mins = (job.optLong("elapsedSec", 0L) / 60).toInt()
                val text = job.textOrNull("text").orEmpty()
                val note = job.optJSONObject("activity")?.let { activity ->
                    activity.textOrNull("title") ?: activity.textOrNull("detail")
                }
                val line = buildString {
                    // The note goes first and the elapsed minutes are rendered separately: on one
                    // line at 10sp only ~45 characters fit, and the ellipsis must eat the least
                    // useful end — the job title, not "what it is doing".
                    if (note != null) append(note.take(32)).append(" — ")
                    append(text.take(40))
                }
                return@withContext AgentTask(
                    id = job.optString("id"),
                    line = line,
                    mins = mins,
                    waiting = maxOf(0, queuedCount - 1),
                    startedAt = job.textOrNull("startedAt"),
                    queued = job.optString("status") != "running",
                    model = agent?.textOrNull("model"),
                    context = agent
                        ?.takeIf { it.has("context") && !it.isNull("context") }
                        ?.optInt("context"),
                )
            } catch (e: Exception) {
                // Silent failure would be invisible in the field: the strip just never appears.
                android.util.Log.w("HubClient", "jobs progress via $base: ${e.message}")
                preferredApi = null
                lastError = e.message
            }
        }
        throw IllegalStateException(lastError ?: "hub unreachable")
    }

    /**
     * Stops a job. The hub settles a cancel in milliseconds.
     *
     * A 409 is the hub saying the job is already over — that is a success for the person who
     * pressed Stop, not an error to report back to them.
     */
    suspend fun cancelTask(id: String): CancelResult = withContext(Dispatchers.IO) {
        val path = "/api/task/${URLEncoder.encode(id, "UTF-8")}/cancel"
        for (base in ordered(apiUrls, preferredApi)) {
            try {
                val (body, code) = postRaw("$base$path", "{}")
                preferredApi = base
                return@withContext when {
                    code == 409 -> CancelResult.ALREADY_DONE
                    JSONObject(body).optBoolean("ok", false) -> CancelResult.STOPPED
                    else -> CancelResult.ALREADY_DONE
                }
            } catch (e: Exception) {
                android.util.Log.w("HubClient", "cancel via $base: ${e.message}")
                preferredApi = null
            }
        }
        CancelResult.FAILED
    }

    /**
     * The one poll the wrist needs: the decision the hub is blocked on plus the running job.
     *
     * `/api/approvals` merges two kinds of block into one list — an open proposal (a yes/no) and a
     * task stopped for an approval code. The wrist shows the newest one; [WristSnapshot.pending]
     * says how many more there are. A failed job poll must not swallow a decision, so the two
     * reads are independent: if the hub is unreachable at all this throws and the watch is told
     * it is offline instead of being shown a stale card.
     */
    suspend fun wristSnapshot(): WristSnapshot = withContext(Dispatchers.IO) {
        val root = getJsonPath("/api/approvals")
        val pending = root.optInt("count", 0)

        var approval: PendingApproval? = null
        val proposal = root.optJSONArray("proposals")?.optJSONObject(0)
        val waiting = root.optJSONArray("tasks")?.optJSONObject(0)
        if (proposal != null) {
            approval = PendingApproval(
                id = proposal.optString("id"),
                kind = "proposal",
                question = proposal.optString("question"),
                code = null,
                source = proposal.optString("source").takeIf { it.isNotBlank() && it != "null" },
                ageSec = proposal.optInt("ageSec", 0),
            ).takeIf { it.id.isNotBlank() }
        } else if (waiting != null) {
            approval = PendingApproval(
                id = waiting.optString("id"),
                kind = "task",
                question = waiting.optString("text"),
                code = waiting.optString("code").takeIf { it.isNotBlank() && it != "null" },
                source = waiting.optString("source").takeIf { it.isNotBlank() && it != "null" },
                ageSec = waiting.optInt("ageSec", 0),
            ).takeIf { it.id.isNotBlank() }
        }

        // Independent read: a job lane that is briefly unreadable leaves the approval card up.
        val running = runCatching { agentLine() }.getOrNull()
        // Newer hubs say which surface is expected to answer. A hub without the field (or with a
        // shape this client does not know) leaves it null, and the wrist keeps its old behaviour.
        WristSnapshot(pending, approval, running, routeOf(root.opt("route")))
    }

    /**
     * `/api/approvals` reports the route as `{ mode, effective, reason, … }` where [effective] is
     * the one in force; a plain string is accepted too so a simpler hub can answer either way.
     */
    private fun routeOf(raw: Any?): String? {
        val text = when (raw) {
            is JSONObject -> raw.optString("effective").takeIf { it.isNotBlank() }
                ?: raw.optString("mode").takeIf { it.isNotBlank() }
            is String -> raw
            else -> null
        } ?: return null
        return text.trim().lowercase().takeIf { it in setOf("wrist", "browser", "both", "auto") }
    }

    /** Answer an open proposal. The hub decides; a 409 is the honest "already answered". */
    suspend fun answerProposal(id: String, accept: Boolean): HubOutcome = withContext(Dispatchers.IO) {
        val verb = if (accept) "accept" else "decline"
        postOutcome("/api/proposal/${URLEncoder.encode(id, "UTF-8")}/$verb", "{}")
    }

    /**
     * Allow a coded task. The code from `/api/approvals` is what turns ALLOW into permission —
     * a wrist tap cannot see a code otherwise, which is why the snapshot carries it.
     */
    suspend fun approveTask(id: String, code: String): HubOutcome = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("code", code).toString()
        postOutcome("/api/task/${URLEncoder.encode(id, "UTF-8")}/approve", payload)
    }

    /** Drop a coded task. A decline is a real answer, not an error. */
    suspend fun declineTask(id: String): HubOutcome = withContext(Dispatchers.IO) {
        postOutcome("/api/task/${URLEncoder.encode(id, "UTF-8")}/decline", "{}")
    }

    /** A JSON string field, or null when it was absent or JSON null (org.json says "null"). */
    private fun JSONObject.textOrNull(key: String): String? {
        val value = optString(key)
        return value.takeIf { it.isNotBlank() && it != "null" }
    }

    private fun ordered(urls: List<String>, preferred: String?): List<String> =
        if (preferred != null) listOf(preferred) + urls.filter { it != preferred } else urls

    private fun get(url: String): String {
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${body.take(160)}")
            }
            return body
        }
    }

    private fun post(url: String, payload: String): String {
        val builder = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .post(payload.toRequestBody(json))
        builder.addHeader("X-Jarvis-Client", clientName ?: "android/${dev.jarvis.terminal.BuildConfig.VERSION_NAME}")
        val request = builder.build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${body.take(160)}")
            }
            return body
        }
    }

    /** POST that hands back the status too: a 409 from cancel is an answer, not a failure. */
    private fun postRaw(url: String, payload: String): Pair<String, Int> {
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .post(payload.toRequestBody(json))
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful && response.code != 409) {
                throw IllegalStateException("HTTP ${response.code}: ${body.take(160)}")
            }
            return body to response.code
        }
    }

    /** GET a JSON object with the same failover as the rest of the client. */
    private fun getJsonPath(path: String): JSONObject {
        var lastError: String? = null
        for (base in ordered(apiUrls, preferredApi)) {
            try {
                val body = get("$base$path")
                preferredApi = base
                return JSONObject(body)
            } catch (e: Exception) {
                android.util.Log.w("HubClient", "GET $path via $base: ${e.message}")
                preferredApi = null
                lastError = e.message
            }
        }
        throw IllegalStateException(lastError ?: "hub unreachable")
    }

    /**
     * POST a decision and turn the answer into something the wrist can display.
     *
     * Unlike [postRaw] this does not throw on 4xx: the hub answers a stale or refused decision
     * with 403/409 plus a sentence ("wrong code", "That proposal is gone."), and that sentence is
     * exactly what the wrist should show. Only transport failure means "hub unreachable".
     */
    private fun postOutcome(path: String, payload: String): HubOutcome {
        var lastError: String? = null
        for (base in ordered(apiUrls, preferredApi)) {
            try {
                val (body, code) = postStatus("$base$path", payload)
                preferredApi = base
                val json = runCatching { JSONObject(body) }.getOrNull()
                val text = when {
                    json == null -> if (code == 200) "Done." else "HTTP $code"
                    json.has("error") -> json.optString("error")
                    json.optString("text").isNotBlank() -> json.optString("text")
                    json.optBoolean("ok", false) -> "Done."
                    else -> "That is already answered."
                }
                return HubOutcome(ok = code == 200 && json?.optBoolean("ok", true) != false, text = text)
            } catch (e: Exception) {
                android.util.Log.w("HubClient", "answer $path via $base: ${e.message}")
                preferredApi = null
                lastError = e.message
            }
        }
        return HubOutcome(false, lastError ?: "hub unreachable")
    }

    private fun postStatus(url: String, payload: String): Pair<String, Int> {
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .post(payload.toRequestBody(json))
            .build()
        http.newCall(request).execute().use { response ->
            return response.body?.string().orEmpty() to response.code
        }
    }

    private fun postBytes(url: String, payload: String): ByteArray {
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .post(payload.toRequestBody(json))
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}")
            }
            return response.body?.bytes() ?: ByteArray(0)
        }
    }
}


