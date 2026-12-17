package dev.jarvis.terminal.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Read-only panels from the hub: the morning brief, the shared TODO list, the house status strip,
 * and (since 2026-12-14) MODEL CONTROL from /api/lanes plus the JOURNAL board and live log from
 * /api/activity. Same bearer auth and the same address order as the other hub clients, so a panel
 * that opens once keeps using the address that worked.
 */
class HubPanels(
    private val baseUrls: List<String>,
    private val token: String,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var preferred: String? = null

    val isConfigured: Boolean = baseUrls.any { it.isNotBlank() } && token.isNotBlank()

    /** Four short lines: night, door, house, day. */
    data class Brief(val title: String, val body: String, val verdict: String)

    /** One row of the shared list: number, item, owner, status. */
    data class TodoRow(val n: String, val item: String, val owner: String, val status: String)

    /** The strip under the header. Nulls mean "hub did not say". */
    data class House(val disks: Int?, val faulted: List<String>, val gate: String, val brain: String, val alerts: Int)

    /** One model a lane would try after the one it is using now. */
    data class LaneTarget(
        val model: String,
        val provider: String?,
        val contextWindow: Int?,
        /** Why the hub would hop to it, when the hub supplies a reason. */
        val note: String?,
    )

    /** One lane from GET /api/lanes: what it would use now, and what it falls back to. */
    data class Lane(
        val id: String,
        val name: String,
        val role: String,
        val model: String?,
        val provider: String?,
        val contextWindow: Int?,
        val state: String,
        val stateLabel: String,
        val detail: String?,
        val fallback: List<LaneTarget>,
        /** The job the lane is running now, as one line; null when it is not working. */
        val jobLine: String?,
        val queueCount: Int,
        val held: Boolean,
        val heldReason: String?,
    )

    /** One inference box the hub owns. [loaded] is the models sitting on it, by name. */
    data class MachineBox(
        val id: String,
        val label: String,
        val state: String,
        val reachable: Boolean,
        val loaded: List<String>,
        val vramMiB: Int?,
        val note: String?,
    )

    /**
     * MODEL CONTROL: every lane, any inference box the hub reports, cloud and the guards.
     *
     * [chatContextWindow] is the window the chat lane would use now: the current model's, or the
     * first fallback that reports one (the cloud lane itself has no window). A null means "the
     * hub did not say" — the phone must not print a number the hub never gave.
     */
    data class LanesSnapshot(
        val lanes: List<Lane>,
        val chatContextWindow: Int?,
        val pc: MachineBox?,
        val cloudLabel: String?,
        val strataNote: String?,
        val online: Boolean?,
        val gaming: Boolean?,
        val paused: Boolean?,
        val updatedLabel: String?,
    )

    /** One card of the JOURNAL board. [ageLabel] is derived from ageMs, never made up. */
    data class ActivityCard(
        val id: String,
        val title: String,
        val sourceLabel: String,
        val statusLabel: String,
        val ageLabel: String,
        val latest: String?,
        val lane: String?,
        val model: String?,
        val progress: Int?,
        val tier: String?,
        val needsCode: Boolean,
        val canStop: Boolean,
        val reason: String?,
    )

    /** The four columns of the JOURNAL board, plus the hub's own counts and guards. */
    data class ActivityBoard(
        val running: List<ActivityCard>,
        val waiting: List<ActivityCard>,
        val attention: List<ActivityCard>,
        val done: List<ActivityCard>,
        val counts: Map<String, Int>,
        val held: Boolean,
        val heldReason: String?,
        val paused: Boolean,
        val pausedReason: String?,
        val updatedLabel: String?,
    )

    /** One row of the JOURNAL live log. [at] is the clock part (HH:mm:ss) of the hub timestamp. */
    data class ActivityEvent(
        val at: String,
        val kindLabel: String,
        val title: String,
        val summary: String?,
        val status: String?,
    )

    /** The newest events the hub keeps, newest first. */
    data class ActivityLive(val events: List<ActivityEvent>)

    /** One audited action: who did what, to what, and how it went. */
    data class ActionRow(val at: String, val actor: String, val action: String, val target: String, val outcome: String)

    /** A parcel parsed out of the mailbox. */
    data class ParcelRow(val item: String, val carrier: String, val status: String, val at: String)
    data class Parcels(val inTransit: List<ParcelRow>, val delivered: List<ParcelRow>)

    suspend fun actions(limit: Int = 20): List<ActionRow> = withContext(Dispatchers.IO) {
        val j = getJson("/api/audit?limit=$limit")
        val arr = j.optJSONArray("actions") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            ActionRow(
                at = o.optString("ts", ""),
                actor = o.optString("actor", ""),
                action = o.optString("action", ""),
                target = o.optString("target", ""),
                outcome = o.optString("outcome", ""),
            )
        }
    }

    suspend fun parcels(): Parcels = withContext(Dispatchers.IO) {
        val j = getJson("/api/parcels")
        fun rows(key: String): List<ParcelRow> {
            val arr = j.optJSONArray(key) ?: JSONArray()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                ParcelRow(
                    item = o.optString("item", "?"),
                    carrier = o.optString("carrier", ""),
                    status = o.optString("status", ""),
                    at = o.optString("at", ""),
                )
            }
        }
        Parcels(rows("inTransit"), rows("delivered"))
    }

    /** A thing JARVIS offered and is waiting on. */
    data class Proposal(val id: String, val question: String, val status: String, val at: String)

    suspend fun proposals(): List<Proposal> = withContext(Dispatchers.IO) {
        val j = getJson("/api/proposals")
        // Older hubs returned `recent`; the community contract returns `proposals`.
        val recent = j.optJSONArray("recent") ?: j.optJSONArray("proposals") ?: JSONArray()
        (0 until recent.length()).mapNotNull { i ->
            val o = recent.optJSONObject(i) ?: return@mapNotNull null
            Proposal(
                id = o.optString("id", ""),
                question = o.optString("question", ""),
                status = o.optString("status", ""),
                at = o.optString("at", ""),
            )
        }
    }

    suspend fun answerProposal(id: String, accept: Boolean): Boolean = withContext(Dispatchers.IO) {
        val verb = if (accept) "accept" else "decline"
        val ordered = listOfNotNull(preferred) + baseUrls.filter { it != preferred }
        for (base in ordered) {
            if (base.isBlank()) continue
            try {
                val c = java.net.URL("${base.trimEnd('/')}/api/proposal/$id/$verb").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"
                c.setRequestProperty("Authorization", "Bearer $token")
                c.setRequestProperty("X-Jarvis-Client", "android/${dev.jarvis.terminal.BuildConfig.VERSION_NAME}")
                c.setRequestProperty("Content-Type", "application/json")
                c.doOutput = true
                c.outputStream.use { it.write("{}".toByteArray()) }
                val ok = c.responseCode == 200
                c.disconnect()
                if (ok) { preferred = base; return@withContext true }
            } catch (io: java.io.IOException) {
                preferred = null
            }
        }
        false
    }

    suspend fun brief(): Brief = withContext(Dispatchers.IO) {
        val j = getJson("/api/brief")
        Brief(
            title = j.optString("title", "Morning brief"),
            body = j.optString("body", ""),
            verdict = j.optString("verdict", ""),
        )
    }

    suspend fun todo(): List<TodoRow> = withContext(Dispatchers.IO) {
        val j = getJson("/api/todo")
        val rows = mutableListOf<TodoRow>()
        val sections = j.optJSONArray("sections") ?: JSONArray()
        for (s in 0 until sections.length()) {
            val section = sections.optJSONObject(s) ?: continue
            val items = section.optJSONArray("rows") ?: continue
            for (r in 0 until items.length()) {
                val row = items.optJSONObject(r) ?: continue
                val status = row.optString("status", "")
                if (status == "done") continue
                rows.add(
                    TodoRow(
                        n = row.optString("n", ""),
                        item = row.optString("item", ""),
                        owner = row.optString("owner", ""),
                        status = status,
                    ),
                )
            }
        }
        rows
    }

    suspend fun house(): House = withContext(Dispatchers.IO) {
        val j = getJson("/api/state")
        val store = j.optJSONObject("store")?.optJSONObject("state") ?: JSONObject()
        val disks = store.optJSONObject("disks") ?: JSONObject()
        val pct = listOf("disk1_pct", "disk2_pct", "disk3_pct")
            .mapNotNull { k -> disks.optDouble(k, Double.NaN).takeIf { !it.isNaN() }?.toInt() }
            .maxOrNull()

        val faulted = mutableListOf<String>()
        store.optJSONObject("containers")?.optString("faulted", "")?.split(",")
            ?.map { it.trim() }?.filter { it.isNotEmpty() }?.let { faulted.addAll(it) }

        val alerts = store.optJSONArray("alerts")?.length() ?: 0
        val brain = j.optJSONObject("brain")?.optString("mode", "cloud") ?: "cloud"
        House(
            disks = pct,
            faulted = faulted,
            gate = if (store.length() == 0) "unknown" else "home",
            brain = brain,
            alerts = alerts,
        )
    }

    /** MODEL CONTROL: what each lane would use right now, the boxes, and the guards. */
    suspend fun lanes(): LanesSnapshot = withContext(Dispatchers.IO) {
        val j = getJson("/api/lanes")
        val arr = j.optJSONArray("lanes") ?: JSONArray()
        val lanes = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { laneOf(it) }
        }
        val machine = j.optJSONObject("machine")
        val guards = j.optJSONObject("guards")
        // The chat lane's own model has a window when it says so. A cloud turn reports none, and
        // then the first LAN fallback's window is the honest answer for the context meter.
        val chat = lanes.firstOrNull { it.id == "chat" }
        LanesSnapshot(
            lanes = lanes,
            chatContextWindow = chat?.contextWindow
                ?: chat?.fallback?.mapNotNull { it.contextWindow }?.firstOrNull(),
            pc = machine?.optJSONObject("pc")?.let { machineOf("pc", it) },
            cloudLabel = cloudLabelOf(machine?.optJSONObject("cloud")),
            strataNote = machine?.stringOrNull("strataNote"),
            online = guards?.boolOrNull("online"),
            gaming = guards?.boolOrNull("gaming"),
            paused = guards?.boolOrNull("paused"),
            updatedLabel = freshnessLabel(j),
        )
    }

    /** The JOURNAL board: what is running, what waits for a person, and what is done. */
    suspend fun activityBoard(): ActivityBoard = withContext(Dispatchers.IO) {
        val j = getJson("/api/activity?view=board")
        val columns = j.optJSONObject("columns")
        fun column(name: String): List<ActivityCard> {
            val arr = columns?.optJSONArray(name) ?: JSONArray()
            return (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { cardOf(it) }
            }
        }
        // The hub's counts are shown as they are; the column sizes are only a fallback in the UI.
        val counts = LinkedHashMap<String, Int>()
        val countsJson = j.optJSONObject("counts")
        if (countsJson != null) {
            val keys = countsJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                counts[key] = countsJson.optInt(key)
            }
        }
        ActivityBoard(
            running = column("running"),
            waiting = column("waiting"),
            attention = column("attention"),
            done = column("done"),
            counts = counts,
            held = j.optBoolean("held", false),
            heldReason = j.stringOrNull("heldReason"),
            paused = j.optBoolean("paused", false),
            pausedReason = j.stringOrNull("pausedReason"),
            updatedLabel = freshnessLabel(j),
        )
    }

    /** The JOURNAL live tab: the newest [limit] events, newest first. */
    suspend fun activityLive(limit: Int = 40): ActivityLive = withContext(Dispatchers.IO) {
        val j = getJson("/api/activity?view=live&limit=$limit")
        val arr = j.optJSONArray("events") ?: JSONArray()
        ActivityLive(
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                ActivityEvent(
                    at = clockOf(o.stringOrNull("at") ?: ""),
                    kindLabel = kindLabelOf(o.stringOrNull("kind") ?: ""),
                    title = o.stringOrNull("title") ?: "",
                    summary = o.stringOrNull("summary"),
                    status = o.stringOrNull("status"),
                )
            },
        )
    }

    private fun laneOf(o: JSONObject): Lane {
        val current = o.optJSONObject("current")
        val fallback = mutableListOf<LaneTarget>()
        val arr = o.optJSONArray("fallback")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                fallback.add(
                    LaneTarget(
                        model = t.stringOrNull("model") ?: "",
                        provider = t.stringOrNull("provider"),
                        contextWindow = t.intOrNull("contextWindow"),
                        note = t.stringOrNull("note"),
                    ),
                )
            }
        }
        val queue = o.optJSONObject("queue")
        val state = o.stringOrNull("state") ?: ""
        return Lane(
            id = o.stringOrNull("id") ?: "",
            name = o.stringOrNull("name") ?: "",
            role = o.stringOrNull("role") ?: "",
            model = current?.stringOrNull("model"),
            provider = current?.stringOrNull("provider"),
            contextWindow = current?.intOrNull("contextWindow"),
            state = state,
            // Older hubs only sent the raw state; the label is what the lane actually says.
            stateLabel = o.stringOrNull("stateLabel") ?: state.uppercase(),
            detail = o.stringOrNull("detail"),
            fallback = fallback,
            jobLine = o.optJSONObject("job")?.let { jobLineOf(it) },
            queueCount = queue?.optInt("count", 0) ?: 0,
            held = queue?.optBoolean("held", false) ?: false,
            heldReason = queue?.stringOrNull("heldReason"),
        )
    }

    /** "the job" as one short line: what it is doing, phase, and whole minutes elapsed. */
    private fun jobLineOf(job: JSONObject): String? {
        val text = job.stringOrNull("text")?.take(80)
        val phase = job.stringOrNull("phase") ?: job.stringOrNull("status")
        val mins = job.longOrNull("elapsedSec")?.let { it / 60 }
        val parts = listOfNotNull(text, phase, mins?.let { "${it}m" })
        return parts.joinToString(" - ").takeIf { it.isNotBlank() }
    }

    private fun machineOf(id: String, o: JSONObject): MachineBox {
        val loaded = mutableListOf<String>()
        val arr = o.optJSONArray("loaded")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                val name = when (item) {
                    is JSONObject -> item.optString("name")
                    is String -> item
                    else -> ""
                }
                if (name.isNotBlank()) loaded.add(name)
            }
        }
        return MachineBox(
            id = o.stringOrNull("id") ?: id,
            label = o.stringOrNull("label") ?: "",
            state = o.stringOrNull("state") ?: "",
            reachable = o.optBoolean("reachable", false),
            loaded = loaded,
            vramMiB = o.intOrNull("vramMiB"),
            note = o.stringOrNull("note"),
        )
    }

    /** The provider/model label the hub reported for its cloud route, when it has one. */
    private fun cloudLabelOf(cloud: JSONObject?): String? {
        if (cloud == null) return null
        val provider = cloud.stringOrNull("provider")
        val model = cloud.stringOrNull("model")
        return when {
            provider != null && model != null -> "$provider / $model"
            provider != null -> provider
            model != null -> model
            else -> cloud.stringOrNull("active")
        }
    }

    private fun cardOf(o: JSONObject): ActivityCard {
        val statusLabel = o.stringOrNull("statusLabel")
            ?: (o.stringOrNull("status") ?: "").uppercase()
        return ActivityCard(
            id = o.stringOrNull("id") ?: "",
            title = o.stringOrNull("title") ?: "",
            sourceLabel = o.stringOrNull("sourceLabel") ?: o.stringOrNull("source") ?: "",
            statusLabel = statusLabel,
            ageLabel = ageLabelOf(o),
            latest = o.stringOrNull("latest"),
            lane = o.stringOrNull("lane"),
            model = o.stringOrNull("model"),
            progress = o.intOrNull("progress"),
            tier = o.stringOrNull("tier"),
            needsCode = o.optBoolean("needsCode", false),
            canStop = o.optBoolean("canStop", false),
            reason = o.stringOrNull("reason"),
        )
    }

    /**
     * A card's age as a short label ("3m", "2h 29m", "3d"). It is only ever derived from the
     * hub's own ageMs: when the hub did not report an age the label stays empty rather than
     * becoming a guess based on the phone's clock.
     */
    private fun ageLabelOf(card: JSONObject): String {
        val ageMs = card.longOrNull("ageMs") ?: return ""
        if (ageMs < 0) return ""
        val mins = ageMs / 60000
        return when {
            mins < 1 -> "now"
            mins < 60 -> "${mins}m"
            mins < 24 * 60 -> {
                val hours = mins / 60
                val rest = mins % 60
                if (rest == 0L) "${hours}h" else "${hours}h ${rest}m"
            }
            else -> "${mins / (24 * 60)}d"
        }
    }

    /** "task.state" -> TASK, "tool.call" -> TOOL; an unknown family is shown as the hub named it. */
    private fun kindLabelOf(kind: String): String = when (kind.substringBefore('.').lowercase()) {
        "task" -> "TASK"
        "tool" -> "TOOL"
        "approval" -> "APPROVAL"
        "model" -> "MODEL"
        "control" -> "CONTROL"
        else -> kind.uppercase()
    }

    /** The clock part of an ISO timestamp ("2026-12-14T09:39:45.733Z" -> "09:39:45"). */
    private fun clockOf(at: String): String {
        val t = at.indexOf('T')
        if (t < 0 || at.length < t + 9) return at
        return at.substring(t + 1, t + 9)
    }

    private fun freshnessLabel(j: JSONObject): String =
        j.optJSONObject("freshness")?.stringOrNull("label") ?: ""

    private fun JSONObject.stringOrNull(key: String): String? {
        val value = optString(key)
        // Android's org.json answers JSON null with the literal "null"; it is not a value.
        return value.takeIf { it.isNotBlank() && it != "null" }
    }

    private fun JSONObject.intOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else optInt(key)

    private fun JSONObject.longOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)

    private fun JSONObject.boolOrNull(key: String): Boolean? =
        if (!has(key) || isNull(key)) null else optBoolean(key)

    private fun getJson(path: String): JSONObject {
        val preferredUrl = preferred
        val ordered = if (preferredUrl != null) {
            listOf(preferredUrl) + baseUrls.filter { it != preferredUrl }
        } else {
            baseUrls
        }

        var lastError: String? = null
        for (base in ordered) {
            if (base.isBlank()) continue
            val body = try {
                get(base.trimEnd('/') + path)
            } catch (io: java.io.IOException) {
                lastError = io.message ?: "connect failed"
                preferred = null
                continue
            }
            preferred = base
            return JSONObject(body)
        }
        throw IllegalStateException(lastError ?: "hub unreachable")
    }

    private fun get(url: String): String {
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .addHeader("X-Jarvis-Client", "android/${dev.jarvis.terminal.BuildConfig.VERSION_NAME}")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("hub panel HTTP ${response.code}")
            }
            return body
        }
    }
}
