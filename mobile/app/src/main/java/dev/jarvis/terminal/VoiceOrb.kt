package dev.jarvis.terminal

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/**
 * The voice orb: one control for the whole conversation.
 *
 * Hold it to speak, tap it to stop the reply, and it shows what JARVIS is doing without a
 * word of text: dim and slow when idle, rings pulled inward by your voice while listening,
 * a fast counter-rotating corona while thinking, and an outward pulse while speaking.
 *
 * [level] is the live microphone 0..1; [speaking] asks for the outward ripple instead.
 */
@Composable
fun VoiceOrb(
    status: JarvisState,
    level: Float,
    modifier: Modifier = Modifier,
    onPressStart: () -> Unit = {},
    onPressEnd: () -> Unit = {},
    onTap: () -> Unit = {},
) {
    val listening = status == JarvisState.LISTENING
    val thinking = status == JarvisState.THINKING
    val speaking = status == JarvisState.SPEAKING
    val live = listening || speaking

    val transition = rememberInfiniteTransition(label = "orb")

    // Idle is slow; thinking spins fast; everything settles when the system is at rest.
    val spin by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            tween(if (thinking) 2_600 else 22_000, easing = LinearEasing),
        ),
        label = "spin",
    )
    val counterSpin by transition.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            tween(if (thinking) 3_800 else 30_000, easing = LinearEasing),
        ),
        label = "counterSpin",
    )
    // Breathing baseline; the mic adds to it while you talk.
    val breath by transition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.03f,
        animationSpec = infiniteRepeatable(tween(3_200, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "breath",
    )
    val ripple by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_900, easing = LinearEasing)),
        label = "ripple",
    )

    val accent = Hud.Cyan
    val glow = when {
        listening -> 0.55f + level * 0.45f
        thinking -> 0.45f
        speaking -> 0.60f
        else -> 0.22f
    }

    Box(
        modifier = modifier.pointerInput(Unit) {
            detectTapGestures(
                onPress = {
                    onPressStart()
                    tryAwaitRelease()
                    onPressEnd()
                },
                onTap = { onTap() },
            )
        },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val d = size.minDimension
            val r = d * 0.44f   // 88% of half-size: the halo can breathe without bleeding into the label
            val c = center
            val scale = breath + level * 0.12f

            // Halo: a soft field that grows with the voice.
            drawCircle(
                color = accent.copy(alpha = 0.05f + glow * 0.10f),
                radius = r * scale,
            )
            drawCircle(
                color = accent.copy(alpha = 0.03f + glow * 0.06f),
                radius = r * (1.02f + level * 0.04f),
            )

            // Speaking ripple: one ring that keeps travelling outward.
            if (speaking) {
                drawCircle(
                    color = accent.copy(alpha = (1f - ripple) * 0.30f),
                    radius = r * (0.72f + ripple * 0.30f),
                    style = Stroke(width = d * 0.006f),
                )
            }

            // Outer corona, counter-rotating.
            rotate(counterSpin) {
                for (i in 0 until 4) {
                    drawArc(
                        color = accent.copy(alpha = 0.18f + glow * 0.22f),
                        startAngle = i * 90f + 12f,
                        sweepAngle = 46f,
                        useCenter = false,
                        topLeft = Offset(c.x - r * 0.90f, c.y - r * 0.90f),
                        size = Size(r * 1.80f, r * 1.80f),
                        style = Stroke(width = d * 0.008f, cap = StrokeCap.Round),
                    )
                }
            }

            // Inner rings, rotating the other way; pulled in and brightened by the voice.
            rotate(spin) {
                for (i in 0 until 3) {
                    val rr = r * (0.62f - level * 0.10f)
                    drawArc(
                        color = accent.copy(alpha = 0.35f + glow * 0.40f),
                        startAngle = i * 120f,
                        sweepAngle = 64f,
                        useCenter = false,
                        topLeft = Offset(c.x - rr, c.y - rr),
                        size = Size(rr * 2, rr * 2),
                        style = Stroke(width = d * 0.012f, cap = StrokeCap.Round),
                    )
                }
            }

            // The core.
            drawCircle(
                color = accent.copy(alpha = 0.16f + glow * 0.28f),
                radius = r * (0.20f + level * 0.06f),
            )
            drawCircle(
                color = accent.copy(alpha = 0.55f + glow * 0.40f),
                radius = r * (0.085f + level * 0.03f),
            )

            // Listening rays: short ticks that breathe outward with the level.
            if (live) {
                val rays = if (listening) 48 else 24
                val baseR = r * 0.74f
                for (i in 0 until rays) {
                    val angle = Math.toRadians(i * (360.0 / rays))
                    val wobble = 0.5f + 0.5f * sin((angle * 3 + spin / 30f).toFloat())
                    val len = d * (0.012f + 0.030f * level * wobble)
                    drawLine(
                        color = accent.copy(alpha = 0.20f + level * 0.55f),
                        start = Offset(c.x + cos(angle).toFloat() * baseR, c.y + sin(angle).toFloat() * baseR),
                        end = Offset(
                            c.x + cos(angle).toFloat() * (baseR + len),
                            c.y + sin(angle).toFloat() * (baseR + len),
                        ),
                        strokeWidth = d * 0.006f,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
    }
}

/** Colour ramp for the status word under the orb. */
internal fun orbAccent(status: JarvisState): Color = when (status) {
    JarvisState.LISTENING -> Hud.Cyan
    JarvisState.THINKING -> Hud.Cyan
    JarvisState.SPEAKING -> Hud.Cyan
    JarvisState.STANDBY -> Hud.Dim
}
