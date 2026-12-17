package dev.jarvis.terminal.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import dev.jarvis.terminal.HubConfig
import dev.jarvis.terminal.llm.HubClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pushes the wrist board to the watch without the watch asking first.
 *
 * Until now the wrist only learned about a decision when its own 15 s poll ran, and only while the
 * face was in front — a sleeping wrist saw an approval only after it happened to be opened, and the
 * browser could answer first. The hub notification stream already reaches the phone the moment a
 * proposal opens, so this turns that edge into a Data Layer push: the same `/jarvis/state` message
 * the relay sends, with the same encoder ([WristStateJson]), addressed to every connected node.
 *
 * Two rules keep it cheap and ordered:
 *  - a 1.5 s debounce collapses a burst (a notification and its buttons, or a proposal plus its
 *    outcome) into a single hub read and one message per node
 *  - only one push job is ever in flight, so two states cannot arrive out of order
 *
 * Best effort by design: with no watch connected nothing is sent and the old poll still covers it,
 * and a hub that cannot be reached is pushed as an honest "offline" board, not as "nothing waiting".
 */
object WristPush {

    private const val TAG = "WristPush"
    private const val DEBOUNCE_MS = 1_500L

    /** The relay's own state path: one wire shape for both producers. */
    private const val PATH_STATE = "/jarvis/state"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var job: Job? = null

    /** Ask for a push. Safe from the main thread and from a notification callback. */
    fun request(context: Context, reason: String) {
        val app = context.applicationContext
        synchronized(lock) {
            if (job?.isActive == true) {
                Log.i(TAG, "push coalesced ($reason)")
                return
            }
            job = scope.launch {
                delay(DEBOUNCE_MS)
                push(app, reason)
            }
        }
    }

    private suspend fun push(context: Context, reason: String) {
        val json = try {
            val client = HubClient(
                chatUrls = HubConfig.chatUrls(context),
                audioUrls = HubConfig.hubUrls(context),
                token = HubConfig.token(context),
            )
            WristStateJson.of(client.wristSnapshot())
        } catch (t: Throwable) {
            Log.w(TAG, "could not read the hub for the wrist: ${t.message}")
            WristStateJson.offline(t.message)
        }
        val bytes = WristStateJson.bytes(json)

        val nodeClient = Wearable.getNodeClient(context)
        val nodes = runCatching { Tasks.await(nodeClient.connectedNodes) }
            .onFailure { Log.w(TAG, "no node list: ${it.message}") }
            .getOrNull()
            .orEmpty()
        val localId = runCatching { Tasks.await(nodeClient.localNode).id }.getOrNull()

        var sent = 0
        for (node in nodes) {
            if (node.id == localId) continue
            runCatching {
                Tasks.await(
                    Wearable.getMessageClient(context).sendMessage(node.id, PATH_STATE, bytes),
                )
            }.onSuccess {
                sent++
            }.onFailure {
                Log.w(TAG, "push to ${node.displayName} failed: ${it.message}")
            }
        }
        Log.i(TAG, "wrist state pushed ($reason): ${bytes.size} bytes to $sent node(s)")
    }
}
