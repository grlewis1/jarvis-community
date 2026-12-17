package dev.jarvis.terminal.wear

import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import dev.jarvis.terminal.BuildConfig
import dev.jarvis.terminal.HubConfig
import dev.jarvis.terminal.llm.CancelResult
import dev.jarvis.terminal.llm.HubClient
import dev.jarvis.terminal.llm.HubOutcome
import dev.jarvis.terminal.voice.SpeechText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Watch relay: the wrist sends a transcript, the phone does the thinking and
 * streams back both the text and the hub's speech audio.
 *
 * It is also the wrist's decision surface. The watch cannot reach the hub, so it
 * asks for `/jarvis/sync`; this service fetches the open approval and the running
 * agent job from the hub and pushes one compact `/jarvis/state` message back. A
 * tap on ALLOW / DENY / STOP comes back as `/jarvis/answer`, is applied to the
 * same endpoints the phone's own cards use, and the outcome is posted back before
 * the cards refresh.
 *
 * Chat, speech and approvals all go through the hub configured at runtime; there
 * are no compiled credentials or host-specific features in the community edition.
 */
class WearRelayService : WearableListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Built lazily, after Android has attached the base context. The cached client is rebound
    // whenever HubConfig changes, so a settings/pairing update is picked up even if this
    // transient service instance survives between watch messages.
    private var hubClient: HubClient? = null
    private var hubConfigVersion: Long = -1L

    @Synchronized
    private fun currentHub(): HubClient {
        val version = HubConfig.configVersion(this)
        val existing = hubClient
        if (existing != null && version == hubConfigVersion) return existing
        return HubClient(
            chatUrls = HubConfig.chatUrls(this),
            audioUrls = HubConfig.hubUrls(this),
            token = HubConfig.token(this),
        ).also {
            hubClient = it
            hubConfigVersion = version
        }
    }

    // One hub fetch at a time: a watch that polls while a decision is being applied must not
    // reorder two state pushes (a stale card arriving after the fresh one looks like a failure).
    private val stateLock = Mutex()

    /**
     * DEBUG ONLY: drive the wrist relay from adb without speaking at the watch.
     *
     * ```
     * adb shell am startservice -n dev.jarvis.terminal/dev.jarvis.terminal.wear.WearRelayService \
     *     --es probe_question "what is on my calendar?"
     * ```
     *
     * It runs the exact path a real `/jarvis/ask` takes, so the per-sentence clips, the Bluetooth
     * framing and the wrist's playback queue can be checked without a microphone.
     */
    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        val question = intent?.getStringExtra(EXTRA_PROBE_QUESTION)
        if (BuildConfig.DEBUG && !question.isNullOrBlank()) {
            scope.launch {
                val nodes = runCatching {
                    Tasks.await(Wearable.getNodeClient(this@WearRelayService).connectedNodes)
                }.getOrNull().orEmpty()
                val watch = nodes.firstOrNull()
                if (watch == null) {
                    Log.w(TAG, "probe: no connected watch node")
                    return@launch
                }
                Log.i(TAG, "probe: relaying \"$question\" to ${watch.displayName}")
                relay(watch.id, question)
            }
        }
        return START_NOT_STICKY
    }

    override fun onMessageReceived(event: MessageEvent) {
        val nodeId = event.sourceNodeId
        when (event.path) {
            PATH_ASK -> {
                val question = runCatching { String(event.data, Charsets.UTF_8) }.getOrNull().orEmpty()
                if (question.isBlank()) return
                Log.i(TAG, "watch asked: $question")
                scope.launch { relay(nodeId, question) }
            }
            // The wrist is open and wants the cards. Nothing is stored here: every sync is a
            // fresh read, so a decision answered on the phone cannot linger on the wrist.
            PATH_SYNC -> scope.launch { pushState(nodeId) }
            // A tap on the wrist: ALLOW / DENY on the approval card, or STOP on the job card.
            PATH_ANSWER -> {
                val raw = runCatching { String(event.data, Charsets.UTF_8) }.getOrNull().orEmpty()
                if (raw.isBlank()) return
                scope.launch { answer(nodeId, raw) }
            }
            else -> Unit
        }
    }

    // ------------------------------------------------------------------ wrist cards

    /**
     * Fetch "what is blocked" + "what is running" and push it to the wrist as one message.
     *
     * A hub that cannot be reached is reported as offline rather than as an empty board: the
     * wrist must never say "nothing waiting" when it has simply not been able to ask.
     */
    private suspend fun pushState(nodeId: String) {
        val payload = stateLock.withLock {
            val json = try {
                WristStateJson.of(currentHub().wristSnapshot())
            } catch (t: Throwable) {
                Log.w(TAG, "wrist sync failed: ${t.message}")
                WristStateJson.offline(t.message)
            }
            val bytes = WristStateJson.bytes(json)
            // Sent inside the lock so two pushes can never arrive out of order.
            send(nodeId, PATH_STATE, bytes)
            bytes.size
        }
        Log.i(TAG, "wrist state pushed: $payload bytes")
    }

    /**
     * Apply a wrist tap to the hub. The same endpoints the phone's notification buttons use, so
     * the audit log says "human" either way; then post the outcome and refresh the cards.
     *
     * A wrong code, a stale proposal and an already-finished job are all answers, not errors:
     * the wrist gets the hub's own sentence instead of "failed".
     */
    private suspend fun answer(nodeId: String, raw: String) {
        val request = runCatching { JSONObject(raw) }.getOrNull()
        if (request == null) {
            sendOutcome(nodeId, false, "Bad request")
            return
        }
        val action = request.optString("action").lowercase()
        val id = request.optString("id")
        if (id.isBlank()) {
            sendOutcome(nodeId, false, "Bad request")
            return
        }
        val kind = request.optString("kind", "proposal")
        Log.i(TAG, "watch answer: $action $kind $id")
        val hub = currentHub()

        val outcome: HubOutcome = try {
            when (action) {
                "stop" -> when (hub.cancelTask(id)) {
                    CancelResult.STOPPED -> HubOutcome(true, "Stopped.")
                    CancelResult.ALREADY_DONE -> HubOutcome(true, "Already finished.")
                    CancelResult.FAILED -> HubOutcome(false, "Could not reach the hub.")
                }
                "allow" -> if (kind == "task") {
                    hub.approveTask(id, request.optString("code"))
                } else {
                    hub.answerProposal(id, accept = true)
                }
                "deny" -> if (kind == "task") hub.declineTask(id) else hub.answerProposal(id, accept = false)
                else -> HubOutcome(false, "Unknown action")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "wrist answer failed", t)
            HubOutcome(false, t.message ?: "Could not reach the hub.")
        }

        sendOutcome(nodeId, outcome.ok, outcome.text)
        // The card is re-read after the decision, so the wrist shows the hub's new truth — not
        // the card it just dismissed. (Offline here still shows the outcome above.)
        pushState(nodeId)
    }

    private fun sendOutcome(nodeId: String, ok: Boolean, text: String) {
        val json = JSONObject().put("ok", ok).put("text", text.take(120))
        send(nodeId, PATH_OUTCOME, json.toString().toByteArray(Charsets.UTF_8))
    }

    private suspend fun relay(nodeId: String, question: String) {
        if (!HubConfig.isConfigured(this)) {
            send(
                nodeId,
                PATH_ERROR,
                "The phone is not connected to a hub. Open Settings on the phone.".toByteArray(Charsets.UTF_8),
            )
            return
        }
        val started = System.currentTimeMillis()
        try {
            val reply = currentHub().chat(question)
            Log.i(TAG, "hub replied in ${System.currentTimeMillis() - started}ms")
            respond(nodeId, reply, reply)
            Log.i(TAG, "relay done in ${System.currentTimeMillis() - started}ms")
        } catch (t: Throwable) {
            Log.e(TAG, "relay failed", t)
            val detail = t.message ?: "relay failed"
            // Silence is the worst outcome. Try to speak a short apology; if the
            // hub really is unreachable, TTS will fail too and we fall back to
            // sending the error text for the watch to display.
            runCatching {
                respond(nodeId, detail, "I couldn't reach the hub, sir.")
            }.onFailure {
                send(nodeId, PATH_ERROR, detail.toByteArray(Charsets.UTF_8))
            }
        }
    }

    /**
     * Sends display text, then the audio for the spoken form.
     *
     * Audio is synthesised in sentence-sized pieces and sent one clip at a time. Sending the whole
     * answer as one clip meant a large WAV that took many seconds just to cross the watch's
     * Bluetooth link before the wrist made a sound. With pieces the wrist starts on the first
     * sentence while later clips are still being queued.
     */
    private suspend fun respond(nodeId: String, display: String, spoken: String) {
        send(nodeId, PATH_REPLY, display.toByteArray(Charsets.UTF_8))
        // 70-character pieces rather than 140: the first clip is what decides how long the wrist
        // waits. Shorter pieces start in a few seconds; the rest stream in behind.
        val pieces = SpeechText.chunks(SpeechText.speakable(spoken), maxChars = 70)
        for ((index, piece) in pieces.withIndex()) {
            if (piece.isBlank()) continue
            val wav = try {
                currentHub().tts(piece)
            } catch (t: Throwable) {
                Log.w(TAG, "relay tts failed for piece $index: ${t.message}")
                continue
            }
            sendAudio(nodeId, wav)
        }
    }

    /** Messages cap at 100 KB, so the wav is split and reassembled on the wrist. */
    private fun sendAudio(nodeId: String, wav: ByteArray) {
        val chunkSize = 60_000
        val total = if (wav.isEmpty()) 0 else (wav.size + chunkSize - 1) / chunkSize
        if (total == 0) return

        val client = Wearable.getMessageClient(this)
        val tasks = ArrayList<com.google.android.gms.tasks.Task<Int>>(total)

        for (index in 0 until total) {
            val start = index * chunkSize
            val end = minOf(start + chunkSize, wav.size)
            val body = wav.copyOfRange(start, end)

            val payload = ByteArray(4 + body.size)
            payload[0] = (index shr 8).toByte()
            payload[1] = index.toByte()
            payload[2] = (total shr 8).toByte()
            payload[3] = total.toByte()
            body.copyInto(payload, 4)

            // Fire all chunks, then await once. Awaiting each send costs a full
            // Bluetooth round trip (~470 ms), which dominated transfer time.
            tasks += client.sendMessage(nodeId, PATH_AUDIO, payload)
        }

        runCatching {
            Tasks.await(com.google.android.gms.tasks.Tasks.whenAll(tasks))
        }.onFailure { Log.w(TAG, "audio send failed: ${it.message}") }

        Log.i(TAG, "sent $total audio chunk(s), ${wav.size} bytes")
    }

    private fun send(nodeId: String, path: String, data: ByteArray) {
        runCatching {
            Tasks.await(Wearable.getMessageClient(this).sendMessage(nodeId, path, data))
        }.onFailure { Log.w(TAG, "send $path failed: ${it.message}") }
    }

    private companion object {
        const val TAG = "WearRelay"
        const val EXTRA_PROBE_QUESTION = "probe_question"
        const val PATH_ASK = "/jarvis/ask"
        const val PATH_REPLY = "/jarvis/reply"
        const val PATH_AUDIO = "/jarvis/audio"
        const val PATH_ERROR = "/jarvis/error"
        // Decision surface: the wrist pulls fresh cards, answers a card, and the phone posts the
        // outcome back. All under /jarvis so they reach this same service.
        const val PATH_SYNC = "/jarvis/sync"
        const val PATH_STATE = "/jarvis/state"
        const val PATH_ANSWER = "/jarvis/answer"
        const val PATH_OUTCOME = "/jarvis/outcome"
    }
}
