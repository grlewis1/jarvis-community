package dev.jarvis.wear

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.wear.complications.data.ComplicationData
import androidx.wear.complications.data.ComplicationType
import androidx.wear.complications.data.PlainComplicationText
import androidx.wear.complications.data.ShortTextComplicationData
import androidx.wear.complications.datasource.ComplicationDataSourceService
import androidx.wear.complications.datasource.ComplicationRequest

/**
 * SHORT_TEXT complication: the last thing JARVIS said, or an invitation to ask.
 *
 * The watch cannot reach the hub on its own (it relays through the phone), so the
 * complication shows what is already known rather than pretending to be live: tapping it
 * opens the app, which is where a fresh question starts.
 */
class JarvisComplicationService : ComplicationDataSourceService() {

    override fun onComplicationRequest(request: ComplicationRequest, listener: ComplicationRequestListener) {
        val type = request.complicationType
        listener.onComplicationData(
            if (type == ComplicationType.SHORT_TEXT) shortText() else emptyText()
        )
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData = shortText()

    private fun shortText(): ComplicationData {
        val last = lastReply(this)
        val text = if (last.isBlank()) "ASK ME" else shorten(last)
        return ShortTextComplicationData.Builder(
            PlainComplicationText.Builder(text).build(),
            PlainComplicationText.Builder(if (last.isBlank()) "Ask JARVIS" else "JARVIS said: $last").build()
        )
            .setTitle(PlainComplicationText.Builder("JARVIS").build())
            .setTapAction(openApp(this))
            .build()
    }

    private fun emptyText(): ComplicationData = ShortTextComplicationData.Builder(
        PlainComplicationText.Builder("ASK ME").build(),
        PlainComplicationText.Builder("Ask JARVIS").build()
    ).build()

    private fun shorten(reply: String, max: Int = 24): String {
        val one = reply.replace(Regex("\\s+"), " ").trim()
        if (one.length <= max) return one
        val cut = one.take(max)
        return cut.substringBeforeLast(' ', cut).trimEnd() + "…"
    }

    private fun openApp(context: Context): PendingIntent {
        // The complication is the wrist's "ask" affordance: one tap lands in LISTENING.
        val intent = Intent(context, AskActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val PREFS = "jarvis_watch"
        private const val KEY_LAST_REPLY = "last_reply"

        fun rememberReply(context: Context, reply: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_REPLY, reply.take(400))
                .apply()
        }

        fun lastReply(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LAST_REPLY, "")
                .orEmpty()
    }
}
