package dev.jarvis.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.jarvis.terminal.llm.HubPanels

/** Which panel a tap opened. MODELS/TASKS are the 2026-12-14 UI round: read-only lanes and journal. */
enum class PanelKind { BRIEF, TODO, POST, ACTIONS, PROPOSALS, MODELS, TASKS }

/**
 * The strip under the header: three numbers worth a glance, and four panels that fit a phone.
 * The desktop HUD's other tables (store, model store, the container table) are deliberately
 * absent — they need columns, not a glance.
 */
@Composable
fun HouseStrip(house: HubPanels.House?, onOpen: (PanelKind) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val disk = house?.disks?.let { "$it%" } ?: "--"
            val diskColour = when {
                house?.disks == null -> Hud.Dim
                house.disks >= 90 -> Hud.Warn
                house.disks >= 85 -> Hud.Cyan
                else -> Hud.Dim
            }
            Text("DISK $disk", color = diskColour, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.4.sp)
            Spacer(Modifier.width(12.dp))
            val down = house?.faulted?.size ?: 0
            Text(
                if (down > 0) "DOWN $down" else "DOWN 0",
                color = if (down > 0) Hud.Warn else Hud.Dim,
                fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.4.sp,
            )
            Spacer(Modifier.width(12.dp))
            val brain = house?.brain ?: "cloud"
            Text(
                if (brain == "local") "LOCAL" else "CLOUD",
                color = if (brain == "local") Hud.Warn else Hud.Dim,
                fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 1.4.sp,
            )
        }
        Spacer(Modifier.height(5.dp))
        // Seven chips do not fit one row on a narrow phone: two short rows, right-aligned like the
        // original strip so the shape of the header is unchanged.
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            PanelChip("BRIEF") { onOpen(PanelKind.BRIEF) }
            PanelChip("TODO") { onOpen(PanelKind.TODO) }
            PanelChip("POST") { onOpen(PanelKind.POST) }
            PanelChip("ACT") { onOpen(PanelKind.ACTIONS) }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            PanelChip("MAY I") { onOpen(PanelKind.PROPOSALS) }
            PanelChip("MODELS") { onOpen(PanelKind.MODELS) }
            PanelChip("TASKS") { onOpen(PanelKind.TASKS) }
        }
    }
}

@Composable
private fun PanelChip(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        color = Hud.Cyan,
        fontFamily = Hud.Mono,
        fontSize = 9.sp,
        letterSpacing = 1.4.sp,
        modifier = Modifier
            .padding(start = 6.dp)
            .background(Hud.Cyan.copy(alpha = 0.10f), RoundedCornerShape(4.dp))
            .pointerTap(onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp),
    )
}

/**
 * A phone-sized panel. All four are read, not edited: brief, open items, post, and what JARVIS
 * has actually done.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PanelSheet(
    kind: PanelKind,
    brief: HubPanels.Brief?,
    todo: List<HubPanels.TodoRow>,
    parcels: HubPanels.Parcels?,
    actions: List<HubPanels.ActionRow>,
    proposals: List<HubPanels.Proposal>,
    onAnswer: (HubPanels.Proposal, Boolean) -> Unit,
    error: String?,
    onDismiss: () -> Unit,
    // 2026-12-14 UI round: lanes (MODEL CONTROL) and the activity journal (TASKS). Read-only.
    lanes: HubPanels.LanesSnapshot? = null,
    activity: HubPanels.ActivityBoard? = null,
    live: HubPanels.ActivityLive? = null,
    onStopTask: (String) -> Unit = {},
    onOpenPanel: (PanelKind) -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Hud.Background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            Text(
                text = when (kind) {
                    PanelKind.BRIEF -> "MORNING BRIEF"
                    PanelKind.TODO -> "OPEN ITEMS"
                    PanelKind.POST -> "POST"
                    PanelKind.ACTIONS -> "WHAT I HAVE DONE"
                    PanelKind.PROPOSALS -> "WAITING ON YOU"
                    PanelKind.MODELS -> "MODEL CONTROL"
                    PanelKind.TASKS -> "JOURNAL"
                },
                color = Hud.Cyan, fontFamily = Hud.Mono, fontSize = 10.sp, letterSpacing = 2.sp,
            )
            Spacer(Modifier.height(12.dp))

            when {
                error != null -> Text(error, color = Hud.Warn, fontFamily = Hud.Body, fontSize = 14.sp)

                kind == PanelKind.BRIEF -> {
                    val b = brief
                    if (b == null) {
                        Text("Reading last night…", color = Hud.Dim, fontFamily = Hud.Body)
                    } else {
                        Text(
                            b.verdict.uppercase(),
                            color = if (b.verdict == "all quiet") Hud.Cyan else Hud.Warn,
                            fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 2.sp,
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(b.body, color = Hud.Text, fontFamily = Hud.Body, fontSize = 15.sp, lineHeight = 22.sp)
                    }
                }

                kind == PanelKind.TODO -> {
                    if (todo.isEmpty()) {
                        Text("Nothing open.", color = Hud.Dim, fontFamily = Hud.Body, fontSize = 15.sp)
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(todo) { row ->
                                Row(verticalAlignment = Alignment.Top) {
                                    Text(
                                        "#${row.n}",
                                        color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 10.sp,
                                        modifier = Modifier.width(34.dp).padding(top = 3.dp),
                                    )
                                    Column {
                                        Text(row.item, color = Hud.Text, fontFamily = Hud.Body, fontSize = 14.sp)
                                        Text(
                                            "${row.owner.ifBlank { "unassigned" }} · ${row.status}",
                                            color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 9.sp,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                kind == PanelKind.POST -> {
                    val p = parcels
                    if (p == null) {
                        Text("Reading the mailbox…", color = Hud.Dim, fontFamily = Hud.Body)
                    } else if (p.inTransit.isEmpty() && p.delivered.isEmpty()) {
                        Text(
                            "Nothing in transit and nothing delivered in the last two weeks.",
                            color = Hud.Dim, fontFamily = Hud.Body, fontSize = 15.sp,
                        )
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (p.inTransit.isNotEmpty()) {
                                item { Text("IN TRANSIT", color = Hud.Cyan, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 2.sp) }
                                items(p.inTransit) { row -> ParcelLine(row, Hud.Cyan) }
                            }
                            if (p.delivered.isNotEmpty()) {
                                item { Text("DELIVERED", color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 9.sp, letterSpacing = 2.sp) }
                                items(p.delivered) { row -> ParcelLine(row, Hud.Dim) }
                            }
                        }
                    }
                }

                kind == PanelKind.MODELS -> ModelPanel(lanes = lanes)

                kind == PanelKind.TASKS -> JournalPanel(
                    activity = activity,
                    live = live,
                    onStopTask = onStopTask,
                    onOpenPanel = onOpenPanel,
                )

                kind == PanelKind.PROPOSALS -> {
                    val open = proposals.filter { it.status == "pending" }
                    if (open.isEmpty()) {
                        Text("Nothing waiting.", color = Hud.Dim, fontFamily = Hud.Body, fontSize = 15.sp)
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            items(open) { proposal ->
                                Column {
                                    Text(proposal.question, color = Hud.Text, fontFamily = Hud.Body, fontSize = 15.sp, lineHeight = 21.sp)
                                    Spacer(Modifier.height(8.dp))
                                    Row {
                                        AnswerButton("YES, DO IT", Hud.Cyan) { onAnswer(proposal, true) }
                                        AnswerButton("NO", Hud.Dim) { onAnswer(proposal, false) }
                                    }
                                }
                            }
                        }
                    }
                }

                else -> {
                    if (actions.isEmpty()) {
                        Text("Nothing yet.", color = Hud.Dim, fontFamily = Hud.Body, fontSize = 15.sp)
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(actions) { row ->
                                Row(verticalAlignment = Alignment.Top) {
                                    Text(
                                        row.at.take(16).replace('T', ' ').takeLast(8),
                                        color = Hud.Dim, fontFamily = Hud.Mono, fontSize = 9.sp,
                                        modifier = Modifier.width(52.dp).padding(top = 2.dp),
                                    )
                                    Column {
                                        Text(
                                            "${row.action}${if (row.target.isNotBlank()) " · ${row.target}" else ""}",
                                            color = Hud.Text, fontFamily = Hud.Body, fontSize = 13.sp,
                                        )
                                        Text(
                                            "${row.actor} · ${row.outcome}",
                                            color = if (row.outcome == "ok") Hud.Dim else Hud.Warn,
                                            fontFamily = Hud.Mono, fontSize = 9.sp,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ParcelLine(row: HubPanels.ParcelRow, colour: Color) {
    Column {
        Text(row.item, color = Hud.Text, fontFamily = Hud.Body, fontSize = 14.sp)
        Text(
            listOfNotNull(row.carrier.ifBlank { null }, row.status, row.at.take(10)).joinToString(" · "),
            color = colour, fontFamily = Hud.Mono, fontSize = 9.sp,
        )
    }
}

@Composable
private fun AnswerButton(label: String, colour: Color, onClick: () -> Unit) {
    Text(
        text = label,
        color = colour,
        fontFamily = Hud.Mono,
        fontSize = 10.sp,
        letterSpacing = 1.6.sp,
        modifier = Modifier
            .padding(end = 10.dp)
            .background(colour.copy(alpha = 0.14f), RoundedCornerShape(4.dp))
            .pointerTap(onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}

/** Small helper so a Text can take a tap without pulling in a Button's chrome. */
private fun Modifier.pointerTap(onTap: () -> Unit): Modifier =
    this.then(Modifier.pointerInput(Unit) { detectTapGestures { onTap() } })
