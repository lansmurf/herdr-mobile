@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package io.github.lansmurf.herdr

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val sharePalette = darkColorScheme(
    background = Ink, surface = Ink, surfaceContainer = Panel, surfaceContainerHigh = Panel,
    surfaceVariant = Panel, onSurfaceVariant = Muted, onBackground = Paper, onSurface = Paper,
    primary = Paper, onPrimary = Ink, secondaryContainer = Paper, onSecondaryContainer = Ink,
    outline = Dim, outlineVariant = Line, error = Paper, surfaceTint = Ink
)

class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IrohTransport.init(applicationContext)
        MachineStore.init(this)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)

        val sharedText = intent?.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        val sharedSubject = intent?.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        val sharedStream: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        val attachment = sharedStream?.let { copySharedUri(it) }

        setContent {
            MaterialTheme(colorScheme = sharePalette) {
                ShareOverlay(
                    sharedText = sharedText,
                    sharedSubject = sharedSubject,
                    attachment = attachment,
                    done = { msg ->
                        if (msg != null) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        attachment?.file?.delete()
                        finish()
                    }
                )
            }
        }
    }

    private fun copySharedUri(uri: Uri): Attachment? {
        return try {
            val mime = contentResolver.getType(uri) ?: "image/jpeg"
            var name = "shared.jpg"
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrBlank()) name = n
                }
            }
            val ext = name.substringAfterLast('.', "").takeIf { it.length in 2..5 } ?: when {
                mime.contains("png") -> "png"
                mime.contains("webp") -> "webp"
                else -> "jpg"
            }
            val out = File.createTempFile("herdr-share-", ".$ext", cacheDir)
            contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
            Attachment(out, name, out.length(), mime)
        } catch (_: Exception) {
            null
        }
    }
}

@Composable
private fun ShareOverlay(
    sharedText: String,
    sharedSubject: String,
    attachment: Attachment?,
    done: (String?) -> Unit
) {
    val scope = rememberCoroutineScope()
    val activeMachine = MachineStore.active
    var note by remember { mutableStateOf("") }
    var tree by remember { mutableStateOf<Tree?>(null) }
    var loadingTree by remember { mutableStateOf(activeMachine != null) }
    var peerPickerOpen by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val previewBitmap = remember(attachment) {
        attachment?.file?.let { f ->
            try { BitmapFactory.decodeFile(f.absolutePath) } catch (_: Exception) { null }
        }
    }

    LaunchedEffect(activeMachine?.id) {
        if (activeMachine == null) return@LaunchedEffect
        loadingTree = true
        try {
            tree = withContext(Dispatchers.IO) { Bridge.spaces() }
            if (tree?.hasCapturesExtension == false) peerPickerOpen = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Could not reach ${activeMachine.name}"
        } finally {
            loadingTree = false
        }
    }

    val capturesSupported = tree?.hasCapturesExtension ?: true
    val combinedText = listOf(sharedSubject, sharedText).filter { it.isNotBlank() }.distinct().joinToString("\n")

    Box(Modifier.fillMaxSize()) {
        ModalBottomSheet(
            onDismissRequest = { if (!busy) done(null) },
            containerColor = Panel,
            contentColor = Paper,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Share to Herdr",
                        color = Paper,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    activeMachine?.let { m ->
                        Text(m.name, color = Muted, fontSize = 12.5.sp)
                    }
                }

                if (activeMachine == null) {
                    Text("No machine linked yet. Open Herdr to pair your computer first.", color = Muted, fontSize = 14.sp)
                    TextButton(onClick = { done(null) }, modifier = Modifier.align(Alignment.End)) {
                        Text("Close")
                    }
                } else {
                    if (previewBitmap != null) {
                        Image(
                            bitmap = previewBitmap.asImageBitmap(),
                            contentDescription = "Shared image",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                        )
                    }
                    if (combinedText.isNotBlank()) {
                        Text(
                            combinedText,
                            color = Body,
                            fontSize = 13.5.sp,
                            lineHeight = 19.sp,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(9.dp))
                                .background(Ink)
                                .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(9.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                        )
                    }

                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 42.dp).clip(RoundedCornerShape(10.dp))
                            .background(Ink).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (note.isEmpty()) Text("Optional note…", color = Dim, fontSize = 14.sp)
                        BasicTextField(
                            value = note,
                            onValueChange = { note = it },
                            enabled = !busy,
                            maxLines = 3,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 14.sp),
                            cursorBrush = SolidColor(Paper),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    error?.let { err ->
                        Text(err, color = Red, fontSize = 12.5.sp, lineHeight = 17.sp)
                    }

                    if (capturesSupported) {
                        Button(
                            onClick = {
                                busy = true
                                error = null
                                scope.launch {
                                    try {
                                        Bridge.captureAdd(text = combinedText, note = note, image = attachment)
                                        done("Saved to cold storage")
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = e.message ?: "Save failed"
                                        busy = false
                                    }
                                }
                            },
                            enabled = !busy && (combinedText.isNotBlank() || attachment != null || note.isNotBlank()),
                            modifier = Modifier.fillMaxWidth().height(46.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            if (busy && !peerPickerOpen) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Ink)
                            } else {
                                Icon(Icons.Rounded.Inventory2, null, Modifier.size(17.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Save to cold storage", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .clickable(enabled = !busy) { peerPickerOpen = !peerPickerOpen }
                            .padding(vertical = 6.dp, horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Send, null, Modifier.size(16.dp), tint = Muted)
                        Text(
                            "Send to peer",
                            color = if (peerPickerOpen) Paper else Muted,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        if (loadingTree) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.6.dp, color = Muted)
                        } else {
                            Icon(
                                if (peerPickerOpen) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                                null,
                                Modifier.size(18.dp),
                                tint = Dim
                            )
                        }
                    }

                    if (peerPickerOpen) {
                        val peers = tree?.peers.orEmpty()
                        if (peers.isEmpty() && !loadingTree) {
                            Text("No live peers available", color = Dim, fontSize = 13.sp)
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                peers.take(12).forEach { peer ->
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .heightIn(min = 44.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(Ink)
                                            .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(9.dp))
                                            .clickable(enabled = !busy) {
                                                busy = true
                                                error = null
                                                scope.launch {
                                                    try {
                                                        val turn = Turn(target = peer.terminal, ref = "", revision = "")
                                                        val msgText = listOf(note.trim(), combinedText)
                                                            .filter { it.isNotBlank() }
                                                            .joinToString("\n\n")
                                                        if (attachment != null) {
                                                            Bridge.sendFile(turn, msgText, attachment)
                                                        } else {
                                                            Bridge.sendText(Message(turn = turn, text = msgText))
                                                        }
                                                        done("Sent to ${peer.space}/${peer.name}")
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    } catch (e: Exception) {
                                                        error = e.message ?: "Send failed"
                                                        busy = false
                                                    }
                                                }
                                            }
                                            .padding(horizontal = 12.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Dot(
                                            color = when (peer.activity) {
                                                ActivityState.Blocked -> Red
                                                ActivityState.Asks -> Amber
                                                ActivityState.Working -> Paper
                                                else -> Dim
                                            },
                                            working = peer.activity == ActivityState.Working
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                "${peer.space} / ${peer.name}",
                                                color = Paper,
                                                fontSize = 13.5.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (peer.focus.isNotBlank()) {
                                                Text(
                                                    peer.focus,
                                                    color = Dim,
                                                    fontSize = 12.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        Icon(Icons.Rounded.ChevronRight, null, Modifier.size(16.dp), tint = Dim)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
