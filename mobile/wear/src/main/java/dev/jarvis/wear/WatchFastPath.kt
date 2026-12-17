package dev.jarvis.wear

import android.content.Context
import android.os.BatteryManager
import android.text.format.DateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The questions the wrist can answer without waking the phone or the hub.
 *
 * This is the cheap fast path: a clock, a calendar and a battery level already live on the
 * watch, so "what time is it" must not cost a Data Layer round-trip (and must keep working
 * when the phone is out of range). Everything else — house status, agent jobs, approvals —
 * still goes through the relay, because only the hub knows those.
 *
 * The matcher is deliberately strict: it matches the whole utterance, so a question that
 * merely contains "time" ("how much time is left on the job") is not answered from the clock.
 */
internal fun localAnswer(context: Context, text: String): String? {
    val battery = batteryPercent(context)
    return localAnswerFor(
        text = text,
        now = ZonedDateTime.now(),
        batteryPct = battery,
        is24Hour = DateFormat.is24HourFormat(context),
    )
}

internal fun localAnswerFor(
    text: String,
    now: ZonedDateTime,
    batteryPct: Int?,
    is24Hour: Boolean,
): String? {
    val q = text.trim().lowercase(Locale.UK)
    if (q.isEmpty()) return null

    if (TIME_ASK.matches(q)) {
        val pattern = if (is24Hour) "HH:mm" else "h:mm a"
        val time = now.format(DateTimeFormatter.ofPattern(pattern, Locale.UK))
        return "It's $time"
    }
    if (DATE_ASK.matches(q)) {
        val date = now.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.UK))
        return "Today is $date"
    }
    if (BATTERY_ASK.matches(q)) {
        return if (batteryPct == null || batteryPct !in 0..100) {
            "Battery level unknown"
        } else {
            "Battery $batteryPct%"
        }
    }
    return null
}

private fun batteryPercent(context: Context): Int? {
    val manager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
    val pct = runCatching {
        manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }.getOrDefault(-1)
    return pct.takeIf { it in 0..100 }
}

// Whole-utterance patterns. Speech recognition returns "what's the time" as often as "what time
// is it", so both shapes are accepted for each of the three answers.
private val PREFIX = "(?:jarvis[,\\s]+)?"

private val TIME_ASK = Regex(
    "^" + PREFIX + "(?:please\\s+)?" +
        "(?:" +
        "what(?:'s|s| is)?\\s+(?:the\\s+)?time(?:\\s+is\\s+it)?(?:\\s+now)?" +
        "|what\\s+time\\s+is\\s+it" +
        "|tell\\s+me\\s+(?:the\\s+)?time" +
        "|the\\s+time" +
        "|time" +
        ")(?:\\s+please)?[?.!]*$",
)

private val DATE_ASK = Regex(
    "^" + PREFIX + "(?:please\\s+)?" +
        "(?:" +
        "what(?:'s|s| is)?\\s+(?:the\\s+)?(?:date|day)(?:\\s+is\\s+it)?(?:\\s+today)?" +
        "|what\\s+day\\s+is\\s+it" +
        "|what(?:'s|s| is)\\s+today(?:'s)?\\s+date" +
        "|today(?:'s)?\\s+date" +
        "|the\\s+date" +
        "|date" +
        ")(?:\\s+please)?[?.!]*$",
)

private val BATTERY_ASK = Regex(
    "^" + PREFIX + "(?:please\\s+)?" +
        "(?:" +
        "what(?:'s|s| is)?\\s+(?:the\\s+)?battery(?:\\s+level)?(?:\\s+at)?" +
        "|battery(?:\\s+level)?" +
        "|how\\s+much\\s+battery(?:\\s+(?:is|do\\s+you\\s+have)\\b.*)?" +
        ")(?:\\s+(?:left|at|on\\s+the\\s+watch))?[?.!]*$",
)
