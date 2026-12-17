package dev.jarvis.terminal.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Start the notification service at boot, and again after the app itself is updated.
 *
 * The second case matters because the way this app gets installed is `adb install -r` from the
 * workspace: a package update force-stops the process and clears its alarms, so without this the
 * phone keeps running (the watch relay binds it) while the alert stream is silently gone until
 * somebody opens the app. That is exactly how "no alerts in the app" started at 19:26 today.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val boot = intent.action == Intent.ACTION_BOOT_COMPLETED
        val updated = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!boot && !updated) return
        try {
            HubNotificationService.start(context)
        } catch (_: Exception) {
            // Android may refuse a foreground start from boot on some ROMs; the app starts it
            // on next open regardless.
        }
        // Even if the immediate start was refused, the heartbeat retries every 15 minutes.
        ServiceHeartbeat.schedule(context)
    }
}
