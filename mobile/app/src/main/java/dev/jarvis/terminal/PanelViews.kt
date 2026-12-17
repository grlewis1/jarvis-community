package dev.jarvis.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.jarvis.terminal.llm.HubPanels

/*
 * The two panels added in the 2026-12-14 Android round: MODEL CONTROL (the lanes the hub
 * reports at /api/lanes) and the JOURNAL (Tasks board + Live activity from /api/activity).
 *
 * Both are read-only views over the hub's own state. The only action is STOP on a task that
 * reports canStop, which goes through the same /api/task/<id>/cancel the HUD uses. Nothing here
 * approves, loads, unloads or changes a model: those stay on the desktop HUD, where the
 * authenticated, audited controls live.
 */

@Composable
fun ModelPanel(lanes: HubPanels.LanesSnapshot?) {
    val snapshot = lanes
    if (snapshot == null) {
        Text("Reading lanes from the hub...", color = Hud.Dim, fontFamily = Hud.Body, fontSize = 14.sp)
        return
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { PanelSection("LANES", snapshot.updatedLabel) }
        items(snapshot.lanes) { lane -> LaneCard(lane) }

        item { PanelSection("THIS MACHINE", null) }
        snapshot.pc?.let { box -> item { MachineRow(box) } }
        item {
            Text(
                "CLOUD · ${snapshot.cloudLabel ?: "no provider reported"}",
                color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.2.sp,
            )
        }
        snapshot.strataNote?.let { note ->
            item {
                Text(
                    "STRATA · $note",
                    color = Hud.Warn, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 0.6.sp,
                )
            }
        }

        item { PanelSection("GUARDS", null) }
        item { GuardsRow(snapshot) }
        item {
            Text(
                "Read-only on the phone. ONLINE / GAMING / model load-unload stay in the desktop HUD.",
                color = Hud.Dim, fontFamily = Hud.Body, fontSize = 11.sp,
            )
        }
    }
}

@Composable
private fun LaneCard(lane: HubPanels.Lane) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Hud.Panel, RoundedCornerShape(8.dp))
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                lane.name,
                color = Hud.Cyan, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 2.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                lane.stateLabel.uppercase(),
                color = laneStateColour(lane.state), fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.6.sp,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            laneCurrent(lane),
            color = Hud.Text, fontFamily = Hud.Body, fontSize = 14.sp,
        )
        lane.detail?.takeIf { it.isNotBlank() }?.let { detail ->
            Spacer(Modifier.height(3.dp))
            Text(detail, color = Hud.Dim, fontFamily = Hud.Body, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (lane.fallback.isNotEmpty()) {
            Spacer(Modifier.height(5.dp))
            Text(
                "FALLBACK · " + lane.fallback.joinToString("  >  ") { target ->
                    buildString {
                        append(target.model)
                        if (target.contextWindow != null) append(" (${ctxLabel(target.contextWindow)})")
                    }
                },
                color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 0.4.sp,
            )
        }
        lane.jobLine?.takeIf { it.isNotBlank() }?.let { job ->
            Spacer(Modifier.height(5.dp))
            Text("JOB · $job", color = Hud.Cyan.copy(alpha = 0.85f), fontFamily = Hud.Mono, fontSize = 9.sp)
        }
        if (lane.queueCount > 0 || lane.held) {
            Spacer(Modifier.height(4.dp))
            Text(
                buildString {
                    if (lane.queueCount > 0) append("${lane.queueCount} queued")
                    if (lane.held) {
                        if (isNotEmpty()) append(" · ")
                        append("HELD")
                    }
                    lane.heldReason?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                },
                color = if (lane.held) Hud.Warn else Hud.Dim,
                fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 0.6.sp,
            )
        }
    }
}

@Composable
private fun MachineRow(box: HubPanels.MachineBox) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            box.label,
            color = Hud.Text.copy(alpha = 0.9f), fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.2.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            box.state.uppercase(),
            color = laneStateColour(box.state), fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.2.sp,
        )
    }
    val extra = buildString {
        box.loaded.takeIf { it.isNotEmpty() }?.let { append(it.joinToString(", ")) }
        if (box.vramMiB != null) {
            if (isNotEmpty()) append(" · ")
            append("${box.vramMiB} MiB VRAM")
        }
        box.note?.takeIf { it.isNotBlank() }?.let {
            if (isNotEmpty()) append(" · ")
            append(it)
        }
    }
    if (extra.isNotBlank()) {
        Text(extra, color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 0.4.sp)
    }
}

@Composable
private fun GuardsRow(snapshot: HubPanels.LanesSnapshot) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Guard("CLOUD", if (snapshot.online == false) "LOCAL ONLY" else "ONLINE", snapshot.online != false)
        Guard("GAMING", if (snapshot.gaming == true) "ON" else "OFF", snapshot.gaming != true)
        Guard("AGENT", if (snapshot.paused == true) "PAUSED" else "RUNNING", snapshot.paused != true)
    }
}

@Composable
private fun Guard(label: String, value: String, healthy: Boolean) {
    Column {
        Text(label, color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 8.sp, letterSpacing = 1.4.sp)
        Text(
            value,
            color = if (healthy) Hud.Cyan.copy(alpha = 0.85f) else Hud.Warn,
            fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.sp,
        )
    }
}

@Composable
fun JournalPanel(
    activity: HubPanels.ActivityBoard?,
    live: HubPanels.ActivityLive?,
    onStopTask: (String) -> Unit,
    onOpenPanel: (PanelKind) -> Unit,
) {
    var tab by remember { mutableStateOf("board") }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ViewChip("BOARD", tab == "board") { tab = "board" }
                ViewChip("LIVE", tab == "live") { tab = "live" }
                Spacer(Modifier.weight(1f))
                activity?.updatedLabel?.let { label ->
                    Text(label, color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 8.sp)
                }
            }
        }
        if (tab == "board") {
            if (activity == null) {
                item { Text("Reading the journal...", color = Hud.Dim, fontFamily = Hud.Body, fontSize = 14.sp) }
            } else {
                if (activity.held) {
                    item {
                        Text(
                            "HELD · ${activity.heldReason ?: "agent claims are held"}",
                            color = Hud.Warn, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 0.6.sp,
                        )
                    }
                }
                boardSection("RUNNING", activity.counts["running"] ?: activity.running.size, activity.running, onStopTask, onOpenPanel)
                boardSection("WAITING FOR YOU", activity.counts["waiting"] ?: activity.waiting.size, activity.waiting, onStopTask, onOpenPanel)
                boardSection("NEEDS ATTENTION", activity.counts["attention"] ?: activity.attention.size, activity.attention, onStopTask, onOpenPanel)
                boardSection("DONE", activity.counts["done"] ?: activity.done.size, activity.done, onStopTask, onOpenPanel)
                item {
                    PanelAction("OPEN MODEL CONTROL") { onOpenPanel(PanelKind.MODELS) }
                }
            }
        } else {
            if (live == null) {
                item { Text("Reading live activity...", color = Hud.Dim, fontFamily = Hud.Body, fontSize = 14.sp) }
            } else if (live.events.isEmpty()) {
                item { Text("Nothing logged recently.", color = Hud.Dim, fontFamily = Hud.Body, fontSize = 14.sp) }
            } else {
                items(live.events) { event -> EventRow(event) }
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.boardSection(
    title: String,
    count: Int,
    rows: List<HubPanels.ActivityCard>,
    onStopTask: (String) -> Unit,
    onOpenPanel: (PanelKind) -> Unit,
) {
    item {
        PanelSection(title, count.toString())
    }
    if (rows.isEmpty()) {
        item {
            Text("Nothing here.", color = Hud.Dim, fontFamily = Hud.Body, fontSize = 13.sp)
        }
    } else {
        items(rows) { card -> JournalCard(card, onStopTask, onOpenPanel) }
    }
}

@Composable
private fun JournalCard(
    card: HubPanels.ActivityCard,
    onStopTask: (String) -> Unit,
    onOpenPanel: (PanelKind) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Hud.Panel, RoundedCornerShape(8.dp))
            .padding(11.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                card.sourceLabel.uppercase(),
                color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 8.sp, letterSpacing = 1.2.sp,
            )
            Spacer(Modifier.weight(1f))
            Text(
                listOfNotNull(card.statusLabel.takeIf { it.isNotBlank() }, card.ageLabel.takeIf { it.isNotBlank() }).joinToString(" · "),
                color = if (card.statusLabel.contains("fail", true)) Hud.Warn else Hud.Dim,
                fontFamily = Hud.Mono, fontSize = 8.sp, letterSpacing = 0.8.sp,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            card.title,
            color = Hud.Text, fontFamily = Hud.Body, fontSize = 14.sp, lineHeight = 19.sp,
            maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
        card.latest?.takeIf { it.isNotBlank() }?.let { latest ->
            Spacer(Modifier.height(3.dp))
            Text(
                latest, color = Hud.Dim, fontFamily = Hud.Body, fontSize = 11.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        val meta = listOfNotNull(
            card.lane?.takeIf { it.isNotBlank() }?.uppercase(),
            card.model?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        if (meta.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(meta, color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 8.sp, letterSpacing = 0.6.sp)
        }
        card.reason?.takeIf { it.isNotBlank() }?.let { reason ->
            Spacer(Modifier.height(4.dp))
            Text(reason, color = Hud.Warn, fontFamily = Hud.Body, fontSize = 11.sp, maxLines = 2)
        }
        if (card.progress != null) {
            Spacer(Modifier.height(6.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Hud.Cyan.copy(alpha = 0.12f), RoundedCornerShape(2.dp)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth((card.progress.coerceIn(0, 100)) / 100f)
                        .height(3.dp)
                        .background(Hud.Cyan, RoundedCornerShape(2.dp)),
                )
            }
        }
        if (card.canStop || card.needsCode) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (card.canStop) {
                    PanelAction("STOP", warn = true) { onStopTask(card.id) }
                }
                if (card.needsCode) {
                    PanelAction("REVIEW") { onOpenPanel(PanelKind.PROPOSALS) }
                }
            }
        }
    }
}

@Composable
private fun EventRow(event: HubPanels.ActivityEvent) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                event.at.takeLast(8),
                color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 8.sp, letterSpacing = 0.8.sp,
                modifier = Modifier.width(58.dp),
            )
            Text(
                event.kindLabel,
                color = if (event.status.equals("failed", true)) Hud.Warn else Hud.Cyan.copy(alpha = 0.7f),
                fontFamily = Hud.Mono, fontSize = 8.sp, letterSpacing = 1.2.sp,
            )
        }
        Text(
            event.title, color = Hud.Text, fontFamily = Hud.Body, fontSize = 12.sp,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        event.summary?.takeIf { it.isNotBlank() }?.let { summary ->
            Text(
                summary, color = Hud.Dim, fontFamily = Hud.Body, fontSize = 10.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PanelSection(title: String, right: String?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            color = Hud.Cyan, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 2.sp,
            modifier = Modifier.weight(1f),
        )
        right?.let {
            Text(it, color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 8.sp)
        }
    }
}

@Composable
private fun ViewChip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        label,
        color = if (active) Hud.Cyan else Hud.Dim,
        fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.4.sp,
        modifier = Modifier
            .background(Hud.Cyan.copy(alpha = if (active) 0.14f else 0.05f), RoundedCornerShape(4.dp))
            .panelTap(onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun PanelAction(label: String, warn: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        color = if (warn) Hud.Warn else Hud.Cyan,
        fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.4.sp,
        modifier = Modifier.panelTap(onClick).padding(vertical = 4.dp, horizontal = 2.dp),
    )
}

private fun Modifier.panelTap(onTap: () -> Unit): Modifier =
    this.then(Modifier.pointerInput(Unit) { detectTapGestures { onTap() } })

private fun laneStateColour(state: String): Color = when (state.lowercase()) {
    "working", "loaded", "ready" -> Hud.Cyan
    "queued", "gaming-fallback", "gaming" -> Hud.Warn
    "offline", "off", "unknown" -> Hud.Dim
    else -> Hud.Dim
}

private fun laneCurrent(lane: HubPanels.Lane): String {
    val model = lane.model ?: "no model reported"
    val bits = mutableListOf(model)
    lane.provider?.takeIf { it.isNotBlank() }?.let { bits.add(it) }
    lane.contextWindow?.let { bits.add("${ctxLabel(it)} ctx") }
    return bits.joinToString(" · ")
}

private fun ctxLabel(ctx: Int): String =
    if (ctx >= 1024 && ctx % 1024 == 0) "${ctx / 1024}K" else "$ctx"
