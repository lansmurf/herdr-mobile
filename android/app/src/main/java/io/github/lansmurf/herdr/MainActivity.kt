@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.lansmurf.herdr

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.*

val Ink = Color(0xFF09090B)
val Panel = Color(0xFF131418)
val Line = Color(0xFF1D1F26)
val Paper = Color(0xFFF4F5F7)
val Muted = Color(0xFF8C919E)
val Dim = Color(0xFF565B66)
val Amber = Color(0xFFF59E0B)
val GoalBlue = Color(0xFF93C5FD)
val Body = Color(0xFFD6D9E0)
val Slate = Color(0xFF3F4450)
val Red = Color(0xFFEF4444)
val Gutter = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 16.dp)
private val palette = darkColorScheme(
    background = Ink, surface = Ink, surfaceContainer = Panel, surfaceContainerHigh = Panel,
    surfaceVariant = Panel, onSurfaceVariant = Muted, onBackground = Paper, onSurface = Paper,
    primary = Paper, onPrimary = Ink, secondaryContainer = Paper, onSecondaryContainer = Ink,
    outline = Dim, outlineVariant = Line, error = Paper, surfaceTint = Ink
)

class MainActivity : ComponentActivity() {
    private var requested by mutableStateOf<String?>(null)
    private var incomingPairUri by mutableStateOf<String?>(null)

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        intent.getStringExtra(OPEN_TERMINAL)?.let { requested = it }
        intent.data?.toString()?.takeIf { it.startsWith("herdr://pair", ignoreCase = true) }?.let {
            incomingPairUri = it
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        IrohTransport.onForeground()
        ReplyWatches.resume(this)
    }

    override fun onStop() {
        if (!isChangingConfigurations) ReplyWatches.leave(this)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IrohTransport.init(applicationContext)
        MachineStore.init(this)
        if (MachineStore.machines.any { it.hasIroh }) IrohTransport.warmup()
        if (savedInstanceState == null) handleIntent(intent)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContent {
            val nav: Navigator = viewModel()
            val scale = nav.textScale
            MaterialTheme(colorScheme = palette, typography = Typography(
                bodyLarge = Typography().bodyLarge.copy(fontSize = scale.bodySp.sp, lineHeight = scale.lineSp.sp,
                    letterSpacing = 0.sp, lineBreak = androidx.compose.ui.text.style.LineBreak.Paragraph)
            )) {
                Herdr(
                    requested = requested,
                    consumed = { requested = null },
                    incomingPairUri = incomingPairUri,
                    consumedPairUri = { incomingPairUri = null },
                    nav = nav
                )
            }
        }
    }
}

class Resource<T> {
    var value: T? by mutableStateOf(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    fun accept(next: T) {
        value = next
        error = null
    }

    fun clear() {
        value = null
        error = null
        busy = false
    }

    fun disconnected(detail: String) { error = detail }

    suspend fun load(fetch: suspend () -> T) {
        busy = true
        try {
            accept(fetch())
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: e.toString() }
        finally { busy = false }
    }
}

@Composable
fun <T> Resource<T>.Content(retry: () -> Unit, body: @Composable (T) -> Unit) {
    if (value == null && (busy || error == null)) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
    error?.let { Problem(it, retry) }
    value?.let { body(it) }
}

@Composable
fun Problem(detail: String, retry: () -> Unit) {
    Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Caption(detail, Paper, Modifier.weight(1f))
        TextButton(onClick = retry) { Text("Retry") }
    }
}

@Composable
fun Caption(label: String, color: Color = Muted, modifier: Modifier = Modifier) {
    Text(label, modifier, color, fontSize = 12.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
}

@Composable
fun Heading(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier, fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold,
        letterSpacing = (-.5).sp)
}

@Composable
fun Rule() = HorizontalDivider(thickness = .5.dp, color = Line)

@Composable
fun Modifier.pulsing(active: Boolean): Modifier {
    if (!active) return this
    val opacity = rememberInfiniteTransition(label = "Activity").animateFloat(.45f, 1f,
        infiniteRepeatable(tween(1050), RepeatMode.Reverse), label = "Pulse")
    return graphicsLayer { alpha = opacity.value }
}

@Composable
fun WorkingSpinner(size: Dp = 10.dp, stroke: Dp = 1.6.dp, color: Color = Paper) {
    val angle by rememberInfiniteTransition(label = "Spin").animateFloat(
        0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "Angle"
    )
    Canvas(Modifier.size(size)) {
        val px = stroke.toPx()
        val inset = px / 2f
        val arcSize = Size(this.size.width - px, this.size.height - px)
        rotate(angle) {
            drawArc(
                brush = Brush.sweepGradient(listOf(Color.Transparent, color.copy(alpha = 0.25f), color)),
                startAngle = 30f, sweepAngle = 300f, useCenter = false,
                topLeft = Offset(inset, inset), size = arcSize,
                style = Stroke(width = px, cap = StrokeCap.Round)
            )
        }
    }
}

@Composable
fun Dot(color: Color, working: Boolean = false) {
    if (working) WorkingSpinner(9.dp, 1.4.dp, color)
    else Box(Modifier.size(6.dp).background(color, CircleShape))
}

@Composable
fun Sheet(dismiss: () -> Unit, locked: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val blocked by rememberUpdatedState(locked)
    ModalBottomSheet(onDismissRequest = { if (!blocked) dismiss() }, containerColor = Panel,
        contentColor = Paper, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
            confirmValueChange = { !blocked || it != SheetValue.Hidden }), content = content)
}

class Navigator(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("sessions", Application.MODE_PRIVATE)
    var recent by mutableStateOf(prefs.getString("recent", null)?.lines().orEmpty())
        private set
    var spaceLayout by mutableStateOf(SpaceLayout.entries.find { it.name == prefs.getString("spaceLayout", null) } ?: SpaceLayout.Bottom)
        private set
    var density by mutableStateOf(PeerDensity.entries.find { it.name == prefs.getString("density", null) } ?: PeerDensity.Standard)
        private set
    var textScale by mutableStateOf(TextScale.entries.find { it.name == prefs.getString("textScale", null) } ?: TextScale.Normal)
        private set
    var showTimestamps by mutableStateOf(prefs.getBoolean("showTimestamps", true))
        private set
    var showPromptAnchor by mutableStateOf(prefs.getBoolean("showPromptAnchor", true))
        private set
    var showQuickReturn by mutableStateOf(prefs.getBoolean("showQuickReturn", true))
        private set
    var showTasksExtension by mutableStateOf(prefs.getBoolean("showTasksExtension", true))
        private set
    var showCapturesExtension by mutableStateOf(prefs.getBoolean("showCapturesExtension", true))
        private set
    var collapsedTaskSagas by mutableStateOf(
        prefs.getStringSet("taskCollapsedSagas", setOf("park", "done")).orEmpty().toSet()
    )
        private set

    var selectedSpace by mutableStateOf<String?>(null)
    var drilledSpace by mutableStateOf<String?>(null)
    var showActive by mutableStateOf(false)
    var showTasks by mutableStateOf(false)
    var showCold by mutableStateOf(false)
    var addTaskSaga by mutableStateOf<String?>(null)
    var linkingMachine by mutableStateOf(false)

    fun updateSpaceLayout(next: SpaceLayout) {
        spaceLayout = next
        if (next != SpaceLayout.Drill) drilledSpace = null
        prefs.edit { putString("spaceLayout", next.name) }
    }
    fun updateDensity(next: PeerDensity) {
        density = next
        prefs.edit { putString("density", next.name) }
    }
    fun updateTextScale(next: TextScale) {
        textScale = next
        prefs.edit { putString("textScale", next.name) }
    }
    fun updateTimestamps(next: Boolean) {
        showTimestamps = next
        prefs.edit { putBoolean("showTimestamps", next) }
    }
    fun updatePromptAnchor(next: Boolean) {
        showPromptAnchor = next
        prefs.edit { putBoolean("showPromptAnchor", next) }
    }
    fun updateQuickReturn(next: Boolean) {
        showQuickReturn = next
        prefs.edit { putBoolean("showQuickReturn", next) }
    }
    fun updateTasksExtension(next: Boolean) {
        showTasksExtension = next
        if (!next && !showCapturesExtension) showTasks = false
        prefs.edit { putBoolean("showTasksExtension", next) }
    }
    fun updateCapturesExtension(next: Boolean) {
        showCapturesExtension = next
        if (!next) showCold = false
        prefs.edit { putBoolean("showCapturesExtension", next) }
    }
    fun toggleTaskSagaCollapsed(key: String) {
        val next = if (key in collapsedTaskSagas) collapsedTaskSagas - key else collapsedTaskSagas + key
        collapsedTaskSagas = next
        prefs.edit { putStringSet("taskCollapsedSagas", next) }
    }
    var query by mutableStateOf("")
    var thread by mutableStateOf(Resource<Transcript>())
        private set

    private val threadCache = LinkedHashMap<String, Transcript>(16, 0.75f, true)

    fun cacheThread(terminal: String, transcript: Transcript) {
        val key = "${MachineStore.activeId.orEmpty()}:$terminal"
        threadCache[key] = transcript
        if (threadCache.size > 16) {
            val eldest = threadCache.keys.firstOrNull()
            if (eldest != null) threadCache.remove(eldest)
        }
    }

    fun onMachineSwitched() {
        peer = null
        doc = null
        questions = null
        choosingFor = null
        selectedSpace = null
        drilledSpace = null
        showActive = false
        showTasks = false
        showCold = false
        query = ""
        tree.clear()
        tasks.clear()
        captures.clear()
        thread = Resource()
        refresh++
    }

    fun visit(next: Peer) {
        recent = (listOf(next.terminal) + recent.filterNot { it == next.terminal }).take(5)
        prefs.edit { putString("recent", recent.joinToString("\n")) }
        if (peer?.terminal != next.terminal) {
            val fresh = Resource<Transcript>()
            val key = "${MachineStore.activeId.orEmpty()}:${next.terminal}"
            val cached = threadCache[key]
            cached?.let { fresh.accept(it) }
            thread = fresh
            if (cached == null) {
                viewModelScope.launch {
                    try {
                        val loaded = Bridge.transcript(next.terminal)
                        cacheThread(next.terminal, loaded)
                        if (peer?.terminal == next.terminal && fresh.value == null) fresh.accept(loaded)
                    } catch (_: Exception) {}
                }
            }
        }
        peer = next
    }

    private val seenWrites = mutableMapOf<String, Pair<Long, Job>>()
    fun mark(terminal: String, turn: Long) {
        val previous = seenWrites[terminal]
        if (previous != null && previous.first >= turn) return
        val job = viewModelScope.launch {
            previous?.second?.join()
            try { Bridge.seen(terminal, turn) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (seenWrites[terminal]?.first == turn) seenWrites.remove(terminal)
                Log.w("Herdr", "Could not mark $terminal seen", e)
            }
        }
        seenWrites[terminal] = turn to job
    }

    val tree = Resource<Tree>()
    val tasks = Resource<TaskBoard>()
    val captures = Resource<CaptureBoard>()
    val deskSignals = Resource<Set<String>>()
    val logged = mutableStateListOf<String>()
    var refresh by mutableIntStateOf(0)
    var peer by mutableStateOf<Peer?>(null)
    var doc by mutableStateOf<String?>(null)
    var questions by mutableStateOf<List<Question>?>(null)
    var choosingFor by mutableStateOf<Binding?>(null)
    var desk by mutableStateOf<Binding?>(null)
    private var returnToDecision by mutableStateOf<List<Question>?>(null)
    fun logged(b: Binding) = b.key in logged || deskSignals.value?.contains(b.key) == true
    fun openDoc(name: String) {
        returnToDecision = questions
        questions = null
        doc = name
    }
    fun closeDoc() {
        doc = null
        questions = returnToDecision
        returnToDecision = null
    }
}

@Composable
private fun Herdr(
    requested: String?,
    consumed: () -> Unit,
    incomingPairUri: String?,
    consumedPairUri: () -> Unit,
    nav: Navigator = viewModel(),
    voice: Outbox = viewModel(),
    updater: Updater = viewModel()
) {
    val activeMachine = MachineStore.active
    val activeMachineId = activeMachine?.id

    if (activeMachine == null || nav.linkingMachine || incomingPairUri != null) {
        Surface(Modifier.fillMaxSize(), color = Ink) {
            Box(Modifier.statusBarsPadding().navigationBarsPadding()) {
                LinkMachineScreen(
                    initialUri = incomingPairUri,
                    canDismiss = activeMachine != null,
                    dismiss = {
                        nav.linkingMachine = false
                        consumedPairUri()
                    },
                    linked = {
                        nav.linkingMachine = false
                        consumedPairUri()
                        nav.onMachineSwitched()
                    }
                )
            }
        }
        return
    }

    val haptic = LocalHapticFeedback.current
    val focus = LocalFocusManager.current
    val owner = LocalLifecycleOwner.current
    val holder = rememberSaveableStateHolder()
    val context = androidx.compose.ui.platform.LocalContext.current
    val pager = rememberPagerState { if (nav.peer == null) 1 else 2 }
    var destination by remember { mutableStateOf<Int?>(null) }
    val tree = nav.tree.value
    val peer = nav.peer
    val panel = pager.settledPage == 0
    val current = !panel && nav.doc == null && nav.questions == null
    val terminal = if (current) peer?.terminal else null

    fun move(page: Int) {
        focus.clearFocus()
        destination = page
    }
    LaunchedEffect(destination) {
        val target = destination ?: return@LaunchedEffect
        try {
            if (target == 1) withFrameNanos { }
            pager.animateScrollToPage(target)
        } finally {
            if (destination == target) destination = null
        }
    }
    fun enter(next: Peer, binding: Binding?) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        if (nav.doc != null) nav.closeDoc()
        nav.questions = null
        nav.choosingFor = null
        voice.select(next.terminal, binding)
        nav.visit(next)
        if (pager.currentPage != 1 || destination != null) move(1)
    }
    fun discuss(binding: Binding) {
        val target = peer?.takeIf { it.terminal == binding.terminal }
            ?: tree?.takeIf { it.online && nav.tree.error == null }?.peer(binding.terminal)
        if (target != null) enter(target, binding)
        else {
            if (nav.doc != null) nav.closeDoc()
            nav.questions = null
            nav.choosingFor = binding
            move(0)
        }
    }
    val drilled = panel && !nav.showTasks && nav.spaceLayout == SpaceLayout.Drill && nav.drilledSpace != null
    val activeFilter = panel && !nav.showTasks && nav.showActive
    val tasksOpen = panel && nav.showTasks
    BackHandler(nav.doc != null || destination == 1 || pager.targetPage == 1 || nav.query.isNotEmpty() || tasksOpen || activeFilter || drilled) {
        when {
            nav.doc != null -> nav.closeDoc()
            destination == 1 || pager.targetPage == 1 -> move(0)
            nav.query.isNotEmpty() -> { nav.query = ""; focus.clearFocus() }
            tasksOpen -> nav.showTasks = false
            activeFilter -> nav.showActive = false
            drilled -> nav.drilledSpace = null
        }
    }
    LaunchedEffect(owner, activeMachineId, nav.showTasks, nav.showCold, nav.refresh, tree?.hasTasksExtension, tree?.hasCapturesExtension) {
        if (nav.showTasks && !nav.showCold && tree?.hasTasksExtension == true) {
            nav.tasks.load { Bridge.tasks() }
        }
        if (nav.showTasks && nav.showCold && tree?.hasCapturesExtension == true) {
            nav.captures.load { Bridge.captures() }
        }
    }
    LaunchedEffect(pager.isScrollInProgress) {
        if (pager.isScrollInProgress) focus.clearFocus()
    }
    LaunchedEffect(panel) {
        if (panel) {
            updater.checkBuild()
        } else nav.choosingFor = null
    }
    LaunchedEffect(owner, activeMachineId, nav.refresh) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            updater.checkBuild()
            nav.deskSignals.load { Bridge.deskSignals() }
        }
    }
    LaunchedEffect(owner, activeMachineId, terminal, nav.refresh) {
        val feed = nav.thread
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var reconnecting = false
            context.events(terminal).collect { event ->
                when (event) {
                    is Event.Spaces -> {
                        nav.tree.accept(event.tree)
                        ShareShortcuts.sync(context, event.tree.hasCapturesExtension)
                        if (!event.tree.hasTasksExtension && !event.tree.hasCapturesExtension) nav.showTasks = false
                        else if (nav.showTasks) {
                            if (nav.showCold && event.tree.hasCapturesExtension) launch { nav.captures.load { Bridge.captures() } }
                            else if (event.tree.hasTasksExtension) launch { nav.tasks.load { Bridge.tasks() } }
                        }
                        ReplyWatches.update(event.tree)
                        if (!event.tree.online && terminal != null) feed.disconnected(event.tree.offlineReason)
                        if (terminal == null) reconnecting = false
                    }
                    is Event.Thread -> {
                        if (terminal != null) nav.cacheThread(terminal, event.transcript)
                        feed.accept(event.transcript)
                        reconnecting = false
                    }
                    is Event.Disconnected -> {
                        if (!reconnecting) {
                            reconnecting = true
                            coroutineScope {
                                launch {
                                    nav.tree.load { Bridge.spaces().also { ReplyWatches.update(it) } }
                                }
                                if (terminal != null) launch {
                                    feed.load { Bridge.transcript(terminal).also { nav.cacheThread(terminal, it) } }
                                }
                            }
                        }
                        if (nav.tree.error == null) nav.tree.disconnected(event.detail)
                        if (terminal != null && feed.error == null) feed.disconnected(event.detail)
                    }
                    Event.Heartbeat -> Unit
                }
            }
        }
    }
    LaunchedEffect(tree, requested) {
        if (tree == null) return@LaunchedEffect
        if (requested != null) {
            tree.peer(requested)?.let {
                enter(it, null)
                consumed()
                return@LaunchedEffect
            }
        }
        if (nav.peer != null) return@LaunchedEffect
        val initial = nav.recent.firstNotNullOfOrNull(tree::peer) ?: return@LaunchedEffect
        voice.select(initial.terminal)
        nav.visit(initial)
    }
    Surface(Modifier.fillMaxSize(), color = Ink) {
        Box(Modifier.statusBarsPadding().navigationBarsPadding().imePadding()) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize(),
                userScrollEnabled = nav.doc == null && nav.questions == null) { index ->
                if (index == 0) {
                    SpacesPanel(nav, updater, panel, { move(1) }) { enter(it, nav.choosingFor) }
                } else if (peer != null) {
                    holder.SaveableStateProvider("tab/$activeMachineId/${peer.terminal}") {
                        Conversation(peer, nav, voice, current, { move(0) }) { enter(it, null) }
                    }
                }
            }
            nav.questions?.let { questions ->
                Surface(Modifier.fillMaxSize(), color = Ink) {
                    holder.SaveableStateProvider("questions/" + questions.joinToString { it.binding.question }) {
                        Decisions(questions, nav, { nav.questions = null }, ::discuss)
                    }
                }
            }
            nav.doc?.let { name ->
                Surface(Modifier.fillMaxSize(), color = Ink) {
                    holder.SaveableStateProvider("doc/$name") { InlineDoc(name, nav, nav::closeDoc, ::discuss) }
                }
            }
        }
    }
    nav.desk?.let { binding ->
        DeskSheet(binding, { nav.desk = null }) {
            nav.logged.add(binding.key)
            nav.desk = null
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }
}
