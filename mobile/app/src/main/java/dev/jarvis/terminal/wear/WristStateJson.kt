package dev.jarvis.terminal.wear

import dev.jarvis.terminal.llm.WristSnapshot
import org.json.JSONObject

/**
 * The one encoder for the `/jarvis/state` payload.
 *
 * Two producers send it now: the relay answers a watch's `/jarvis/sync`, and [WristPush] fires one
 * when the hub announces a decision. Two hand-written encoders would eventually disagree, and the
 * watch parses only one shape — so both go through here.
 */
internal object WristStateJson {

    fun of(snapshot: WristSnapshot): JSONObject {
        val root = JSONObject()
            .put("ok", true)
            .put("at", System.currentTimeMillis())
            .put("pending", snapshot.pending)

        // Which surface the hub expects to answer (`wrist`, `browser`, `both`). Optional: an older
        // hub does not send it, and the watch then treats the approval as waking (the old behaviour).
        snapshot.route?.let { root.put("route", it) }

        snapshot.approval?.let { a ->
            val o = JSONObject()
                .put("id", a.id)
                .put("kind", a.kind)
                .put("question", a.question.take(160))
                .put("ageSec", a.ageSec)
            a.code?.let { o.put("code", it) }
            a.source?.let { o.put("source", it) }
            root.put("approval", o)
        }

        snapshot.running?.let { r ->
            val o = JSONObject()
                .put("id", r.id)
                .put("line", r.line.take(60))
                .put("queued", r.queued)
                .put("waiting", r.waiting)
            r.startedAt?.let { o.put("startedAt", it) }
            root.put("running", o)
        }
        return root
    }

    /**
     * A hub that cannot be reached is reported as offline rather than as an empty board: the wrist
     * must never say "nothing waiting" when it has simply not been able to ask.
     */
    fun offline(error: String?): JSONObject = JSONObject()
        .put("ok", false)
        .put("offline", true)
        .put("error", (error ?: "hub unreachable").take(80))

    fun bytes(json: JSONObject): ByteArray = json.toString().toByteArray(Charsets.UTF_8)
}
