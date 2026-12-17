package dev.jarvis.terminal.llm

/**
 * The structured events the phone needs from one chat turn.
 *
 * [ChatEvent.Content] is the answer as it is written: it is the only part that is read aloud and
 * shown as the reply. [ChatEvent.Reasoning] is the model's thinking, when the provider sends it;
 * it is shown collapsed above the answer and never spoken or folded into the text. [ChatEvent.Final]
 * carries the hub's own account of the turn — which model actually answered, what it cost, what it
 * did — and arrives once, just before `[DONE]`.
 *
 * A hub that sends no final metadata object reports what it can (the requested model and the
 * streamed token usage) and still sends exactly one [ChatEvent.Final].
 */
sealed interface ChatEvent {
    data class Content(val text: String) : ChatEvent
    data class Reasoning(val text: String) : ChatEvent
    data class Final(val meta: ChatMeta) : ChatEvent
}

/**
 * What the hub says it did with the turn.
 *
 * Every field is optional on purpose: an older hub, or a provider that reports nothing, leaves a
 * field absent rather than inventing a number, and the UI shows a dash. The string fields are null
 * rather than "" because requested/actual can genuinely be unknown, and that is not the same as
 * an empty model name.
 */
data class ChatMeta(
    /** The model the hub says wrote the reply. */
    val model: String? = null,
    /** Where it came from: litellm, cloud, local, conversation, … (hub vocabulary). */
    val source: String? = null,
    /** The alias the turn asked for, when the hub knows it. */
    val requested: String? = null,
    /** The model that actually served it, when the hub knows it. */
    val actual: String? = null,
    /** True when the answer did not come from the route that was asked for. */
    val fallback: Boolean = false,
    /** Every model/alias the hub tried, in order, without duplicates. */
    val fallbackChain: List<String> = emptyList(),
    /** The tool calls the turn made, in order. Empty for a plain answer. */
    val tools: List<ChatTool> = emptyList(),
    /** The model's reasoning, when the hub has it as a completed string. */
    val reasoning: String? = null,
    /** Time spent thinking before the first answer token, in milliseconds. */
    val reasoningMs: Long? = null,
    /** Token counts, measured or estimated; null when the provider reported none. */
    val usage: ChatUsage? = null,
    /** When the first output token arrived and when the turn finished. */
    val timing: ChatTiming? = null,
    /** Completion tokens per second, as the hub measured them. */
    val tps: Double? = null,
    /** True when [tps] was derived rather than measured, so the UI can label it "est.". */
    val tpsEstimated: Boolean = false,
    /** The turn's work log, summarised; null when it used no tools. */
    val activity: ChatActivity? = null,
)

/** Token counts for the turn. [estimated] marks a context estimate, not a provider measurement. */
data class ChatUsage(
    val prompt: Int? = null,
    val completion: Int? = null,
    val estimated: Boolean = false,
)

/** Time to first output token and the whole turn, in milliseconds; null when not measured. */
data class ChatTiming(
    val firstMs: Long? = null,
    val totalMs: Long? = null,
)

/**
 * One tool call: enough for a chip and the "what it did" disclosure. Deliberately no arguments and
 * no output — the transcript should say that it looked something up, not paste the payload.
 */
data class ChatTool(
    val name: String,
    val ok: Boolean = true,
    val ms: Long? = null,
    val summary: String? = null,
)

/** The turn's work log as the hub summarises it. Steps are the same shape as [ChatTool]. */
data class ChatActivity(
    val summary: String,
    val steps: List<ChatTool> = emptyList(),
)
