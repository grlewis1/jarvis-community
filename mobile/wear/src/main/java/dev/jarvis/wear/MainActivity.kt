package dev.jarvis.wear

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

// Shared with the wrist card surfaces in WristCards.kt so there is one palette on the face.
internal val Background = Color(0xFF04070A)
internal val Cyan = Color(0xFF3FE0FF)
internal val Dim = Color(0xFF35606C)
internal val Warn = Color(0xFFFF8A65)
internal val Mono = FontFamily.Monospace

// Cards are polled from the phone while the face is in front. 15 s is fast enough for a decision
// to appear, slow enough that a glance at the wrist does not cost a round-trip every second.
private const val SYNC_EVERY_MS = 15_000L
// A tap must resolve or admit failure: the hub's accept path can run a container action.
private const val DECISION_TIMEOUT_MS = 25_000L

open class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Without this the screen dims between the code and the confirmation,
        // and the next press only wakes the display instead of registering.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        // The tile and the complication launch AskActivity, which sets this flag: one tap on the
        // wrist should land in LISTENING, not on a screen that then needs a press-and-hold.
        val autoAsk = intent?.getBooleanExtra(EXTRA_ASK, false) == true
        setContent { WearApp(autoAsk = autoAsk) }
    }

    companion object {
        const val EXTRA_ASK = "dev.jarvis.wear.EXTRA_ASK"
    }
}

/**
 * The "ask" entry point: same screen, straight into listening. Kept as a separate activity so a
 * launcher tap still opens the idle face (the mic is not opened without an explicit ask).
 */
class AskActivity : MainActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        intent?.putExtra(EXTRA_ASK, true)
        super.onCreate(savedInstanceState)
    }
}

// Haptics that match the states the screen is already showing. The wrist is usually
// glanced at, not read, so a press, an answer and an error each get their own feel.
private enum class Buzz { PRESS, ANSWER, ERROR }

private fun buzz(context: android.content.Context, kind: Buzz) {
    runCatching {
        val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            (context.getSystemService(android.content.Context.VIBRATOR_MANAGER_SERVICE)
                as android.os.VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(android.content.Context.VIBRATOR_SERVICE) as android.os.Vibrator
        }
        if (!vibrator.hasVibrator()) return
        val effect = when (kind) {
            Buzz.PRESS -> android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_TICK)
            Buzz.ANSWER -> android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_DOUBLE_CLICK)
            Buzz.ERROR -> android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_HEAVY_CLICK)
        }
        vibrator.vibrate(effect)
    }
}

@Composable
fun WearApp(autoAsk: Boolean = false) {
    val context = LocalContext.current
    var state by remember { mutableStateOf(WatchState.IDLE) }
    var reply by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    // The cards. The cached board paints on the first frame (no round-trip to show it), then the
    // relay's fresh state replaces it as soon as one `/jarvis/sync` comes back.
    var wrist by remember { mutableStateOf(WristState.cached(context)) }
    // The card whose tap is in flight, so a double tap cannot answer twice and the card can show
    // SENDING… without pretending the hub already agreed.
    var decidingId by remember { mutableStateOf<String?>(null) }
    var outcome by remember { mutableStateOf<String?>(null) }
    var outcomeOk by remember { mutableStateOf(true) }
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    // Android 13+ gates notifications. The push path posts a HIGH-importance approval alert from a
    // background service, so the permission is asked for once, on a normal open, rather than the
    // wrist finding out it could not be woken only by silence.
    var notifyGranted by remember {
        mutableStateOf(
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val notifyLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { notifyGranted = it }

    val link = remember {
        WatchLink(
            context = context,
            onReply = {
                reply = it
                // The complication shows the last answer; storing it here is the only
                // place the watch learns a reply, since it cannot reach the hub alone.
                JarvisComplicationService.rememberReply(context, it)
                buzz(context, Buzz.ANSWER)
            },
            onState = { state = it },
            onError = {
                error = it
                buzz(context, Buzz.ERROR)
            },
            onWristState = { wrist = it },
            onOutcome = { text, ok ->
                decidingId = null
                error = null
                outcome = text
                outcomeOk = ok
                buzz(context, if (ok) Buzz.ANSWER else Buzz.ERROR)
            },
        )
    }

    var recognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { isGranted ->
        granted = isGranted
        if (!isGranted) error = "Microphone permission needed"
    }

    // Ask for the notification permission on a normal open. Skipped for the tile/complication
    // entry point, where a permission dialog in front of listening would be the wrong first thing.
    LaunchedEffect(notifyGranted, autoAsk) {
        if (!notifyGranted && !autoAsk) notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    DisposableEffect(Unit) {
        link.start()
        onDispose {
            link.stop()
            recognizer?.destroy()
            recognizer = null
        }
    }

    // Card polling only while the face is actually in front: a stopped activity leaving a 15 s hub
    // poll running is battery for nothing. ON_START/ON_STOP is enough, so this module needs no new
    // lifecycle dependency.
    val lifecycleOwner = remember(context) { context.findLifecycleOwner() }
    var foreground by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner) {
        val owner = lifecycleOwner
        if (owner == null) {
            foreground = true
            onDispose { }
        } else {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                when (event) {
                    androidx.lifecycle.Lifecycle.Event.ON_START -> {
                        foreground = true
                        // The face is in front: the phone's push listener must not post a second
                        // copy of the card as a notification, and a stale one can go.
                        WristAlerts.appVisible = true
                        WristAlerts.cancel(context)
                    }
                    androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                        foreground = false
                        WristAlerts.appVisible = false
                    }
                    else -> Unit
                }
            }
            owner.lifecycle.addObserver(observer)
            foreground = owner.lifecycle.currentState
                .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
            WristAlerts.appVisible = foreground
            onDispose {
                owner.lifecycle.removeObserver(observer)
                foreground = false
                WristAlerts.appVisible = false
            }
        }
    }

    // The board is pushed by the phone; the wrist only asks. First sync happens on the first
    // frame, so a card appears within a couple of seconds of opening the app.
    LaunchedEffect(foreground) {
        if (!foreground) return@LaunchedEffect
        while (true) {
            link.sync()
            delay(SYNC_EVERY_MS)
        }
    }

    // A tap the phone never answers must not leave the card saying SENDING… for ever.
    LaunchedEffect(decidingId) {
        val id = decidingId ?: return@LaunchedEffect
        delay(DECISION_TIMEOUT_MS)
        if (decidingId == id && outcome == null) {
            decidingId = null
            outcome = "No answer from the phone"
            outcomeOk = false
            buzz(context, Buzz.ERROR)
        }
    }

    // One tick a second only while a job is running: the elapsed clock is the card's own.
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val runningJob = wrist?.running
    LaunchedEffect(runningJob?.id) {
        if (runningJob == null) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }

    // Tile/complication path: ask permission if needed, then listen as soon as it is granted.
    // A launcher tap (autoAsk=false) is unchanged — the mic is only opened by the hold gesture.
    // (Declared after startListening so the local function is in scope.)

    fun startListening() {
        android.util.Log.i("WatchApp", "startListening granted=$granted")
        if (!granted) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            error = "No speech recogniser on this watch"
            android.util.Log.w("WatchApp", "no speech recogniser")
            return
        }

        error = null
        reply = ""
        outcome = null

        val engine = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also { created ->
            created.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onError(code: Int) {
                    state = WatchState.IDLE
                    error = when (code) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Heard nothing"
                        else -> "Speech error $code"
                    }
                    android.util.Log.w("WatchApp", "recognition error $code")
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    android.util.Log.i("WatchApp", "heard: '$text'")
                    if (text.isBlank()) {
                        state = WatchState.IDLE
                        error = "Didn't catch that"
                    } else {
                        // Fast path first: the clock, the calendar and the battery are already on
                        // the watch. Only a real status question wakes the phone.
                        val local = localAnswer(context, text)
                        if (local != null) {
                            state = WatchState.IDLE
                            error = null
                            reply = local
                            JarvisComplicationService.rememberReply(context, local)
                            buzz(context, Buzz.ANSWER)
                            android.util.Log.i("WatchApp", "fast path: '$text' -> '$local'")
                        } else {
                            link.ask(text)
                        }
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) = Unit
            })
            recognizer = created
            created
        }

        state = WatchState.LISTENING
        // The press is acknowledged before the watch even starts moving: this is the
        // difference between "did it take?" and a second, cancelled press.
        buzz(context, Buzz.PRESS)

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-GB")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

        runCatching { engine.startListening(intent) }.onFailure {
            state = WatchState.IDLE
            error = "Could not listen"
        }
    }

    fun stopListening() {
        runCatching { recognizer?.stopListening() }
    }

    // One handler for both cards: the press is acknowledged before the Data Layer send, so a tap
    // never waits on the hub. The outcome line below says what the hub actually did.
    fun decide(action: String) {
        val approval = wrist?.approval ?: return
        if (decidingId != null) return
        decidingId = approval.id
        error = null
        outcome = null
        buzz(context, Buzz.PRESS)
        link.answer(action, approval.id, approval.kind, approval.code)
    }

    fun stopJob() {
        val job = wrist?.running ?: return
        if (decidingId != null) return
        decidingId = job.id
        error = null
        outcome = null
        buzz(context, Buzz.PRESS)
        link.answer("stop", job.id, "running", null)
    }

    // Tile/complication path: ask permission if needed, then listen as soon as it is granted.
    // A launcher tap (autoAsk=false) is unchanged — the mic is only opened by the hold gesture.
    LaunchedEffect(autoAsk) {
        if (autoAsk && !granted) permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }
    LaunchedEffect(autoAsk, granted) {
        if (autoAsk && granted) startListening()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Background),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                // Scrollable so approval + running + the reactor never clip on a 192 dp face;
                // a tap or hold on the core still works because scrolling only claims drags.
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            StatusLine(state)

            val board = wrist
            val approval = board?.approval
            val running = board?.running
            val hasCards = approval != null || running != null

            Spacer(Modifier.height(4.dp))
            // Nothing has come back yet -> show no board rather than an invented empty one.
            if (board == null) {
                // First sync is in flight; the cached board was already shown if there was one.
            } else if (board.offline) {
                OfflineLine(hub = board.detail != null) { link.sync() }
            } else {
                if (approval != null) {
                    ApprovalCard(
                        approval = approval,
                        pending = board.pending,
                        deciding = decidingId == approval.id,
                        onAllow = { decide("allow") },
                        onDeny = { decide("deny") },
                    )
                    Spacer(Modifier.height(4.dp))
                }
                if (running != null) {
                    RunningCard(
                        running = running,
                        nowMs = nowMs,
                        stopping = decidingId == running.id,
                        onStop = { stopJob() },
                    )
                }
                if (!hasCards) NothingWaitingLine()
            }

            Spacer(Modifier.height(6.dp))

            Box(
                modifier = Modifier
                    .size(if (hasCards) 56.dp else 88.dp)
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onPress = {
                                startListening()
                                tryAwaitRelease()
                                stopListening()
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Reactor(active = state == WatchState.LISTENING || state == WatchState.SPEAKING)
            }

            Spacer(Modifier.height(6.dp))

            val message = error ?: outcome ?: if (reply.isBlank()) "HOLD TO SPEAK" else reply
            val messageColor = when {
                error != null -> Warn
                outcome != null -> if (outcomeOk) Color(0xFFCFEAF2) else Warn
                reply.isBlank() -> Dim
                else -> Color(0xFFCFEAF2)
            }
            Text(
                text = message,
                color = messageColor,
                fontFamily = Mono,
                fontSize = 9.sp,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StatusLine(state: WatchState) {
    val label = when (state) {
        WatchState.IDLE -> "STANDBY"
        WatchState.LISTENING -> "LISTENING"
        WatchState.THINKING -> "PROCESSING"
        WatchState.SPEAKING -> "SPEAKING"
    }
    Text(
        text = label,
        color = Cyan.copy(alpha = 0.8f),
        fontFamily = Mono,
        fontSize = 9.sp,
        letterSpacing = 2.sp,
    )
}

@Composable
private fun Reactor(active: Boolean) {
    val transition = rememberInfiniteTransition(label = "reactor")
    val spin by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(if (active) 6_000 else 14_000, easing = LinearEasing)),
        label = "spin",
    )

    Canvas(Modifier.fillMaxSize()) {
        val d = size.minDimension
        val r = d / 2f
        val c = center

        drawCircle(
            color = Cyan.copy(alpha = if (active) 0.18f else 0.06f),
            radius = r * 0.98f,
        )

        rotate(spin) {
            val rr = r * 0.86f
            for (i in 0 until 3) {
                drawArc(
                    color = Cyan.copy(alpha = if (active) 0.85f else 0.5f),
                    startAngle = i * 120f,
                    sweepAngle = 62f,
                    useCenter = false,
                    topLeft = Offset(c.x - rr, c.y - rr),
                    size = Size(rr * 2, rr * 2),
                    style = Stroke(width = d * 0.030f, cap = StrokeCap.Round),
                )
            }
        }

        drawCircle(color = Cyan.copy(alpha = 0.9f), radius = r * 0.22f, center = c)
        drawCircle(color = Color.White.copy(alpha = 0.9f), radius = r * 0.09f, center = c)
    }
}

/**
 * The Activity under the composition (possibly wrapped in a ContextThemeWrapper). Used only to
 * stop the card poll when the face is not in front; null just means "always poll".
 */
private fun android.content.Context.findLifecycleOwner(): androidx.lifecycle.LifecycleOwner? {
    var current: android.content.Context? = this
    while (current != null) {
        if (current is androidx.lifecycle.LifecycleOwner) return current
        current = (current as? android.content.ContextWrapper)?.baseContext
    }
    return null
}
