package dev.jarvis.terminal.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.jarvis.terminal.HubConfig
import dev.jarvis.terminal.MainActivity
import dev.jarvis.terminal.R
import dev.jarvis.terminal.llm.HubClient
import dev.jarvis.terminal.llm.HubNotifications
import dev.jarvis.terminal.voice.HubTts
import dev.jarvis.terminal.voice.VoiceSession
import dev.jarvis.terminal.wake.WakeWordDetector
import dev.jarvis.terminal.wear.WristPush
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps a live line to the hub and turns what arrives into notifications that survive:
 *
 *  - persistent while they carry an action, so a "restart frigate?" question cannot be swiped
 *    away before it is answered
 *  - one notification per thing (the hub's key collapses repeats), so a poll every 30 s does not
 *    stack a dozen copies
 *  - tapping opens the panel it belongs to; each action posts straight back to the hub
 *
 * A foreground service rather than WorkManager: 15 minutes is useless for a doorbell, and an
 * open SSE connection costs far less than waking the radio every poll.
 *
 * It also owns the microphone. Two modes, never at the same time:
 *
 *  - screen lit, app in the background: the old [WakeWordDetector]. On a detection the
 *    microphone is released and the app is asked to open and listen with `SpeechRecognizer`.
 *  - screen off and CHARGING with the pilot toggle on: [VoiceSession] holds one `AudioRecord`
 *    across wake → command → reply, so the phrase is heard with the screen dark. This is the
 *    only mode that can hear anything while the display is off, and it is off by default.
 *
 * Three rules keep that honest:
 *
 *  - it stays quiet while the activity is visible, because the activity runs its own microphone
 *  - the microphone type is added to the foreground service only when the app is actually in
 *    front (Android 14 forbids starting a microphone service from the background), so after a
 *    reboot the wake word comes back the first time the app is opened — until then this service
 *    logs that it is inert rather than pretending to listen
 *  - the foreground notification says "JARVIS is listening" for exactly as long as a microphone
 *    is open, whichever mode opened it
 */
class HubNotificationService : android.app.Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connection: Job? = null
    private var legacyWake: WakeWordDetector? = null
    private var voice: VoiceSession? = null
    private var screenOn = false
    private var charging = false
    private var lastMode: String? = null
    private var lastAudioModeOk = true
    private val main = Handler(Looper.getMainLooper())

    private val audioManager: AudioManager? by lazy { getSystemService(AudioManager::class.java) }
    private val battery: BatteryManager? by lazy { getSystemService(BatteryManager::class.java) }

    /** Chat turns from the screen-off voice path: same "main" session as the app, tagged for logs. */
    private val hubChat: HubClient by lazy {
        HubClient(
            chatUrls = HubConfig.chatUrls(this),
            audioUrls = HubConfig.hubUrls(this),
            token = HubConfig.token(this),
            clientName = "android-voice",
        )
    }

    // "kind: speak" records are the hub's spoken alerts: this service says one in the same voice
    // the app uses. The id set stops a reconnect from saying the same sentence twice.
    private val spokenIds = LinkedHashSet<String>()
    private val speech: HubTts by lazy {
        HubTts(
            baseUrls = HubConfig.hubUrls(this),
            token = HubConfig.token(this),
            onSpeechStart = {},
            onSpeechFinish = {},
            onSpeechError = { android.util.Log.w("JarvisNotify", "speak: $it") },
            onFallback = { text -> postSpokenFallback(text) },
        )
    }
    // Older releases do not gate microphone use on the service type; 14+ does, and it can only be
    // claimed while an activity is visible — which is why a fresh boot listens again only after the
    // app has been opened once.
    private var microphoneType = Build.VERSION.SDK_INT < 34

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    syncListening()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    syncListening()
                }
            }
        }
    }

    // Pilot C's trigger. ACTION_POWER_CONNECTED is only delivered to a registered receiver, which
    // is exactly what this is: the phone decides for itself whether it is charging.
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_POWER_CONNECTED -> {
                    charging = true
                    android.util.Log.i(TAG, "power connected")
                    syncListening()
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    charging = false
                    android.util.Log.i(TAG, "power disconnected")
                    syncListening()
                }
            }
        }
    }

    companion object {
        const val CHANNEL_ALERTS = "jarvis.alerts"
        const val CHANNEL_BACKGROUND = "jarvis.background"
        private const val FOREGROUND_ID = 41
        private const val HEARD_ID = 42
        private const val GROUP = "dev.jarvis.terminal.alerts"
        private const val TAG = "JarvisWake"

        @Volatile private var instance: HubNotificationService? = null
        @Volatile private var appVisible = false

        fun start(context: Context) {
            // Nothing to listen to until the user has connected a hub. The settings/pairing flow
            // calls reconnect() once the first URL and token are saved.
            if (!HubConfig.isConfigured(context)) return
            val intent = Intent(context, HubNotificationService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        /**
         * Stops the current service instance and starts a fresh one, so every client and the SSE
         * connection are rebuilt from the newly saved HubConfig values. The short delay lets the
         * old instance finish onDestroy first. If the hub was cleared this only stops the service.
         */
        fun reconnect(context: Context) {
            val app = context.applicationContext
            runCatching { app.stopService(Intent(app, HubNotificationService::class.java)) }
            Handler(Looper.getMainLooper()).postDelayed({
                if (HubConfig.isConfigured(app)) start(app)
            }, 500)
        }

        /**
         * The activity calls this from onStart/onStop. Visible means "the UI is running its own
         * microphone", so the service's goes quiet; it also means the microphone service type may
         * be claimed, which is only legal while the app is in front.
         */
        fun onVisibility(context: Context, visible: Boolean) {
            appVisible = visible
            instance?.let { service ->
                if (visible) service.claimMicrophone()
                service.syncListening()
            }
        }

        /** The pilot toggle changed in the settings sheet: apply it without waiting for a reboot. */
        fun onPolicyChanged(context: Context) {
            instance?.syncListening()
        }

        /** The activity is now listening or talking: drop the "I heard you" prompt. */
        fun clearHeard(context: Context) {
            NotificationManagerCompat.from(context).cancel(HEARD_ID)
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ALERTS, "JARVIS alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Proposals, post and anything that needs an answer"
                    enableVibration(true)
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_BACKGROUND, "JARVIS connection", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "The quiet row that keeps alerts flowing"
                    setShowBadge(false)
                }
            )
        }
    }

    /** Debug-only: lets adb provoke a detection so the background hand-off can be tested. */
    private val EXTRA_SIMULATE_WAKE = "simulateWake"

    /**
     * Charging truth, asked afresh: at startup, after every plug broadcast and on the 2 s tick.
     * `BatteryManager.isCharging` can read false on a fresh process that started after the cable
     * was already in (proven 2026-11-20: install while charging left the pilot inert), so fall
     * back to the sticky BATTERY_CHANGED intent.
     *
     * Status is the only truth. `EXTRA_PLUGGED` says a cable is present, not that charge is
     * flowing: a dead charger, an adaptive-charge pause and a suspended USB port all keep it
     * non-zero while the battery gains nothing. Counting that as charging is what kept the pilot
     * armed on battery all night (2026-11-21).
     */
    private fun currentlyCharging(): Boolean {
        if (battery?.isCharging == true) return true
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ServiceHeartbeat.schedule(this)
        ensureChannels(this)
        // dataSync only: this is also what a reboot start sees, and a microphone service may not be
        // started from the background. claimMicrophone() upgrades it when the app comes forward.
        foreground(foregroundTypes())
        screenOn = (getSystemService(PowerManager::class.java)?.isInteractive) == true
        charging = currentlyCharging()
        ContextCompat.registerReceiver(
            this, screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this, powerReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        connection = scope.launch { listen() }
        // The phone's own state tells us most of the story; a call or navigation taking the audio
        // route has no broadcast, so it is reconciled on a timer instead of guessed at.
        scope.launch {
            while (isActive) {
                delay(2_000)
                // Power truth is re-read, never remembered. A cable that stays in while charging
                // stops — adaptive-charge pause, battery full and idling, dead outlet, suspended
                // USB port — fires no ACTION_POWER_DISCONNECTED, and a stale `true` left the pilot
                // listening all night on battery (2026-11-21: 14 h armed on a phone that was not
                // charging). This tick is the only place that can notice.
                charging = currentlyCharging()
                syncListening()
            }
        }
        // The notification is the privacy indicator: it must change with the microphone, not
        // whenever someone remembers to update it.
        scope.launch {
            VoiceSession.phase.collect { main.post { refreshNotification() } }
        }
        // The activity's onStart can arrive before this service exists, in which case its
        // onVisibility(true) found no instance to tell. The service is started from the activity,
        // so if that flag is set we are visible right now and may claim the microphone type.
        if (appVisible) claimMicrophone()
        syncListening()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (connection?.isActive != true) connection = scope.launch { listen() }
        // Test hook: provoke a detection without a human voice, so the "app is not in front" path
        // can be exercised from adb (run-as, or the debug build).
        if (intent?.getBooleanExtra(EXTRA_SIMULATE_WAKE, false) == true) {
            android.util.Log.i(TAG, "simulated wake")
            onHeard()
        }
        return START_STICKY
    }

    private fun foregroundTypes(): Int =
        if (microphoneType) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        }

    private fun foreground(types: Int) {
        val note = backgroundNotification()
        try {
            ServiceCompat.startForeground(this, FOREGROUND_ID, note, types)
        } catch (e: Exception) {
            // dataSync had a 6-hour daily budget: when it ran out, every revival crashed the
            // process with ForegroundServiceStartNotAllowedException (2026-11-20). remoteMessaging
            // has no such budget; if the platform still refuses, stop quietly and let the
            // heartbeat try again rather than crash-looping in front of the user.
            android.util.Log.w(TAG, "cannot go foreground (type=$types): ${e.message}; stopping until the next heartbeat")
            stopSelf()
        }
    }

    private fun refreshNotification() {
        runCatching { foreground(foregroundTypes()) }
            .onFailure { android.util.Log.w(TAG, "could not update the foreground notification: ${it.message}") }
    }

    /** Add the microphone type while the app is in front; harmless to repeat. */
    private fun claimMicrophone() {
        if (Build.VERSION.SDK_INT < 34) {
            microphoneType = true
            return
        }
        if (!hasMicrophone()) return
        runCatching {
            foreground(ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            microphoneType = true
        }.onFailure { android.util.Log.w(TAG, "could not claim microphone type: ${it.message}") }
    }

    private fun hasMicrophone(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * The one place that decides whether a microphone should be open, and for what:
     *
     *   app visible            → the activity owns it, the service lets go
     *   pilot, charging, dark  → [VoiceSession] (pre-roll, screen off)
     *   screen lit, background → the old screen-on detector (unchanged behaviour)
     *   anything else          → no microphone
     *
     * Called from every receiver, from the activity's lifecycle and on a 2 s timer. It is
     * idempotent, and logs only when the mode actually changes.
     */
    private fun syncListening() {
        val pilot = HubConfig.wakeScreenOffWhileCharging(this)
        val micPermission = hasMicrophone()
        val canHoldMic = micPermission && microphoneType
        val audioMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        val audioModeOk = audioMode == AudioManager.MODE_NORMAL
        if (audioModeOk != lastAudioModeOk) {
            lastAudioModeOk = audioModeOk
            if (!audioModeOk) {
                android.util.Log.i(TAG, "released: audio mode $audioMode (call or navigation has the route)")
            } else {
                android.util.Log.i(TAG, "audio mode back to normal")
            }
        }

        val wantPilot = pilot && charging && !screenOn
        val reason: String
        val next: String
        when {
            appVisible -> {
                next = "app visible"
                reason = "the activity is listening"
            }
            !micPermission -> {
                next = "inert: no microphone permission"
                reason = next
            }
            wantPilot && !canHoldMic -> {
                next = "inert: microphone type not held"
                reason = "open the app once after boot before the screen-off pilot can listen"
            }
            wantPilot && !audioModeOk -> {
                next = "inert: audio mode $audioMode"
                reason = "a call or navigation has the microphone"
            }
            wantPilot -> {
                next = "pilot: screen off + charging"
                reason = ""
            }
            screenOn && canHoldMic && audioModeOk -> {
                next = "screen on"
                reason = ""
            }
            else -> {
                next = when {
                    !screenOn && pilot && !charging -> "idle: pilot waits for power"
                    !screenOn -> "idle: screen off"
                    else -> "idle"
                }
                reason = ""
            }
        }

        if (next != lastMode) {
            lastMode = next
            android.util.Log.i(
                TAG,
                "mode -> $next (pilot=$pilot charging=$charging screenOn=$screenOn " +
                    "micType=$microphoneType audioMode=$audioMode)",
            )
            if (next.startsWith("inert")) android.util.Log.w(TAG, "listening inert: $reason")
        }

        when {
            appVisible -> {
                stopVoice("the activity is listening")
                stopLegacy()
            }
            next.startsWith("pilot:") -> {
                stopLegacy()
                startVoice()
            }
            next == "screen on" -> {
                stopVoice("screen on (activity takes over)")
                startLegacy()
            }
            else -> {
                stopVoice("policy inactive: $next")
                stopLegacy()
            }
        }
    }

    private fun startLegacy() {
        if (legacyWake?.isRunning == true) return
        val detector = legacyWake ?: WakeWordDetector(this, onWake = { onHeard() }).also { legacyWake = it }
        android.util.Log.i(TAG, "armed: screen-on detector (app in background)")
        detector.start()
        refreshNotification()
    }

    private fun stopLegacy() {
        if (legacyWake?.isRunning != true) return
        legacyWake?.stop()
        android.util.Log.i(TAG, "released: screen-on detector")
        refreshNotification()
    }

    private fun startVoice() {
        if (voice?.micOpen == true) return
        val session = voice ?: VoiceSession(
            context = this,
            chat = { transcript -> hubChat.chat(transcript) },
            onSttFailed = {
                android.util.Log.w(TAG, "stt unavailable; falling back to the in-app recogniser")
                openForWake()
            },
            onNotice = { title, text -> postNotice(title, text) },
        ).also { voice = it }
        // The session logs "armed:" itself once the AudioRecord is actually open; this only sets
        // the attempt going, and the policy re-tries every couple of seconds while it is wanted.
        session.start()
        refreshNotification()
    }

    private fun stopVoice(reason: String) {
        val session = voice ?: return
        if (!session.micOpen && session.phaseNow == VoiceSession.Phase.IDLE) return
        session.stop(reason)
        refreshNotification()
    }

    private fun openForWake() {
        openApp { putExtra(MainActivity.EXTRA_WAKE, true) }
    }

    /**
     * Opening the app from a service is restricted; the settings sheet's overlay permission is
     * the one user-grantable exemption. When it fails the notification is the honest fallback.
     */
    private fun openApp(configure: Intent.() -> Unit) {
        main.post {
            val open = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                configure()
            }
            runCatching { startActivity(open) }
                .onFailure { android.util.Log.w(TAG, "could not open the app: ${it.message}") }
        }
    }

    /**
     * Called on the screen-on detector's worker after the microphone is released. The app may not
     * be visible, so ask for it and leave a notification behind in case the system blocks the
     * launch (background activity starts are restricted); the notification is the honest fallback,
     * not the plan.
     */
    private fun onHeard() {
        android.util.Log.i(TAG, "wake word heard with the app in the background")
        scope.launch(Dispatchers.Main) {
            clearHeard(this@HubNotificationService)
            postHeard()
            openForWake()
            // If the launch was blocked nothing happened; listen again so the next attempt is heard.
            delay(9_000)
            syncListening()
        }
    }

    private fun postHeard() {
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_WAKE, true)
        }
        val content = PendingIntent.getActivity(
            this, HEARD_ID, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val note = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle("JARVIS heard you")
            .setContentText("Tap to talk")
            .setContentIntent(content)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        NotificationManagerCompat.from(this).notify(HEARD_ID, note)
    }

    /** Words that could not be spoken (or answered) still have to reach the person. */
    private fun postNotice(title: String, text: String) {
        ensureChannels(this)
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val content = PendingIntent.getActivity(
            this, text.hashCode(), open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val note = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(content)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(this).notify((title + text).hashCode(), note)
    }

    /**
     * A foreground service needs a notification of its own, and while a microphone is open it is
     * also the privacy indicator: the title says "JARVIS is listening" only for exactly as long
     * as one is.
     */
    private fun backgroundNotification(): Notification {
        val phase = VoiceSession.phase.value
        val voiceOpen = voice?.micOpen == true
        val legacy = legacyWake?.isRunning == true
        val listening = voiceOpen || legacy
        val title = if (listening) "JARVIS is listening" else "JARVIS is listening for alerts"
        val text = when {
            voiceOpen -> when (phase) {
                VoiceSession.Phase.ARMED -> "Microphone open · screen off, charging"
                VoiceSession.Phase.HEARD -> "Heard you · microphone open"
                VoiceSession.Phase.LISTENING -> "Listening for the command · microphone open"
                VoiceSession.Phase.THINKING -> "Thinking · microphone still open"
                VoiceSession.Phase.SPEAKING -> "Speaking · microphone still open"
                VoiceSession.Phase.IDLE -> "Microphone open"
            }
            legacy -> "Screen on · app in the background"
            else -> "Microphone closed · alerts only"
        }
        return NotificationCompat.Builder(this, CHANNEL_BACKGROUND)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private suspend fun listen() {
        while (scope.isActive) {
            if (!HubConfig.isConfigured(this)) {
                delay(15_000)
                continue
            }
            try {
                android.util.Log.i("JarvisNotify", "connecting to hub")
                HubNotifications.stream(this) { item ->
                    scope.launch(Dispatchers.Main) { show(item) }
                }
            } catch (e: Exception) {
                android.util.Log.w("JarvisNotify", "stream ended: " + e.message, e)
            }
            delay(15_000)
        }
    }

    /** If the hub TTS cannot be reached, the sentence still has to land: a normal alert. */
    private fun postSpokenFallback(text: String) {
        ensureChannels(this)
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val content = PendingIntent.getActivity(
            this, text.hashCode(), open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val note = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle("JARVIS · spoken")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(content)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        NotificationManagerCompat.from(this).notify(text.hashCode(), note)
    }

    private fun show(item: HubNotifications.Item) {
        android.util.Log.i("JarvisNotify", "post " + item.id + " title=" + item.title + " text=" + item.message.take(40) + " actions=" + item.actions.size)
        // The wrist is asleep between 15 s polls, and an approval the hub just announced has to
        // reach it now. Only the decision notifications trigger a push: waking the watch for every
        // agent progress note would be battery for no decision. (A proposal is the hub's "may I?";
        // `open == "proposals"` catches the same thing if a release renames the kind. A coded task
        // now announces itself as kind "approval", and a resolution as "approval-result" so the
        // wrist can cancel an alert that was answered elsewhere.)
        if (item.kind == "proposal" || item.kind == "approval" || item.kind == "approval-result" || item.open == "proposals") {
            WristPush.request(this, "hub ${item.kind}")
        }
        // A resolution is delivery-only: the wrist needs the new state, the phone does not need a
        // second card saying the thing it already showed is over.
        if (item.kind == "approval-result") return
        // Away-from-home speech: the hub already decided the Echo cannot do it, so the phone is
        // the mouth. Speak the words instead of showing a notification, unless the hub TTS route
        // is not configured on this build (then the text still has to reach the user).
        if (item.kind == "speak") {
            if (!spokenIds.add(item.id)) return
            while (spokenIds.size > 64) spokenIds.remove(spokenIds.first())
            if (speech.isConfigured) {
                speech.speak(item.message)
                return
            }
        }
        // The agent cards are the HUD's own components now. While the app is in front they are drawn
        // there and this would be the same card twice — one styled, one by the system.
        if (item.kind == "agent") {
            JarvisCards.upsert(item)
            if (appVisible) return
        }
        ensureChannels(this)
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (item.open != null) putExtra(MainActivity.EXTRA_OPEN, item.open)
        }
        val content = PendingIntent.getActivity(
            this, item.id.hashCode(), open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_jarvis)
            .setContentTitle(item.title)
            .setContentText(item.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(item.message))
            .setContentIntent(content)
            .setAutoCancel(true)
            .setGroup(GROUP)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)

        // Anything with buttons is persistent: a question you cannot see is a question you
        // cannot answer, and swiping it away used to lose the proposal entirely.
        builder.setOngoing(item.actions.isNotEmpty())
        builder.setOnlyAlertOnce(false)

        item.actions.forEach { action ->
            val intent = Intent(this, NotificationActionReceiver::class.java).apply {
                this.action = NotificationActionReceiver.ACTION_RUN
                putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION, item.id)
                putExtra(NotificationActionReceiver.EXTRA_ACTION, action.id)
            }
            val pending = PendingIntent.getBroadcast(
                this, (item.id + action.id).hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, action.label, pending)
        }

        NotificationManagerCompat.from(this).notify(item.id.hashCode(), builder.build())
    }

    override fun onDestroy() {
        instance = null
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { unregisterReceiver(powerReceiver) }
        // Release the microphone first, then the models: the notification says nothing is
        // listening after this point and it must be true.
        voice?.close()
        voice = null
        legacyWake?.close()
        legacyWake = null
        connection?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}

/**
 * Runs the button: POST the action to the hub, then clear the notification. Kept separate from
 * the service so it works even if the service has been killed.
 */
class NotificationActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_RUN = "dev.jarvis.terminal.NOTIFICATION_ACTION"
        const val EXTRA_NOTIFICATION = "notification"
        const val EXTRA_ACTION = "action"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_NOTIFICATION) ?: return
        val action = intent.getStringExtra(EXTRA_ACTION) ?: return
        val pending = goAsync()
        Thread {
            var outcome = HubNotifications.Outcome(false, "No answer from the hub.")
            try {
                outcome = kotlinx.coroutines.runBlocking { HubNotifications.runAction(context, id, action) }
            } catch (e: Exception) {
                outcome = HubNotifications.Outcome(false, e.message ?: "Action failed.")
            } finally {
                NotificationManagerCompat.from(context).cancel(id.hashCode())
                // The decision was answered on the phone: the wrist must stop offering it.
                WristPush.request(context, "answered on the phone")
                tell(context, outcome)
                pending.finish()
            }
        }.start()
    }

    /** Answer the button out loud: a tap that changes nothing must say why. */
    private fun tell(context: Context, outcome: HubNotifications.Outcome) {
        HubNotificationService.ensureChannels(context)
        val builder = NotificationCompat.Builder(context, HubNotificationService.CHANNEL_ALERTS)
            .setSmallIcon(dev.jarvis.terminal.R.drawable.ic_stat_jarvis)
            .setContentTitle(if (outcome.ok) "Done" else "That did not go through")
            .setContentText(outcome.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(outcome.text))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        val open = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        builder.setContentIntent(
            PendingIntent.getActivity(
                context, 9871, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        NotificationManagerCompat.from(context).notify(9871, builder.build())
    }
}
