@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.lansmurf.herdr

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.node.Node

private data class Document(val doc: Doc, val blocks: List<Node>, val cards: List<List<Node>>)

@Composable
fun InlineDoc(name: String, nav: Navigator, back: () -> Unit, discuss: (Binding) -> Unit) {
    val page = remember(name) { Resource<Document>() }
    var refresh by remember { mutableIntStateOf(0) }
    var mode by rememberSaveable(name) { mutableIntStateOf(0) }
    LaunchedEffect(name, refresh) {
        page.load {
            val doc = Bridge.doc(name)
            withContext(Dispatchers.Default) {
                val blocks = documentBlocks(doc.body)
                Document(doc, blocks, sections(blocks))
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
            Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            IconButton(onClick = { refresh++ }) { Icon(Icons.Rounded.Refresh, "Refresh", tint = Muted) }
        }
        Rule()
        page.Content({ refresh++ }) { current ->
            val doc = current.doc
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Caption(date(doc.at), modifier = Modifier.weight(1f))
                listOf("Cards", "Doc").forEachIndexed { i, text ->
                    TextButton(onClick = { mode = i }) { Text(text, color = if (mode == i) Paper else Muted) }
                }
            }
            Rule()
            val positions = listOf(rememberLazyListState(), rememberLazyListState())
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = positions[mode], contentPadding = Gutter,
                verticalArrangement = Arrangement.spacedBy(if (mode == 1) 0.dp else 16.dp)) {
                when (mode) {
                    1 -> itemsIndexed(current.blocks) { index, block ->
                        Spacer(Modifier.height(blockGap(current.blocks.getOrNull(index - 1), block)))
                        SelectionContainer { MarkdownBlock(block) }
                    }
                    else -> items(current.cards) { card ->
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            card.forEach { block -> SelectionContainer { MarkdownBlock(block) } }
                            Rule()
                        }
                    }
                }
            }
            Rule()
            val binding = Binding(doc.title, doc = doc.name, revision = doc.id)
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { discuss(binding) }, modifier = Modifier.weight(1f)) {
                    Text("Discuss")
                }
                TextButton(onClick = { nav.desk = binding }, modifier = Modifier.weight(1f),
                    enabled = !nav.logged(binding)) {
                    Text(if (nav.logged(binding)) "Logged for desk" else "Save for desk")
                }
            }
        }
    }
}
