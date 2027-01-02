package io.github.lansmurf.herdr

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.*
import org.commonmark.node.Heading as MdHeading
import org.commonmark.node.Text as MdText
import org.commonmark.parser.Parser
import org.commonmark.parser.IncludeSourceSpans

private val parser = Parser.builder().extensions(listOf(TablesExtension.create())).build()
private val replyParser = Parser.builder().extensions(listOf(TablesExtension.create()))
    .includeSourceSpans(IncludeSourceSpans.BLOCKS).build()
internal fun replyBlocks(text: String) = replyParser.parse(text).children()
private fun Node.children() = generateSequence(firstChild) { it.next }.toList()
fun documentBlocks(text: String) = parser.parse(text).children()

private val reference = Regex("""#\d+|[A-Z]{2,}-\d+""")
private val inlineRef = Regex("""(?<![A-Za-z0-9_])(#\d+|[A-Z]{2,}-\d+)\b""")
private val linkStyle = TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.Underline))
private val CardBg = Color(0xFF101217)
private val HeaderBg = Color(0xFF161922)
private val CardBorder = Color(0xFF1E212B)
private val CellLine = Color(0xFF191C25)
private val GreenTint = Color(0xFF34D399)
private val BlueTint = Color(0xFF93C5FD)

private fun AnnotatedString.Builder.appendHighlightedText(text: String) {
    var cursor = 0
    for (m in inlineRef.findAll(text)) {
        if (m.range.first > cursor) append(text.substring(cursor, m.range.first))
        withStyle(SpanStyle(color = Paper, fontWeight = FontWeight.Medium)) { append(m.value) }
        cursor = m.range.last + 1
    }
    if (cursor < text.length) append(text.substring(cursor))
}

private fun AnnotatedString.Builder.render(n: Node) {
    fun contents() = n.children().forEach { render(it) }
    when (n) {
        is MdText -> appendHighlightedText(n.literal)
        is HtmlInline -> append(n.literal)
        is HtmlBlock -> append(n.literal)
        is SoftLineBreak -> append(" ")
        is HardLineBreak -> append("\n")
        is Code -> withStyle(if (reference.matches(n.literal))
            SpanStyle(color = Paper, fontFamily = FontFamily.Default, fontWeight = FontWeight.Medium)
        else SpanStyle(fontFamily = FontFamily.Monospace, fontSize = .9.em, fontWeight = FontWeight.Normal)) {
            append(n.literal)
        }
        is StrongEmphasis -> withStyle(SpanStyle(color = Paper, fontWeight = FontWeight.SemiBold)) { contents() }
        is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { contents() }
        is Link -> withLink(LinkAnnotation.Url(n.destination, linkStyle)) { contents() }
        is FencedCodeBlock -> append(n.literal)
        is IndentedCodeBlock -> append(n.literal)
        is OrderedList, is BulletList, is Document -> n.children().forEachIndexed { i, child ->
            if (i > 0) append("\n")
            if (child is ListItem) append(if (n is OrderedList) "${n.markerStartNumber + i}. " else "• ")
            render(child)
        }
        else -> contents()
    }
}

private fun parseInlineRich(text: String, doc: ((String) -> Unit)? = null): AnnotatedString =
    buildAnnotatedString { render(parser.parse(text)) }.docLinks(doc)

@Composable
fun inlineMarkdown(text: String) = remember(text) { buildAnnotatedString { render(parser.parse(text)) } }

private val docRef = Regex("""\bctx doc(?: show)?\s+([A-Za-z0-9][A-Za-z0-9._-]*)""")

fun AnnotatedString.docLinks(open: ((String) -> Unit)?): AnnotatedString {
    if (open == null || !contains("ctx doc")) return this
    return buildAnnotatedString {
        append(this@docLinks)
        for (match in docRef.findAll(this@docLinks)) {
            val name = match.groupValues[1].trimEnd('.')
            val end = match.groups[1]!!.range.first + name.length
            val style = TextLinkStyles(style = SpanStyle(color = Paper, textDecoration = TextDecoration.Underline))
            addLink(LinkAnnotation.Clickable(name, style) { open(name) }, match.range.first, end)
        }
    }
}

private fun Node.rich(doc: ((String) -> Unit)? = null) = buildAnnotatedString { render(this@rich) }.docLinks(doc)

fun sections(blocks: List<Node>): List<List<Node>> {
    val groups = mutableListOf<MutableList<Node>>()
    for (block in blocks) {
        if (groups.isEmpty() || block is MdHeading || groups.last().size >= 7) groups.add(mutableListOf())
        groups.last().add(block)
    }
    return groups
}

fun blockGap(before: Node?, after: Node) = when {
    before == null -> 0.dp
    after is MdHeading -> 20.dp
    before is MdHeading -> 6.dp
    else -> 12.dp
}

@Composable
fun MarkdownBlocks(blocks: List<Node>, doc: ((String) -> Unit)? = null, color: Color = Body, depth: Int = 0) {
    Column {
        blocks.forEachIndexed { i, block ->
            if (i > 0) Spacer(Modifier.height(if (depth > 0) 4.dp else blockGap(blocks[i - 1], block)))
            MarkdownBlock(block, doc, color, depth)
        }
    }
}

@Composable
fun MarkdownBlock(block: Node, doc: ((String) -> Unit)? = null, color: Color = Body, depth: Int = 0) {
    when (block) {
        is MdHeading -> {
            val rich = remember(block, doc) { block.rich(doc) }
            Text(rich, color = Paper,
                fontSize = when (block.level) { 1 -> 19.sp; 2 -> 17.sp; else -> 15.5.sp },
                lineHeight = when (block.level) { 1 -> 26.sp; 2 -> 24.sp; else -> 23.sp },
                fontWeight = FontWeight.SemiBold, letterSpacing = if (block.level == 1) (-.2).sp else 0.sp)
        }
        is ThematicBreak -> Rule()
        is TableBlock -> {
            val rows = remember(block, doc) {
                block.children().flatMap { it.children() }.map { row -> row.children().map { it.rich(doc) } }
            }
            GridTable(rows)
        }
        is FencedCodeBlock, is IndentedCodeBlock -> {
            val text = remember(block) { block.rich().text.trimEnd('\n') }
            val info = (block as? FencedCodeBlock)?.info.orEmpty().trim()
            val table = remember(block, doc) {
                if (block is FencedCodeBlock) boxRows(text)?.map { row -> row.map { parseInlineRich(it, doc) } } else null
            }
            val diagram = remember(block) {
                if (table == null && block is FencedCodeBlock && (info.isEmpty() || info == "text" || info == "txt"))
                    parseFlowDiagram(text)
                else null
            }
            when {
                table != null -> GridTable(table)
                diagram != null -> FlowDiagramView(diagram, doc)
                else -> CodeBlock(text)
            }
        }
        is BulletList, is OrderedList -> {
            val items = remember(block) { block.children() }
            Column(verticalArrangement = Arrangement.spacedBy(if (depth == 0) 6.dp else 4.dp)) {
                items.forEachIndexed { i, li ->
                    val children = remember(li) { li.children() }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val marker = if (block is OrderedList) "${block.markerStartNumber + i}." else "•"
                        Text(marker, Modifier.width(18.dp), color = Muted, softWrap = false,
                            fontSize = if (marker.length > 2) 11.sp else 15.5.sp,
                            style = androidx.compose.material3.LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
                        Box(Modifier.weight(1f)) { MarkdownBlocks(children, doc, color, depth + 1) }
                    }
                }
            }
        }
        is BlockQuote -> {
            val children = remember(block) { block.children() }
            Box(Modifier.drawWithContent {
                drawLine(Dim, Offset(1.dp.toPx(), 0f), Offset(1.dp.toPx(), size.height), 2.dp.toPx())
                drawContent()
            }.padding(start = 14.dp)) { MarkdownBlocks(children, doc, Muted, depth) }
        }
        else -> {
            val rich = remember(block, doc) { block.rich(doc) }
            Text(rich, color = color)
        }
    }
}

private fun boxRows(text: String): List<List<String>>? {
    val lines = text.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
    if (lines.size < 3 || !lines.first().startsWith('┌')) return null
    val columns = lines.first().count { it == '┬' } + 1
    if (columns < 2 || lines.first().any { it !in "┌─┬┐" } || !lines.last().startsWith('└')) return null
    val rows = mutableListOf<List<String>>()
    val row = List(columns) { mutableListOf<String>() }
    for ((i, line) in lines.withIndex()) {
        if (i == 0) continue
        when (line.firstOrNull()) {
            '│' -> {
                val inner = line.removePrefix("│").removeSuffix("│")
                val parts = inner.split('│')
                if (parts.size !in 1..columns) return null
                parts.forEachIndexed { index, cell ->
                    if (cell.isNotBlank()) row[index].add(cell.trim())
                }
            }
            '├', '└' -> {
                if (line.any { it !in "├┼┤─└┴┘ " }) return null
                if (row.any { it.isNotEmpty() }) {
                    rows.add(row.map { it.joinToString(" ") })
                    row.forEach { it.clear() }
                }
            }
            else -> return null
        }
    }
    return rows.takeIf { it.size >= 2 }
}

private data class FlowNode(val title: String, val detail: String, val badge: String)

private val arrowSep = Regex("""\s*(?:──▶|-->|->|→)\s*""")
private val bracketBadge = Regex("""^\[(.+)]$""")

private fun parseFlowDiagram(text: String): List<FlowNode>? {
    val lines = text.lines().filter { it.isNotBlank() }
    if (lines.isEmpty()) return null
    if (lines.size == 1 && (lines[0].contains("──▶") || lines[0].contains("-->") || lines[0].contains("→"))) {
        val parts = lines[0].split(arrowSep).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size in 2..6) return parts.map { FlowNode(it, "", "") }
    }
    if (lines.size in 2..8 && lines.any { it.contains("──▶") || it.contains("→") || it.contains("[") }) {
        val maxLen = lines.maxOf { it.length }
        if (maxLen < 45) return null
        val cleaned = lines.map { line ->
            line.replace("──▶", "   ").replace("-->", "   ").replace("→", " ").padEnd(maxLen, ' ')
        }
        val sep = BooleanArray(maxLen) { col -> cleaned.all { it[col] == ' ' } }
        val header = cleaned[0]
        val headerEnd = header.indexOfLast { it != ' ' }
        val headerGap = BooleanArray(maxLen)
        var i = 0
        while (i < headerEnd) {
            if (header[i] == ' ') {
                val s = i
                while (i < headerEnd && header[i] == ' ') i++
                if (i - s >= 2) for (k in s until i) headerGap[k] = true
            } else i++
        }
        val cut = BooleanArray(maxLen) { col -> sep[col] && headerGap[col] }
        val ranges = mutableListOf<IntRange>()
        var c = 0
        while (c < maxLen) {
            while (c < maxLen && cut[c]) c++
            if (c >= maxLen) break
            val start = c
            while (c < maxLen && !cut[c]) c++
            ranges.add(start until c)
        }
        if (ranges.size in 2..5) {
            val nodes = ranges.mapNotNull { r ->
                val colLines = cleaned.map { it.substring(r.first, minOf(r.last + 1, it.length)).trim() }
                    .filter { it.isNotEmpty() }
                if (colLines.isEmpty()) return@mapNotNull null
                val lastBadge = bracketBadge.matchEntire(colLines.last())?.groupValues?.get(1)?.trim().orEmpty()
                val bodyLines = if (lastBadge.isNotEmpty()) colLines.dropLast(1) else colLines
                val title = bodyLines.firstOrNull().orEmpty()
                val detail = bodyLines.drop(1).joinToString(" ")
                if (title.isEmpty()) null else FlowNode(title, detail, lastBadge)
            }
            if (nodes.size >= 2) return nodes
        }
    }
    return null
}

@Composable
private fun FlowDiagramView(nodes: List<FlowNode>, doc: ((String) -> Unit)?) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .background(CardBg).border(BorderStroke(.5.dp, CardBorder), RoundedCornerShape(12.dp))
        .padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        nodes.forEachIndexed { index, node ->
            if (index > 0) {
                Row(Modifier.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.ArrowDownward, null, Modifier.size(14.dp), tint = Dim)
                }
            }
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .background(Panel).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                val titleRich = remember(node.title, doc) { parseInlineRich(node.title, doc) }
                Text(titleRich, color = Paper, fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp, lineHeight = 19.sp)
                if (node.detail.isNotBlank()) {
                    val detailRich = remember(node.detail, doc) { parseInlineRich(node.detail, doc) }
                    Text(detailRich, color = Muted, fontSize = 13.sp, lineHeight = 18.5.sp)
                }
                if (node.badge.isNotBlank()) StatusPill(node.badge)
            }
        }
    }
}

private fun statusTint(label: String): Color = when (label.lowercase()) {
    "done", "merged", "merge", "ready", "live", "green", "passed", "clean" -> GreenTint
    "blocked", "failed", "red" -> Amber
    "built", "in progress", "open", "draft", "active" -> BlueTint
    else -> Muted
}

@Composable
private fun StatusPill(label: String) {
    val tint = statusTint(label.substringBefore(' ').trim())
    Box(Modifier.clip(RoundedCornerShape(6.dp))
        .background(tint.copy(alpha = 0.12f))
        .padding(horizontal = 7.dp, vertical = 2.dp)) {
        Text(label, color = tint, fontSize = 11.5.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium)
    }
}

private fun columnWidths(rows: List<List<AnnotatedString>>): List<Dp> {
    val cols = rows.firstOrNull()?.size ?: return emptyList()
    return List(cols) { col ->
        val longest = rows.maxOfOrNull { it.getOrNull(col)?.length ?: 0 } ?: 6
        val dp = when {
            col == 0 -> (longest * 7 + 24).coerceIn(104, 152)
            else -> (longest * 7 + 24).coerceIn(92, 210)
        }
        dp.dp
    }
}

@Composable
private fun GridTable(rows: List<List<AnnotatedString>>) {
    val headers = rows.firstOrNull() ?: return
    val body = rows.drop(1)
    if (body.isEmpty()) return
    val cols = headers.size
    var expanded by remember { mutableStateOf(false) }
    val wide = cols >= 3
    val shape = RoundedCornerShape(10.dp)
    Box(Modifier.fillMaxWidth().clip(shape).background(CardBg).border(BorderStroke(.5.dp, CardBorder), shape)) {
        if (!wide) {
            val c0 = rows.maxOf { it.getOrNull(0)?.length ?: 0 }.coerceIn(8, 28)
            val c1 = rows.maxOf { it.getOrNull(1)?.length ?: 0 }.coerceIn(10, 60)
            val w0 = (c0.toFloat() / (c0 + c1).toFloat()).coerceIn(0.30f, 0.42f)
            GridBody(headers, body, listOf(w0, 1f - w0), null)
        } else {
            val scroll = rememberScrollState()
            val widths = remember(rows) { columnWidths(rows) }
            Box(Modifier.fillMaxWidth().drawWithContent {
                drawContent()
                if (scroll.canScrollForward) drawRect(
                    Brush.horizontalGradient(listOf(Color.Transparent, CardBg), size.width - 24.dp.toPx(), size.width)
                )
            }.horizontalScroll(scroll)) {
                GridBody(headers, body, null, widths)
            }
            IconButton(onClick = { expanded = true },
                modifier = Modifier.align(Alignment.TopEnd).size(30.dp)) {
                Icon(Icons.Rounded.OpenInFull, "Expand table", Modifier.size(14.dp), tint = Muted)
            }
        }
    }
    if (expanded) {
        Dialog(onDismissRequest = { expanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize().padding(10.dp), shape = RoundedCornerShape(14.dp),
                color = Ink, border = BorderStroke(.5.dp, CardBorder)) {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 16.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Caption("Table", Paper, Modifier.weight(1f))
                        IconButton(onClick = { expanded = false }) {
                            Icon(Icons.Rounded.Close, "Close table", tint = Muted)
                        }
                    }
                    Rule()
                    val hScroll = rememberScrollState()
                    val vScroll = rememberScrollState()
                    val widths = remember(rows) { columnWidths(rows) }
                    Box(Modifier.weight(1f).verticalScroll(vScroll).horizontalScroll(hScroll).padding(12.dp)) {
                        Box(Modifier.clip(shape).background(CardBg).border(BorderStroke(.5.dp, CardBorder), shape)) {
                            GridBody(headers, body, null, widths)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GridBody(headers: List<AnnotatedString>, body: List<List<AnnotatedString>>,
                     weights: List<Float>?, widths: List<Dp>?) {
    val numStyle = LocalTextStyle.current.copy(fontFeatureSettings = "tnum")
    Column(if (weights != null) Modifier.fillMaxWidth() else Modifier.wrapContentWidth()) {
        Row(Modifier.background(HeaderBg).height(IntrinsicSize.Min)) {
            headers.forEachIndexed { col, title ->
                if (col > 0) VerticalDivider(thickness = .5.dp, color = CellLine)
                val cellMod = when {
                    weights != null -> Modifier.weight(weights[col])
                    widths != null -> Modifier.width(widths[col])
                    else -> Modifier.width(120.dp)
                }
                Box(cellMod.padding(horizontal = 10.dp, vertical = 8.dp)) {
                    Text(title, color = Muted, fontSize = 12.sp, lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold, style = numStyle)
                }
            }
        }
        body.forEach { row ->
            HorizontalDivider(thickness = .5.dp, color = CellLine)
            Row(Modifier.height(IntrinsicSize.Min)) {
                headers.indices.forEach { col ->
                    if (col > 0) VerticalDivider(thickness = .5.dp, color = CellLine)
                    val cellMod = when {
                        weights != null -> Modifier.weight(weights[col])
                        widths != null -> Modifier.width(widths[col])
                        else -> Modifier.width(120.dp)
                    }
                    val cell = row.getOrElse(col) { AnnotatedString("") }
                    Box(cellMod.padding(horizontal = 10.dp, vertical = 9.dp)) {
                        Text(cell, color = if (col == 0) Paper else Body,
                            fontWeight = if (col == 0) FontWeight.Medium else FontWeight.Normal,
                            fontSize = 13.sp, lineHeight = 18.5.sp, style = numStyle)
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlock(text: String) {
    val scroll = rememberScrollState()
    Surface(color = Panel, shape = RoundedCornerShape(8.dp), border = BorderStroke(.5.dp, CardBorder)) {
        Text(text, Modifier.fillMaxWidth().drawWithContent {
            drawContent()
            if (scroll.canScrollForward) drawRect(Brush.horizontalGradient(
                listOf(Color.Transparent, Panel), size.width - 24.dp.toPx(), size.width))
        }.horizontalScroll(scroll).padding(horizontal = 12.dp, vertical = 10.dp), softWrap = false,
            color = Body, fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, lineHeight = 18.sp)
    }
}
