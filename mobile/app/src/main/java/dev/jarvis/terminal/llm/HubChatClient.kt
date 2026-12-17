package dev.jarvis.terminal.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class Role(val wire: String) {
    USER("user"),
    ASSISTANT("assistant"),
}

data class ChatTurn(val role: Role, val text: String)

/**
 * Streams chat completions from the JARVIS hub's OpenAI-compatible endpoint over SSE.
 *
 * The hub owns the persona, tools, memory and clock; this client sends only the conversation.
 * Deliberately parses SSE framing by hand rather than pulling in okhttp-sse.
 */
class HubChatClient(
    private val token: String,
    private val baseUrl: String,
    private val model: String = "jarvis",
    connectTimeoutSeconds: Long = 20,
) {
    private val json = "application/json".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    /**
     * Streams one turn as [ChatEvent]s.
     *
     * Content arrives as it is written; reasoning arrives separately when the hub sends it (and
     * is never mixed into the answer); exactly one [ChatEvent.Final] ends the flow. The hub's
     * last SSE frame carries a `jarvis` object with the model that actually answered, usage,
     * timing and the tool summary. A hub that does not send one gets a minimal local meta.
     */
    fun stream(history: List<ChatTurn>): Flow<ChatEvent> = flow {
        if (token.isBlank()) {
            throw IllegalStateException("No hub access token is configured. Open Settings to connect.")
        }

        val messages = JSONArray().apply {
            history.forEach { turn ->
                put(JSONObject().put("role", turn.role.wire).put("content", turn.text))
            }
        }

        val payload = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("stream", true)
            .put("stream_options", JSONObject().put("include_usage", true))
            .put("temperature", 0.7)
            .put("max_tokens", 700)
            .toString()

        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/chat/completions")
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Accept", "text/event-stream")
            // Lets the hub tell a phone turn from a watch relay or a curl, and say so in logs.
            .addHeader("X-Jarvis-Client", "android/${dev.jarvis.terminal.BuildConfig.VERSION_NAME}")
            .post(payload.toRequestBody(json))
            .build()

        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val detail = runCatching { response.body?.string()?.take(300) }.getOrNull().orEmpty()
                throw IllegalStateException("Hub returned ${response.code}. $detail")
            }

            val body = response.body ?: throw IllegalStateException("Empty response body")
            val source = body.source()

            var logged = 0
            var sawFinal = false
            var usage: ChatUsage? = null
            while (!source.exhausted()) {
                val line = source.readUtf8Line() ?: break
                if (logged == 0 && line.isNotBlank()) android.util.Log.i("JarvisStream", "first line=" + line.take(120))
                if (!line.startsWith("data:")) continue

                val data = line.substring(5).trim()
                if (data.isEmpty()) continue
                if (data == "[DONE]") break

                val frame = runCatching { JSONObject(data) }.getOrNull() ?: continue
                streamError(frame)?.let { throw IllegalStateException("Stream error: $it") }

                val choice = frame.optJSONArray("choices")?.optJSONObject(0)
                val delta = choice?.optJSONObject("delta")

                parseUsage(frame.optJSONObject("usage") ?: choice?.optJSONObject("usage"))?.let { usage = it }

                // `reasoning_content` is the vLLM-style field; `reasoning` is the OpenRouter one.
                // Some gateways send both aliases in one delta; take the first non-empty one only.
                val reasoning = reasoningText(delta?.opt("reasoning_content"))
                    .ifEmpty { reasoningText(delta?.opt("reasoning")) }
                    .ifEmpty { reasoningText(choice?.opt("reasoning_content")) }
                    .ifEmpty { reasoningText(choice?.opt("reasoning")) }
                if (reasoning.isNotEmpty()) emit(ChatEvent.Reasoning(reasoning))

                val piece = ((delta?.opt("content")) as? String).orEmpty()
                if (piece.isNotEmpty()) {
                    if (logged < 3) { logged++; android.util.Log.i("JarvisStream", "delta[" + logged + "]=" + piece) }
                    emit(ChatEvent.Content(piece))
                }

                val jarvis = frame.optJSONObject("jarvis")
                if (jarvis != null) {
                    sawFinal = true
                    emit(ChatEvent.Final(parseMeta(jarvis)))
                }
            }

            // One Final still ends the flow, so a collector never has to special-case the end.
            if (!sawFinal) emit(ChatEvent.Final(minimalMeta(usage)))
        }
    }.flowOn(Dispatchers.IO)

    /** The hub's failure sentence, when this frame is an error rather than a delta. */
    private fun streamError(frame: JSONObject): String? {
        val raw = frame.opt("error") ?: return null
        val message = when (raw) {
            is JSONObject -> text(raw, "message") ?: raw.toString()
            is String -> raw
            else -> return null
        }
        return message.takeIf { it.isNotBlank() }
    }

    /**
     * Normalises a usage object. The hub sends `{prompt, completion, estimated?}`; an upstream
     * provider may send OpenAI's `prompt_tokens`/`completion_tokens`. Returns null when nothing
     * numeric is there — never invents a 0.
     */
    private fun parseUsage(raw: JSONObject?): ChatUsage? {
        if (raw == null) return null
        val prompt = int(raw, "prompt") ?: int(raw, "prompt_tokens") ?: int(raw, "input_tokens")
        val completion = int(raw, "completion") ?: int(raw, "completion_tokens")
            ?: int(raw, "output_tokens")
        if (prompt == null && completion == null) return null
        return ChatUsage(prompt, completion, raw.optBoolean("estimated", false))
    }

    /** The final frame's `jarvis` object, mapped onto the fields the phone renders. */
    private fun parseMeta(jarvis: JSONObject): ChatMeta = ChatMeta(
        model = text(jarvis, "model"),
        source = text(jarvis, "source"),
        requested = text(jarvis, "requested"),
        actual = text(jarvis, "actual"),
        fallback = jarvis.optBoolean("fallback", false),
        fallbackChain = stringList(jarvis.optJSONArray("fallbackChain")),
        tools = toolList(jarvis.optJSONArray("tools")),
        reasoning = text(jarvis, "reasoning"),
        reasoningMs = long(jarvis, "reasoningMs"),
        usage = parseUsage(jarvis.optJSONObject("usage")),
        timing = jarvis.optJSONObject("timing")?.let {
            ChatTiming(firstMs = long(it, "firstMs"), totalMs = long(it, "totalMs"))
        },
        tps = double(jarvis, "tps"),
        tpsEstimated = jarvis.optBoolean("tpsEstimated", false),
        activity = jarvis.optJSONObject("activity")?.let {
            ChatActivity(
                summary = text(it, "summary").orEmpty(),
                steps = toolList(it.optJSONArray("steps")),
            )
        },
    )

    /** A hub that did not send its final `jarvis` frame still gets a minimal local meta. */
    private fun minimalMeta(usage: ChatUsage?): ChatMeta = ChatMeta(
        model = model,
        source = "hub",
        usage = usage,
    )

    private fun toolList(array: JSONArray?): List<ChatTool> {
        if (array == null) return emptyList()
        val out = ArrayList<ChatTool>(array.length())
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            out.add(
                ChatTool(
                    name = text(row, "name") ?: "tool",
                    ok = row.optBoolean("ok", true),
                    ms = long(row, "ms"),
                    summary = text(row, "summary"),
                )
            )
        }
        return out
    }

    /** fallbackChain is a list of model/alias names; anything else in it is not a name. */
    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val item = array.opt(i)
            if (item is String && item.isNotBlank()) out.add(item)
        }
        return out
    }

    /**
     * Reasoning arrives as a plain string from some providers (`reasoning_content`), an array of
     * parts from some gateways (`[{text}]`), or an object with `text`/`content` (content may itself
     * be an array). Anything else is not reasoning and yields "".
     */
    private fun reasoningText(value: Any?): String = when (value) {
        is String -> value
        is JSONArray -> buildString {
            for (i in 0 until value.length()) append(reasoningText(value.opt(i)))
        }
        is JSONObject -> reasoningText(value.opt("text")).ifEmpty { reasoningText(value.opt("content")) }
        else -> ""
    }

    /** A JSON string, or null for a missing, null or non-string value (optString would say "null"). */
    private fun text(obj: JSONObject, key: String): String? =
        (obj.opt(key) as? String)?.takeIf { it.isNotBlank() }

    private fun int(obj: JSONObject, key: String): Int? {
        val value = obj.opt(key)
        return if (value is Number) value.toInt() else null
    }

    private fun long(obj: JSONObject, key: String): Long? {
        val value = obj.opt(key)
        return if (value is Number) value.toLong() else null
    }

    private fun double(obj: JSONObject, key: String): Double? {
        val value = obj.opt(key)
        return if (value is Number) value.toDouble() else null
    }
}
