@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.lansmurf.herdr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

private val TaskGreen = Color(0xFF22C55E)
private val TierList = listOf("critical" to "critical", "core" to "core", "secondary" to "secondary")
private val PriorityOrder = mapOf("critical" to 0, "core" to 1, "secondary" to 2, "park" to 3)
private val PriorityOptions = listOf("critical" to "Crit", "core" to "Core", "secondary" to "Sec", "park" to "Park")

private data class DueBadge(val label: String, val detail: String, val urgent: Boolean, val overdue: Boolean)

private fun parseDueBadge(raw: String): DueBadge? {
    if (raw.isBlank()) return null
    val instant = try {
        OffsetDateTime.parse(raw).toInstant()
    } catch (_: Exception) {
        return null
    }
    val zone = ZoneId.systemDefault()
    val zdt = instant.atZone(zone)
    val today = LocalDate.now(zone)
    val dayDiff = ChronoUnit.DAYS.between(today, zdt.toLocalDate())
    val now = Instant.now()
    val dateOnly = raw.contains("T14:00:00")
    val shortDate = zdt.format(DateTimeFormatter.ofPattern("MMM d"))
    val diffMs = instant.toEpochMilli() - now.toEpochMilli()

    if (dayDiff < 0 || (!dateOnly && diffMs <= 0)) {
        val label = if (dayDiff == 0L) "now" else shortDate
        return DueBadge(label, "Overdue · $shortDate", urgent = true, overdue = true)
    }
    if (dayDiff == 0L || diffMs <= 86_400_000L) {
        val label = when {
            !dateOnly && diffMs < 3_600_000L -> "in ${maxOf(1L, diffMs / 60_000L)}m"
            !dateOnly && diffMs <= 12 * 3_600_000L -> "in ${maxOf(1L, diffMs / 3_600_000L)}h"
            dayDiff == 0L -> "today"
            else -> shortDate
        }
        return DueBadge(label, "Due $label · $shortDate", urgent = true, overdue = false)
    }
    val rel = if (dayDiff == 1L) "tomorrow" else "in ${dayDiff}d"
    return DueBadge(shortDate, "Due $shortDate · $rel", urgent = false, overdue = false)
}

private data class SagaGroup(val key: String, val name: String, val items: List<TaskItem>)

private fun groupSagas(items: List<TaskItem>, spaceOrder: List<String>): List<SagaGroup> {
    val rank = spaceOrder.mapIndexed { idx, name -> name.lowercase() to idx }.toMap()
    val grouped = items.groupBy { it.saga.trim() }
    return grouped.entries.sortedWith(
        compareBy<Map.Entry<String, List<TaskItem>>>(
            { it.key.isEmpty() },
            { rank[it.key.lowercase()] ?: Int.MAX_VALUE },
            { it.key.lowercase() }
        )
    ).map { (name, list) ->
        val sorted = list.sortedWith(
            compareBy<TaskItem>(
                { PriorityOrder[it.priority] ?: 1 },
                { it.dueAt.ifEmpty { "9999" } },
                { it.at }
            )
        )
        SagaGroup(key = "saga:$name", name = name.ifEmpty { "Unsorted" }, items = sorted)
    }
}

private sealed class ShelfRow {
    data class Header(val key: String, val title: String, val count: Int, val working: Boolean, val sagaForAdd: String?) : ShelfRow()
    data class TierDivider(val key: String, val label: String) : ShelfRow()
    data class Item(val item: TaskItem) : ShelfRow()
}

@Composable
fun TasksPanel(
    nav: Navigator,
    query: String,
    addOpen: Boolean,
    dismissAdd: () -> Unit,
    openAddForSaga: (String?) -> Unit
) {
    var selectedTaskId by remember { mutableStateOf<String?>(null) }
    var dueOnly by remember { mutableStateOf(false) }
    var mutationError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    nav.tasks.Content({ nav.refresh++ }) { board ->
        val q = query.trim().lowercase()
        val allOpen = board.items.filter { !it.isDone }
        val doneItems = board.items.filter { it.isDone }.sortedByDescending { it.doneAt }
        val dueItems = allOpen.filter { it.dueAt.isNotEmpty() }.sortedBy { it.dueAt }
        if (dueOnly && dueItems.isEmpty()) dueOnly = false

        val matches: (TaskItem) -> Boolean = { it ->
            if (q.isEmpty()) true
            else it.title.lowercase().contains(q) ||
                it.saga.lowercase().contains(q) ||
                it.note.lowercase().contains(q) ||
                it.ticket.lowercase().contains(q) ||
                it.steps.any { s -> s.text.lowercase().contains(q) || s.ticket.lowercase().contains(q) }
        }

        val filteredOpen = allOpen.filter(matches)
        val filteredDone = doneItems.filter(matches)
        val parked = filteredOpen.filter { it.priority == "park" }
        val active = filteredOpen.filter { it.priority != "park" }
        val spaceOrder = nav.tree.value?.spaces.orEmpty()
        val sagas = groupSagas(active, spaceOrder)

        val rows = remember(board, q, dueOnly, nav.collapsedTaskSagas, spaceOrder) {
            buildList {
                if (dueOnly) {
                    add(ShelfRow.Header("due", "Deadlines", dueItems.size, working = false, sagaForAdd = null))
                    dueItems.filter(matches).forEach { add(ShelfRow.Item(it)) }
                } else {
                    for (group in sagas) {
                        val folded = q.isEmpty() && group.key in nav.collapsedTaskSagas
                        val working = board.orchestrators[group.name] == true ||
                            board.orchestrators[group.name.lowercase()] == true
                        add(ShelfRow.Header(group.key, group.name, group.items.size, working, group.name))
                        if (!folded) {
                            val tiers = TierList.mapNotNull { (tierKey, label) ->
                                val bucket = group.items.filter { it.priority == tierKey }
                                if (bucket.isEmpty()) null else Triple(tierKey, label, bucket)
                            }
                            val multiTier = tiers.size > 1
                            if (!multiTier) {
                                group.items.forEach { add(ShelfRow.Item(it)) }
                            } else {
                                tiers.forEachIndexed { idx, (tierKey, label, bucket) ->
                                    if (idx > 0 || tierKey == "secondary") {
                                        add(ShelfRow.TierDivider("${group.key}:$tierKey", label))
                                    }
                                    bucket.forEach { add(ShelfRow.Item(it)) }
                                }
                            }
                        }
                    }
                    if (parked.isNotEmpty()) {
                        val folded = q.isEmpty() && ("park" in nav.collapsedTaskSagas)
                        add(ShelfRow.Header("park", "Parked", parked.size, working = false, sagaForAdd = null))
                        if (!folded) parked.forEach { add(ShelfRow.Item(it)) }
                    }
                    if (filteredDone.isNotEmpty()) {
                        val folded = q.isEmpty() && ("done" in nav.collapsedTaskSagas)
                        add(ShelfRow.Header("done", "Done", filteredDone.size, working = false, sagaForAdd = null))
                        if (!folded) filteredDone.take(25).forEach { add(ShelfRow.Item(it)) }
                    }
                }
            }
        }

        Column(Modifier.fillMaxSize()) {
            if (dueItems.isNotEmpty() || mutationError != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (dueItems.isNotEmpty()) {
                        val anyOverdue = dueItems.any { parseDueBadge(it.dueAt)?.overdue == true }
                        val tint = if (anyOverdue) Red else Amber
                        Row(
                            Modifier.height(28.dp).clip(RoundedCornerShape(8.dp))
                                .background(if (dueOnly) tint.copy(alpha = 0.22f) else Panel)
                                .border(BorderStroke(.5.dp, if (dueOnly) tint else Edge), RoundedCornerShape(8.dp))
                                .clickable { dueOnly = !dueOnly }
                                .padding(horizontal = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(Icons.Rounded.Schedule, null, Modifier.size(13.dp), tint = tint)
                            Text(
                                if (dueOnly) "Deadlines (${dueItems.size}) · All" else "${dueItems.size} due",
                                color = if (dueOnly) Paper else tint,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    mutationError?.let { err ->
                        Text(err, color = Red, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                }
            }

            if (rows.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Caption(if (q.isEmpty()) "No open threads" else "No matching threads", Dim)
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 28.dp)
                ) {
                    items(rows, key = { row ->
                        when (row) {
                            is ShelfRow.Header -> "h:${row.key}"
                            is ShelfRow.TierDivider -> "d:${row.key}"
                            is ShelfRow.Item -> "i:${row.item.id}"
                        }
                    }) { row ->
                        when (row) {
                            is ShelfRow.Header -> SagaHeaderRow(
                                row = row,
                                folded = row.key in nav.collapsedTaskSagas && q.isEmpty(),
                                canWrite = board.canWrite,
                                onToggle = { if (row.key != "due") nav.toggleTaskSagaCollapsed(row.key) },
                                onAdd = { row.sagaForAdd?.let(openAddForSaga) }
                            )
                            is ShelfRow.TierDivider -> TierDividerRow(row.label)
                            is ShelfRow.Item -> TaskShelfRow(row.item) {
                                selectedTaskId = row.item.id
                            }
                        }
                    }
                }
            }
        }

        val selectedTask = selectedTaskId?.let { id -> board.items.find { it.id == id } }
        if (selectedTask != null) {
            TaskBriefingSheet(
                item = selectedTask,
                canWrite = board.canWrite,
                dismiss = { selectedTaskId = null },
                onMutate = { op ->
                    mutationError = null
                    scope.launch {
                        try {
                            val updated = op()
                            nav.tasks.accept(updated)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            mutationError = e.message ?: "Update failed"
                        }
                    }
                }
            )
        }

        if (addOpen) {
            AddTaskSheet(
                initialSaga = nav.addTaskSaga.orEmpty(),
                sagas = (sagas.map { it.name } + spaceOrder).distinct().filter { it.isNotBlank() && it != "Unsorted" },
                dismiss = dismissAdd,
                onSubmit = { title, saga, priority, due ->
                    mutationError = null
                    dismissAdd()
                    scope.launch {
                        try {
                            val updated = Bridge.taskAdd(title, saga, priority, due)
                            nav.tasks.accept(updated)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            mutationError = e.message ?: "Could not add thread"
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun SagaHeaderRow(
    row: ShelfRow.Header,
    folded: Boolean,
    canWrite: Boolean,
    onToggle: () -> Unit,
    onAdd: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth()
            .padding(top = 14.dp, bottom = 2.dp, start = 16.dp, end = 12.dp)
            .height(30.dp)
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Text(
            row.title,
            color = Muted,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (row.working) {
            WorkingSpinner(size = 10.dp, stroke = 1.5.dp, color = Amber)
        }
        Spacer(Modifier.weight(1f))
        if (canWrite && row.sagaForAdd != null && !folded) {
            IconButton(onClick = onAdd, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Rounded.Add, "Add to ${row.title}", Modifier.size(16.dp), tint = Dim)
            }
        }
        Text(
            if (folded) "${row.count} ▸" else row.count.toString(),
            color = Dim,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun TierDividerRow(label: String) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(label, color = Dim.copy(alpha = 0.85f), fontSize = 10.5.sp, fontWeight = FontWeight.Medium)
        Box(Modifier.weight(1f).height(0.5.dp).background(Line))
    }
}

@Composable
private fun TaskShelfRow(item: TaskItem, onClick: () -> Unit) {
    val isCritical = !item.isDone && item.priority == "critical"
    val remaining = item.openStepCount
    val urgentDue = if (!item.isDone) parseDueBadge(item.dueAt)?.takeIf { it.urgent } else null

    // Inverted brightness: threads an agent is already carrying dim quietly; unheld threads stay bright.
    val titleColor = when {
        item.isDone -> Dim
        item.exclusiveWorking -> Muted
        item.priority == "secondary" || item.priority == "park" -> Muted
        else -> Paper
    }

    Box(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 1.dp)
    ) {
        if (isCritical) {
            Box(
                Modifier.align(Alignment.CenterStart)
                    .padding(start = 3.dp)
                    .width(2.5.dp)
                    .height(20.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Red.copy(alpha = 0.78f))
            )
        }
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = 44.dp)
                .padding(start = 12.dp, end = 10.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp)
        ) {
            TaskGlyph(item)
            Text(
                item.title,
                modifier = Modifier.weight(1f),
                color = titleColor,
                fontSize = 14.5.sp,
                lineHeight = 19.5.sp,
                fontWeight = if (isCritical && !item.exclusiveWorking) FontWeight.Medium else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (urgentDue != null) {
                val tint = if (urgentDue.overdue) Red else Amber
                Text(
                    urgentDue.label,
                    color = tint,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clip(RoundedCornerShape(5.dp))
                        .background(tint.copy(alpha = 0.14f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            if (remaining > 0 && !item.isDone) {
                Text(
                    remaining.toString(),
                    color = Dim,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun TaskGlyph(item: TaskItem, size: Dp = 16.dp) {
    if (item.exclusiveWorking) {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            WorkingSpinner(size = 14.dp, stroke = 1.8.dp, color = Amber)
        }
        return
    }
    val total = item.steps.size
    if (total == 0) {
        val dotColor = when {
            item.isDone -> TaskGreen
            item.priority == "critical" -> Paper
            else -> Dim
        }
        Box(Modifier.size(size), contentAlignment = Alignment.Center) {
            Box(Modifier.size(5.dp).background(dotColor, CircleShape))
        }
        return
    }
    val done = item.doneStepCount
    val ringColor = when {
        item.isDone -> TaskGreen
        item.priority == "critical" && done > 0 -> Paper
        done > 0 -> Muted
        else -> Dim
    }
    val sweep = when {
        item.isDone -> 360f
        done == 0 -> 0f
        else -> (minOf(7, maxOf(1, Math.round((done.toFloat() / total) * 8f))) * 45f)
    }
    Canvas(Modifier.size(size)) {
        val trackStroke = 1.6.dp.toPx()
        val arcStroke = 2.1.dp.toPx()
        val inset = arcStroke / 2f
        val arcSize = Size(this.size.width - arcStroke, this.size.height - arcStroke)
        drawArc(
            color = ringColor.copy(alpha = if (done == 0 && !item.isDone) 0.36f else 0.22f),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = trackStroke)
        )
        if (sweep > 0f) {
            drawArc(
                color = ringColor,
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = arcStroke, cap = StrokeCap.Round)
            )
        }
    }
}

@Composable
private fun TaskBriefingSheet(
    item: TaskItem,
    canWrite: Boolean,
    dismiss: () -> Unit,
    onMutate: (suspend () -> TaskBoard) -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var expandedSteps by remember(item.id) { mutableStateOf(emptySet<Int>()) }
    var showDoneSteps by remember(item.id) { mutableStateOf(false) }
    var showLinks by remember(item.id) { mutableStateOf(false) }
    var addingStep by remember(item.id) { mutableStateOf(false) }
    var newStepText by remember(item.id) { mutableStateOf("") }
    var confirmDrop by remember(item.id) { mutableStateOf(false) }

    val openSteps = item.steps.filter { !it.done }
    val doneSteps = item.steps.filter { it.done }
    val due = if (!item.isDone) parseDueBadge(item.dueAt) else null

    val peerLine = when {
        item.live && item.sharedTab -> "${item.peerRef} · shared"
        item.live && item.exclusiveWorking -> "${item.peerRef} · working"
        item.live -> "${item.peerRef} · live"
        item.resumable -> "${item.peerRef.ifBlank { "closed" }} · ${item.agent}"
        item.peerRef.isNotBlank() -> "${item.peerRef} · closed"
        else -> "unstarted"
    }
    val metaBits = listOfNotNull(
        item.saga.ifBlank { "unsorted" },
        item.priority.takeIf { it != "core" },
        item.phase.ifBlank { null },
        due?.detail
    ).joinToString(" · ")

    val taskTickets = item.ticket.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    Sheet(dismiss) {
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    item.title,
                    color = Paper,
                    fontSize = 18.5.sp,
                    lineHeight = 24.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    metaBits,
                    color = Muted,
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp
                )
            }

            if (item.note.isNotBlank()) {
                Text(
                    item.note,
                    color = Body,
                    fontSize = 14.5.sp,
                    lineHeight = 21.sp
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (item.steps.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "What's left · ${doneSteps.size} of ${item.steps.size} done",
                            color = Dim,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        if (doneSteps.isNotEmpty()) {
                            Text(
                                if (showDoneSteps) "Hide done" else "Show ${doneSteps.size} done",
                                color = Muted,
                                fontSize = 12.sp,
                                modifier = Modifier.clip(RoundedCornerShape(6.dp))
                                    .clickable { showDoneSteps = !showDoneSteps }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                openSteps.forEach { step ->
                    val expanded = step.num in expandedSteps
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (expanded) Ink else Color.Transparent)
                            .border(
                                width = if (expanded) 0.5.dp else 0.dp,
                                color = if (expanded) Edge else Color.Transparent,
                                shape = RoundedCornerShape(9.dp)
                            )
                            .clickable(enabled = step.hasMore || expanded) {
                                expandedSteps = if (expanded) expandedSteps - step.num else expandedSteps + step.num
                            }
                            .padding(
                                horizontal = if (expanded) 10.dp else 2.dp,
                                vertical = if (expanded) 9.dp else 5.dp
                            ),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                Modifier.size(22.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = canWrite) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onMutate { Bridge.taskStep(item.id, "done", num = step.num) }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    Modifier.size(14.dp)
                                        .border(1.4.dp, Dim, CircleShape)
                                )
                            }
                            Text(
                                step.text,
                                modifier = Modifier.weight(1f).padding(top = 1.dp),
                                color = Paper,
                                fontSize = 14.sp,
                                lineHeight = 19.5.sp,
                                maxLines = if (expanded) Int.MAX_VALUE else 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (!expanded && step.hasMore) {
                                Icon(
                                    Icons.Rounded.ChevronRight,
                                    "Expand step",
                                    Modifier.size(16.dp).padding(top = 2.dp),
                                    tint = Dim
                                )
                            }
                        }
                        if (expanded && step.detail.isNotBlank()) {
                            Text(
                                step.detail,
                                color = Muted,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                modifier = Modifier.padding(start = 32.dp)
                            )
                        }
                        if (expanded && (step.prs.isNotEmpty() || step.tickets.isNotEmpty())) {
                            FlowRow(
                                modifier = Modifier.padding(start = 32.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                step.prs.forEach { num ->
                                    RefChip("#$num") { copyToClipboard(context, "#$num") }
                                }
                                step.tickets.forEach { tk ->
                                    RefChip(tk) { copyToClipboard(context, tk) }
                                }
                            }
                        }
                    }
                }

                if (showDoneSteps && doneSteps.isNotEmpty()) {
                    doneSteps.take(15).forEach { step ->
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                Modifier.size(22.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = canWrite) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onMutate { Bridge.taskStep(item.id, "open", num = step.num) }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    Modifier.size(14.dp).background(TaskGreen, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Rounded.Check, null, Modifier.size(10.dp), tint = Ink)
                                }
                            }
                            Text(
                                step.text,
                                modifier = Modifier.weight(1f),
                                color = Dim,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                if (canWrite && !item.isDone) {
                    if (!addingStep) {
                        Text(
                            "+ Add step",
                            color = Muted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.clip(RoundedCornerShape(6.dp))
                                .clickable { addingStep = true }
                                .padding(horizontal = 4.dp, vertical = 4.dp)
                        )
                    } else {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(9.dp))
                                    .background(Ink).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(9.dp))
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                if (newStepText.isEmpty()) Text("Short action…", color = Dim, fontSize = 14.sp)
                                BasicTextField(
                                    value = newStepText,
                                    onValueChange = { newStepText = it },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 14.sp),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = {
                                        val txt = newStepText.trim()
                                        if (txt.isNotEmpty()) {
                                            newStepText = ""
                                            addingStep = false
                                            onMutate { Bridge.taskStep(item.id, "add", text = txt) }
                                        }
                                    }),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            TextButton(onClick = {
                                val txt = newStepText.trim()
                                if (txt.isNotEmpty()) {
                                    newStepText = ""
                                    addingStep = false
                                    onMutate { Bridge.taskStep(item.id, "add", text = txt) }
                                } else {
                                    addingStep = false
                                }
                            }) {
                                Text(if (newStepText.isBlank()) "Cancel" else "Add")
                            }
                        }
                    }
                }
            }

            if (item.prs.isNotEmpty() || taskTickets.isNotEmpty()) {
                Rule()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val summary = listOfNotNull(
                        item.prs.takeIf { it.isNotEmpty() }?.let { "${it.size} ${if (it.size == 1) "PR" else "PRs"}" },
                        taskTickets.joinToString(", ").ifBlank { null }
                    ).joinToString(" · ")
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(7.dp))
                            .clickable { showLinks = !showLinks }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(if (showLinks) "▾" else "▸", color = Dim, fontSize = 12.sp)
                        Text(summary, color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    if (showLinks) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            item.prs.forEach { num ->
                                RefChip("#$num") { copyToClipboard(context, "#$num") }
                            }
                            taskTickets.forEach { tk ->
                                RefChip(tk) { copyToClipboard(context, tk) }
                            }
                        }
                    }
                }
            }

            Rule()
            if (canWrite) {
                SegmentedRow(
                    options = PriorityOptions,
                    selected = PriorityOptions.find { it.first == item.priority } ?: PriorityOptions[1],
                    label = { it.second }
                ) { (nextKey, _) ->
                    if (nextKey != item.priority) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onMutate { Bridge.taskSet(item.id, "priority", priority = nextKey) }
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(
                    Modifier.weight(1f)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            copyToClipboard(context, item.id)
                        }
                        .padding(vertical = 2.dp)
                ) {
                    Text(peerLine, color = Dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(item.id, color = Dim.copy(alpha = 0.75f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (canWrite) {
                    TextButton(onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onMutate { Bridge.taskSet(item.id, if (item.isDone) "open" else "done") }
                        dismiss()
                    }) {
                        Text(if (item.isDone) "Reopen" else "Done", color = TaskGreen)
                    }
                    if (!confirmDrop) {
                        TextButton(onClick = { confirmDrop = true }) {
                            Text("Drop", color = Muted)
                        }
                    } else {
                        TextButton(onClick = {
                            onMutate { Bridge.taskSet(item.id, "drop") }
                            dismiss()
                        }) {
                            Text("Confirm drop", color = Red)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RefChip(label: String, onClick: () -> Unit) {
    Text(
        label,
        color = Body,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.clip(RoundedCornerShape(6.dp))
            .background(Panel)
            .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    )
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("herdr", text))
    Toast.makeText(context, "Copied $text", Toast.LENGTH_SHORT).show()
}

@Composable
private fun AddTaskSheet(
    initialSaga: String,
    sagas: List<String>,
    dismiss: () -> Unit,
    onSubmit: (title: String, saga: String, priority: String, due: String) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var saga by remember { mutableStateOf(initialSaga) }
    var priority by remember { mutableStateOf("core") }
    var due by remember { mutableStateOf("") }
    var showMore by remember { mutableStateOf(initialSaga.isNotBlank()) }

    Sheet(dismiss) {
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Heading("Add thread")
            Box(
                Modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(10.dp))
                    .background(Ink).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (title.isEmpty()) Text("Short thread title…", color = Dim, fontSize = 15.sp)
                BasicTextField(
                    value = title,
                    onValueChange = { title = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 15.sp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        if (title.isNotBlank()) onSubmit(title, saga, priority, due)
                    }),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (showMore) "Hide options" else "Area, tier & deadline…",
                    color = Muted,
                    fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp))
                        .clickable { showMore = !showMore }
                        .padding(vertical = 4.dp, horizontal = 4.dp)
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = dismiss) { Text("Cancel", color = Muted) }
                Button(
                    onClick = { if (title.isNotBlank()) onSubmit(title, saga, priority, due) },
                    enabled = title.isNotBlank()
                ) { Text("Add") }
            }

            if (showMore) {
                if (sagas.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Caption("Area")
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            sagas.forEach { name ->
                                val selected = saga.equals(name, ignoreCase = true)
                                Text(
                                    name,
                                    color = if (selected) Paper else Muted,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    modifier = Modifier.clip(RoundedCornerShape(7.dp))
                                        .background(if (selected) Color(0xFF1E222E) else Ink)
                                        .border(BorderStroke(.5.dp, if (selected) Paper else Edge), RoundedCornerShape(7.dp))
                                        .clickable { saga = if (selected) "" else name }
                                        .padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Caption("Urgency")
                    SegmentedRow(
                        options = PriorityOptions,
                        selected = PriorityOptions.find { it.first == priority } ?: PriorityOptions[1],
                        label = { it.second }
                    ) { priority = it.first }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Caption("Deadline")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("" to "None", "today" to "Today", "tomorrow" to "Tomorrow", "+3d" to "+3d", "+1w" to "+1w").forEach { (v, lbl) ->
                            val selected = due == v
                            Text(
                                lbl,
                                color = if (selected) Paper else Muted,
                                fontSize = 12.5.sp,
                                modifier = Modifier.clip(RoundedCornerShape(7.dp))
                                    .background(if (selected) Color(0xFF1E222E) else Ink)
                                    .border(BorderStroke(.5.dp, if (selected) Paper else Edge), RoundedCornerShape(7.dp))
                                    .clickable { due = v }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
