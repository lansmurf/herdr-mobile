@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.lansmurf.herdr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Log
import android.util.LruCache
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

private data class PreviewKey(val machine: String, val id: String, val file: String, val width: Int)
private val previews = object : LruCache<PreviewKey, Bitmap>(16 * 1024 * 1024) {
    override fun sizeOf(key: PreviewKey, value: Bitmap) = value.allocationByteCount
}

internal fun decodePreview(source: ImageDecoder.Source, width: Int, crop: Boolean = false): Bitmap =
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val size = info.size
        val target = width.coerceAtLeast(1)
        val side = if (crop) minOf(size.width, size.height) else size.width
        // Bound the long edge too, including panoramic photos and tall screenshots.
        val sample = maxOf(1, side / target, maxOf(size.width, size.height) / (target * 3))
        decoder.setTargetSampleSize(sample)
    }

@Composable
private fun rememberCaptureBitmap(id: String, file: String, thumbnail: Boolean = false): Bitmap? {
    val machine = MachineStore.active ?: return null
    val width = if (thumbnail) with(LocalDensity.current) { 62.dp.roundToPx() }
        else LocalContext.current.resources.displayMetrics.widthPixels
    val key = PreviewKey(machine.id, id, file, width)
    var bmp by remember(key) { mutableStateOf(previews.get(key)) }
    LaunchedEffect(key) {
        if (bmp != null) return@LaunchedEffect
        try {
            bmp = withContext(Dispatchers.IO) {
                val bytes = Bridge.captureMediaBytes(machine, id, file)
                decodePreview(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), width, thumbnail)
                    .also { previews.put(key, it) }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Log.w("Herdr", "Capture preview failed", e) }
    }
    return bmp
}

private fun shortAge(iso: String): String = try {
    val mins = Duration.between(OffsetDateTime.parse(iso).toInstant(), Instant.now()).toMinutes().coerceAtLeast(0)
    when {
        mins < 1 -> "now"
        mins < 60 -> "${mins}m"
        mins < 24 * 60 -> "${mins / 60}h"
        else -> "${mins / (24 * 60)}d"
    }
} catch (_: Exception) {
    ""
}

@Composable
fun CapturesPanel(nav: Navigator, query: String) {
    var selectedTag by remember { mutableStateOf<String?>(null) }
    var selectedKind by remember { mutableStateOf<String?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var mutationError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    nav.captures.Content({ nav.refresh++ }) { board ->
        val q = query.trim().lowercase()
        val topTags = remember(board.items) {
            val counts = mutableMapOf<String, Int>()
            board.items.forEach { item ->
                item.tags.forEach { t ->
                    val k = t.trim().lowercase()
                    if (k.isNotEmpty()) counts[k] = (counts[k] ?: 0) + 1
                }
            }
            counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(14).map { it.key }
        }
        val kinds = remember(board.items) {
            board.items.mapNotNull { it.kind.takeIf(String::isNotBlank) }.distinct().sorted()
        }
        if (selectedTag != null && selectedTag !in topTags) selectedTag = null
        if (selectedKind != null && selectedKind !in kinds) selectedKind = null

        val filtered = remember(board.items, q, selectedTag, selectedKind) {
            board.items.filter { item ->
                (selectedTag == null || item.tags.any { it.equals(selectedTag, ignoreCase = true) }) &&
                    (selectedKind == null || item.kind.equals(selectedKind, ignoreCase = true)) &&
                    (q.isEmpty() ||
                        item.title.lowercase().contains(q) ||
                        item.summary.lowercase().contains(q) ||
                        item.rawText.lowercase().contains(q) ||
                        item.author.lowercase().contains(q) ||
                        item.kind.lowercase().contains(q) ||
                        item.tags.any { it.lowercase().contains(q) })
            }
        }

        Column(Modifier.fillMaxSize()) {
            if (topTags.isNotEmpty() || kinds.size > 1) {
                Row(
                    Modifier.fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChipPill("All", selectedTag == null && selectedKind == null) {
                        selectedTag = null
                        selectedKind = null
                    }
                    kinds.forEach { kind ->
                        FilterChipPill(kind, selectedKind == kind) {
                            selectedKind = if (selectedKind == kind) null else kind
                        }
                    }
                    topTags.forEach { tag ->
                        FilterChipPill("#$tag", selectedTag == tag) {
                            selectedTag = if (selectedTag == tag) null else tag
                        }
                    }
                }
            }
            mutationError?.let { err ->
                Text(err, color = Red, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }

            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Caption(if (q.isEmpty()) "Cold storage is empty" else "No matching captures", Dim)
                        if (q.isEmpty()) {
                            Text(
                                "Share any tweet, link, or screenshot to Herdr from another app.",
                                color = Dim.copy(alpha = 0.8f),
                                fontSize = 12.5.sp
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filtered, key = { it.id }) { item ->
                        CaptureCardRow(item) { selectedId = item.id }
                    }
                }
            }
        }

        val selected = selectedId?.let { id -> board.items.find { it.id == id } }
        if (selected != null) {
            CaptureDetailSheet(
                item = selected,
                canWrite = board.canWrite,
                dismiss = { selectedId = null },
                onAction = { op ->
                    mutationError = null
                    scope.launch {
                        try {
                            nav.captures.mutate(op)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            mutationError = e.message ?: "Action failed"
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun FilterChipPill(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        label,
        color = if (selected) Paper else Muted,
        fontSize = 12.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier.clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0xFF1E222E) else Panel)
            .border(BorderStroke(.5.dp, if (selected) Paper else Edge), RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    )
}

@Composable
private fun CaptureCardRow(item: CaptureItem, onClick: () -> Unit) {
    val firstMedia = item.media.firstOrNull()?.file?.takeIf(String::isNotBlank)
    val thumb = firstMedia?.let { rememberCaptureBitmap(item.id, it, thumbnail = true) }
    val pending = item.status == "pending"
    val meta = listOfNotNull(
        item.kind.ifBlank { if (pending) "classifying" else null },
        item.author.ifBlank { null },
        shortAge(item.at).ifBlank { null }
    ).joinToString(" · ")

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(Panel)
            .border(BorderStroke(.5.dp, Line), RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (pending) WorkingSpinner(size = 10.dp, stroke = 1.5.dp, color = Amber)
                Text(
                    item.title.ifBlank { item.url.ifBlank { item.id } },
                    color = Paper,
                    fontSize = 14.5.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            val body = item.summary.ifBlank { item.note.ifBlank { item.rawText } }
            if (body.isNotBlank()) {
                Text(
                    body,
                    color = Muted,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    color = Dim,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (item.tags.isNotEmpty()) {
                Text(
                    item.tags.take(4).joinToString("  ") { "#$it" },
                    color = Dim.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (thumb != null) {
            Image(
                bitmap = thumb.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(62.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(8.dp))
            )
        }
    }
}

@Composable
private fun CaptureDetailSheet(
    item: CaptureItem,
    canWrite: Boolean,
    dismiss: () -> Unit,
    onAction: (suspend () -> CaptureBoard) -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var showRaw by remember(item.id) { mutableStateOf(false) }
    var enriching by remember(item.id) { mutableStateOf(false) }

    val meta = listOfNotNull(
        item.kind.ifBlank { null },
        item.author.ifBlank { null },
        date(item.at).ifBlank { null }
    ).joinToString(" · ")

    Sheet(dismiss) {
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    item.title.ifBlank { item.url.ifBlank { item.id } },
                    color = Paper,
                    fontSize = 18.sp,
                    lineHeight = 23.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (meta.isNotBlank()) Text(meta, color = Muted, fontSize = 12.5.sp)
            }

            if (item.summary.isNotBlank()) {
                Text(item.summary, color = Body, fontSize = 14.5.sp, lineHeight = 21.sp)
            }

            if (item.note.isNotBlank()) {
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(9.dp))
                        .background(Ink)
                        .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(9.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text("Your note", color = Dim, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                    Text(item.note, color = Body, fontSize = 13.5.sp, lineHeight = 19.sp)
                }
            }

            item.media.forEach { m ->
                if (m.file.isNotBlank()) {
                    val bmp = rememberCaptureBitmap(item.id, m.file)
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                        )
                    }
                }
            }

            if (item.tags.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    item.tags.forEach { tag ->
                        Text(
                            tag,
                            color = Muted,
                            fontSize = 12.sp,
                            modifier = Modifier.clip(RoundedCornerShape(6.dp))
                                .background(Ink)
                                .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (item.rawText.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { showRaw = !showRaw }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(if (showRaw) "▾" else "▸", color = Dim, fontSize = 12.sp)
                        Text("Original text", color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    if (showRaw) {
                        Text(item.rawText, color = Muted, fontSize = 13.sp, lineHeight = 19.sp)
                    }
                }
            }

            Rule()
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (item.url.isNotBlank()) {
                    TextButton(onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.url)))
                        } catch (_: Exception) {
                            Toast.makeText(context, "Could not open link", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("Open link") }
                }
                TextButton(onClick = {
                    val text = listOf(item.title, item.summary, item.url).filter(String::isNotBlank).joinToString("\n")
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("herdr", text))
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    Toast.makeText(context, "Copied capture", Toast.LENGTH_SHORT).show()
                }) { Text("Copy", color = Muted) }
                Spacer(Modifier.weight(1f))
                if (canWrite) {
                    TextButton(
                        enabled = !enriching,
                        onClick = {
                            enriching = true
                            onAction {
                                try {
                                    Bridge.captureAction(item.id, "enrich")
                                } finally {
                                    enriching = false
                                }
                            }
                        }
                    ) { Text(if (enriching) "…" else "Re-classify", color = Muted) }
                    TextButton(onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onAction { Bridge.captureAction(item.id, "archive") }
                        dismiss()
                    }) { Text("Archive", color = Red) }
                }
            }
        }
    }
}
