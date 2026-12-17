package dev.jarvis.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

enum class WatchState { IDLE, LISTENING, THINKING, SPEAKING }

/**
 * Data Layer link to the phone.
 *
 * The watch has no Tailscale, so it never talks to the hub itself: it sends a
 * transcript to the phone, which answers with text plus Piper audio. Same
 * brain, same voice, anywhere the phone has signal.
 *
 * It also carries the decision surface: [sync] asks the phone for the current
 * approval/job cards, [answer] sends a tap back, and the phone posts the outcome.
 * The ask watchdog and the audio chunk machine below are deliberately separate
 * from the sync watchdog, so a background card refresh can never make a spoken
 * question look dead (or the reverse).
 */
class WatchLink(
    private val context: Context,
    private val onReply: (String) -> Unit,
    private val onState: (WatchState) -> Unit,
    private val onError: (String) -> Unit,
    /** Fresh cards from the phone; also fired with an offline state when sync times out. */
    private val onWristState: (WristState) -> Unit = {},
    /** (text, ok) for a tap the phone has answered. */
    private val onOutcome: (String, Boolean) -> Unit = { _, _ -> },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val chunks = HashMap<Int, ByteArray>()
    private var expected = 0
    // A question with no reply used to leave the face on PROCESSING forever. These two timers are
    // the watchdog: one for "the phone never answered", one for "the answer stopped arriving
    // mid-audio" (a half reply must not hold stale chunks for the next question).
    private var askTimeout: Job? = null
    private var chunkTimeout: Job? = null
    // Separate from askTimeout: a card sync that fails must not cancel a spoken question, and a
    // slow hub answer must not be reported as "phone unreachable" by a card poll.
    private var syncTimeout: Job? = null
    @Volatile private var lastPhoneId: String? = null

    /** Clips waiting to be spoken: the phone now sends one per sentence, not one per reply. */
    private val audioQueue = Channel<ByteArray>(Channel.UNLIMITED)
    private val pendingClips = java.util.concurrent.atomic.AtomicInteger(0)
    private var audioPlayer: Job? = null

    private val listener = MessageClient.OnMessageReceivedListener { event: MessageEvent ->
        when (event.path) {
            PATH_REPLY -> {
                cancelAskTimeout()
                onReply(runCatching { String(event.data, Charsets.UTF_8) }.getOrDefault(""))
            }
            PATH_ERROR -> {
                cancelAskTimeout()
                onError(runCatching { String(event.data, Charsets.UTF_8) }.getOrDefault("error"))
                onState(WatchState.IDLE)
            }
            PATH_AUDIO -> onChunk(event.data)
            PATH_STATE -> {
                val raw = runCatching { String(event.data, Charsets.UTF_8) }.getOrDefault("")
                WristState.parse(raw)?.let {
                    cancelSyncTimeout()
                    // Cache before the callback so a card that is on screen survives a cold start.
                    WristState.remember(context, raw)
                    onWristState(it)
                }
            }
            PATH_OUTCOME -> {
                val raw = runCatching { String(event.data, Charsets.UTF_8) }.getOrDefault("")
                WristState.parseOutcome(raw)?.let { (text, ok) -> onOutcome(text, ok) }
            }
        }
    }

    fun start() {
        Wearable.getMessageClient(context).addListener(listener)
        // One consumer for the wrist's audio: clips play strictly in arrival order, so the phone's
        // per-sentence clips join up instead of overlapping each other.
        audioPlayer = scope.launch {
            for (wav in audioQueue) {
                onState(WatchState.SPEAKING)
                val ok = WatchAudio.play(wav)
                Log.i(TAG, "clip finished ok=$ok")
                if (pendingClips.decrementAndGet() <= 0) onState(WatchState.IDLE)
            }
        }
    }

    fun stop() {
        cancelAskTimeout()
        cancelChunkTimeout()
        cancelSyncTimeout()
        Wearable.getMessageClient(context).removeListener(listener)
        stopAudio()
        audioPlayer?.cancel()
        audioPlayer = null
    }

    /**
     * The phone that answered last, then a nearby non-local node, then any non-local node.
     * With a second Wear device paired, `firstOrNull()` could pick the wrong one and the ask was
     * lost — so every message (ask, sync, answer) goes through this one choice.
     */
    private suspend fun phoneNode(): Node? {
        val nodes = Tasks.await(Wearable.getNodeClient(context).connectedNodes)
        val localId = runCatching { Tasks.await(Wearable.getNodeClient(context).localNode).id }
            .getOrNull()
        val phone = nodes.firstOrNull { it.id == lastPhoneId }
            ?: nodes.firstOrNull { it.isNearby && it.id != localId }
            ?: nodes.firstOrNull { it.id != localId }
        if (phone != null) lastPhoneId = phone.id
        return phone
    }

    fun ask(text: String) {
        val question = text.trim()
        if (question.isEmpty()) return
        cancelAskTimeout()
        // Never let the previous answer's tail follow the new question.
        clearAudio()
        scope.launch {
            onState(WatchState.THINKING)
            try {
                val phone = phoneNode()
                if (phone == null) {
                    onError("No phone connected")
                    onState(WatchState.IDLE)
                    return@launch
                }
                Tasks.await(
                    Wearable.getMessageClient(context)
                        .sendMessage(phone.id, PATH_ASK, question.toByteArray(Charsets.UTF_8)),
                )
                Log.i(TAG, "asked phone: $question")
                // 45 s without a reply is not a slow hub, it is a dead relay: say so and go idle.
                askTimeout = scope.launch {
                    delay(ASK_TIMEOUT_MS)
                    onError("No answer from the phone")
                    onState(WatchState.IDLE)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "send failed", t)
                onError(t.message ?: "send failed")
                onState(WatchState.IDLE)
            }
        }
    }

    /**
     * Ask the phone for the current cards. Deliberately does not touch [WatchState]: a refresh
     * happens while the face is STANDBY or mid-answer, and must not rewrite either.
     */
    fun sync() {
        cancelSyncTimeout()
        scope.launch {
            val phone = try {
                phoneNode()
            } catch (t: Throwable) {
                Log.w(TAG, "sync node lookup failed: ${t.message}")
                null
            }
            if (phone == null) {
                onWristState(WristState.offline())
                return@launch
            }
            val sent = runCatching {
                Tasks.await(
                    Wearable.getMessageClient(context)
                        .sendMessage(phone.id, PATH_SYNC, ByteArray(0)),
                )
            }
            if (sent.isFailure) {
                Log.w(TAG, "sync send failed: ${sent.exceptionOrNull()?.message}")
                onWristState(WristState.offline())
                return@launch
            }
            // The phone fetches the hub on its own; 12 s covers Tailscale→LAN failover on a bad
            // day. Without this the wrist would keep showing yesterday's card for ever.
            syncTimeout = scope.launch {
                delay(SYNC_TIMEOUT_MS)
                onWristState(WristState.offline())
            }
        }
    }

    /**
     * Send a tap back to the phone. The card is already off the screen by the time this runs —
     * rendering never waits for the hub; only the outcome line does, and that has its own
     * watchdog in the UI.
     */
    fun answer(action: String, id: String, kind: String, code: String?) {
        if (action.isBlank() || id.isBlank()) return
        scope.launch {
            try {
                val phone = phoneNode()
                if (phone == null) {
                    onOutcome("No phone connected", false)
                    return@launch
                }
                val payload = org.json.JSONObject()
                    .put("action", action)
                    .put("id", id)
                    .put("kind", kind)
                if (code != null) payload.put("code", code)
                Tasks.await(
                    Wearable.getMessageClient(context)
                        .sendMessage(phone.id, PATH_ANSWER, payload.toString().toByteArray(Charsets.UTF_8)),
                )
                Log.i(TAG, "answered phone: $action $kind $id")
            } catch (t: Throwable) {
                Log.e(TAG, "answer send failed", t)
                onOutcome(t.message ?: "send failed", false)
            }
        }
    }

    private fun cancelAskTimeout() {
        askTimeout?.cancel()
        askTimeout = null
    }

    private fun cancelSyncTimeout() {
        syncTimeout?.cancel()
        syncTimeout = null
    }

    // --------------------------------------------------------------- audio

    private fun cancelChunkTimeout() {
        chunkTimeout?.cancel()
        chunkTimeout = null
    }

    private fun onChunk(data: ByteArray) {
        if (data.size < 5) return
        val index = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        val total = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        if (total <= 0) return

        cancelAskTimeout()
        // A new clip starts at index 0. Without this reset, a dropped chunk from the previous
        // answer could complete the map for the next one and play a mixture of both.
        if (index == 0) {
            chunks.clear()
            expected = total
        } else if (total != expected) {
            Log.w(TAG, "stale chunk $index/$total (expected $expected) — dropping")
            return
        }
        chunks[index] = data.copyOfRange(4, data.size)
        if (index == 0) Log.i(TAG, "audio clip: $total chunk(s) expected")
        // If the rest never arrives, forget the partial clip rather than keep it for the next one.
        cancelChunkTimeout()
        chunkTimeout = scope.launch {
            delay(CHUNK_TIMEOUT_MS)
            Log.w(TAG, "audio stalled at ${chunks.size}/$expected chunks — dropping")
            chunks.clear()
        }
        if (chunks.size < total) return

        cancelChunkTimeout()
        val wav = ByteArrayOutputStream().use { out ->
            for (i in 0 until total) out.write(chunks[i] ?: ByteArray(0))
            out.toByteArray()
        }
        chunks.clear()
        Log.i(TAG, "audio clip assembled: ${wav.size} bytes from $total chunk(s)")
        enqueueAudio(wav)
    }

    private fun enqueueAudio(wav: ByteArray) {
        // Playback lives in WatchAudio: segmented static tracks, 85 % volume, logged frames.
        // One static track for a whole reply was silently truncating long answers on the wrist.
        pendingClips.incrementAndGet()
        audioQueue.trySend(wav)
    }

    /** Drop anything still queued: a new question must not be preceded by the old answer. */
    private fun clearAudio() {
        while (audioQueue.tryReceive().isSuccess) {
            // drain
        }
        pendingClips.set(0)
    }

    fun stopAudio() {
        clearAudio()
        onState(WatchState.IDLE)
    }

    private companion object {
        const val TAG = "WatchLink"
        // Local brain + Piper can take 30-60 s cold; the first live relay took 28 s just for the
        // text. 10 s made a working answer look dead; 45 s still bounds a real failure.
        const val ASK_TIMEOUT_MS = 45_000L
        const val CHUNK_TIMEOUT_MS = 5_000L
        // A card sync is just a hub poll behind the phone. 12 s covers a Tailscale→LAN failover;
        // longer than that and "phone unreachable" is the truthful thing to say.
        const val SYNC_TIMEOUT_MS = 12_000L
        const val PATH_ASK = "/jarvis/ask"
        const val PATH_REPLY = "/jarvis/reply"
        const val PATH_AUDIO = "/jarvis/audio"
        const val PATH_ERROR = "/jarvis/error"
        // Decision surface: ask the phone for cards, answer a card.
        const val PATH_SYNC = "/jarvis/sync"
        const val PATH_STATE = "/jarvis/state"
        const val PATH_ANSWER = "/jarvis/answer"
        const val PATH_OUTCOME = "/jarvis/outcome"
    }
}
