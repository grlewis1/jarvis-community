package dev.jarvis.wear

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * The wrist's approval alert: the thing that makes a sleeping watch useful.
 *
 * The phone pushes `/jarvis/state` the moment the hub announces a proposal; [WristListenerService]
 * parses it, caches it with [WristState.remember] so the cards paint on the first frame, and this
 * object raises one HIGH-importance Wear notification when there is a pending approval. A tap opens
 * [MainActivity] onto those cached cards.
 *
 * Rules that keep it from becoming noise:
 *  - one alert per approval id (the id is remembered until the approval resolves), so the phone's
 *    burst of pushes and the watch's own 15 s sync cannot post the same decision twice
 *  - when the hub routes the approval to the browser (`route == "browser"`) the state is cached but
 *    nothing wakes the wrist: the desk popup is the surface that should answer it
 *  - when the app is in front the cards are already on screen, so no notification is posted and any
 *    stale one is cancelled
 *  - an "offline" push changes nothing: a hub that could not be reached must not silently wipe a
 *    decision the wrist already knows about
 */
object WristAlerts {

    const val CHANNEL_APPROVALS = "jarvis.approvals"
    private const val CHANNEL_NAME = "JARVIS approvals"
    private const val TAG = "WristAlerts"
    private const val NOTIFICATION_ID = 71
    private const val PREFS = "jarvis_watch_alerts"
    private const val KEY_ALERTED = "alerted_approval_id"

    /**
     * True while a JARVIS screen is in front. The listener suppresses the notification then: the
     * same decision as a card on the face and a notification over it would be two of the same thing.
     */
    @Volatile
    var appVisible: Boolean = false

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_APPROVALS) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_APPROVALS,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Approvals waiting for an answer on the wrist"
                enableVibration(true)
                // Three pulses: recognisable on a wrist without being a phone-style ring.
                vibrationPattern = longArrayOf(0, 150, 100, 260, 100, 260)
                enableLights(true)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            }
        )
    }

    /**
     * Called for every `/jarvis/state` the phone pushes, in front or not. Always caches; only
     * decides whether this is a new decision worth waking the wrist for.
     */
    fun onState(context: Context, raw: String, state: WristState) {
        // Cache first: whatever happens below, opening the app must show these cards.
        WristState.remember(context, raw)

        if (!state.ok) {
            // Hub unreachable. Keep the board (and any alert) the wrist already has.
            Log.i(TAG, "offline push; keeping the current alert")
            return
        }

        val approval = state.approval
        if (approval == null) {
            cancel(context)
            clearAlerted(context)
            return
        }

        if (state.route == "browser") {
            // Routed to the browser: the wrist may show it when open, but must not wake for it.
            Log.i(TAG, "approval ${approval.id} routed to browser; not waking the wrist")
            if (appVisible) cancel(context)
            return
        }

        if (appVisible) {
            // The user is looking at the cards already; don't post the same decision over them.
            cancel(context)
            return
        }

        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_ALERTED, null) == approval.id) {
            Log.i(TAG, "approval ${approval.id} already alerted; not re-posting")
            return
        }
        alert(context, approval, prefs)
    }

    /** Called when a JARVIS screen comes to the front: the decision is on the face now. */
    fun cancel(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context.applicationContext).cancel(NOTIFICATION_ID)
        }.onFailure { Log.w(TAG, "cancel failed: ${it.message}") }
    }

    private fun alert(context: Context, approval: WristApproval, prefs: android.content.SharedPreferences) {
        ensureChannel(context)
        prefs.edit().putString(KEY_ALERTED, approval.id).apply()

        // No extra: MainActivity paints the cached board on its first frame and then syncs. A tap
        // must land on the cards, not on an empty screen waiting for the phone.
        val open = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val content = PendingIntent.getActivity(
            context,
            approval.id.hashCode(),
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val text = approval.question.ifBlank { "Approve?" }
        val note = NotificationCompat.Builder(context, CHANNEL_APPROVALS)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle("APPROVAL")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(content)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            // A safety net only: the hub now pushes a resolution, and WristAlerts cancels on it.
            .setTimeoutAfter(45L * 60_000)
            .build()

        // Android 13+ needs POST_NOTIFICATIONS; without it notify() is a silent no-op, so say so
        // in the log rather than pretending the wrist was woken.
        if (!notificationsAllowed(context)) {
            Log.w(TAG, "cannot post the approval alert: notifications are not allowed on this watch")
            return
        }
        // The delivery callback may be the last thing this process does before it is frozen.
        // Use a screen wake lock, not a partial one: the point of this alert is that a sleeping
        // wrist lights up with the question. A timed acquire cannot leak past 10 s.
        val power = context.getSystemService(android.os.PowerManager::class.java)
        @Suppress("DEPRECATION")
        val wake = runCatching {
            power?.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "jarvis:approval:screen",
            )
        }.getOrNull()
        runCatching { wake?.acquire(10_000L) }
        try {
            runCatching {
                NotificationManagerCompat.from(context.applicationContext).notify(NOTIFICATION_ID, note)
                Log.i(TAG, "approval ${approval.id} posted: ${text.take(60)}")
            }.onFailure { Log.w(TAG, "post failed: ${it.message}") }
        } finally {
            runCatching { if (wake?.isHeld == true) wake.release() }
        }
    }

    private fun notificationsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    private fun clearAlerted(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_ALERTED).apply()
    }
}
