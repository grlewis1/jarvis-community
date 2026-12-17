package dev.jarvis.wear

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/**
 * Receives the phone's pushed wrist board while the JARVIS app is not in front.
 *
 * The watch used to learn about an approval only from its own 15 s poll, which ran while the face
 * was open — so a sleeping wrist saw nothing and a decision could be answered in the browser
 * before it ever appeared. The phone now pushes `/jarvis/state` as soon as the hub announces a
 * proposal (the phone's `WristPush`), and this service is what wakes the watch app's process for it
 * even when nothing is running.
 *
 * It does not draw anything: it caches the state with [WristState.remember] and hands off to
 * [WristAlerts], which raises the HIGH-importance approval notification. When the app is in front
 * the message also reaches [WatchLink]; both paths cache, so the cards agree.
 */
class WristListenerService : WearableListenerService() {

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != PATH_STATE) return
        val raw = runCatching { String(event.data, Charsets.UTF_8) }.getOrDefault("")
        if (raw.isBlank()) return
        val state = WristState.parse(raw)
        if (state == null) {
            Log.w(TAG, "ignoring a state payload that did not parse")
            return
        }
        Log.i(
            TAG,
            "pushed state: pending=${state.pending} approval=${state.approval?.id} " +
                "running=${state.running?.id} route=${state.route}",
        )
        WristAlerts.onState(this, raw, state)
    }

    private companion object {
        const val TAG = "WristListener"
        const val PATH_STATE = "/jarvis/state"
    }
}
