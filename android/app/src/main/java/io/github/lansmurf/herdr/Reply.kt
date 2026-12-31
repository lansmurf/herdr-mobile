package io.github.lansmurf.herdr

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
import org.commonmark.node.*
import org.commonmark.node.Heading as MdHeading
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.commonmark.ext.gfm.tables.TablesExtension

private val replyParser = Parser.builder().extensions(listOf(TablesExtension.create()))
    .includeSourceSpans(IncludeSourceSpans.BLOCKS).build()

internal data class Reply(val body: String, val choices: List<String>, val more: String)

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

internal fun splitReply(text: String, latest: Boolean): Reply {
    val lines = text.lines()
    val root = replyParser.parse(text)
    val blocks = generateSequence(root.firstChild) { it.next }.toList()
    // A standalone divider immediately below prose parses as a Setext heading.
    val divider = blocks.firstNotNullOfOrNull { block ->
        if (block !is ThematicBreak && block !is MdHeading) null
        else block.sourceSpans.lastOrNull()?.lineIndex?.takeIf { lines[it].trim() == "---" }
    }
    val end = divider ?: lines.size
    val more = lines.drop(if (divider != null) end + 1 else end).joinToString("\n").trimEnd().trimStart('\n')
    val answer = lines.take(end).joinToString("\n").trimEnd()
    val content = if (end == lines.size) root else replyParser.parse(answer)
    val list = content.lastChild as? OrderedList
    val choices = if (latest) options(list, lines) else emptyList()
    val prose = if (choices.isEmpty()) answer else lines.take(requireNotNull(list).sourceSpans.first().lineIndex)
        .joinToString("\n").trimEnd()
    return Reply(prose, choices, more)
}

@Composable
fun ReplyView(text: String, latest: Boolean, canChoose: Boolean, choose: (String) -> Unit, doc: ((String) -> Unit)?) {
    val reply = remember(text, latest) { splitReply(text, latest) }
    if (reply.body.isNotBlank()) SelectionContainer {
        MarkdownBlocks(remember(reply.body) { documentBlocks(reply.body) }, doc)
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
    if (reply.more.isNotBlank()) {
        var open by rememberSaveable { mutableStateOf(false) }
        val count = reply.more.count { it == '\n' } + 1
        Row(Modifier.fillMaxWidth().clickable { open = !open }.heightIn(min = 44.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Caption("More · $count " + if (count == 1) "line" else "lines")
            Icon(if (open) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                if (open) "Collapse details" else "Expand details", Modifier.size(17.dp), tint = Muted)
        }
        if (open) SelectionContainer {
            MarkdownBlocks(remember(reply.more) { documentBlocks(reply.more) }, doc)
        }
    }
}
