package dev.jarvis.terminal

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.jarvis.terminal.llm.AgentTask
import dev.jarvis.terminal.llm.AppUpdate
import dev.jarvis.terminal.llm.AppUpdater
import dev.jarvis.terminal.llm.CancelResult
import dev.jarvis.terminal.llm.ChatMeta
import dev.jarvis.terminal.llm.ChatTool
import dev.jarvis.terminal.llm.HubClient
import dev.jarvis.terminal.llm.HubNotifications
import dev.jarvis.terminal.llm.HubPanels
import dev.jarvis.terminal.notify.HubNotificationService
import dev.jarvis.terminal.notify.JarvisCards
import dev.jarvis.terminal.llm.Role
import dev.jarvis.terminal.voice.HubTts
import dev.jarvis.terminal.voice.ListenMonitor
import dev.jarvis.terminal.voice.Mic
import dev.jarvis.terminal.voice.Speaker
import dev.jarvis.terminal.voice.VoiceSession
import dev.jarvis.terminal.wake.WakeWordDetector
import dev.jarvis.terminal.wear.WristPush
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

/** Which part of the conversation loop JARVIS is in. */
enum class JarvisState { STANDBY, LISTENING, THINKING, SPEAKING }

/** Single source of truth for HUD colour and type. */
object Hud {
    val Background = Color(0xFF04070A)
    val Panel = Color(0xFF0A1218)
    val Cyan = Color(0xFF3FE0FF)
    val Text = Color(0xFFCFEAF2)
    val Dim = Color(0xFF35606C)
    val Warn = Color(0xFFFF8A65)
    val Mono = FontFamily.Monospace
    val Body = FontFamily.Default
}

class MainActivity : ComponentActivity() {

    companion object {
        /** Which panel a notification wants opened: brief, todo, post, actions, proposals. */
        const val EXTRA_OPEN = "open"
        /** The service heard the wake word and wants the orb listening straight away. */
        const val EXTRA_WAKE = "wake"
    }

    /** Panel target from a notification extra or an external jarvis://open/<panel> link. */
    private fun openTargetFrom(intent: Intent?): String? {
        intent ?: return null
        intent.getStringExtra(EXTRA_OPEN)?.let { return it }
        val data = intent.data ?: return null
        if (data.scheme != "jarvis" || data.host != "open") return null
        return data.lastPathSegment
    }

    /** `jarvis://pair?url=<hub>&code=<code>` from the hub's pairing QR/link. */
    private fun pairRequestFrom(intent: Intent?): PairRequest? {
        val data = intent?.data ?: return null
        if (data.scheme != "jarvis" || data.host != "pair") return null
        return PairRequest(
            url = data.getQueryParameter("url").orEmpty(),
            code = data.getQueryParameter("code").orEmpty(),
        )
    }

    private val openRequest = MutableStateFlow<String?>(null)
    private val wakeRequest = MutableStateFlow(false)
    private val pairRequest = MutableStateFlow<PairRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Waking the phone with a voice is the point: the screen comes up and the app shows over
        // the keyguard. The device stays locked — this shows the conversation, it does not unlock
        // anything.
        setShowWhenLocked(true)
        setTurnScreenOn(true)        // Keep the screen awake while JARVIS is on screen: the reply, the cards and the orb are the
        // thing being watched, and a phone that dims mid-answer is unusable. The flag only holds
        // while this window is visible, so it cannot keep the phone awake from the background.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        openRequest.value = openTargetFrom(intent)
        wakeRequest.value = intent?.getBooleanExtra(EXTRA_WAKE, false) == true
        pairRequest.value = pairRequestFrom(intent)
        setContent {
            JarvisApp(viewModel(), openRequest, wakeRequest, pairRequest)
        }
    }

    // A notification tapped while the app is already open still switches panel.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openRequest.value = openTargetFrom(intent)
        if (intent.getBooleanExtra(EXTRA_WAKE, false)) wakeRequest.value = true
        pairRequestFrom(intent)?.let { pairRequest.value = it }
    }

    override fun onStart() {
        super.onStart()
        // Tells the service to hand the microphone over: from here the UI runs its own detector.
        HubNotificationService.onVisibility(this, true)
    }

    override fun onStop() {
        // Home screen, another app, or the screen locking — the service takes the microphone from
        // here, which is what keeps the wake word alive when this activity is not.
        HubNotificationService.onVisibility(this, false)
        super.onStop()
    }
}

private fun hasMic(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

/** A pairing link waiting to be exchanged. */
data class PairRequest(val url: String, val code: String)

private data class PairDialogState(
    val title: String,
    val message: String,
    val busy: Boolean,
    val ok: Boolean,
)

@Composable
fun JarvisApp(
    vm: JarvisViewModel,
    openRequest: MutableStateFlow<String?>,
    wakeRequest: MutableStateFlow<Boolean>,
    pairRequest: MutableStateFlow<PairRequest?>,
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val listState = rememberLazyListState()
    // The hub's agent cards: one live job, and the pause switch. Drawn by the HUD below, while the
    // service keeps the system notification for when the app is not in front.
    val cards by JarvisCards.items.collectAsStateWithLifecycle()
    // What the foreground service's microphone is doing. Usually IDLE while this screen is up
    // (the activity owns the microphone then), but a pipeline can still be finishing when the
    // screen is woken, and the HUD should say which part of the loop it is in.
    val servicePhase by VoiceSession.phase.collectAsStateWithLifecycle()

    var draft by remember { mutableStateOf("") }
    var micGranted by remember { mutableStateOf(hasMic(context)) }
    var showSettings by remember { mutableStateOf(false) }
    var configTick by remember { mutableStateOf(0) }
    var pairDialog by remember { mutableStateOf<PairDialogState?>(null) }
    var micLevel by remember { mutableStateOf(0f) }
    val configured = remember(configTick) { HubConfig.isConfigured(context) }

    // Panels: the two HUD tables that survive a phone screen, plus the strip. Rebuilt whenever
    // the connection settings change so they always use the current URL and token.
    val panels = remember(configTick) {
        HubPanels(
            baseUrls = HubConfig.hubUrls(context),
            token = HubConfig.token(context),
        )
    }
    var sheet by remember { mutableStateOf<PanelKind?>(null) }
    var brief by remember { mutableStateOf<HubPanels.Brief?>(null) }
    var todo by remember { mutableStateOf<List<HubPanels.TodoRow>>(emptyList()) }
    var panelError by remember { mutableStateOf<String?>(null) }
    var house by remember { mutableStateOf<HubPanels.House?>(null) }
    var parcels by remember { mutableStateOf<HubPanels.Parcels?>(null) }
    var actions by remember { mutableStateOf<List<HubPanels.ActionRow>>(emptyList()) }
    var proposals by remember { mutableStateOf<List<HubPanels.Proposal>>(emptyList()) }
    // 2026-12-14 UI round: the lanes (MODEL CONTROL + the chat context window), the journal board
    // and its live log. Read-only hub views; the phone never loads, unloads or switches a model.
    var lanes by remember { mutableStateOf<HubPanels.LanesSnapshot?>(null) }
    var board by remember { mutableStateOf<HubPanels.ActivityBoard?>(null) }
    var liveFeed by remember { mutableStateOf<HubPanels.ActivityLive?>(null) }

    // First run (or a cleared connection): open the setup sheet immediately. A pairing link in
    // the launch intent takes precedence and produces its own success/failure dialog.
    LaunchedEffect(Unit) {
        if (!HubConfig.isConfigured(context) && pairRequest.value == null) showSettings = true
    }

    LaunchedEffect(configTick) {
        house = null
        lanes = null
        if (!HubConfig.isConfigured(context)) return@LaunchedEffect
        runCatching { house = panels.house() }
        // The chat stats need the chat lane's context window; fetch it once for the transcript.
        runCatching { lanes = panels.lanes() }
    }

    LaunchedEffect(sheet, configTick) {
        val kind = sheet ?: return@LaunchedEffect
        panelError = null
        runCatching {
            when (kind) {
                PanelKind.BRIEF -> brief = panels.brief()
                PanelKind.TODO -> todo = panels.todo()
                PanelKind.POST -> parcels = panels.parcels()
                PanelKind.ACTIONS -> actions = panels.actions(20)
                PanelKind.PROPOSALS -> proposals = panels.proposals()
                PanelKind.MODELS -> lanes = panels.lanes()
                PanelKind.TASKS -> {
                    board = panels.activityBoard()
                    liveFeed = panels.activityLive(40)
                }
            }
        }.onFailure { panelError = it.message ?: "Panels need the hub on this network." }
    }

    // True only while audio is actually coming out of the speaker. `ui.status` cannot be used for
    // this: the view model flips to STANDBY as soon as the reply *text* finishes, seconds before the
    // last sentence has been spoken. The follow-up mic window used to arm off that flip, heard
    // JARVIS's own voice and cut the reply (the "one word, then silence" bug of 2026-12-03).
    var audioPlaying by remember { mutableStateOf(false) }

    val speaker = remember {
        Speaker(
            context = context,
            onSpeechStart = { audioPlaying = true; vm.setStatus(JarvisState.SPEAKING) },
            onSpeechFinish = { audioPlaying = false; vm.setStatus(JarvisState.STANDBY) },
            onSpeechError = { audioPlaying = false; vm.reportError(it) },
        )
    }

    // Speech via the hub, with the system engine as a local fallback when the hub cannot be
    // reached. Rebuilt when the connection settings change.
    val hubTts = remember(configTick) {
        HubTts(
            baseUrls = HubConfig.hubUrls(context),
            token = HubConfig.token(context),
            onSpeechStart = { audioPlaying = true; vm.setStatus(JarvisState.SPEAKING) },
            onSpeechFinish = { audioPlaying = false; vm.setStatus(JarvisState.STANDBY) },
            onSpeechError = { audioPlaying = false; vm.reportError(it) },
            onFallback = { text -> speaker.speak(text) },
        )
    }

    val mic = remember {
        Mic(
            context = context,
            onPartial = { vm.setPartial(it) },
            onResult = { vm.send(it) },
            onError = { vm.reportError(it) },
            onEnd = {
                micLevel = 0f
                if (vm.ui.value.status == JarvisState.LISTENING) vm.setStatus(JarvisState.STANDBY)
            },
            onLevel = { micLevel = it },
        )
    }

    LaunchedEffect(hubTts) {
        vm.onReplyComplete = { speech ->
            when {
                // "" means the sentences were already spoken as they arrived.
                // STANDBY is set by onSpeechFinish when the last sentence has actually played;
                // setting it here would claim the reply is over while it is still being spoken.
                speech.isBlank() -> hubTts.endStreaming()
                hubTts.isConfigured -> hubTts.speak(speech)
                else -> speaker.speak(speech)
            }
        }
        // Sentence-by-sentence speech: the first full stop starts the voice.
        vm.onSentence = { sentence ->
            if (hubTts.isConfigured) hubTts.enqueue(sentence) else speaker.speak(sentence)
        }
    }

    DisposableEffect(hubTts) {
        onDispose { hubTts.shutdown() }
    }

    DisposableEffect(Unit) {
        onDispose {
            mic.destroy()
            speaker.shutdown()
        }
    }

    fun applyConnectionConfig() {
        vm.reloadConfig()
        HubNotificationService.reconnect(context)
        configTick += 1
    }

    // A jarvis://pair link is exchanged once. The result is shown plainly, and on success the
    // token is stored and every client is rebuilt without waiting for a relaunch.
    val pairNow by pairRequest.collectAsStateWithLifecycle()
    LaunchedEffect(pairNow) {
        val request = pairNow ?: return@LaunchedEffect
        pairRequest.value = null
        showSettings = false
        pairDialog = PairDialogState("PAIRING", "Contacting the hub...", busy = true, ok = false)
        when (val result = HubPairing.exchange(request.url, request.code, "android/${BuildConfig.VERSION_NAME}")) {
            is HubPairing.Result.Success -> {
                HubConfig.savePairing(context, result.hubUrl, result.token)
                applyConnectionConfig()
                val who = result.assistantName.ifBlank { "your hub" }
                pairDialog = PairDialogState(
                    title = "PAIRED",
                    message = "Connected to $who.\n${result.hubUrl}\n\nYou can start talking now.",
                    busy = false,
                    ok = true,
                )
            }
            is HubPairing.Result.Failure -> {
                pairDialog = PairDialogState(
                    title = "PAIRING FAILED",
                    message = result.message,
                    busy = false,
                    ok = false,
                )
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        micGranted = granted
        if (!granted) vm.reportError("Microphone permission is required for voice.")
    }

    // Notifications are how the hub reaches the phone. Ask once, then keep the stream open.
    val scope = rememberCoroutineScope()

    // Both listeners below call back from a worker thread. SpeechRecognizer may only be created
    // and driven from the main thread — getting this wrong is a hard crash, not a warning.
    val main = remember { Handler(Looper.getMainLooper()) }
    val onMain: (() -> Unit) -> Unit = { block ->
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    // The one way into listening: the orb, barge-in and "the service heard the wake word" all land
    // here, so they cannot drift apart. Assigned below; the callbacks that use it only fire after
    // composition, by which time the lambda refers to the live state.
    var listenNow: () -> Unit = {}

    // "Hey Jarvis" while this screen is up. When the app is not in front the service listens
    // instead — see HubNotificationService.
    val wake = remember {
        WakeWordDetector(
            context = context,
            onWake = { onMain { listenNow() } },
        )
    }
    // Voice interrupt, part 2: the wake detector cannot hear a person over JARVIS at full
    // playback volume (proved on the phone, 2026-12-07: detection failed at 15/15, worked at
    // 6/15). While a reply is speaking, duck the media stream so "Hey Jarvis" wins; the orb
    // remains the primary interrupt. The original volume is restored when speech stops or
    // listening starts.
    val audioManager = remember { context.getSystemService(android.media.AudioManager::class.java) }
    val duckedVolume = remember { intArrayOf(-1) }
    fun duckSpeakingAudio() {
        if (duckedVolume[0] >= 0) return
        val max = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        val from = audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        duckedVolume[0] = from
        val to = maxOf(1, (max * 0.4f).toInt())
        audioManager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, to, 0)
        android.util.Log.i("JarvisVoice", "duck: media $from -> $to while speaking")
    }
    fun restoreSpeakingAudio() {
        if (duckedVolume[0] < 0) return
        audioManager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, duckedVolume[0], 0)
        android.util.Log.i("JarvisVoice", "restore: media -> ${duckedVolume[0]}")
        duckedVolume[0] = -1
    }

    // Barge-in: while JARVIS is talking, listen for a person talking over it. VOICE_COMMUNICATION
    // gives us the system's echo cancellation, so what crosses the threshold is usually human.
    val monitor = remember { ListenMonitor(
        context = context,
        onSpeech = {
            // The detector may still be holding the microphone; give it up before the recogniser
            // opens it, or the query starts with "recogniser busy".
            wake.stop()
            onMain { listenNow() }
        },
        onLevel = { micLevel = it }
    ) }

    listenNow = {
        wake.stop()
        hubTts.stop()
        speaker.stop()
        vm.stopSpeaking()
        // A new question cancels an answer that is still being generated; the same turn-scoped
        // stop as the orb tap, never the top-bar emergency STOP of the hub.
        vm.cancelReply()
        vm.setPartial("")
        vm.setStatus(JarvisState.LISTENING)
        mic.start()
    }

    // The service heard the wake word while the app was elsewhere: it opened this screen, so start
    // listening on arrival. The short delay lets the service release the microphone first, and the
    // flag is cleared last — clearing it first would recompose and cancel this very effect.
    val wakeNow by wakeRequest.collectAsStateWithLifecycle()
    LaunchedEffect(wakeNow) {
        if (!wakeNow) return@LaunchedEffect
        HubNotificationService.clearHeard(context)
        delay(250)
        if (micGranted) listenNow() else permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        wakeRequest.value = false
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var inFront by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> inFront = true
                Lifecycle.Event.ON_STOP -> inFront = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(inFront, micGranted, ui.status, audioPlaying) {
        // Wake-word interrupt: "Hey Jarvis" also cuts a spoken reply; the orb stays the primary
        // interrupt. The detector runs in STANDBY, THINKING and SPEAKING so it is already listening
        // by the time audio starts (stopping it at every phase change left it silent for a whole
        // reply on the first 0.5.8 build, 2026-12-07). It stops only while LISTENING, when the
        // recogniser owns the microphone, and when the app is not in front. Named trade-off: this
        // detector has no echo cancellation, so a reply that itself says "hey jarvis" can cut
        // itself. The phrase is rare in replies; the alternative (0.5.7) is no voice interrupt.
        val listening = ui.status == JarvisState.LISTENING
        val speaking = audioPlaying || ui.status == JarvisState.SPEAKING
        if (inFront && micGranted && !listening) {
            if (speaking) {
                duckSpeakingAudio()
                delay(400)
            } else {
                restoreSpeakingAudio()
            }
            wake.start()
        } else {
            restoreSpeakingAudio()
            wake.stop()
        }
    }

    DisposableEffect(Unit) { onDispose { restoreSpeakingAudio(); wake.close() } }

    // Armed while speaking and for four seconds after, so "…and what about the garage?" works
    // without reaching for the phone.
    LaunchedEffect(audioPlaying, ui.status) {
        // Deliberately NOT arming the mic while JARVIS is speaking. Opening a
        // VOICE_COMMUNICATION AudioRecord during playback drags Samsung's output through the
        // voice-call processing chain (AEC/NS), which turned clean speech audio into the "starts
        // well, then falls apart half way" distortion on 2026-12-03 — and the same mic heard
        // JARVIS's own voice and cut replies. The orb remains the interrupt; this effect only
        // provides the four-second "and what about the garage?" follow-up after the reply.
        monitor.disarm()
        if (!audioPlaying && ui.status == JarvisState.STANDBY && ui.turns.isNotEmpty()) {
            delay(4096)
            if (!audioPlaying && ui.status == JarvisState.STANDBY) monitor.arm()
        }
    }

    DisposableEffect(Unit) { onDispose { monitor.disarm() } }
    val notifyPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    val localNetPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(Unit) {
        // Android 17 gates LAN access behind ACCESS_LOCAL_NETWORK. Without the grant every hub
        // socket (notification stream, chat, TTS) times out on the local network although INTERNET
        // is granted; ask before the notification prompt so the stream works on first launch.
        if (android.os.Build.VERSION.SDK_INT >= 37 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            localNetPermission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        runCatching { HubNotificationService.start(context) }
        HubNotificationService.onVisibility(context, true)
    }

    // Deep link: a tapped notification names the panel it belongs to.
    val requested by openRequest.collectAsStateWithLifecycle()
    LaunchedEffect(requested) {
        val kind = when (requested?.lowercase()) {
            "brief" -> PanelKind.BRIEF
            "todo" -> PanelKind.TODO
            "post" -> PanelKind.POST
            "actions", "act" -> PanelKind.ACTIONS
            "proposals" -> PanelKind.PROPOSALS
            "models", "model" -> PanelKind.MODELS
            "tasks", "journal" -> PanelKind.TASKS
            else -> null
        }
        if (kind != null) sheet = kind
        openRequest.value = null
    }

    LaunchedEffect(ui.turns.size, ui.turns.lastOrNull()?.text?.length) {
        if (ui.turns.isNotEmpty()) {
            listState.animateScrollToItem(ui.turns.lastIndex)
        }
    }

    // The agent strip. Polled rather than streamed: the hub already pushes the live card as a
    // notification, and ten seconds is fast enough for a line that only changes when the job
    // moves on. Stopped while the app is in the background — nothing is showing it then.
    var agent by remember { mutableStateOf<AgentTask?>(null) }
    LaunchedEffect(inFront) {
        if (!inFront) return@LaunchedEffect
        while (true) {
            // A failed poll keeps the last line: the hub being briefly unreachable is not the
            // same thing as the job having finished.
            runCatching { vm.hub.agentLine() }.onSuccess { agent = it }
            delay(10_000)
        }
    }

    val stopAgent: () -> Unit = {
        agent?.let { job ->
            scope.launch {
                val result = runCatching { vm.hub.cancelTask(job.id) }.getOrDefault(CancelResult.FAILED)
                when (result) {
                    // "Already done" is the answer the person wanted: the line was a poll behind.
                    CancelResult.STOPPED, CancelResult.ALREADY_DONE -> agent = null
                    CancelResult.FAILED -> vm.reportError("Could not reach the hub to stop that job.")
                }
            }
        }
    }

    // A card's buttons are the hub's own notification actions, so Stop and Pause work exactly as
    // they do from the lock screen — the hub answers and re-emits the card, which updates in place.
    val runCardAction: (HubNotifications.Item, HubNotifications.Action) -> Unit = { card, action ->
        scope.launch {
            val outcome = HubNotifications.runAction(context, card.id, action.id)
            if (!outcome.ok) vm.reportError(outcome.text)
        }
    }
    // One live job has two surfaces (the strip and the card); while the card is up the strip would
    // be the same line twice.
    val liveCard = cards.any { it.title.contains("working", true) || it.title.contains("queued", true) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Hud.Background)
            .systemBarsPadding()
            .imePadding(),
    ) {
        Header(
            status = ui.status,
            brain = ui.brain,
            agent = if (liveCard) null else agent,
            servicePhase = servicePhase,
            onStop = stopAgent,
            onStopReply = { vm.cancelReply() },
            onLongPress = { showSettings = true },
            onSettings = { showSettings = true },
        )
        AgentHudCards(
            cards = cards,
            onAction = runCardAction,
            onDismiss = { JarvisCards.remove(it) },
        )

        HouseStrip(house = house, onOpen = { sheet = it })
        Spacer(Modifier.height(4.dp))

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectTapGestures {
                        hubTts.stop()
                        speaker.stop()
                        vm.stopSpeaking()
                    }
                },
        ) {
            if (ui.turns.isEmpty()) {
                IdleState(partial = ui.partial, status = ui.status)
            } else {
                Transcript(
                    turns = ui.turns,
                    partial = ui.partial,
                    listState = listState,
                    chatContextWindow = lanes?.chatContextWindow,
                )
            }
        }

        ui.error?.let { message ->
            ErrorBar(message = message, onDismiss = { vm.clearError() })
        }

        if (!configured) {
            SetupBar(onOpen = { showSettings = true })
        }

        InputBar(
            draft = draft,
            onDraftChange = { draft = it },
            onSend = {
                val text = draft
                draft = ""
                vm.send(text)
            },
        )

        // The orb is the control: hold to talk, tap to stop the reply.
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            VoiceOrb(
                status = ui.status,
                level = micLevel,
                modifier = Modifier.size(if (ui.turns.isEmpty()) 168.dp else 120.dp),
                onPressStart = {
                    if (!micGranted) {
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else if (ui.status != JarvisState.THINKING) {
                        listenNow()
                    }
                },
                onPressEnd = {
                    if (ui.status == JarvisState.LISTENING) mic.stop()
                },
                onTap = {
                    // Mid-answer: stop the generation. Otherwise: stop the speech.
                    if (ui.status == JarvisState.THINKING) {
                        vm.cancelReply()
                    } else {
                        hubTts.stop()
                        speaker.stop()
                        vm.stopSpeaking()
                    }
                },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = statusLabel(ui.status),
                color = orbAccent(ui.status),
                fontFamily = Hud.Mono,
                fontSize = 9.sp,
                letterSpacing = 2.sp,
            )
        }

        Spacer(Modifier.height(10.dp))
    }

    sheet?.let { kind ->
        PanelSheet(
            kind = kind,
            brief = brief,
            todo = todo,
            parcels = parcels,
            actions = actions,
            proposals = proposals,
            onAnswer = { proposal, accept ->
                scope.launch {
                    val ok = panels.answerProposal(proposal.id, accept)
                    panelError = if (ok) null else "Could not reach the hub to answer that."
                    proposals = runCatching { panels.proposals() }.getOrDefault(proposals)
                    // Answered here, so the wrist must stop offering the same decision.
                    WristPush.request(context, "answered in the app")
                    if (ok) sheet = null
                }
            },
            lanes = lanes,
            activity = board,
            live = liveFeed,
            onStopTask = { taskId ->
                scope.launch {
                    val outcome = runCatching { vm.hub.cancelTask(taskId) }
                        .getOrDefault(CancelResult.FAILED)
                    when (outcome) {
                        // "Already done" is a poll lag, not a failure; either way the row is stale.
                        CancelResult.STOPPED, CancelResult.ALREADY_DONE ->
                            board = runCatching { panels.activityBoard() }.getOrNull() ?: board
                        CancelResult.FAILED ->
                            vm.reportError("Could not reach the hub to stop that job.")
                    }
                }
            },
            onOpenPanel = { next -> sheet = next },
            error = panelError,
            onDismiss = { sheet = null },
        )
    }

    if (showSettings) {
        SettingsDialog(
            onDismiss = { showSettings = false },
            onSaved = { applyConnectionConfig() },
        )
    }

    pairDialog?.let { dialog ->
        PairingDialog(
            dialog = dialog,
            onDismiss = { pairDialog = null },
            onOpenSettings = {
                pairDialog = null
                showSettings = true
            },
        )
    }
}

@Composable
private fun SettingsDialog(onDismiss: () -> Unit, onSaved: () -> Unit) {
    val context = LocalContext.current
    val wasConfigured = remember { HubConfig.isConfigured(context) }
    var token by remember { mutableStateOf(HubConfig.token(context)) }
    var hub by remember { mutableStateOf(HubConfig.hubUrl(context)) }
    var alt by remember { mutableStateOf(HubConfig.hubUrlAlt(context)) }
    var error by remember { mutableStateOf<String?>(null) }
    var pilotOn by remember { mutableStateOf(HubConfig.wakeScreenOffWhileCharging(context)) }
    var hubInfo by remember { mutableStateOf("HUB · checking capabilities…") }
    LaunchedEffect(Unit) {
        if (!HubConfig.isConfigured(context)) {
            hubInfo = "HUB · not connected"
            return@LaunchedEffect
        }
        val client = HubClient(
            chatUrls = HubConfig.chatUrls(context),
            audioUrls = HubConfig.hubUrls(context),
            token = HubConfig.token(context),
            clientName = "android/${BuildConfig.VERSION_NAME}",
        )
        val caps = runCatching { client.capabilities() }.getOrNull()
        hubInfo = if (caps == null) "HUB · capabilities unavailable"
        else "HUB ${caps.hubVersion} · API ${caps.api} · ${caps.features.size} features"
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .background(Hud.Panel, RoundedCornerShape(14.dp))
                .padding(18.dp),
        ) {
            Text(
                text = if (wasConfigured) "HUB SETTINGS" else "SET UP JARVIS",
                color = Hud.Cyan,
                fontFamily = Hud.Mono,
                fontSize = 11.sp,
                letterSpacing = 2.sp,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (wasConfigured) {
                    "Saving reconnects the hub clients and restarts the alert service. " +
                        "You can reopen this from SETTINGS in the header."
                } else {
                    "Enter your hub address and access token to connect. The pairing link or QR " +
                        "from your hub fills these in automatically. HTTPS is recommended; HTTP " +
                        "is allowed for a hub on your local network."
                },
                color = Hud.Dim,
                fontFamily = Hud.Body,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(12.dp))

            Text(
                text = hubInfo,
                color = Hud.Dim,
                fontFamily = Hud.Mono,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
            )
            Spacer(Modifier.height(8.dp))
            SettingsField("HUB URL", hub) { hub = it }
            SettingsField("BACKUP HUB URL (OPTIONAL)", alt) { alt = it }
            TokenField(token) { token = it }
            error?.let { message ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = message,
                    color = Hud.Warn,
                    fontFamily = Hud.Body,
                    fontSize = 10.sp,
                )
            }

            // 2026-12-14: one-tap app updates from the hub. The check is public; the download is a
            // single file from the configured hub and Android's own installer does the install.
            Spacer(Modifier.height(14.dp))
            AppUpdateSection(context)

            Spacer(Modifier.height(12.dp))
            // Android will not let a background service raise an activity. This is the one
            // user-grantable exemption; without it the wake word still fires but leaves a
            // notification instead of opening the screen.
            val canOverlay = android.provider.Settings.canDrawOverlays(context)
            Text(
                text = if (canOverlay) "WAKE WORD CAN OPEN THE SCREEN" else "ALLOW JARVIS OVER OTHER APPS",
                color = if (canOverlay) Hud.Dim else Hud.Cyan,
                fontFamily = Hud.Mono,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
                modifier = Modifier.pointerInput(canOverlay) {
                    detectTapGestures {
                        if (!canOverlay) {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        android.net.Uri.parse("package:" + context.packageName),
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    }
                },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (canOverlay) {
                    "Hey Jarvis will open this screen from anywhere, including the lock screen."
                } else {
                    "Tap to grant. Needed so \"Hey Jarvis\" can raise this screen while the phone is locked."
                },
                color = Hud.Dim,
                fontFamily = Hud.Body,
                fontSize = 10.sp,
            )

            Spacer(Modifier.height(14.dp))
            Text(
                text = if (pilotOn) "SCREEN-OFF WAKE · ON (CHARGING)" else "SCREEN-OFF WAKE · OFF",
                color = if (pilotOn) Hud.Cyan else Hud.Dim,
                fontFamily = Hud.Mono,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
                modifier = Modifier.pointerInput(pilotOn) {
                    detectTapGestures {
                        pilotOn = !pilotOn
                        HubConfig.setWakeScreenOffWhileCharging(context, pilotOn)
                        HubNotificationService.onPolicyChanged(context)
                    }
                },
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "While the phone is charging, keep the microphone open for \"Hey Jarvis\" " +
                    "with the screen OFF and answer out loud without waking it. The notification " +
                    "says when the microphone is open; it only applies while charging.",
                color = Hud.Dim,
                fontFamily = Hud.Body,
                fontSize = 10.sp,
            )

            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Text(
                    text = "CANCEL",
                    color = Hud.Dim,
                    fontFamily = Hud.Mono,
                    fontSize = 11.sp,
                    modifier = Modifier.pointerInput(Unit) { detectTapGestures { onDismiss() } },
                )
                Spacer(Modifier.width(22.dp))
                Text(
                    text = "SAVE",
                    color = Hud.Cyan,
                    fontFamily = Hud.Mono,
                    fontSize = 11.sp,
                    modifier = Modifier.pointerInput(Unit) {
                        detectTapGestures {
                            val normalized = HubConfig.normalizeHubUrl(hub)
                            val normalizedAlt = if (alt.isBlank()) "" else HubConfig.normalizeHubUrl(alt)
                            error = when {
                                normalized == null ->
                                    "Enter a hub URL such as https://hub.example or http://hub.example:8099."
                                token.isBlank() ->
                                    "Enter the access token from your hub's Settings page."
                                alt.isNotBlank() && normalizedAlt == null ->
                                    "The backup hub URL is not a valid http(s) address."
                                else -> null
                            }
                            if (error == null) {
                                HubConfig.save(context, normalized!!, normalizedAlt ?: "", token)
                                onSaved()
                                onDismiss()
                            }
                        }
                    },
                )
            }
        }
    }
}

/**
 * APP UPDATE: check the hub's public update channel, download the signed APK and hand it to the
 * system installer. One tap for a normal update; REINSTALL is offered when the hub's build matches
 * the installed one, so a bad install can be repaired without a cable.
 *
 * Nothing is installed silently: Android's installer still asks, and the first time it asks the
 * user to allow installs from JARVIS. The download comes only from the configured hub.
 */
@Composable
private fun AppUpdateSection(context: android.content.Context) {
    val updater = remember { AppUpdater(context) }
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(true) }
    var latest by remember { mutableStateOf<AppUpdate?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }

    fun check() {
        scope.launch {
            checking = true
            error = null
            runCatching { updater.latest() }
                .onSuccess { latest = it }
                .onFailure { error = it.message ?: "update check failed" }
            checking = false
        }
    }

    LaunchedEffect(Unit) { check() }

    val available = latest?.let { it.versionCode > updater.currentVersionCode } == true
    val sizeMb = latest?.size?.takeIf { it > 0 }?.let { it / (1024.0 * 1024.0) }

    Text("APP UPDATE", color = Hud.Cyan, fontFamily = Hud.Mono, fontSize = 10.sp, letterSpacing = 1.6.sp)
    Spacer(Modifier.height(4.dp))
    val status = when {
        checking -> "CHECKING THE HUB..."
        error != null -> "UPDATE CHECK UNAVAILABLE - ${error!!.take(120)}"
        available -> "UPDATE AVAILABLE - v${latest!!.versionName}" + (sizeMb?.let { " (%.1f MB)".format(it) } ?: "")
        latest != null -> "UP TO DATE - v${updater.currentVersionName}"
        else -> "NO ANDROID BUILD PUBLISHED ON THE HUB"
    }
    Text(
        text = status,
        color = if (available) Hud.Warn else Hud.Dim,
        fontFamily = Hud.Mono,
        fontSize = 9.sp,
        lineHeight = 13.sp,
    )
    Spacer(Modifier.height(3.dp))
    Text(
        text = "INSTALLED v${updater.currentVersionName} (build ${updater.currentVersionCode})",
        color = Hud.Dim,
        fontFamily = Hud.Mono,
        fontSize = 8.sp,
        letterSpacing = 0.8.sp,
    )

    if (busy) {
        Spacer(Modifier.height(5.dp))
        Text("DOWNLOADING - $progress%", color = Hud.Cyan, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.sp)
    } else {
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            if (latest != null) {
                Text(
                    text = if (available) "INSTALL v${latest!!.versionName}" else "REINSTALL v${updater.currentVersionName}",
                    color = Hud.Cyan,
                    fontFamily = Hud.Mono,
                    fontSize = 10.sp,
                    letterSpacing = 1.2.sp,
                    modifier = Modifier.pointerInput(latest, checking) {
                        detectTapGestures {
                            val target = latest ?: return@detectTapGestures
                            if (!updater.canInstall()) {
                                updater.openInstallPermission()
                                error = "Allow installs from JARVIS, then tap again."
                                return@detectTapGestures
                            }
                            scope.launch {
                                busy = true
                                progress = 0
                                error = null
                                try {
                                    val file = updater.download(target) { progress = it }
                                    if (!updater.install(file)) error = "Could not open the installer."
                                } catch (t: Throwable) {
                                    error = t.message ?: "Update failed."
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    },
                )
            }
            Text(
                text = "CHECK",
                color = Hud.Dim,
                fontFamily = Hud.Mono,
                fontSize = 10.sp,
                letterSpacing = 1.2.sp,
                modifier = Modifier.pointerInput(checking) {
                    detectTapGestures { if (!checking && !busy) check() }
                },
            )
        }
    }
    val browserBase = updater.hubRoot
    if (browserBase != null) {
        Spacer(Modifier.height(3.dp))
        Text(
            text = "BROWSER: $browserBase/update",
            color = Hud.Dim,
            fontFamily = Hud.Mono,
            fontSize = 8.sp,
            modifier = Modifier.pointerInput(browserBase) {
                detectTapGestures {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, android.net.Uri.parse(browserBase + "/update"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            },
        )
    }
}

/**
 * The hub token, masked. The sheet used to print it in clear text, so a screenshot, a shoulder or
 * a screen recording leaked a credential that can drive the whole house. First 4 + last 4 is enough
 * to tell two tokens apart; REVEAL copies the real value to the clipboard (shown as COPIED) so it
 * can be pasted where it is needed without ever being legible on screen. EDIT replaces it, and
 * saving still goes through HubConfig.save unchanged.
 */
@Composable
private fun TokenField(value: String, onValueChange: (String) -> Unit) {
    val context = LocalContext.current
    var editing by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000)
            copied = false
        }
    }

    Text(
        text = "TOKEN",
        color = Hud.Dim,
        fontFamily = Hud.Mono,
        fontSize = 9.sp,
        letterSpacing = 1.sp,
    )
    Spacer(Modifier.height(3.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .background(Hud.Background, RoundedCornerShape(8.dp))
                .padding(10.dp),
        ) {
            if (editing) {
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    textStyle = TextStyle(color = Hud.Text, fontFamily = Hud.Mono, fontSize = 11.sp),
                    cursorBrush = SolidColor(Hud.Cyan),
                    // A token being replaced is still a secret: dots, not clear text.
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text(
                    text = maskToken(value),
                    color = Hud.Text,
                    fontFamily = Hud.Mono,
                    fontSize = 11.sp,
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text = when {
                copied -> "COPIED"
                editing -> "DONE"
                else -> "REVEAL"
            },
            color = Hud.Cyan,
            fontFamily = Hud.Mono,
            fontSize = 10.sp,
            letterSpacing = 1.sp,
            modifier = Modifier.pointerInput(value, editing, copied) {
                detectTapGestures {
                    when {
                        editing -> editing = false
                        else -> {
                            runCatching {
                                context.getSystemService(android.content.ClipboardManager::class.java)
                                    ?.setPrimaryClip(
                                        android.content.ClipData.newPlainText("JARVIS hub token", value),
                                    )
                            }
                            copied = true
                        }
                    }
                }
            },
        )
        if (!editing) {
            Spacer(Modifier.width(12.dp))
            Text(
                text = "EDIT",
                color = Hud.Dim,
                fontFamily = Hud.Mono,
                fontSize = 10.sp,
                letterSpacing = 1.sp,
                modifier = Modifier.pointerInput(Unit) { detectTapGestures { editing = true } },
            )
        }
    }
    Spacer(Modifier.height(10.dp))
}

/** `abcd…wxyz`: enough to recognise a token, not enough to use it. */
private fun maskToken(token: String): String = when {
    token.isBlank() -> "NOT SET"
    token.length <= 8 -> "•".repeat(token.length)
    else -> token.take(4) + "…" + token.takeLast(4)
}

@Composable
private fun SettingsField(label: String, value: String, onValueChange: (String) -> Unit) {
    Text(
        text = label,
        color = Hud.Dim,
        fontFamily = Hud.Mono,
        fontSize = 9.sp,
        letterSpacing = 1.sp,
    )
    Spacer(Modifier.height(3.dp))
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(Hud.Background, RoundedCornerShape(8.dp))
            .padding(10.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            textStyle = TextStyle(color = Hud.Text, fontFamily = Hud.Mono, fontSize = 11.sp),
            cursorBrush = SolidColor(Hud.Cyan),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Spacer(Modifier.height(10.dp))
}
@Composable
private fun Header(
    status: JarvisState,
    brain: String,
    agent: AgentTask? = null,
    servicePhase: VoiceSession.Phase = VoiceSession.Phase.IDLE,
    onStop: () -> Unit = {},
    onStopReply: () -> Unit = {},
    onLongPress: () -> Unit = {},
    onSettings: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 18.dp, start = 24.dp, end = 24.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                modifier = Modifier.pointerInput(Unit) { detectTapGestures(onLongPress = { onLongPress() }) },
                text = "J.A.R.V.I.S.",
                color = Hud.Cyan,
                fontFamily = Hud.Mono,
                fontWeight = FontWeight.Medium,
                fontSize = 17.sp,
                letterSpacing = 6.sp,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = if (brain.isBlank()) statusLabel(status) else "${statusLabel(status)} · $brain",
                color = Hud.Cyan.copy(alpha = 0.75f),
                fontFamily = Hud.Mono,
                fontSize = 10.sp,
                letterSpacing = 2.sp,
            )
        }
        Spacer(Modifier.height(4.dp))
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            // Visible entry point to setup; the title long-press still opens the same sheet.
            Text(
                text = "SETTINGS",
                color = Hud.Cyan.copy(alpha = 0.9f),
                fontFamily = Hud.Mono,
                fontSize = 9.sp,
                letterSpacing = 1.4.sp,
                modifier = Modifier
                    .pointerInput(Unit) { detectTapGestures { onSettings() } }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
            )
            Spacer(Modifier.width(8.dp))
            // Which build this is. The version and stamp identify the installed APK.
            Text(
                text = "v${BuildConfig.VERSION_NAME} · ${BuildConfig.BUILD_STAMP}",
                color = Hud.Dim,
                fontFamily = Hud.Mono,
                fontSize = 8.sp,
                letterSpacing = 1.2.sp,
            )
        }
        // The foreground service's microphone, when it is doing something this screen can see.
        // The same states the notification shows, in the HUD's own type.
        val serviceLine = when (servicePhase) {
            VoiceSession.Phase.ARMED -> "SERVICE MIC · ARMED · SCREEN OFF"
            VoiceSession.Phase.HEARD -> "SERVICE MIC · HEARD"
            VoiceSession.Phase.LISTENING -> "SERVICE MIC · LISTENING"
            VoiceSession.Phase.THINKING -> "SERVICE MIC · THINKING"
            VoiceSession.Phase.SPEAKING -> "SERVICE MIC · SPEAKING"
            VoiceSession.Phase.IDLE -> null
        }
        if (serviceLine != null) {
            Spacer(Modifier.height(4.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                Text(
                    text = serviceLine,
                    color = Hud.Cyan.copy(alpha = 0.85f),
                    fontFamily = Hud.Mono,
                    fontSize = 8.sp,
                    letterSpacing = 1.2.sp,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        // The agent lane, in one line: what it is doing, how long, and Stop. Absent when idle,
        // so the header is unchanged unless there is something to say.
        if (agent != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Hud.Cyan.copy(alpha = 0.05f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    // "+2" is the queue behind this job. It sits in the label, not beside the
                    // elapsed time, so it cannot be misread as "+2 minutes". The model comes from
                    // /api/jobs/progress, and is inferred there — "inferred" is left to the web HUD;
                    // on the phone the line is only a glance, not a source of truth.
                    text = buildString {
                        append("AGENT")
                        if (agent.waiting > 0) append(" +").append(agent.waiting)
                        if (!agent.model.isNullOrBlank()) append(" · ").append(agent.model)
                        append(" · ").append(agent.line)
                    },
                    color = Hud.Cyan.copy(alpha = 0.85f),
                    fontFamily = Hud.Mono,
                    fontSize = 10.sp,
                    letterSpacing = 1.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                // Fixed, so a long job line cannot ellipsize the answer to "how long?".
                if (agent.mins >= 1) {
                    Text(
                        text = "${agent.mins}m",
                        color = Hud.Cyan.copy(alpha = 0.6f),
                        fontFamily = Hud.Mono,
                        fontSize = 10.sp,
                        letterSpacing = 1.sp,
                    )
                    Spacer(Modifier.width(10.dp))
                }
                Text(
                    text = "STOP",
                    color = Hud.Warn,
                    fontFamily = Hud.Mono,
                    fontSize = 10.sp,
                    letterSpacing = 1.5.sp,
                    // Padding inside the tap area: the glyphs alone are a 13dp-tall target,
                    // and Stop is pressed in a hurry.
                    modifier = Modifier
                        .pointerInput(agent.id) { detectTapGestures { onStop() } }
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
        }
        // While a turn is being generated the orb tap and this line both mean "stop this answer".
        // The top-bar STOP on the web HUD is the emergency switch; this is only the turn.
        if (status == JarvisState.THINKING) {
            Spacer(Modifier.height(4.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text(
                    text = "STOP ANSWER",
                    color = Hud.Warn,
                    fontFamily = Hud.Mono,
                    fontSize = 9.sp,
                    letterSpacing = 1.6.sp,
                    modifier = Modifier
                        .pointerInput(Unit) { detectTapGestures { onStopReply() } }
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Hud.Cyan.copy(alpha = 0.14f)),
        )
    }
}

/**
 * The hub's two agent cards as HUD components: the live job (with Stop and Pause) and the pause
 * switch (with Resume). They are the same cards the lock screen shows, drawn in the app's own
 * type and colours instead of the system's — one card, whichever surface is in front.
 *
 * A finished job's card is a result to read, so it stays long enough to read and then goes: the
 * job itself belongs to the task lane, not to the screen.
 */
@Composable
private fun AgentHudCards(
    cards: List<HubNotifications.Item>,
    onAction: (HubNotifications.Item, HubNotifications.Action) -> Unit,
    onDismiss: (String) -> Unit,
) {
    cards.forEach { card ->
        // Three states persist: a job working, a job queued, the agent paused. Everything else is
        // an event ("done", "failed", "stopped", "resumed") — read it, then it goes.
        val persists = card.title.contains("working", true) || card.title.contains("queued", true) ||
            card.title.contains("paused", true)
        if (!persists) {
            LaunchedEffect(card.id) {
                delay(45_000)
                onDismiss(card.id)
            }
        }
        val live = persists
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 3.dp)
                .background(Hud.Panel, RoundedCornerShape(10.dp))
                .padding(start = 12.dp, end = 8.dp, top = 9.dp, bottom = 6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = card.title.removePrefix("JARVIS · ").uppercase(),
                    color = if (live) Hud.Cyan else Hud.Dim,
                    fontFamily = Hud.Mono,
                    fontSize = 9.sp,
                    letterSpacing = 2.sp,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "×",
                    color = Hud.Dim,
                    fontFamily = Hud.Mono,
                    fontSize = 13.sp,
                    modifier = Modifier
                        .pointerInput(card.id) { detectTapGestures { onDismiss(card.id) } }
                        .padding(horizontal = 4.dp),
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = card.message,
                color = Hud.Text,
                fontFamily = Hud.Body,
                fontSize = 12.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            if (card.actions.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Row {
                    card.actions.forEach { action ->
                        Text(
                            text = action.label.uppercase(),
                            // Resume is the safe way forward; Stop is the sharp one.
                            color = if (action.id == "resume") Hud.Cyan else Hud.Warn,
                            fontFamily = Hud.Mono,
                            fontSize = 9.sp,
                            letterSpacing = 1.5.sp,
                            modifier = Modifier
                                .pointerInput(card.id, action.id) { detectTapGestures { onAction(card, action) } }
                                .padding(end = 18.dp, top = 4.dp, bottom = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun IdleState(partial: String, status: JarvisState) {
    // No reactor here: the voice orb below is the one centrepiece. This is just the words
    // that are being heard, so the middle of the screen is quiet.
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.weight(1f))
        Text(
            text = partial.ifBlank { "STANDING BY" },
            color = if (partial.isBlank()) Hud.Dim else Hud.Cyan.copy(alpha = 0.9f),
            fontFamily = Hud.Mono,
            fontSize = if (partial.isBlank()) 11.sp else 16.sp,
            letterSpacing = if (partial.isBlank()) 3.sp else 1.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 32.dp),
        )
        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun Transcript(
    turns: List<Turn>,
    partial: String,
    listState: androidx.compose.foundation.lazy.LazyListState,
    chatContextWindow: Int? = null,
) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 20.dp,
            end = 20.dp,
            top = 12.dp,
            bottom = 12.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        itemsIndexed(turns) { _, turn ->
            val fromUser = turn.role == Role.USER
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = if (fromUser) Alignment.End else Alignment.Start,
            ) {
                Text(
                    text = if (fromUser) "YOU" else "JARVIS",
                    color = if (fromUser) Hud.Dim else Hud.Cyan.copy(alpha = 0.7f),
                    fontFamily = Hud.Mono,
                    fontSize = 9.sp,
                    letterSpacing = 2.sp,
                )
                Spacer(Modifier.height(4.dp))
                // A turn with reasoning and no answer yet is visibly thinking, not stuck: the
                // brain is working before the first answer token. Once text starts the normal
                // cursor takes over.
                val waitingOnModel = turn.streaming && turn.text.isEmpty()
                val thinking = waitingOnModel && !turn.reasoning.isNullOrBlank()
                val body = when {
                    thinking -> "THINKING…"
                    waitingOnModel -> "▌"
                    turn.streaming -> turn.text + "▌"
                    else -> turn.text
                }
                Text(
                    text = body,
                    color = if (fromUser) Hud.Text.copy(alpha = 0.75f)
                    else if (thinking) Hud.Dim else Hud.Text,
                    fontFamily = if (thinking) Hud.Mono else Hud.Body,
                    fontSize = if (thinking) 11.sp else 15.sp,
                    letterSpacing = if (thinking) 2.sp else 0.sp,
                    textAlign = if (fromUser) TextAlign.End else TextAlign.Start,
                )
                if (!fromUser && !turn.streaming) {
                    AssistantWorkProduct(turn = turn, chatContextWindow = chatContextWindow)
                }
            }
        }

        if (partial.isNotBlank()) {
            item {
                Text(
                    text = partial,
                    color = Hud.Dim,
                    fontFamily = Hud.Body,
                    fontSize = 15.sp,
                )
            }
        }
    }
}

/**
 * The chat's work product under one finished answer (2026-12-14): which brain/model answered,
 * routing fallback, timing and tokens, the activity summary, the reasoning behind a tap, and the
 * tool calls behind another tap. Everything is optional: a turn whose provider reported nothing
 * simply shows no line, never a zero or an invented model.
 */
@Composable
private fun AssistantWorkProduct(turn: Turn, chatContextWindow: Int?) {
    val meta = turn.meta
    val reasoning = turn.reasoning?.trim()?.takeIf { it.isNotEmpty() }
    if (meta == null && reasoning == null) return
    var showReasoning by remember { mutableStateOf(false) }
    var showTools by remember { mutableStateOf(false) }
    val tools: List<ChatTool> = meta?.activity?.steps?.takeIf { it.isNotEmpty() } ?: meta?.tools.orEmpty()

    if (meta != null) {
        Spacer(Modifier.height(7.dp))
        val badge = listOfNotNull(
            meta.source?.uppercase()?.takeIf { it.isNotBlank() },
            (meta.actual ?: meta.model)?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        if (badge.isNotBlank()) {
            Text(
                text = badge + if (meta.fallback) " · FALLBACK" else "",
                color = if (meta.fallback) Hud.Warn else Hud.Dim,
                fontFamily = Hud.Mono, fontSize = 8.sp, letterSpacing = 1.2.sp,
            )
        }
        val stats = chatStatsLine(meta, chatContextWindow)
        if (stats.isNotBlank()) {
            Text(
                text = stats,
                color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 8.sp, letterSpacing = 0.8.sp,
            )
        }
        meta.activity?.summary?.takeIf { it.isNotBlank() }?.let { summary ->
            Spacer(Modifier.height(3.dp))
            Text(summary, color = Hud.Dim, fontFamily = Hud.Body, fontSize = 11.sp)
        }
    }

    if (reasoning != null) {
        Spacer(Modifier.height(6.dp))
        Text(
            text = "REASONING" + (meta?.reasoningMs?.let { " · thought for " + fmtDuration(it) } ?: ""),
            color = Hud.Cyan.copy(alpha = 0.7f),
            fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.4.sp,
            modifier = Modifier
                .pointerInput(turn) { detectTapGestures { showReasoning = !showReasoning } }
                .padding(vertical = 3.dp),
        )
        if (showReasoning) {
            Text(reasoning, color = Hud.Dim, fontFamily = Hud.Body, fontSize = 11.sp, lineHeight = 16.sp)
        }
    }

    if (tools.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        Text(
            text = "WHAT IT DID (${tools.size})",
            color = Hud.Cyan.copy(alpha = 0.7f),
            fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.4.sp,
            modifier = Modifier
                .pointerInput(tools.size) { detectTapGestures { showTools = !showTools } }
                .padding(vertical = 3.dp),
        )
        if (showTools) {
            tools.forEach { tool ->
                Text(
                    text = buildString {
                        append(if (tool.ok) "✓ " else "× ")
                        append(tool.name)
                        tool.ms?.let { append(" · ").append(it).append("ms") }
                        tool.summary?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it.take(90)) }
                    },
                    color = if (tool.ok) Hud.Dim else Hud.Warn,
                    fontFamily = Hud.Mono, fontSize = 9.sp, lineHeight = 13.sp,
                )
            }
        }
    }
}

private fun chatStatsLine(meta: ChatMeta, chatContextWindow: Int?): String {
    val parts = mutableListOf<String>()
    meta.timing?.totalMs?.let { parts.add(fmtDuration(it)) }
    meta.tps?.let { tps ->
        val est = if (meta.tpsEstimated) "est. " else ""
        parts.add(est + String.format(java.util.Locale.UK, "%.1f", tps) + " tok/s")
    }
    meta.usage?.let { usage ->
        usage.completion?.let { parts.add(fmtTokens(it) + " tok") }
        usage.prompt?.let { prompt ->
            val est = if (usage.estimated) "est. " else ""
            parts.add(
                if (chatContextWindow != null) "$est${fmtTokens(prompt)} / ${fmtTokens(chatContextWindow)} ctx"
                else "$est${fmtTokens(prompt)} tok",
            )
        }
    }
    return parts.joinToString(" · ")
}

private fun fmtDuration(ms: Long): String = when {
    ms < 1000 -> "${ms}ms"
    ms < 60_000 -> String.format(java.util.Locale.UK, "%.1fs", ms / 1000.0)
    else -> "${ms / 60_000}m ${(ms % 60_000) / 1000}s"
}

private fun fmtTokens(n: Int): String =
    if (n >= 1000) String.format(java.util.Locale.UK, "%.1fk", n / 1000.0) else n.toString()

@Composable
private fun InputBar(
    draft: String,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .background(Hud.Panel, RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            if (draft.isEmpty()) {
                Text(
                    text = "Type, or hold to speak",
                    color = Hud.Dim,
                    fontFamily = Hud.Body,
                    fontSize = 15.sp,
                )
            }
            BasicTextField(
                value = draft,
                onValueChange = onDraftChange,
                modifier = Modifier.fillMaxWidth(),
                textStyle = TextStyle(
                    color = Hud.Text,
                    fontFamily = Hud.Body,
                    fontSize = 15.sp,
                ),
                cursorBrush = SolidColor(Hud.Cyan),
                maxLines = 3,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
            )
        }

        Spacer(Modifier.width(10.dp))

        Box(
            modifier = Modifier
                .size(46.dp)
                .background(
                    if (draft.isBlank()) Hud.Panel else Hud.Cyan.copy(alpha = 0.18f),
                    RoundedCornerShape(10.dp),
                )
                .pointerInput(draft.isNotBlank()) {
                    if (draft.isNotBlank()) detectTapGestures { onSend() }
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "SEND",
                color = if (draft.isBlank()) Hud.Dim else Hud.Cyan,
                fontFamily = Hud.Mono,
                fontSize = 9.sp,
                letterSpacing = 1.sp,
            )
        }
    }
}

@Composable
private fun HoldToTalk(
    status: JarvisState,
    onPressStart: () -> Unit,
    onPressEnd: () -> Unit,
) {
    val listening = status == JarvisState.LISTENING

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(78.dp)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            onPressStart()
                            tryAwaitRelease()
                            onPressEnd()
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val r = size.minDimension / 2f
                drawCircle(
                    color = Hud.Cyan.copy(alpha = if (listening) 0.16f else 0.05f),
                    radius = r,
                )
                drawCircle(
                    color = Hud.Cyan.copy(alpha = if (listening) 0.85f else 0.35f),
                    radius = r * 0.97f,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
                )
                drawCircle(
                    color = Hud.Cyan.copy(alpha = if (listening) 0.9f else 0.45f),
                    radius = r * 0.30f,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (listening) "LISTENING" else "HOLD TO SPEAK",
            color = if (listening) Hud.Cyan else Hud.Dim,
            fontFamily = Hud.Mono,
            fontSize = 9.sp,
            letterSpacing = 2.sp,
        )
    }
}

@Composable
private fun SetupBar(onOpen: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .background(Hud.Cyan.copy(alpha = 0.10f), RoundedCornerShape(8.dp))
            .pointerInput(Unit) { detectTapGestures { onOpen() } }
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = "HUB NOT CONFIGURED · TAP TO SET UP",
            color = Hud.Cyan,
            fontFamily = Hud.Mono,
            fontSize = 10.sp,
            letterSpacing = 1.sp,
        )
    }
}

@Composable
private fun PairingDialog(
    dialog: PairDialogState,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Dialog(onDismissRequest = { if (!dialog.busy) onDismiss() }) {
        Column(
            modifier = Modifier
                .background(Hud.Panel, RoundedCornerShape(14.dp))
                .padding(18.dp),
        ) {
            Text(
                text = dialog.title,
                color = if (dialog.ok) Hud.Cyan else Hud.Warn,
                fontFamily = Hud.Mono,
                fontSize = 11.sp,
                letterSpacing = 2.sp,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = dialog.message,
                color = Hud.Text,
                fontFamily = Hud.Body,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (dialog.busy) {
                    Text(
                        text = "PLEASE WAIT",
                        color = Hud.Dim,
                        fontFamily = Hud.Mono,
                        fontSize = 10.sp,
                        letterSpacing = 1.2.sp,
                    )
                } else {
                    if (!dialog.ok) {
                        Text(
                            text = "OPEN SETTINGS",
                            color = Hud.Dim,
                            fontFamily = Hud.Mono,
                            fontSize = 10.sp,
                            letterSpacing = 1.2.sp,
                            modifier = Modifier
                                .pointerInput(Unit) { detectTapGestures { onOpenSettings() } }
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                        )
                        Spacer(Modifier.width(18.dp))
                    }
                    Text(
                        text = "OK",
                        color = Hud.Cyan,
                        fontFamily = Hud.Mono,
                        fontSize = 11.sp,
                        letterSpacing = 1.2.sp,
                        modifier = Modifier
                            .pointerInput(Unit) { detectTapGestures { onDismiss() } }
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ErrorBar(message: String, onDismiss: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .background(Hud.Warn.copy(alpha = 0.12f), RoundedCornerShape(8.dp))
            .pointerInput(Unit) { detectTapGestures { onDismiss() } }
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = message,
            color = Hud.Warn,
            fontFamily = Hud.Body,
            fontSize = 12.sp,
        )
    }
}

private fun statusLabel(state: JarvisState): String = when (state) {
    JarvisState.STANDBY -> "STANDBY"
    JarvisState.LISTENING -> "LISTENING"
    JarvisState.THINKING -> "PROCESSING"
    JarvisState.SPEAKING -> "SPEAKING"
}

/**
 * The arc reactor. [level] is 0..1, driven by mic amplitude once voice is live.
 */
@Composable
fun ArcReactor(modifier: Modifier = Modifier, level: Float = 0.3f) {
    val transition = rememberInfiniteTransition(label = "reactor")

    val spin by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(18_000, easing = LinearEasing)),
        label = "spin",
    )
    val counterSpin by transition.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(27_000, easing = LinearEasing)),
        label = "counterSpin",
    )
    val pulse by transition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2600, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "pulse",
    )

    Canvas(modifier) {
        val d = size.minDimension
        val r = d / 2f
        val c = center

        drawCircle(
            color = Hud.Cyan.copy(alpha = 0.07f),
            radius = r * 0.99f,
            style = Stroke(width = d * 0.004f),
        )

        rotate(spin) {
            val rr = r * 0.92f
            for (i in 0 until 3) {
                drawArc(
                    color = Hud.Cyan.copy(alpha = 0.45f),
                    startAngle = i * 120f,
                    sweepAngle = 58f,
                    useCenter = false,
                    topLeft = Offset(c.x - rr, c.y - rr),
                    size = Size(rr * 2, rr * 2),
                    style = Stroke(width = d * 0.010f, cap = StrokeCap.Round),
                )
            }
        }

        val tickOuter = r * 0.78f
        for (i in 0 until 72) {
            val major = i % 6 == 0
            val angle = Math.toRadians(i * 5.0)
            val tickInner = tickOuter - (if (major) d * 0.036f else d * 0.018f)
            drawLine(
                color = Hud.Cyan.copy(alpha = if (major) 0.50f else 0.20f),
                start = Offset(
                    c.x + cos(angle).toFloat() * tickInner,
                    c.y + sin(angle).toFloat() * tickInner,
                ),
                end = Offset(
                    c.x + cos(angle).toFloat() * tickOuter,
                    c.y + sin(angle).toFloat() * tickOuter,
                ),
                strokeWidth = if (major) d * 0.006f else d * 0.003f,
                cap = StrokeCap.Round,
            )
        }

        rotate(counterSpin) {
            val rr = r * 0.62f
            for (i in 0 until 2) {
                drawArc(
                    color = Hud.Cyan.copy(alpha = 0.30f),
                    startAngle = i * 180f + 20f,
                    sweepAngle = 110f,
                    useCenter = false,
                    topLeft = Offset(c.x - rr, c.y - rr),
                    size = Size(rr * 2, rr * 2),
                    style = Stroke(width = d * 0.007f, cap = StrokeCap.Round),
                )
            }
        }

        val core = r * 0.30f * pulse * (0.94f + level * 0.18f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Hud.Cyan.copy(alpha = 0.55f),
                    Hud.Cyan.copy(alpha = 0.14f),
                    Color.Transparent,
                ),
                center = c,
                radius = core * 2.2f,
            ),
            radius = core * 2.2f,
            center = c,
        )
        drawCircle(color = Hud.Cyan.copy(alpha = 0.85f), radius = core * 0.62f, center = c)
        drawCircle(color = Color.White.copy(alpha = 0.90f), radius = core * 0.26f, center = c)
    }
}


