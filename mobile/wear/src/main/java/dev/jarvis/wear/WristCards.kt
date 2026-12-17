package dev.jarvis.wear

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.time.Instant

/**
 * What the wrist knows about the hub's decisions, as pushed by the phone relay.
 *
 * The watch still has no network of its own: this is the phone's answer to one `/jarvis/sync`,
 * cached so the cards paint instantly when the app opens and refreshed every few seconds while
 * it is in front. [offline] is an honest "could not ask", never "nothing waiting".
 */
data class WristApproval(
    val id: String,
    val kind: String,
    val question: String,
    val code: String?,
    val source: String?,
    val ageSec: Int,
)

data class WristRunning(
    val id: String,
    val line: String,
    val startedAt: String?,
    val queued: Boolean,
    val waiting: Int,
)

data class WristState(
    val ok: Boolean,
    val offline: Boolean,
    val pending: Int,
    val approval: WristApproval?,
    val running: WristRunning?,
    /**
     * Non-null only when the phone answered but the hub did not — the wrist should say "hub
     * unreachable", not blame the phone.
     */
    val detail: String? = null,
    /**
     * Which surface the hub expects to answer: `wrist`, `browser`, `both` or `auto`, or null when
     * the hub/phone did not say. `browser` means "show the card if it is open, but do not wake a
     * sleeping wrist": the popup on the desk is the one that should be answered.
     */
    val route: String? = null,
) {
    val hasCards: Boolean get() = approval != null || running != null

    companion object {
        /** Nothing has been fetched yet: show no board at all rather than invent one. */
        fun unknown(): WristState = WristState(false, false, 0, null, null)

        /** The phone/Data Layer did not answer, or the hub errored on the phone's behalf. */
        fun offline(detail: String? = null): WristState = WristState(false, true, 0, null, null, detail)

        /**
         * Parse the relay's `/jarvis/state` payload. Null means the message was not a state
         * payload; a well-formed "offline" payload becomes [offline], not null.
         */
        fun parse(raw: String): WristState? {
            if (raw.isBlank()) return null
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            if (!root.optBoolean("ok", false) || root.optBoolean("offline", false)) {
                return offline(root.stringOrNull("error"))
            }

            val approval = root.optJSONObject("approval")?.let { o ->
                val id = o.stringOrNull("id") ?: return@let null
                WristApproval(
                    id = id,
                    kind = o.stringOrNull("kind") ?: "proposal",
                    question = o.stringOrNull("question") ?: "Approve?",
                    code = o.stringOrNull("code"),
                    source = o.stringOrNull("source"),
                    ageSec = o.optInt("ageSec", 0),
                )
            }
            val running = root.optJSONObject("running")?.let { o ->
                val id = o.stringOrNull("id") ?: return@let null
                WristRunning(
                    id = id,
                    line = o.stringOrNull("line") ?: "working",
                    startedAt = o.stringOrNull("startedAt"),
                    queued = o.optBoolean("queued", false),
                    waiting = o.optInt("waiting", 0),
                )
            }
            return WristState(
                ok = true,
                offline = false,
                pending = root.optInt("pending", 0),
                approval = approval,
                running = running,
                // Optional: an older phone relay does not send it, and the watch then behaves as it
                // always did (a pending approval wakes it).
                route = root.stringOrNull("route")?.trim()?.lowercase(),
            )
        }

        /** The last state the relay pushed, or null if there is none (or it is a day old). */
        fun cached(context: Context): WristState? {
            val prefs = prefs(context)
            val at = prefs.getLong(KEY_AT, 0L)
            if (at == 0L || System.currentTimeMillis() - at > CACHE_TTL_MS) return null
            return prefs.getString(KEY_STATE, null)?.let { parse(it) }
        }

        /** Caching is what makes the cards appear without waiting for a hub round-trip. */
        fun remember(context: Context, raw: String) {
            prefs(context).edit()
                .putString(KEY_STATE, raw.take(4_000))
                .putLong(KEY_AT, System.currentTimeMillis())
                .apply()
        }

        fun parseOutcome(raw: String): Pair<String, Boolean>? {
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val text = root.optString("text").takeIf { it.isNotBlank() } ?: "Done."
            return text to root.optBoolean("ok", false)
        }

        private const val PREFS = "jarvis_watch"
        private const val KEY_STATE = "wrist_state"
        private const val KEY_AT = "wrist_state_at"
        private const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L

        private fun prefs(context: Context) =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
}

/** `optString` renders a JSON null as "null", which must never reach a card. */
private fun JSONObject.stringOrNull(key: String): String? =
    optString(key).takeIf { it.isNotBlank() && it != "null" }

/** "3m", "42s", "1h04" — the wrist renders its own clock from the hub's ISO start stamp. */
internal fun elapsedLabel(startedAt: String?, nowMs: Long): String {
    if (startedAt.isNullOrBlank()) return ""
    val start = runCatching { Instant.parse(startedAt).toEpochMilli() }.getOrNull() ?: return ""
    val secs = ((nowMs - start) / 1000).coerceAtLeast(0)
    return when {
        secs < 60 -> "${secs}s"
        secs < 3600 -> "${secs / 60}m"
        else -> "${secs / 3600}h" + (secs % 3600 / 60).toString().padStart(2, '0')
    }
}

private fun ageLabel(secs: Int): String = when {
    secs <= 0 -> "now"
    secs < 60 -> "${secs}s"
    secs < 3600 -> "${secs / 60}m"
    else -> "${secs / 3600}h"
}

// --------------------------------------------------------------------------- cards

@Composable
internal fun ApprovalCard(
    approval: WristApproval,
    pending: Int,
    deciding: Boolean,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    CardShell {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "APPROVAL",
                color = Cyan,
                fontFamily = Mono,
                fontSize = 8.sp,
                letterSpacing = 1.5.sp,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = ageLabel(approval.ageSec),
                color = Dim,
                fontFamily = Mono,
                fontSize = 7.sp,
            )
            if (pending > 1) {
                Spacer(Modifier.weight(1f))
                Text(
                    text = "+${pending - 1} MORE",
                    color = Dim,
                    fontFamily = Mono,
                    fontSize = 7.sp,
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = approval.question,
            color = Color(0xFFCFEAF2),
            fontFamily = Mono,
            fontSize = 9.sp,
            lineHeight = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))
        if (deciding) {
            // The tap is acknowledged immediately; the outcome line below says what the hub said.
            Text(
                text = "SENDING…",
                color = Cyan,
                fontFamily = Mono,
                fontSize = 8.sp,
                letterSpacing = 1.sp,
            )
        } else {
            Row {
                Pill("ALLOW", Cyan, onAllow)
                Spacer(Modifier.width(8.dp))
                Pill("DENY", Warn, onDeny)
            }
        }
    }
}

@Composable
internal fun RunningCard(running: WristRunning, nowMs: Long, stopping: Boolean, onStop: () -> Unit) {
    CardShell {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val label = if (running.queued) "QUEUED" else "RUNNING"
                val elapsed = elapsedLabel(running.startedAt, nowMs)
                val suffix = buildString {
                    if (elapsed.isNotBlank()) append(" · ").append(elapsed)
                    if (running.queued && running.waiting > 0) append(" · ").append(running.waiting).append(" behind")
                }
                Text(
                    text = label + suffix,
                    color = Cyan,
                    fontFamily = Mono,
                    fontSize = 8.sp,
                    letterSpacing = 1.2.sp,
                )
                Text(
                    text = running.line,
                    color = Color(0xFFCFEAF2),
                    fontFamily = Mono,
                    fontSize = 8.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(6.dp))
            if (stopping) {
                Text("STOPPING…", color = Warn, fontFamily = Mono, fontSize = 7.sp)
            } else {
                Pill("STOP", Warn, onStop)
            }
        }
    }
}

/** The honest board when the hub is reachable and has nothing for the wrist. */
@Composable
internal fun NothingWaitingLine() {
    Text(
        text = "NOTHING WAITING",
        color = Dim,
        fontFamily = Mono,
        fontSize = 8.sp,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(vertical = 2.dp),
    )
}

/**
 * The honest board when nothing could be fetched. [hub] separates "the phone did not answer"
 * from "the phone answered, the hub did not" — blaming the wrong hop is not honest.
 */
@Composable
internal fun OfflineLine(hub: Boolean, onRetry: () -> Unit) {
    Text(
        text = if (hub) "HUB UNREACHABLE · TAP TO RETRY" else "PHONE UNREACHABLE · TAP TO RETRY",
        color = Warn,
        fontFamily = Mono,
        fontSize = 8.sp,
        letterSpacing = 0.5.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onRetry)
            .padding(horizontal = 6.dp, vertical = 3.dp),
    )
}

@Composable
private fun CardShell(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF0A141A))
            .border(1.dp, Cyan.copy(alpha = 0.30f), RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 6.dp),
        content = content,
    )
}

@Composable
private fun Pill(label: String, color: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.55f), RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = color,
            fontFamily = Mono,
            fontSize = 9.sp,
            letterSpacing = 1.sp,
        )
    }
}
