package io.github.lansmurf.herdr

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import kotlinx.coroutines.delay

private val ComposerBg = Color(0xFF14161C)
private val ComposerBorder = Color(0xFF232630)

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "${bytes} B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}

@Composable
fun Composer(voice: Outbox, peer: Peer, current: Boolean) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val enabled = current && voice.ready && voice.sending.isEmpty() && voice.target == peer.terminal
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) voice.attachFromUri(uri)
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) voice.attachFromUri(uri)
    }
    var attachMenu by remember { mutableStateOf(false) }

    fun send(retry: Message? = null) {
        if (retry == null) voice.sendText(peer) else voice.upload(retry, peer)
        val prefs = context.getSharedPreferences("sessions", 0)
        if (!prefs.getBoolean("askedNotifications", false) &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.edit { putBoolean("askedNotifications", true) }
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val pending = voice.messages.filter {
        it.turn.target == peer.terminal && it.receipt == null && it.turn.id !in voice.sending
    }
    LaunchedEffect(voice.notice) {
        if (voice.notice != null) {
            delay(4000)
            voice.notice = null
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        voice.binding?.let {
            Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Caption("${it.label} · ${it.revision}", modifier = Modifier.weight(1f))
                IconButton(onClick = { voice.select(peer.terminal) }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.Close, "Remove context", Modifier.size(16.dp))
                }
            }
        }
        voice.attachment?.let { att ->
            Row(Modifier.padding(horizontal = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF181B24))
                .border(BorderStroke(.5.dp, Edge), RoundedCornerShape(12.dp))
                .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if (att.mimeType.startsWith("image/")) Icons.Rounded.Image else Icons.Rounded.Description,
                    null, Modifier.size(16.dp), tint = Paper)
                Text(att.name, Modifier.weight(1f), color = Paper, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Caption(formatSize(att.sizeBytes), Muted)
                IconButton(onClick = { voice.clearAttachment() }, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.Close, "Remove attachment", Modifier.size(16.dp), tint = Muted)
                }
            }
        }
        if (pending.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 138.dp).padding(horizontal = 6.dp)) {
            items(pending, key = { it.turn.id }) { message ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val label = if (message.legacyClip) "Saved recording · text only now" else message.text
                    Text(listOf(label, message.turn.ref).filter(String::isNotBlank).joinToString(" · "),
                        Modifier.weight(1f), color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (!message.legacyClip) TextButton(enabled = enabled,
                        onClick = { send(message) }) { Text("Send") }
                    IconButton(onClick = { voice.discard(message) }) { Icon(Icons.Rounded.Close, "Discard") }
                }
            }
        }
        voice.error?.let {
            Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Caption(it, Paper, Modifier.weight(1f))
                if (voice.ready) IconButton(onClick = { voice.error = null }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.Close, "Dismiss", Modifier.size(16.dp))
                }
            }
        }
        if (voice.sending.isNotEmpty()) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        }
        voice.notice?.let { Caption(it, modifier = Modifier.padding(horizontal = 8.dp)) }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(ComposerBg)
            .border(BorderStroke(.5.dp, ComposerBorder), RoundedCornerShape(24.dp))
            .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box {
                IconButton(enabled = enabled, onClick = { attachMenu = true }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.Add, "Attach image or file", Modifier.size(21.dp),
                        tint = if (enabled) Muted else Dim)
                }
                DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false },
                    containerColor = Panel) {
                    DropdownMenuItem(
                        text = { Text("Photo or image", color = Paper) },
                        leadingIcon = { Icon(Icons.Rounded.Image, null, tint = Muted) },
                        onClick = {
                            attachMenu = false
                            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("File or document", color = Paper) },
                        leadingIcon = { Icon(Icons.Rounded.AttachFile, null, tint = Muted) },
                        onClick = {
                            attachMenu = false
                            pickFile.launch(arrayOf("*/*"))
                        }
                    )
                }
            }
            var edit by remember(peer.terminal, voice.binding) { mutableStateOf(TextFieldValue()) }
            val value = if (edit.text == voice.draft) edit else TextFieldValue(voice.draft, TextRange(voice.draft.length))
            BasicTextField(value, {
                edit = it
                voice.draft = it.text
            }, Modifier.weight(1f).padding(vertical = 8.dp), enabled = current && voice.ready,
                maxLines = 5, textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper),
                cursorBrush = SolidColor(Paper)) { input ->
                Box {
                    if (voice.draft.isEmpty()) Text(
                        if (voice.attachment != null) "Add caption (optional)…" else "Message ${peer.name}…",
                        color = Dim, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    input()
                }
            }
            val canSend = enabled && voice.canSend
            Box(Modifier.size(36.dp)
                .background(if (canSend) Paper else Color(0xFF1E212B), CircleShape)
                .clip(CircleShape),
                contentAlignment = Alignment.Center) {
                IconButton(enabled = canSend, onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    send()
                }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ArrowUpward, "Send", Modifier.size(19.dp),
                        tint = if (canSend) Ink else Dim)
                }
            }
        }
    }
}
