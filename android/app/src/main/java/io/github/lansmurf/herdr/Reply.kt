package io.github.lansmurf.herdr

import android.util.LruCache
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.node.*
import org.commonmark.node.Heading as MdHeading

private data class Reply(val blocks: List<Node>, val choices: List<String>, val more: List<Node>, val lines: Int)
private data class ReplyKey(val text: String, val latest: Boolean)
private val replies = object : LruCache<ReplyKey, Reply>(512 * 1024) {
    override fun sizeOf(key: ReplyKey, value: Reply) = key.text.length.coerceAtLeast(2048)
}

private fun options(list: OrderedList?, lines: List<String>): List<String> {
    val items = generateSequence(list?.firstChild) { it.next }.toList()
    if (items.size !in 2..4) return emptyList()
    return items.mapIndexed { index, item ->
        val spans = item.sourceSpans
        val source = lines.subList(spans.first().lineIndex, spans.last().lineIndex + 1)
        val marker = "${index + 1}."
        val line = source.first().trimStart()
        if (!line.startsWith(marker) || line.getOrNull(marker.length)?.isWhitespace() != true) return emptyList()
        val option = source.joinToString("\n").trimStart().removePrefix(marker).trim()
        if (option.isEmpty()) return emptyList()
        option
    }
}

private fun splitReply(text: String, latest: Boolean): Reply {
    val lines = text.lines()
    val normalized = lines.joinToString("\n").trimEnd()
    val blocks = replyBlocks(normalized)
    // A standalone divider immediately below prose parses as a Setext heading.
    val divider = blocks.firstNotNullOfOrNull { block ->
        if (block !is ThematicBreak && block !is MdHeading) null
        else block.sourceSpans.lastOrNull()?.lineIndex?.takeIf { lines[it].trim() == "---" }
    }
    val end = divider ?: lines.size
    val more = lines.drop(if (divider != null) end + 1 else end).joinToString("\n").trimEnd().trimStart('\n')
    val answer = if (divider == null) normalized else lines.take(end).joinToString("\n").trimEnd()
    val content = if (divider == null) blocks else replyBlocks(answer)
    val list = content.lastOrNull() as? OrderedList
    val choices = if (latest) options(list, lines) else emptyList()
    val prose = if (choices.isEmpty()) answer else lines.take(requireNotNull(list).sourceSpans.first().lineIndex)
        .joinToString("\n").trimEnd()
    return Reply(
        if (choices.isEmpty()) content else documentBlocks(prose),
        choices, if (more.isBlank()) emptyList() else documentBlocks(more), more.count { it == '\n' } + 1
    )
}

@Composable
fun ReplyView(text: String, latest: Boolean, canChoose: Boolean, choose: (String) -> Unit, doc: ((String) -> Unit)?) {
    val key = remember(text, latest) { ReplyKey(text, latest) }
    var parsed by remember(key) { mutableStateOf(replies.get(key)) }
    LaunchedEffect(key) {
        if (parsed == null) parsed = withContext(Dispatchers.Default) {
            splitReply(text, latest).also { replies.put(key, it) }
        }
    }
    val reply = parsed ?: return Spacer(Modifier.height(24.dp))
    if (reply.blocks.isNotEmpty()) SelectionContainer {
        MarkdownBlocks(reply.blocks, doc)
    }
    if (reply.choices.isNotEmpty()) Column {
        Rule()
        reply.choices.forEachIndexed { index, option ->
            Row(Modifier.fillMaxWidth().clickable(enabled = canChoose) { choose(option) }
                .heightIn(min = 48.dp).padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${index + 1}.", color = Muted)
                Text(inlineMarkdown(option), color = Paper)
            }
            Rule()
        }
    }
    if (reply.more.isNotEmpty()) {
        var open by rememberSaveable { mutableStateOf(false) }
        val count = reply.lines
        Row(Modifier.fillMaxWidth().clickable { open = !open }.heightIn(min = 44.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Caption("More · $count " + if (count == 1) "line" else "lines")
            Icon(if (open) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                if (open) "Collapse details" else "Expand details", Modifier.size(17.dp), tint = Muted)
        }
        if (open) SelectionContainer {
            MarkdownBlocks(reply.more, doc)
        }
    }
}
