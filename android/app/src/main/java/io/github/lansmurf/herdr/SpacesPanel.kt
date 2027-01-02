@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package io.github.lansmurf.herdr

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

val Edge = Color(0xFF262932)
private val RailBg = Color(0xFF0D0E12)
private val Selected = Color(0xFF171A21)
private val TileBg = Color(0xFF111319)
private val SubtleLine = Color(0xFF16181F)
private val PreviewInk = Color(0xFF7D8391)
private val DetailedInk = Color(0xFFA6ACB8)

@Composable
fun SpacesPanel(nav: Navigator, updater: Updater, active: Boolean, resume: () -> Unit, enter: (Peer) -> Unit) {
    val focus = LocalFocusManager.current
    val query = nav.query
    var settingsOpen by remember { mutableStateOf(false) }
    var newPeerOpen by remember { mutableStateOf(false) }
    var addTaskOpen by remember { mutableStateOf(false) }
    var machinesOpen by remember { mutableStateOf(false) }
    var manageSpacesOpen by remember { mutableStateOf(false) }
    val activeMachine = MachineStore.active
    val online = nav.tree.value?.online == true && nav.tree.error == null
    val tasksAvailable = nav.tree.value?.hasTasksExtension == true && nav.showTasksExtension
    val capturesAvailable = nav.tree.value?.hasCapturesExtension == true && nav.showCapturesExtension
    val shelfAvailable = tasksAvailable || capturesAvailable
    val showingTasks = shelfAvailable && nav.showTasks
    val showingCold = showingTasks && (nav.showCold && capturesAvailable || !tasksAvailable)
    val currentPeer = if (nav.showQuickReturn && query.isEmpty() && !showingTasks) nav.peer else null
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(50.dp).padding(start = 12.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.height(34.dp).clip(RoundedCornerShape(10.dp))
                .background(Selected).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                .clickable { focus.clearFocus(); machinesOpen = true }
                .padding(start = 10.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(7.dp).background(if (online) Color(0xFF22C55E) else Amber, CircleShape))
                Text(activeMachine?.name ?: "Link", color = Paper, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp))
                Icon(Icons.Rounded.KeyboardArrowDown, "Switch machine", Modifier.size(16.dp), tint = Muted)
            }
            Spacer(Modifier.weight(1f))
            val activePeers = nav.tree.value?.peers.orEmpty().filter { it.activity != ActivityState.Quiet }
            if (shelfAvailable) {
                Row(Modifier.height(32.dp).clip(RoundedCornerShape(9.dp))
                    .background(if (showingTasks) Color(0xFF1E222E) else Selected)
                    .border(BorderStroke(.5.dp, if (showingTasks) Paper else Edge), RoundedCornerShape(9.dp))
                    .clickable {
                        focus.clearFocus()
                        nav.showTasks = !nav.showTasks
                    }.padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(Icons.Rounded.Checklist, "Tasks", Modifier.size(15.dp), tint = if (showingTasks) Paper else Muted)
                    Caption(if (tasksAvailable) "Tasks" else "Cold", if (showingTasks) Paper else Muted)
                }
            }
            if (!showingTasks && (activePeers.isNotEmpty() || nav.showActive)) {
                val anyWorking = activePeers.any { it.activity == ActivityState.Working }
                Row(Modifier.height(32.dp).clip(RoundedCornerShape(9.dp))
                    .background(if (nav.showActive) Color(0xFF1E222E) else Selected)
                    .border(BorderStroke(.5.dp, if (nav.showActive) Paper else Edge), RoundedCornerShape(9.dp))
                    .clickable {
                        focus.clearFocus()
                        nav.showActive = !nav.showActive
                    }.padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Dot(Paper, working = anyWorking)
                    Caption(activePeers.size.toString(), Paper)
                }
            }
            val waiting = nav.tree.value?.waiting.orEmpty()
            if (!showingTasks && waiting.isNotEmpty()) {
                Row(Modifier.height(32.dp).clip(RoundedCornerShape(9.dp))
                    .background(Selected).clickable {
                        focus.clearFocus()
                        nav.questions = waiting
                    }.padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Dot(Amber)
                    Caption(waiting.size.toString(), Paper)
                }
            }
            IconButton(onClick = {
                focus.clearFocus()
                if (showingTasks) {
                    nav.addTaskSaga = null
                    addTaskOpen = true
                } else {
                    newPeerOpen = true
                }
            }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Add, if (showingTasks) "Add thread" else "New peer", Modifier.size(22.dp), tint = Paper)
            }
            IconButton(onClick = { focus.clearFocus(); settingsOpen = true }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Tune, "Display settings", Modifier.size(20.dp), tint = Muted)
            }
            IconButton(onClick = { nav.refresh++ }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Refresh, "Refresh", Modifier.size(20.dp), tint = Muted)
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
            .height(38.dp).clip(RoundedCornerShape(10.dp))
            .background(Panel).padding(horizontal = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Search, null, Modifier.size(18.dp), tint = Dim)
            BasicTextField(query, { nav.query = it }, Modifier.weight(1f).padding(start = 8.dp),
                enabled = active, singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 14.5.sp),
                cursorBrush = SolidColor(Paper)) { input ->
                Box {
                    if (query.isEmpty()) Text(
                        when {
                            showingCold -> "Search cold captures"
                            showingTasks -> "Search threads"
                            else -> "Search spaces and peers"
                        },
                        color = Dim,
                        fontSize = 14.5.sp
                    )
                    input()
                }
            }
            if (query.isNotEmpty()) IconButton(onClick = { nav.query = ""; focus.clearFocus() },
                modifier = Modifier.size(28.dp)) {
                Icon(Icons.Rounded.Close, "Clear search", Modifier.size(16.dp), tint = Muted)
            }
        }
        Rule()
        UpdateStrip(updater)
        nav.choosingFor?.let { binding ->
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Caption("Discuss · ${binding.label}", modifier = Modifier.weight(1f))
                IconButton(onClick = { nav.choosingFor = null }) { Icon(Icons.Rounded.Close, "Remove context") }
            }
            Rule()
        }
        if (showingTasks) {
            if (tasksAvailable && capturesAvailable) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                    SegmentedRow(
                        options = listOf(false to "Shelf", true to "Cold"),
                        selected = if (showingCold) (true to "Cold") else (false to "Shelf"),
                        label = { it.second }
                    ) { (cold, _) ->
                        nav.showCold = cold
                    }
                }
            }
            if (showingCold) {
                CapturesPanel(nav = nav, query = query.trim())
            } else {
                TasksPanel(
                    nav = nav,
                    query = query.trim(),
                    addOpen = addTaskOpen,
                    dismissAdd = { addTaskOpen = false },
                    openAddForSaga = { saga ->
                        nav.addTaskSaga = saga
                        addTaskOpen = true
                    }
                )
            }
        } else {
            nav.tree.Content({ nav.refresh++ }) { tree ->
                if (!tree.online) Caption("${tree.offlineReason} · Snapshot ${date(tree.at)}",
                    modifier = Modifier.padding(12.dp))
                SpaceTabs(tree, nav, query.trim(), currentPeer, resume,
                    onManageSpaces = { focus.clearFocus(); manageSpacesOpen = true }) { peer ->
                    nav.query = ""
                    enter(peer)
                }
            }
        }
    }
    if (machinesOpen) MachinesSheet(
        activeOnline = online,
        dismiss = { machinesOpen = false },
        onSelect = {
            machinesOpen = false
            nav.onMachineSwitched()
        },
        onLinkNew = {
            machinesOpen = false
            nav.linkingMachine = true
        }
    )
    if (settingsOpen) SettingsSheet(
        nav = nav,
        updater = updater,
        onManageSpaces = { manageSpacesOpen = true },
        dismiss = { settingsOpen = false }
    )
    if (manageSpacesOpen) ManageSpacesSheet(nav) { manageSpacesOpen = false }
    if (newPeerOpen) NewPeerSheet(nav, { newPeerOpen = false }) { created ->
        newPeerOpen = false
        nav.query = ""
        enter(created)
    }
}

private enum class AgentChoice(val id: String, val label: String) {
    Neon("neon", "Neon"),
    Astra("astra", "Astra"),
    Claude("claude", "Claude"),
    Pi("pi", "Pi"),
}

@Composable
private fun NewPeerSheet(nav: Navigator, dismiss: () -> Unit, created: (Peer) -> Unit) {
    val spaces = nav.tree.value?.spaces.orEmpty()
    val defaultSpace = nav.drilledSpace?.takeIf { it in spaces }
        ?: nav.selectedSpace?.takeIf { it in spaces }
        ?: spaces.firstOrNull().orEmpty()
    var space by remember(spaces) { mutableStateOf(defaultSpace) }
    var agent by remember { mutableStateOf(AgentChoice.Neon) }
    var name by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var turnId by remember { mutableStateOf(UUID.randomUUID().toString()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun resetTurn() {
        turnId = UUID.randomUUID().toString()
        error = null
    }

    Sheet(dismiss, locked = busy) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Heading("New peer")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption("Space")
                if (spaces.isEmpty()) {
                    Caption("Waiting for spaces…", Dim)
                } else {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        spaces.forEach { sp ->
                            val active = sp == space
                            Box(Modifier.height(34.dp).clip(RoundedCornerShape(9.dp))
                                .background(if (active) Color(0xFF1E212B) else Ink)
                                .border(BorderStroke(.5.dp, if (active) Edge else SubtleLine), RoundedCornerShape(9.dp))
                                .clickable(enabled = !busy) { space = sp; resetTurn() }
                                .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center) {
                                Text(sp, color = if (active) Paper else Muted, fontSize = 13.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium)
                            }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Caption("Agent")
                SegmentedRow(AgentChoice.entries, agent, { it.label }) {
                    if (!busy) { agent = it; resetTurn() }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Caption("Name (optional)")
                Box(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp))
                    .background(Ink).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart) {
                    BasicTextField(name, { name = it; resetTurn() }, Modifier.fillMaxWidth(),
                        enabled = !busy, singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 14.5.sp),
                        cursorBrush = SolidColor(Paper)) { input ->
                        if (name.isEmpty()) Text("e.g. pricing-v2", color = Dim, fontSize = 14.5.sp)
                        input()
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Caption("First message (optional)")
                Box(Modifier.fillMaxWidth().heightIn(min = 74.dp).clip(RoundedCornerShape(10.dp))
                    .background(Ink).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)) {
                    BasicTextField(prompt, { prompt = it; resetTurn() }, Modifier.fillMaxWidth(),
                        enabled = !busy, maxLines = 5,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 14.5.sp),
                        cursorBrush = SolidColor(Paper)) { input ->
                        if (prompt.isEmpty()) Text("Start with a prompt or leave blank…", color = Dim, fontSize = 14.5.sp)
                        input()
                    }
                }
            }
            error?.let { Caption(it, Amber) }
            Button(
                onClick = {
                    if (busy || space.isBlank()) return@Button
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            val peer = Bridge.createPeer(space, name, agent.id, prompt, turnId)
                            nav.refresh++
                            created(peer)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            error = e.message ?: "Could not create peer"
                            busy = false
                        }
                    }
                },
                enabled = !busy && space.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(46.dp)
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Ink)
                    Spacer(Modifier.width(8.dp))
                    Text("Creating…", fontWeight = FontWeight.SemiBold)
                } else {
                    Text("Create peer", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun QuickReturnPill(peer: Peer, resume: () -> Unit, modifier: Modifier = Modifier) {
    Surface(onClick = resume, shape = RoundedCornerShape(20.dp), color = Color(0xFF151820),
        border = BorderStroke(.5.dp, Edge), shadowElevation = 4.dp,
        modifier = modifier.padding(16.dp).height(40.dp)) {
        Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(peer.name, color = Paper, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp))
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, "Return to peer", Modifier.size(16.dp), tint = Muted)
        }
    }
}

@Composable
private fun ManageSpacesButton(onClick: () -> Unit) {
    Row(Modifier.height(28.dp).clip(RoundedCornerShape(8.dp))
        .background(Selected).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(8.dp))
        .clickable(onClick = onClick)
        .padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(Icons.Rounded.Edit, null, Modifier.size(13.dp), tint = Muted)
        Text("Edit", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ManageSpacesSheet(nav: Navigator, dismiss: () -> Unit) {
    val tree = nav.tree.value
    val spaceInfos = remember(tree) {
        val infos = tree?.spaceInfos.orEmpty()
        if (infos.isNotEmpty()) infos else tree?.spaces.orEmpty().map { SpaceInfo(it, it) }
    }
    val hcMachines = tree?.hcMachines.orEmpty()
    val scope = rememberCoroutineScope()

    var creating by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var newFolder by remember { mutableStateOf("") }
    var newMachine by remember { mutableStateOf("") }
    var createTurnId by remember { mutableStateOf(UUID.randomUUID().toString()) }

    var renamingId by remember { mutableStateOf<String?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var confirmClose by remember { mutableStateOf<SpaceInfo?>(null) }

    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun resetCreateTurn() {
        createTurnId = UUID.randomUUID().toString()
        error = null
    }

    suspend fun syncTree() {
        try {
            nav.tree.accept(Bridge.spaces())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        nav.refresh++
    }

    Sheet(dismiss, locked = busy) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Heading("Spaces", Modifier.weight(1f))
                Row(Modifier.height(34.dp).clip(RoundedCornerShape(9.dp))
                    .background(if (creating) Selected else Paper)
                    .border(BorderStroke(.5.dp, if (creating) Edge else Paper), RoundedCornerShape(9.dp))
                    .clickable(enabled = !busy) {
                        creating = !creating
                        error = null
                        if (creating) resetCreateTurn()
                    }
                    .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(if (creating) Icons.Rounded.Close else Icons.Rounded.Add, null,
                        Modifier.size(16.dp), tint = if (creating) Muted else Ink)
                    Text(if (creating) "Cancel" else "New space",
                        color = if (creating) Muted else Ink,
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            if (creating) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(Ink).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(12.dp))
                    .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Caption("Name")
                        Box(Modifier.fillMaxWidth().height(42.dp).clip(RoundedCornerShape(9.dp))
                            .background(Panel).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(9.dp))
                            .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.CenterStart) {
                            BasicTextField(newName, { newName = it; resetCreateTurn() }, Modifier.fillMaxWidth(),
                                enabled = !busy, singleLine = true,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 14.5.sp),
                                cursorBrush = SolidColor(Paper)) { input ->
                                if (newName.isEmpty()) Text("e.g. backend", color = Dim, fontSize = 14.5.sp)
                                input()
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Caption("Folder (optional)")
                        Box(Modifier.fillMaxWidth().height(42.dp).clip(RoundedCornerShape(9.dp))
                            .background(Panel).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(9.dp))
                            .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.CenterStart) {
                            BasicTextField(newFolder, { newFolder = it; resetCreateTurn() }, Modifier.fillMaxWidth(),
                                enabled = !busy, singleLine = true,
                                textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 14.sp),
                                cursorBrush = SolidColor(Paper)) { input ->
                                if (newFolder.isEmpty()) Text("e.g. ~/code/app", color = Dim, fontSize = 14.sp)
                                input()
                            }
                        }
                    }
                    if (hcMachines.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Caption("Machine")
                            val choices = listOf("" to "Local") + hcMachines.map { it to it }
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                choices.forEach { (value, label) ->
                                    val selected = newMachine == value
                                    Box(Modifier.height(34.dp).clip(RoundedCornerShape(9.dp))
                                        .background(if (selected) Color(0xFF1E212B) else Panel)
                                        .border(BorderStroke(.5.dp, if (selected) Edge else SubtleLine), RoundedCornerShape(9.dp))
                                        .clickable(enabled = !busy) { newMachine = value; resetCreateTurn() }
                                        .padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.Center) {
                                        Text(label, color = if (selected) Paper else Muted, fontSize = 13.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    }
                    Button(
                        onClick = {
                            if (busy || newName.isBlank()) return@Button
                            busy = true
                            error = null
                            scope.launch {
                                try {
                                    Bridge.createSpace(newName, newFolder, newMachine, createTurnId)
                                    newName = ""
                                    newFolder = ""
                                    newMachine = ""
                                    creating = false
                                    resetCreateTurn()
                                    syncTree()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = e.message ?: "Could not create space"
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy && newName.isNotBlank(),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                    ) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Ink)
                            Spacer(Modifier.width(8.dp))
                            Text("Creating…", fontWeight = FontWeight.SemiBold)
                        } else {
                            Text("Create space", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            error?.let { Caption(it, Amber) }

            if (spaceInfos.isEmpty()) {
                Caption("No spaces yet", Dim, Modifier.padding(vertical = 8.dp))
            } else {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(Ink).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(12.dp))) {
                    spaceInfos.forEachIndexed { idx, sp ->
                        val tabCount = tree?.peers?.count { it.space == sp.name } ?: 0
                        val tabLabel = if (tabCount == 1) "1 tab" else "$tabCount tabs"
                        val caption = listOfNotNull(
                            tabLabel,
                            sp.machine.takeIf { it.isNotBlank() },
                            sp.folder.takeIf { it.isNotBlank() }
                        ).joinToString(" · ")
                        val isRenaming = renamingId == sp.id

                        if (isRenaming) {
                            Column(Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Box(Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(9.dp))
                                    .background(Panel).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(9.dp))
                                    .padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.CenterStart) {
                                    BasicTextField(renameDraft, { renameDraft = it }, Modifier.fillMaxWidth(),
                                        enabled = !busy, singleLine = true,
                                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 14.5.sp),
                                        cursorBrush = SolidColor(Paper))
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                                    verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = { renamingId = null; error = null }, enabled = !busy) {
                                        Text("Cancel", color = Muted)
                                    }
                                    Spacer(Modifier.width(6.dp))
                                    Button(
                                        onClick = {
                                            val trimmed = renameDraft.trim()
                                            if (busy || trimmed.isEmpty()) return@Button
                                            if (trimmed == sp.name) {
                                                renamingId = null
                                                return@Button
                                            }
                                            busy = true
                                            error = null
                                            scope.launch {
                                                try {
                                                    Bridge.renameSpace(sp.id, trimmed)
                                                    if (nav.selectedSpace == sp.name) nav.selectedSpace = trimmed
                                                    if (nav.drilledSpace == sp.name) nav.drilledSpace = trimmed
                                                    renamingId = null
                                                    syncTree()
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    error = e.message ?: "Could not rename space"
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        },
                                        enabled = !busy && renameDraft.isNotBlank(),
                                        shape = RoundedCornerShape(9.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                    ) {
                                        Text("Save", fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        } else {
                            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(sp.name, color = Paper, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(caption, color = PreviewInk, fontSize = 12.5.sp, lineHeight = 17.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                IconButton(
                                    onClick = {
                                        renamingId = sp.id
                                        renameDraft = sp.name
                                        error = null
                                    },
                                    enabled = !busy,
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(Icons.Rounded.Edit, "Rename ${sp.name}", Modifier.size(18.dp), tint = Muted)
                                }
                                IconButton(
                                    onClick = { confirmClose = sp; error = null },
                                    enabled = !busy,
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, "Close ${sp.name}", Modifier.size(18.dp), tint = Red)
                                }
                            }
                        }
                        if (idx < spaceInfos.lastIndex) HorizontalDivider(thickness = .5.dp, color = SubtleLine)
                    }
                }
            }
        }
    }

    confirmClose?.let { target ->
        val count = tree?.peers?.count { it.space == target.name } ?: 0
        val tabPhrase = if (count == 1) "1 tab" else "$count tabs"
        AlertDialog(
            onDismissRequest = { if (!busy) confirmClose = null },
            containerColor = Panel,
            titleContentColor = Paper,
            textContentColor = Body,
            title = { Text("Close ${target.name}?", fontWeight = FontWeight.SemiBold) },
            text = { Text("Close ${target.name} and end its $tabPhrase?") },
            dismissButton = {
                TextButton(onClick = { confirmClose = null }, enabled = !busy) {
                    Text("Cancel", color = Muted)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (busy) return@Button
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                Bridge.closeSpace(target.id)
                                if (nav.selectedSpace == target.name) nav.selectedSpace = null
                                if (nav.drilledSpace == target.name) nav.drilledSpace = null
                                confirmClose = null
                                syncTree()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                error = e.message ?: "Could not close space"
                                confirmClose = null
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = Red, contentColor = Paper),
                    shape = RoundedCornerShape(9.dp)
                ) {
                    Text(if (busy) "Closing…" else "Close space", fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}

@Composable
private fun SpaceTabs(latest: Tree, nav: Navigator, term: String,
                      currentPeer: Peer?, resume: () -> Unit,
                      onManageSpaces: () -> Unit, enter: (Peer) -> Unit) {
    val haptic = LocalHapticFeedback.current
    val openManage = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onManageSpaces()
    }
    val rail = rememberLazyListState()
    val tabs = rememberLazyListState()
    val overview = rememberLazyListState()
    var touching by remember { mutableStateOf(false) }
    // Freeze lists through touch and fling so an event cannot move the target under a finger.
    var snapshot by remember { mutableStateOf(latest) }
    val tree = if (touching || rail.isScrollInProgress || tabs.isScrollInProgress || overview.isScrollInProgress) snapshot else latest
    SideEffect { snapshot = tree }

    val layout = nav.spaceLayout
    val density = nav.density
    val showTimestamps = nav.showTimestamps
    val recent = nav.recent
    val active = remember(tree) { tree.peers.filter { it.activity != ActivityState.Quiet } }
    val spaces = remember(tree) { tree.spaces }
    val defaultSpace = remember(tree) {
        tree.spaceInfos.firstOrNull { it.active }?.name ?: tree.spaces.firstOrNull()
    }
    val space = nav.selectedSpace?.takeIf { it in spaces } ?: defaultSpace
    val drilled = nav.drilledSpace?.takeIf { it in spaces }
    val showingActive = nav.showActive && term.isEmpty()
    val effectiveSpace = when {
        showingActive -> null
        layout == SpaceLayout.Drill -> drilled
        else -> space
    }
    val peers = remember(tree, effectiveSpace, term, recent, showingActive) {
        val sorted = tree.peers.sortedWith(compareByDescending<Peer> { it.pinned }
            .thenBy { it.priority }.thenByDescending { it.statusMs })
        when {
            term.isNotEmpty() -> ranked(sorted, term, recent)
            showingActive -> sorted.filter { it.activity != ActivityState.Quiet }
            effectiveSpace == null -> emptyList()
            else -> sorted.filter { it.space == effectiveSpace }
        }
    }
    LaunchedEffect(term, effectiveSpace, layout, showingActive) { tabs.scrollToItem(0) }

    val freezeModifier = Modifier.fillMaxSize().pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            touching = true
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                } while (event.changes.any { it.pressed })
            } finally { touching = false }
        }
    }

    when {
        term.isNotEmpty() -> {
            Box(freezeModifier) {
                PeerList(peers, true, density, showTimestamps, tabs, "No matching tabs", enter)
            }
        }
        layout == SpaceLayout.Bottom -> {
            Column(freezeModifier) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (showingActive) "Active" else (space ?: "Spaces"), color = Paper, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Caption(peers.size.toString(), Dim)
                    Spacer(Modifier.weight(1f))
                    if (showingActive) {
                        TextButton(onClick = { nav.showActive = false }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp)) {
                            Caption("All spaces", Muted)
                        }
                    } else {
                        ManageSpacesButton(onManageSpaces)
                    }
                }
                HorizontalDivider(thickness = .5.dp, color = SubtleLine)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    PeerList(peers, showingActive, density, showTimestamps, tabs,
                        if (showingActive) "Nothing running" else "No tabs", enter,
                        bottomPadding = if (currentPeer != null) 72.dp else 16.dp)
                    if (currentPeer != null) QuickReturnPill(currentPeer, resume, Modifier.align(Alignment.BottomEnd))
                }
                Rule()
                BottomSpaceDock(tree, spaces, if (showingActive) null else space, onLongClick = openManage) { picked ->
                    nav.showActive = false
                    nav.selectedSpace = picked
                }
            }
        }
        layout == SpaceLayout.Left -> {
            Box(freezeModifier) {
                Row(Modifier.fillMaxSize()) {
                    LazyColumn(Modifier.width(98.dp).fillMaxHeight().background(RailBg),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp), state = rail) {
                        items(spaces, key = { "space/$it" }) { name ->
                            val selectedHere = !showingActive && name == space
                            val state = tree.peers.filter { it.space == name }
                                .minByOrNull { it.priority }?.activity ?: ActivityState.Quiet
                            Row(Modifier.fillMaxWidth().height(40.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selectedHere) Selected else Color.Transparent)
                                .combinedClickable(
                                    onClick = {
                                        nav.showActive = false
                                        nav.selectedSpace = name
                                    },
                                    onLongClick = openManage
                                ).padding(horizontal = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(name, Modifier.weight(1f), color = if (selectedHere) Paper else Muted,
                                    fontWeight = if (selectedHere) FontWeight.SemiBold else FontWeight.Medium,
                                    fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (state != ActivityState.Quiet) RailGlyph(state)
                            }
                        }
                    }
                    VerticalDivider(thickness = .5.dp, color = SubtleLine)
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        if (showingActive) {
                            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Active", color = Paper, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Caption(active.size.toString(), Dim)
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = { nav.showActive = false }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp)) {
                                    Caption("Close", Muted)
                                }
                            }
                            HorizontalDivider(thickness = .5.dp, color = SubtleLine)
                        }
                        PeerList(peers, showingActive, density, showTimestamps, tabs,
                            if (showingActive) "Nothing running" else "No tabs", enter,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            bottomPadding = if (currentPeer != null) 72.dp else 20.dp)
                    }
                }
                if (currentPeer != null) QuickReturnPill(currentPeer, resume, Modifier.align(Alignment.BottomEnd))
            }
        }
        else -> {
            Box(freezeModifier) {
                if (showingActive) {
                    Column(Modifier.fillMaxSize()) {
                        Row(Modifier.fillMaxWidth().height(46.dp)
                            .clickable { nav.showActive = false }
                            .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to spaces", Modifier.size(18.dp), tint = Muted)
                            Text("Spaces", color = Muted, fontSize = 13.5.sp)
                            Text("/", color = Dim, fontSize = 13.5.sp)
                            Text("Active", color = Paper, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Caption(peers.size.toString(), Dim)
                        }
                        HorizontalDivider(thickness = .5.dp, color = SubtleLine)
                        PeerList(peers, true, density, showTimestamps, tabs, "Nothing running", enter,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            bottomPadding = if (currentPeer != null) 72.dp else 20.dp)
                    }
                } else if (drilled == null) {
                    Column(Modifier.fillMaxSize()) {
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Spaces", color = Paper, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Caption(spaces.size.toString(), Dim)
                            Spacer(Modifier.weight(1f))
                            ManageSpacesButton(onManageSpaces)
                        }
                        HorizontalDivider(thickness = .5.dp, color = SubtleLine)
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = overview,
                            contentPadding = PaddingValues(top = 6.dp, bottom = if (currentPeer != null) 76.dp else 20.dp)) {
                            itemsIndexed(spaces, key = { _, it -> "ov/$it" }) { idx, name ->
                                val group = tree.peers.filter { it.space == name }
                                val topState = group.minByOrNull { it.priority }?.activity ?: ActivityState.Quiet
                                val workingCount = group.count { it.activity == ActivityState.Working }
                                val asksCount = group.count { it.activity == ActivityState.Asks || it.activity == ActivityState.Blocked }
                                val waitingCount = group.count { it.activity == ActivityState.Waiting }
                                val subtitle = if (group.isEmpty()) "No tabs" else {
                                    val stats = buildList {
                                        if (asksCount > 0) add("$asksCount needs you")
                                        if (workingCount > 0) add("$workingCount working")
                                        if (waitingCount > 0) add("$waitingCount waiting")
                                    }
                                    val names = group.filter { it.activity != ActivityState.Quiet }
                                        .ifEmpty { group }.take(3).joinToString(", ") { it.name }
                                    if (stats.isNotEmpty()) "${stats.joinToString(" · ")} · $names" else names
                                }
                                Row(Modifier.fillMaxWidth()
                                    .combinedClickable(
                                        onClick = { nav.drilledSpace = name },
                                        onLongClick = openManage
                                    )
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(name, color = if (topState != ActivityState.Quiet) Paper else Body,
                                                fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Caption(group.size.toString(), Dim)
                                        }
                                        Text(subtitle, color = PreviewInk, fontSize = 13.sp, lineHeight = 18.sp,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (topState != ActivityState.Quiet) RailGlyph(topState)
                                    Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = Dim)
                                }
                                if (idx < spaces.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 16.dp),
                                    thickness = .5.dp, color = SubtleLine)
                            }
                        }
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        Row(Modifier.fillMaxWidth().height(46.dp)
                            .clickable { nav.drilledSpace = null }
                            .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to spaces", Modifier.size(18.dp), tint = Muted)
                            Text("Spaces", color = Muted, fontSize = 13.5.sp)
                            Text("/", color = Dim, fontSize = 13.5.sp)
                            Text(drilled, color = Paper, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Caption(peers.size.toString(), Dim)
                        }
                        HorizontalDivider(thickness = .5.dp, color = SubtleLine)
                        PeerList(peers, false, density, showTimestamps, tabs, "No tabs", enter,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            bottomPadding = if (currentPeer != null) 72.dp else 20.dp)
                    }
                }
                if (currentPeer != null) QuickReturnPill(currentPeer, resume, Modifier.align(Alignment.BottomEnd))
            }
        }
    }
}

@Composable
private fun BottomSpaceDock(tree: Tree, spaces: List<String>, selected: String?,
                            onLongClick: () -> Unit, select: (String) -> Unit) {
    val rows = remember(spaces) { spaces.chunked(4) }
    Column(Modifier.fillMaxWidth().background(RailBg)
        .heightIn(max = 204.dp).verticalScroll(rememberScrollState())
        .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { rowItems ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowItems.forEach { name ->
                    val selectedHere = name == selected
                    val state = tree.peers.filter { it.space == name }
                        .minByOrNull { it.priority }?.activity ?: ActivityState.Quiet
                    Row(Modifier.weight(1f).height(36.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selectedHere) Selected else TileBg)
                        .border(BorderStroke(.5.dp, if (selectedHere) Edge else SubtleLine), RoundedCornerShape(9.dp))
                        .combinedClickable(onClick = { select(name) }, onLongClick = onLongClick)
                        .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(name, Modifier.weight(1f),
                            color = if (selectedHere) Paper else if (state != ActivityState.Quiet) Body else Muted,
                            fontWeight = if (selectedHere) FontWeight.SemiBold else FontWeight.Medium,
                            fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (state != ActivityState.Quiet) RailGlyph(state)
                    }
                }
                repeat(4 - rowItems.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun PeerList(peers: List<Peer>, showSpace: Boolean, density: PeerDensity,
                     showTimestamps: Boolean, state: LazyListState, emptyLabel: String,
                     enter: (Peer) -> Unit, modifier: Modifier = Modifier.fillMaxSize(),
                     bottomPadding: androidx.compose.ui.unit.Dp = 20.dp) {
    LazyColumn(modifier, contentPadding = PaddingValues(top = 4.dp, bottom = bottomPadding), state = state) {
        if (peers.isEmpty()) item {
            Caption(emptyLabel, modifier = Modifier.padding(16.dp))
        }
        itemsIndexed(peers, key = { _, p -> p.terminal }) { index, peer ->
            Tab(peer, showSpace, density, showTimestamps, showRule = index < peers.lastIndex) { enter(peer) }
        }
    }
}

val ActivityState.tint get() = when (this) {
    ActivityState.Asks, ActivityState.Blocked -> Amber
    ActivityState.Working -> Paper
    else -> Muted
}

@Composable
fun GoalBadge() {
    Text("Goal", color = GoalBlue, fontSize = 10.5.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.clip(RoundedCornerShape(4.dp))
            .background(GoalBlue.copy(alpha = 0.13f))
            .padding(horizontal = 5.dp, vertical = 1.dp))
}

@Composable
private fun RailGlyph(state: ActivityState) {
    if (state == ActivityState.Working) {
        Box(Modifier.semantics { contentDescription = state.label }) {
            WorkingSpinner(8.5.dp, 1.4.dp, Paper)
        }
    } else {
        val glyph = Modifier.size(6.dp).semantics { contentDescription = state.label }
        Box(if (state == ActivityState.Waiting) glyph.border(1.3.dp, Muted, CircleShape)
            else glyph.background(state.tint, CircleShape))
    }
}

@Composable
fun ActivityGlyph(state: ActivityState) {
    Box(Modifier.width(15.dp), contentAlignment = Alignment.CenterStart) {
        when (state) {
            ActivityState.Working -> Box(Modifier.semantics { contentDescription = state.label }) {
                WorkingSpinner(10.dp, 1.6.dp, Paper)
            }
            ActivityState.Waiting -> Box(Modifier.size(7.dp).semantics { contentDescription = state.label }
                .border(1.5.dp, Muted, CircleShape))
            ActivityState.Quiet -> Unit
            else -> Box(Modifier.size(7.dp).semantics { contentDescription = state.label }
                .background(state.tint, CircleShape))
        }
    }
}

private fun shortApp(app: String) = when (app) {
    "antigravity" -> "agy"
    "claude-code" -> "claude"
    else -> app
}

@Composable
private fun Tab(peer: Peer, showSpace: Boolean, density: PeerDensity, showTimestamps: Boolean,
                showRule: Boolean, enter: () -> Unit) {
    val state = peer.activity
    val quiet = state == ActivityState.Quiet
    val ageText = if (showTimestamps) peer.statusMs.takeIf { it > 0 }?.let(::age).orEmpty() else ""
    val statusLabel = when {
        quiet -> null
        density == PeerDensity.Compact && state == ActivityState.Asks -> "Asks"
        else -> state.label
    }
    val meta = listOfNotNull(statusLabel, ageText.takeIf { it.isNotEmpty() }).joinToString(" · ")
    val vPad = when (density) {
        PeerDensity.Compact -> 12.dp
        PeerDensity.Standard -> 13.dp
        PeerDensity.Detailed -> 15.dp
    }
    Column(Modifier.fillMaxWidth()
        .clickable(onClick = enter)
        .padding(horizontal = 16.dp, vertical = vPad),
        verticalArrangement = Arrangement.spacedBy(if (density == PeerDensity.Detailed) 6.dp else 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(buildAnnotatedString {
                    if (showSpace) withStyle(SpanStyle(color = Muted, fontWeight = FontWeight.Normal)) {
                        append(peer.space + " / ")
                    }
                    append(peer.name)
                }, Modifier.weight(1f, fill = false), fontSize = if (density == PeerDensity.Detailed) 15.5.sp else 15.sp,
                    lineHeight = 20.sp,
                    fontWeight = if (quiet) FontWeight.Medium else FontWeight.SemiBold,
                    color = if (quiet) Body else Paper, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (peer.goal) GoalBadge()
            }
            if (meta.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (!quiet) RailGlyph(state)
                Text(meta, color = if (quiet) Dim else state.tint, fontSize = 12.sp, lineHeight = 16.sp,
                    fontWeight = if (quiet) FontWeight.Normal else FontWeight.Medium)
            }
        }
        when (density) {
            PeerDensity.Compact -> Unit
            PeerDensity.Standard -> {
                val hasFocus = peer.focus.isNotBlank()
                val subtitle = if (hasFocus) peer.focus else peer.preview.ifBlank { peer.title }
                if (subtitle.isNotBlank()) {
                    Text(subtitle, color = if (hasFocus) DetailedInk else PreviewInk, fontSize = 13.5.sp,
                        lineHeight = 19.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            PeerDensity.Detailed -> {
                if (peer.focus.isNotBlank()) {
                    Text(peer.focus, color = Body, fontSize = 13.5.sp, lineHeight = 19.sp,
                        fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                val contextLine = when {
                    peer.lastPrompt.isNotBlank() -> "You: ${peer.lastPrompt}"
                    peer.title.isNotBlank() && peer.title != peer.preview -> peer.title
                    else -> ""
                }
                if (contextLine.isNotBlank()) {
                    Text(contextLine, color = Muted, fontSize = 12.5.sp, lineHeight = 17.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val excerpt = peer.summary.ifBlank { peer.preview.ifBlank { peer.title } }
                if (excerpt.isNotBlank()) {
                    Text(excerpt, color = DetailedInk, fontSize = 13.5.sp, lineHeight = 19.5.sp,
                        maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
                if (peer.waitingTitles.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Dot(Amber)
                        Text(peer.waitingTitles.first(), color = Amber, fontSize = 12.sp, lineHeight = 16.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                val facts = buildList {
                    if (peer.app.isNotBlank()) add(shortApp(peer.app))
                    if (peer.turn > 0) add(if (peer.turn == 1L) "1 turn" else "${peer.turn} turns")
                    if (peer.helpers > 0) add(if (peer.helpers == 1) "1 subagent" else "${peer.helpers} subagents")
                    if (peer.waitingCount > 1) add("${peer.waitingCount} questions")
                }
                if (facts.isNotEmpty()) {
                    Text(facts.joinToString(" · "), color = Dim, fontSize = 11.5.sp, lineHeight = 15.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    if (showRule) HorizontalDivider(Modifier.padding(horizontal = 16.dp), thickness = .5.dp, color = SubtleLine)
}

private fun age(ms: Long): String {
    val minutes = ((System.currentTimeMillis() - ms) / 60000).coerceAtLeast(0)
    return when {
        minutes == 0L -> "now"
        minutes < 60 -> "${minutes}m"
        minutes < 1440 -> "${minutes / 60}h"
        else -> "${minutes / 1440}d"
    }
}

@Composable
fun QuestionRow(q: Question, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(horizontal = 20.dp, vertical = 14.dp)) {
        Box(Modifier.padding(top = 8.dp)) { Dot(Amber) }
        Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Caption(q.area + if (q.critical) " · Critical" else "")
                Text("  /  ", color = Muted)
                Text(q.binding.label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            }
            Text(inlineMarkdown(q.body), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Muted, fontSize = 14.sp)
        }
    }
    Rule()
}
