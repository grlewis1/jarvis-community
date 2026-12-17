package dev.jarvis.terminal.notify

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

/**
 * A dead notification service is a silent failure: the phone still looks fine, but nothing reaches
 * the watch or the alert card. During round 4 testing the service was found killed with no push
 * path left, so this alarm is the cheap safety net — every 15 minutes it checks that the service is
 * running and starts it if Android has taken it away. START_STICKY and the boot receiver cover the
 * normal cases; this covers the "swiped away / low memory" ones.
 */
object ServiceHeartbeat {

    private const val TAG = "JarvisHeartbeat"
    private const val ACTION = "dev.jarvis.terminal.SERVICE_HEARTBEAT"
    private const val INTERVAL_MS = 15L * 60_000
    private const val REQUEST = 7101

    fun schedule(context: Context) {
        val app = context.applicationContext
        val alarm = app.getSystemService(AlarmManager::class.java) ?: return
        val pending = PendingIntent.getBroadcast(
            app,
            REQUEST,
            Intent(app, ServiceHeartbeatReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            alarm.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + INTERVAL_MS,
                INTERVAL_MS,
                pending,
            )
        }.onFailure { Log.w(TAG, "could not schedule the heartbeat: ${it.message}") }
    }
}

class ServiceHeartbeatReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Log.i("JarvisHeartbeat", "heartbeat: ensuring the notification service is running")
        runCatching { HubNotificationService.start(context) }
            .onFailure { Log.w("JarvisHeartbeat", "heartbeat could not start the service: ${it.message}") }
        ServiceHeartbeat.schedule(context)
    }
}
