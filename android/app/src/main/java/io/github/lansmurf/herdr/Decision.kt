@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.lansmurf.herdr

import androidx.compose.foundation.layout.*
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val markers = listOf(
    Regex("""(?i)(?<!\w)choice\s+\d+[.:)]?(?=\s)"""),
    Regex("""(?i)(?<!\w)\(?[a-z]\)(?=\s)"""),
    Regex("""(?<!\w)\(?\d+\)(?=\s)"""),
    Regex("""(?m)^\s*\d+\.(?=\s)""")
)

private fun splitQuestion(body: String): Pair<String, List<Pair<String, String>>> {
    val parts = markers.map { it.findAll(body).toList() }.firstOrNull { it.size >= 2 }
        ?: return body to emptyList()
    return body.take(parts.first().range.first).trim() to parts.mapIndexed { i, part ->
        val next = parts.getOrNull(i + 1)?.range?.first ?: body.length
        part.value.trim().trim('(', ')', '.', ':').uppercase() to body.substring(part.range.last + 1, next).trim()
    }
}

@Composable
fun Decisions(questions: List<Question>, nav: Navigator, dismiss: () -> Unit, discuss: (Binding) -> Unit) {
    var selected by rememberSaveable(questions) { mutableStateOf(questions.singleOrNull()?.binding?.question) }
    val q = questions.find { it.binding.question == selected }
    fun back() {
        if (q != null && questions.size > 1) selected = null else dismiss()
    }
    BackHandler { back() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
            Text(if (q == null) "Questions" else "Question", fontWeight = FontWeight.Medium)
        }
        Rule()
        if (q == null) {
            LazyColumn {
                items(questions) { item -> QuestionRow(item) { selected = item.binding.question } }
            }
        } else {
            val (intro, parts) = remember(q.body) { splitQuestion(q.body) }
            Column(Modifier.weight(1f)) {
                LazyColumn(Modifier.weight(1f), contentPadding = Gutter, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    item {
                        Caption("${q.area} · ${q.owner}")
                        Caption(date(q.binding.revision))
                        Spacer(Modifier.height(12.dp))
                        Heading(q.binding.label)
                    }
                    if (intro.isNotBlank()) item { Text(inlineMarkdown(intro)) }
                    items(parts) { (tag, body) ->
                        Rule()
                        Spacer(Modifier.height(10.dp))
                        Caption(if (tag.startsWith("CHOICE")) tag else "Part $tag")
                        Text(inlineMarkdown(body))
                    }
                    if (q.recommendation.isNotBlank()) item {
                        Rule()
                        Spacer(Modifier.height(12.dp))
                        Caption("Recommendation")
                        Text(inlineMarkdown(q.recommendation))
                    }
                    items(q.docs) { doc ->
                        Row(Modifier.fillMaxWidth().clickable { nav.openDoc(doc) }.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(Icons.AutoMirrored.Rounded.Article, null, tint = Muted)
                            Text(doc, Modifier.weight(1f), fontWeight = FontWeight.Medium)
                            Icon(Icons.AutoMirrored.Rounded.ArrowForward, "Open document", tint = Muted)
                        }
                    }
                }
                Rule()
                ContextActions(q.binding, nav, if (nav.peer != null) "Reply" else "Discuss", discuss)
            }
        }
    }
}

@Composable
fun ContextActions(binding: Binding, nav: Navigator, label: String, discuss: (Binding) -> Unit) {
    nav.deskSignals.error?.let { Problem("Desk history · $it") { nav.refresh++ } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Button(onClick = { discuss(binding) }) { Text(label) }
        TextButton(onClick = { nav.desk = binding }) {
            Caption(if (nav.logged(binding)) "Desk logged" else "Needed the desk")
        }
    }
}

@Composable
fun DeskSheet(binding: Binding, dismiss: () -> Unit, saved: () -> Unit) {
    var reason by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Sheet(dismiss, busy) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Heading("Needed the desk")
            Text(binding.label, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            TextField(reason, { if (it.length <= 500) reason = it }, enabled = !busy,
                label = { Text("What got in the way? · Optional") }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), colors = TextFieldDefaults.colors(
                    focusedContainerColor = Panel, unfocusedContainerColor = Panel))
            error?.let { Text(it, color = Paper) }
            Button(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), onClick = {
                busy = true
                scope.launch {
                    try {
                        Bridge.desk(binding, reason.trim())
                        saved()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = "Couldn’t save · ${e.message}" }
                    finally { busy = false }
                }
            }) { Text(if (busy) "Saving…" else "Log desk signal") }
        }
    }
}
