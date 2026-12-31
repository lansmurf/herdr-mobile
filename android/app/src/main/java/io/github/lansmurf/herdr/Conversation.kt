package io.github.lansmurf.herdr

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.*

private val AnchorHeight = 40.dp
private val legacyPhonePrefix = Regex("""^\[via:\s*phone[^\]]*\]\s*""")

private fun cleanPromptText(text: String) = text.trimStart().replace(legacyPhonePrefix, "").trim()

private data class OptimisticTurn(val id: String, val text: String, val status: String, val active: Boolean, val warn: Boolean)

@Composable
fun Conversation(peer: Peer, nav: Navigator, voice: Outbox, current: Boolean, spaces: () -> Unit, switchPeer: (Peer) -> Unit) {
    val owner = LocalLifecycleOwner.current
    val density = LocalDensity.current
    val anchorPx = remember(density) { with(density) { (AnchorHeight + 1.dp).roundToPx() } }
    val feed = nav.thread
    val data = feed.value
    val sent = voice.lastSent[peer.terminal]
    val position = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val live = nav.tree.value?.peer(peer.terminal) ?: peer
    val working = live.activity == ActivityState.Working
    val isGoal = live.goal || data?.goal == true
    val helpers = data?.helpers.orEmpty()
    var helpersOpen by remember { mutableStateOf(false) }
    val messages = data?.messages.orEmpty()
    val recentUserTexts = remember(messages) {
        messages.filter { it.role == "user" }.takeLast(10).map { cleanPromptText(it.text) }
    }
    val recentUserSet = remember(recentUserTexts) { recentUserTexts.toSet() }
    val optimistic = remember(voice.messages.toList(), voice.sending.toList(), voice.sentTimes.toMap(),
        recentUserTexts, peer.terminal, live.activity) {
        val now = SystemClock.elapsedRealtime()
        voice.messages.filter { it.turn.target == peer.terminal && !it.legacyClip }.mapNotNull { msg ->
            val inFlight = msg.turn.id in voice.sending
            val clean = msg.text.trim()
            val t = voice.sentTimes[msg.turn.id]
            val landed = if (msg.receipt?.optString("mode") == "file") {
                val fn = msg.receipt.optString("filename")
                fn.isNotEmpty() && recentUserTexts.any { fn in it }
            } else clean in recentUserSet
            when {
                inFlight -> OptimisticTurn(msg.turn.id, clean,
                    if (msg.attachment != null) "Uploading…" else "Sending…", true, false)
                msg.receipt == null -> OptimisticTurn(msg.turn.id, clean, "Not sent · tap Send below", false, true)
                t != null && now - t < 300_000L && !landed -> {
                    val label = when (live.activity) {
                        ActivityState.Working -> "Queued · agent working"
                        ActivityState.Waiting -> "Queued · waiting for reply"
                        else -> "Delivered · waiting for reply"
                    }
                    OptimisticTurn(msg.turn.id, clean, label, true, false)
                }
                else -> null
            }
        }
    }
    val latest = messages.indexOfLast { it.role == "assistant" && it.text.isNotBlank() }
    val latestId = messages.getOrNull(latest)?.id
    val visible by remember(position, latestId) {
        derivedStateOf { latestId != null && position.layoutInfo.visibleItemsInfo.any { it.key == latestId } }
    }
    val interactive = current && nav.questions == null
    val lifecycle by owner.lifecycle.currentStateAsState()
    LaunchedEffect(current, lifecycle, visible, data?.turn, live.turn, live.seen, feed.error) {
        if (current && lifecycle == Lifecycle.State.RESUMED && visible && data?.turn == live.turn &&
            live.seen < live.turn && feed.error == null && !live.running) nav.mark(peer.terminal, live.turn)
    }
    var previousSend by remember { mutableStateOf(sent) }
    var previousReply by remember { mutableStateOf<String?>(null) }
    var previousOptimistic by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(current, data != null, latestId, messages.lastOrNull()?.id, sent, optimistic.size) {
        if (!current || data == null) return@LaunchedEffect
        val sending = previousSend != sent || optimistic.size > previousOptimistic
        val newReply = previousReply != latestId
        val follow = !position.canScrollForward || position.layoutInfo.visibleItemsInfo.any { it.key == previousReply }
        previousSend = sent
        previousReply = latestId
        previousOptimistic = optimistic.size
        val initial = !loaded
        loaded = true
        val sentAppeared = !initial && messages.lastOrNull()?.role == "user" && sent != null &&
            SystemClock.elapsedRealtime() - sent < 20000L
        val total = messages.size + optimistic.size
        when {
            sending || sentAppeared -> position.animateScrollToItem(total)
            initial -> {
                val start = if (optimistic.isNotEmpty()) total else if (latest >= 0) latest else messages.size
                val hasPromptAbove = nav.showPromptAnchor && optimistic.isEmpty() && start > 0 && messages.take(start).any { it.isPrompt }
                position.scrollToItem(start, if (hasPromptAbove) -anchorPx else 0)
            }
            latest >= 0 && newReply && follow -> {
                val hasPromptAbove = nav.showPromptAnchor && latest > 0 && messages.take(latest).any { it.isPrompt }
                position.animateScrollToItem(latest, if (hasPromptAbove) -anchorPx else 0)
            }
            latest < 0 && follow -> position.animateScrollToItem(total)
        }
    }
    val waiting = data?.waiting ?: nav.tree.value?.waiting.orEmpty().filter { it.binding.terminal == peer.terminal }
    val docs = data?.docs.orEmpty()
    val openDoc = remember(nav) { { name: String -> nav.openDoc(name) } }
    val chooseOption = remember(voice) {
        { option: String ->
            voice.draft = if (voice.draft.isBlank()) option else voice.draft.trimEnd() + " " + option
        }
    }
    val heights = remember(peer.terminal) { mutableStateMapOf<String, Int>() }
    val clippedPrompts = remember(peer.terminal) { mutableStateMapOf<String, Boolean>() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(58.dp).padding(start = 8.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = spaces) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
            Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(onClick = spaces),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.weight(1f, fill = false), verticalAlignment = Alignment.CenterVertically) {
                    Text(live.space, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 76.dp))
                    Text(" / ", color = Muted)
                    Text(live.name, Modifier.weight(1f, fill = false), fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                if (isGoal) GoalBadge()
            }
            val previousPeer = if (nav.showQuickReturn) nav.recent.firstOrNull { it != peer.terminal }
                ?.let { nav.tree.value?.peer(it) } else null
            if (previousPeer != null) {
                Box(Modifier.heightIn(min = 44.dp).clickable { switchPeer(previousPeer) }.padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center) {
                    Row(Modifier.height(32.dp)
                        .background(Color(0xFF151820), RoundedCornerShape(16.dp))
                        .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(16.dp))
                        .padding(horizontal = 10.dp).widthIn(max = 128.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(Icons.Rounded.SwapHoriz, "Previous peer", Modifier.size(15.dp), tint = Muted)
                        Text(previousPeer.name, color = Body, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (live.activity != ActivityState.Quiet) Row(Modifier.clickable { nav.refresh++ }.heightIn(min = 48.dp)
                .padding(start = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ActivityGlyph(live.activity)
                Caption(live.activity.label, live.activity.tint)
            }
        }
        Rule()
        if (waiting.isNotEmpty() || helpers.isNotEmpty() || docs.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (waiting.isNotEmpty()) TextButton(onClick = { nav.questions = waiting }) {
                    Dot(Amber)
                    Spacer(Modifier.width(7.dp))
                    Caption(if (waiting.size == 1) "1 question" else "${waiting.size} questions", Paper)
                }
                if (helpers.isNotEmpty()) {
                    val activeHelpers = helpers.count { it.activity == ActivityState.Working }
                    val label = when {
                        activeHelpers > 0 -> "${helpers.size} subagents · $activeHelpers active"
                        helpers.size == 1 -> "1 subagent"
                        else -> "${helpers.size} subagents"
                    }
                    TextButton(onClick = { helpersOpen = true }) {
                        if (activeHelpers > 0) WorkingSpinner(9.dp, 1.4.dp, Paper)
                        else Icon(Icons.Rounded.AccountTree, null, Modifier.size(15.dp), tint = Muted)
                        Spacer(Modifier.width(6.dp))
                        Caption(label, if (activeHelpers > 0) Paper else Muted)
                    }
                }
                docs.forEach { doc ->
                    TextButton(onClick = { openDoc(doc) }) {
                        Icon(Icons.Rounded.Description, null, Modifier.size(15.dp), tint = Muted)
                        Spacer(Modifier.width(6.dp))
                        Caption(doc)
                    }
                }
            }
            Rule()
        }
        Box(Modifier.weight(1f)) {
            Column(Modifier.fillMaxSize()) {
                feed.Content({ nav.refresh++ }) {
                    LazyColumn(Modifier.fillMaxSize(), state = position, contentPadding = Gutter) {
                        if (messages.isEmpty() && optimistic.isEmpty()) item { Caption(if (working) "Working…" else "No turns yet") }
                        itemsIndexed(messages, key = { _, entry -> entry.id }, contentType = { _, entry -> entry.role }) { index, entry ->
                            val gap = when {
                                entry.isPrompt -> 28.dp
                                messages.getOrNull(index - 1)?.isPrompt == true -> 12.dp
                                index > 0 -> 20.dp
                                else -> 0.dp
                            }
                            Column(Modifier.onSizeChanged { heights[entry.id] = it.height }.padding(top = gap)) {
                                TurnView(entry, index == latest, working && index == messages.lastIndex,
                                    interactive && voice.ready && voice.target == peer.terminal,
                                    clippedPrompts, chooseOption, if (interactive) openDoc else null)
                            }
                        }
                        items(optimistic, key = { "opt/${it.id}" }, contentType = { "optimistic" }) { item ->
                            Column(Modifier.fillMaxWidth().padding(top = 20.dp), horizontalAlignment = Alignment.End,
                                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(item.text, Modifier.fillMaxWidth(.85f).wrapContentWidth(Alignment.End)
                                    .background(Color(0xFF171920), RoundedCornerShape(14.dp))
                                    .border(BorderStroke(.5.dp, if (item.warn) Amber else Color(0xFF2B3040)), RoundedCornerShape(14.dp))
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                    color = Paper)
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.padding(end = 4.dp)) {
                                    Dot(if (item.warn) Amber else Muted, item.active)
                                    Caption(item.status, if (item.warn) Amber else Muted)
                                }
                            }
                        }
                        item("bottom") { Spacer(Modifier.height(1.dp)) }
                    }
                }
            }
            if (nav.showPromptAnchor) PromptAnchor(messages, position, anchorPx, Modifier.align(Alignment.TopCenter))
            val above by remember(position, heights, messages) {
                derivedStateOf {
                    val info = position.layoutInfo
                    val last = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf false
                    val screen = info.viewportEndOffset - info.viewportStartOffset
                    val unseen = (last.index + 1 until messages.size)
                    val average = info.visibleItemsInfo.sumOf { it.size } / info.visibleItemsInfo.size
                    val remaining = last.offset + last.size + info.afterContentPadding - info.viewportEndOffset +
                        unseen.sumOf { heights[messages[it].id] ?: average }
                    position.canScrollForward && remaining > screen
                }
            }
            if (above) OutlinedIconButton(onClick = { scope.launch {
                position.animateScrollToItem(position.layoutInfo.totalItemsCount - 1)
            } }, border = BorderStroke(.5.dp, Edge),
                colors = IconButtonDefaults.outlinedIconButtonColors(containerColor = Panel, contentColor = Paper),
                modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp).size(40.dp)) {
                Icon(Icons.Rounded.ArrowDownward, "Latest turn")
            }
        }
        if (voice.target == peer.terminal) Composer(voice, live, current)
    }
    if (helpersOpen) SubagentsSheet(helpers) { helpersOpen = false }
}

@Composable
private fun SubagentsSheet(helpers: List<Helper>, dismiss: () -> Unit) {
    var selected by remember { mutableStateOf<Helper?>(null) }
    var tailText by remember { mutableStateOf<String?>(null) }
    var tailError by remember { mutableStateOf<String?>(null) }
    var tailLoading by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(selected?.address, reloadTick) {
        val target = selected?.address?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        tailLoading = true
        tailError = null
        try {
            tailText = Bridge.tail(target)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { tailError = e.message ?: "Could not load terminal tail" }
        finally { tailLoading = false }
    }

    Sheet(dismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Heading(if (helpers.size == 1) "1 subagent" else "${helpers.size} subagents", Modifier.weight(1f))
                if (selected != null) TextButton(onClick = { selected = null; tailText = null; tailError = null }) {
                    Text("All")
                }
            }
            val current = selected
            if (current != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActivityGlyph(current.activity)
                    Text(current.name, Modifier.weight(1f), color = Paper, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = { reloadTick++ }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Rounded.Refresh, "Refresh tail", Modifier.size(18.dp), tint = Muted)
                    }
                }
                val meta = listOf(current.app, current.host, current.address).filter(String::isNotBlank).joinToString(" · ")
                if (meta.isNotBlank()) Caption(meta, Dim)
                if (tailLoading && tailText == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                }
                tailError?.let { Caption(it, Amber) }
                tailText?.let { raw ->
                    val scroll = rememberScrollState()
                    LaunchedEffect(raw) { scroll.scrollTo(scroll.maxValue) }
                    SelectionContainer {
                        Text(raw.ifBlank { "(empty output)" },
                            Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 360.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Ink)
                                .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                                .verticalScroll(scroll)
                                .padding(12.dp),
                            color = Body, fontSize = 11.5.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            } else {
                helpers.forEachIndexed { idx, h ->
                    val peekable = h.address.isNotBlank()
                    val rowMod = if (peekable) Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .clickable { selected = h; tailText = null; tailError = null }
                        .padding(vertical = 10.dp, horizontal = 4.dp)
                    else Modifier.fillMaxWidth().padding(vertical = 10.dp, horizontal = 4.dp)
                    Column(rowMod, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ActivityGlyph(h.activity)
                            Text(h.name, Modifier.weight(1f), color = Paper, fontSize = 14.5.sp,
                                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (h.kind == "headless") "headless" else "subagent", color = Muted,
                                fontSize = 11.sp, modifier = Modifier.clip(RoundedCornerShape(5.dp))
                                    .background(Ink).padding(horizontal = 6.dp, vertical = 2.dp))
                            if (peekable) Icon(Icons.Rounded.ChevronRight, null, Modifier.size(16.dp), tint = Dim)
                        }
                        val sub = listOf(
                            h.status.takeIf { it.isNotBlank() },
                            h.app.takeIf { it.isNotBlank() },
                            h.host.takeIf { it.isNotBlank() }
                        ).filterNotNull().joinToString(" · ")
                        if (sub.isNotBlank()) Caption(sub, Dim, Modifier.padding(start = 23.dp))
                        if (h.title.isNotBlank()) {
                            Text(h.title, color = Muted, fontSize = 13.sp, lineHeight = 18.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 23.dp))
                        }
                    }
                    if (idx < helpers.lastIndex) Rule()
                }
            }
        }
    }
}

@Composable
private fun PromptAnchor(messages: List<Entry>, position: LazyListState, anchorPx: Int, modifier: Modifier = Modifier) {
    val prompt by remember(messages, position, anchorPx) {
        derivedStateOf {
            val visible = position.layoutInfo.visibleItemsInfo
            val first = (visible.firstOrNull { it.offset >= 0 || it.offset + it.size > anchorPx } ?: visible.firstOrNull())?.key
            val top = messages.indexOfFirst { it.id == first }
            if (top <= 0) null
            else (top - 1 downTo 0).firstOrNull { messages[it].isPrompt }
        }
    }
    var lastShown by remember { mutableStateOf<Pair<Int, String>?>(null) }
    val currentPrompt = prompt?.let { index -> messages.getOrNull(index)?.let { index to it.text } }
    if (currentPrompt != null) lastShown = currentPrompt
    val scope = rememberCoroutineScope()
    AnimatedVisibility(visible = currentPrompt != null, modifier = modifier.fillMaxWidth(),
        enter = fadeIn(tween(110)), exit = fadeOut(tween(110))) {
        val shown = currentPrompt ?: lastShown ?: return@AnimatedVisibility
        val label = remember(shown.second) { "You: " + cleanPromptText(shown.second).replace(Regex("\\s+"), " ") }
        Column(Modifier.fillMaxWidth().background(Color(0xFF0D0E12))) {
            Row(Modifier.fillMaxWidth().clickable { scope.launch { position.animateScrollToItem(shown.first, 0) } }
                .height(AnchorHeight).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), color = Muted, fontSize = 12.5.sp, lineHeight = 18.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Rounded.ArrowUpward, "Jump to prompt", Modifier.padding(start = 8.dp).size(15.dp), tint = Muted)
            }
            Rule()
        }
    }
}

private val Entry.isPrompt get() = role == "user" && text.isNotBlank() && !text.trimStart().startsWith("<hc from=")

@Composable
private fun UserTurn(entry: Entry, clippedPrompts: MutableMap<String, Boolean>) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    if (!entry.isPrompt) {
        val note = remember(entry.text) {
            entry.text.replace(Regex("""</?hc(?:\s+from=[^>]*)?>"""), "").trim()
        }
        Text(note, Modifier.fillMaxWidth().clickable { expanded = !expanded }, color = Muted,
            fontSize = 12.5.sp, lineHeight = 18.sp, maxLines = if (expanded) Int.MAX_VALUE else 2,
            overflow = TextOverflow.Ellipsis)
        return
    }
    val display = remember(entry.text) { cleanPromptText(entry.text) }
    val clipped = clippedPrompts[entry.id] == true
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        SelectionContainer {
            Text(display, Modifier.fillMaxWidth(.85f).wrapContentWidth(Alignment.End)
                .background(Color(0xFF171920), RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
                maxLines = if (expanded) Int.MAX_VALUE else 8, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded && it.hasVisualOverflow && !clipped) clippedPrompts[entry.id] = true })
        }
        if (clipped) {
            Caption(if (expanded) "Show less" else "Show all", Muted,
                Modifier.clickable { expanded = !expanded }.padding(top = 6.dp, bottom = 2.dp, start = 8.dp, end = 4.dp))
        }
    }
}

private fun action(text: String): String {
    val label = text.removePrefix("run_command: ").trim()
    return if (label.matches(Regex("[a-zA-Z_]+"))) label.replace('_', ' ') else label
}

@Composable
private fun TurnView(entry: Entry, latest: Boolean, active: Boolean, canChoose: Boolean,
                     clippedPrompts: MutableMap<String, Boolean>,
                     choose: (String) -> Unit, doc: ((String) -> Unit)?) {
    if (entry.role == "user") {
        UserTurn(entry, clippedPrompts)
        return
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (entry.tools.isNotEmpty()) {
            var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
            val count = entry.tools.size
            Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (active) {
                    ActivityGlyph(ActivityState.Working)
                    Text(action(entry.tools.last()), color = Muted, fontSize = 12.5.sp, lineHeight = 18.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                } else {
                    Caption(if (count == 1) "1 action" else "$count actions")
                    Icon(if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                        if (expanded) "Collapse actions" else "Expand actions", Modifier.size(14.dp), Muted)
                }
            }
            if (expanded) SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    entry.tools.forEach { Text(action(it), color = Muted, fontSize = 13.5.sp, lineHeight = 19.sp) }
                }
            }
        }
        if (entry.text.isNotBlank()) ReplyView(entry.text, latest, canChoose, choose, doc)
    }
}
