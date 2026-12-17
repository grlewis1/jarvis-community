package dev.jarvis.terminal

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.jarvis.terminal.llm.ChatEvent
import dev.jarvis.terminal.llm.ChatMeta
import dev.jarvis.terminal.llm.ChatTurn
import dev.jarvis.terminal.llm.HubChatClient
import dev.jarvis.terminal.llm.HubClient
import dev.jarvis.terminal.llm.JarvisPrompt
import dev.jarvis.terminal.voice.SentenceSplitter
import dev.jarvis.terminal.llm.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class Turn(
    val role: Role,
    val text: String,
    val streaming: Boolean = false,
    /**
     * The model's thinking for this turn, when it sent any. Shown collapsed above the answer;
     * never spoken and never folded into [text]. Null (or blank) means the turn had no reasoning.
     */
    val reasoning: String? = null,
    /**
     * What the hub said about the turn: model, route, usage, timing, tools. Null on a local turn
     * (an error sentence) or for a hub that sent no metadata.
     */
    val meta: ChatMeta? = null,
)

data class JarvisUi(
    val status: JarvisState = JarvisState.STANDBY,
    val turns: List<Turn> = emptyList(),
    val partial: String = "",
    val error: String? = null,
    /** Which brain produced the last reply. Only the hub answers in the community edition. */
    val brain: String = "",
)

class JarvisViewModel(app: Application) : AndroidViewModel(app) {

    private val _ui = MutableStateFlow(JarvisUi())
    val ui: StateFlow<JarvisUi> = _ui.asStateFlow()

    private val app: Application = getApplication()

    private var configVersion: Long = HubConfig.configVersion(app)
    private var hubClients: List<Pair<String, HubChatClient>> = buildHubClients()

    /**
     * The task lane: what the hub's agent is doing right now. Same hosts as the chat clients,
     * but the root (/v1 is chat-only) because `/api/jobs/progress` lives there.
     */
    var hub: HubClient = buildHub()
        private set

    private var request: Job? = null

    /** Set by the UI so a finished reply can be spoken. */
    var onReplyComplete: ((String) -> Unit)? = null

    /**
     * Called with each complete sentence as it arrives, so the voice can start on the first
     * one while the model is still writing the rest. Null means "speak it all at the end".
     */
    var onSentence: ((String) -> Unit)? = null

    fun setStatus(status: JarvisState) {
        _ui.value = _ui.value.copy(status = status)
    }

    fun setPartial(text: String) {
        _ui.value = _ui.value.copy(partial = text)
    }

    fun reportError(message: String) {
        _ui.value = _ui.value.copy(error = message, status = JarvisState.STANDBY)
    }

    fun clearError() {
        _ui.value = _ui.value.copy(error = null)
    }

    /** Rebuilds every hub client after settings or pairing changed. */
    fun reloadConfig() {
        configVersion = HubConfig.configVersion(app)
        hubClients = buildHubClients()
        hub = buildHub()
    }

    private fun syncConfigIfChanged() {
        if (configVersion != HubConfig.configVersion(app)) reloadConfig()
    }

    private fun buildHubClients(): List<Pair<String, HubChatClient>> {
        val urls = HubConfig.chatUrls(app)
        val token = HubConfig.token(app)
        if (urls.isEmpty() || token.isBlank()) return emptyList()
        return urls.map { url ->
            url to HubChatClient(
                token = token,
                baseUrl = url,
                model = HUB_MODEL,
                connectTimeoutSeconds = 3,
            )
        }
    }

    private fun buildHub(): HubClient = HubClient(
        chatUrls = HubConfig.chatUrls(app),
        audioUrls = HubConfig.hubUrls(app),
        token = HubConfig.token(app),
    )

    fun send(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (request?.isActive == true) return

        syncConfigIfChanged()
        if (hubClients.isEmpty()) {
            reportError("No hub configured. Open Settings to connect.")
            return
        }

        val history = _ui.value.turns + Turn(Role.USER, trimmed)

        _ui.value = _ui.value.copy(
            turns = history + Turn(Role.ASSISTANT, "", streaming = true),
            partial = "",
            error = null,
            status = JarvisState.THINKING,
        )

        request = viewModelScope.launch {
            val wire = history.map { ChatTurn(it.role, it.text) }
            val buffer = StringBuilder()
            val thinking = StringBuilder()
            val splitter = SentenceSplitter()
            val speakEarly = onSentence != null

            suspend fun collect(client: HubChatClient) {
                buffer.setLength(0)
                thinking.setLength(0)
                var meta: ChatMeta? = null
                client.stream(wire).collect { event ->
                    when (event) {
                        is ChatEvent.Content -> {
                            // Only answer text drives the transcript and the voice. Reasoning is
                            // a separate disclosure above it and must never be spoken.
                            buffer.append(event.text)
                            updateStreamingTurn(buffer.toString(), reasoningOf(thinking), meta)
                            if (speakEarly) {
                                for (sentence in splitter.feed(event.text)) onSentence?.invoke(sentence)
                            }
                        }

                        is ChatEvent.Reasoning -> {
                            thinking.append(event.text)
                            updateStreamingTurn(buffer.toString(), reasoningOf(thinking), meta)
                        }

                        is ChatEvent.Final -> {
                            meta = event.meta
                            // A hub that streams no reasoning may still hand it over in the final
                            // payload; what actually streamed wins so the disclosure matches.
                            val shown = thinking.toString().ifBlank { event.meta.reasoning.orEmpty() }
                            updateStreamingTurn(
                                buffer.toString(),
                                shown.takeIf { it.isNotBlank() },
                                event.meta,
                            )
                        }
                    }
                }
            }

            try {
                var answered = false
                var lastError: String? = null
                for ((url, client) in hubClients) {
                    try {
                        collect(client)
                        answered = true
                        android.util.Log.i("JarvisVM", "reply via hub $url")
                        break
                    } catch (t: Throwable) {
                        // A cancelled turn must fall out, not fall over to the next hub.
                        if (t is CancellationException) throw t
                        lastError = t.message
                        android.util.Log.w("JarvisVM", "hub failed $url: ${t.message}")
                    }
                }

                // cancelReply() has already finished this turn: a cancelled job must not write
                // anything else, or it would resurrect the turn the user stopped.
                if (!isActive) return@launch

                if (!answered) {
                    dropStreamingTurn()
                    reportError(
                        "Could not reach the hub. Check Settings and your network." +
                            (lastError?.let { " ($it)" } ?: ""),
                    )
                    return@launch
                }

                val complete = buffer.toString().trim()
                if (complete.isEmpty()) {
                    dropStreamingTurn()
                    reportError("Empty reply from the hub.")
                    return@launch
                }

                replaceLastAssistant(Markdown.plain(complete), streaming = false)
                _ui.value = _ui.value.copy(brain = "HUB", status = JarvisState.SPEAKING)
                if (speakEarly) {
                    // Sentences were already handed to the voice as they arrived; flush the
                    // tail and pass "" so the UI closes the audio queue without repeating it.
                    splitter.flush().takeIf { it.isNotBlank() }?.let { onSentence?.invoke(it) }
                    onReplyComplete?.invoke("")
                } else {
                    onReplyComplete?.invoke(JarvisPrompt.forSpeech(Markdown.plain(complete)))
                }
            } catch (t: Throwable) {
                // cancelReply() already finalised the turn and returned to STANDBY; its
                // cancellation must propagate instead of becoming an error banner.
                if (t is CancellationException) throw t
                if (speakEarly) onReplyComplete?.invoke("")   // close any open audio queue
                dropStreamingTurn()
                reportError(t.message ?: "Request failed.")
            }
        }
    }

    fun stopSpeaking() {
        setStatus(JarvisState.STANDBY)
    }

    /**
     * Stops the reply in flight: the transcript's Stop, not just the voice's.
     *
     * The turn is finalised where it stands rather than thrown away, so the transcript keeps what
     * the user interrupted; a turn that never got a token is removed so Stop does not leave a
     * blank JARVIS line. The audio queue is closed with "" — the same signal the error path uses —
     * and the HUD returns to STANDBY. A later coroutine completion cannot undo this: the request
     * job is cancelled, and its handlers re-throw the CancellationException instead of writing.
     */
    fun cancelReply() {
        val job = request
        request = null
        job?.cancel()

        val turns = _ui.value.turns.toMutableList()
        val index = turns.indexOfLast { it.role == Role.ASSISTANT && it.streaming }
        if (index >= 0) {
            val turn = turns[index]
            if (turn.text.isBlank()) {
                turns.removeAt(index)
            } else {
                turns[index] = turn.copy(text = Markdown.plain(turn.text), streaming = false)
            }
        }
        _ui.value = _ui.value.copy(turns = turns, status = JarvisState.STANDBY)
        onReplyComplete?.invoke("")
    }

    /** The streamed reasoning as a value, or null when there has not been any yet. */
    private fun reasoningOf(thinking: StringBuilder): String? =
        if (thinking.isBlank()) null else thinking.toString()

    /**
     * Rewrites the turn that is being streamed: answer text, reasoning and metadata. Kept separate
     * from [replaceLastAssistant] because every field here is authoritative — a retry that sends
     * no reasoning must clear the previous attempt's, not inherit it.
     */
    private fun updateStreamingTurn(text: String, reasoning: String?, meta: ChatMeta?) {
        val turns = _ui.value.turns.toMutableList()
        val index = turns.indexOfLast { it.role == Role.ASSISTANT }
        if (index < 0) return
        turns[index] = turns[index].copy(
            text = text,
            streaming = true,
            reasoning = reasoning,
            meta = meta,
        )
        _ui.value = _ui.value.copy(turns = turns)
    }

    private fun replaceLastAssistant(text: String, streaming: Boolean) {
        val turns = _ui.value.turns.toMutableList()
        val index = turns.indexOfLast { it.role == Role.ASSISTANT }
        if (index < 0) return
        turns[index] = turns[index].copy(text = text, streaming = streaming)
        _ui.value = _ui.value.copy(turns = turns)
    }

    private fun dropStreamingTurn() {
        val turns = _ui.value.turns.toMutableList()
        if (turns.isNotEmpty() && turns.last().streaming) turns.removeAt(turns.lastIndex)
        _ui.value = _ui.value.copy(turns = turns)
    }

    private companion object {
        const val HUB_MODEL = "jarvis"
    }
}
