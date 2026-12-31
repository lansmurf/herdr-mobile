package io.github.lansmurf.herdr

import android.Manifest
import android.content.pm.PackageManager
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.Executors

private val OnlineGreen = Color(0xFF22C55E)

@Composable
fun LinkMachineScreen(
    initialUri: String? = null,
    canDismiss: Boolean,
    dismiss: () -> Unit,
    linked: (Machine) -> Unit
) {
    var scanning by remember { mutableStateOf(false) }
    var pairInput by remember(initialUri) { mutableStateOf(initialUri.orEmpty()) }
    var manualUrl by remember { mutableStateOf("") }
    var manualToken by remember { mutableStateOf("") }
    var manualName by remember { mutableStateOf("") }
    var manualMode by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanning = true
        else error = "Camera permission is needed to scan a QR code"
    }

    fun verifyAndSave(candidate: Machine) {
        if (busy) return
        busy = true
        error = null
        status = "Connecting to ${candidate.name}…"
        scope.launch {
            try {
                val probe = Bridge.probe(candidate)
                val finalMachine = candidate.copy(
                    id = probe.machineId.ifBlank { candidate.id },
                    name = probe.host.ifBlank { candidate.name }
                )
                MachineStore.upsert(finalMachine, makeActive = true)
                status = null
                busy = false
                linked(finalMachine)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                status = null
                error = e.message ?: "Could not reach machine"
                busy = false
            }
        }
    }

    LaunchedEffect(initialUri) {
        val raw = initialUri?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        MachineStore.parsePairingUri(raw)?.let { verifyAndSave(it) }
    }

    if (scanning) {
        QrScannerOverlay(
            onScanned = { raw ->
                val parsed = MachineStore.parsePairingUri(raw)
                if (parsed != null) {
                    scanning = false
                    pairInput = raw
                    verifyAndSave(parsed)
                }
            },
            onClose = { scanning = false }
        )
        return
    }

    Column(Modifier.fillMaxSize().background(Ink)) {
        if (canDismiss) {
            Row(Modifier.fillMaxWidth().height(58.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = dismiss, enabled = !busy) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
                }
                Text("Link a machine", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
            Rule()
        }
        Column(Modifier.weight(1f).fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (!canDismiss) {
                Heading("Link your Herdr machine")
            }
            Text("Run this command on your Mac or Linux box, then scan the QR code or paste the pairing link:",
                color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(Panel).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp)) {
                Text("herdr-bridge pair", color = Paper, fontSize = 13.5.sp, fontFamily = FontFamily.Monospace)
            }

            Button(
                onClick = {
                    error = null
                    if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        scanning = true
                    } else {
                        cameraPermission.launch(Manifest.permission.CAMERA)
                    }
                },
                enabled = !busy,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Text("Scan QR code", fontWeight = FontWeight.SemiBold)
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HorizontalDivider(Modifier.weight(1f), thickness = .5.dp, color = Line)
                Caption("or", Dim)
                HorizontalDivider(Modifier.weight(1f), thickness = .5.dp, color = Line)
            }

            SegmentedRow(listOf(false, true), manualMode, { if (it) "Manual URL" else "Pairing link" }) {
                manualMode = it
                error = null
            }

            if (!manualMode) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Caption("Pairing link")
                    InputBox(pairInput, { pairInput = it; error = null }, "herdr://pair?...", enabled = !busy, maxLines = 3)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Caption("Bridge URL")
                        InputBox(manualUrl, { manualUrl = it; error = null }, "iroh://<endpoint-id> or https://192.168.1.42:8444", enabled = !busy)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Caption("Bearer token (optional)")
                        InputBox(manualToken, { manualToken = it; error = null }, "From ~/.config/herdr-mobile/token", enabled = !busy)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Caption("Display name (optional)")
                        InputBox(manualName, { manualName = it; error = null }, "e.g. laptop or studio", enabled = !busy)
                    }
                }
            }

            status?.let {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    WorkingSpinner(11.dp, 1.6.dp, Paper)
                    Caption(it, Paper)
                }
            }
            error?.let { Caption(it, Amber) }

            val canSubmit = !busy && if (!manualMode) pairInput.isNotBlank() else manualUrl.isNotBlank()
            OutlinedButton(
                onClick = {
                    val candidate = if (!manualMode) {
                        MachineStore.parsePairingUri(pairInput)
                    } else {
                        val url = manualUrl.trim().trimEnd('/')
                        if (!url.startsWith("https://", ignoreCase = true) && !IrohTransport.isIrohEndpoint(url)) null
                        else Machine(
                            id = UUID.randomUUID().toString().take(12),
                            name = manualName.trim(),
                            endpoints = listOf(url),
                            token = manualToken.trim()
                        )
                    }
                    if (candidate == null) {
                        error = if (!manualMode) "Paste a valid herdr://pair?... link, iroh:// ID, or https:// URL"
                        else "Enter an iroh:// endpoint or https:// bridge URL"
                    } else {
                        verifyAndSave(candidate)
                    }
                },
                enabled = canSubmit,
                border = BorderStroke(.5.dp, if (canSubmit) Paper else Edge),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(46.dp)
            ) {
                Text("Connect", color = if (canSubmit) Paper else Dim, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun InputBox(value: String, onChange: (String) -> Unit, placeholder: String,
                     enabled: Boolean = true, maxLines: Int = 1) {
    Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp))
        .background(Panel).border(BorderStroke(.5.dp, Edge), RoundedCornerShape(10.dp))
        .padding(horizontal = 12.dp, vertical = 11.dp),
        contentAlignment = Alignment.CenterStart) {
        BasicTextField(value, onChange, Modifier.fillMaxWidth(), enabled = enabled,
            singleLine = maxLines == 1, maxLines = maxLines,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = Paper, fontSize = 14.sp),
            cursorBrush = SolidColor(Paper)) { input ->
            if (value.isEmpty()) Text(placeholder, color = Dim, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            input()
        }
    }
}

@Composable
private fun QrScannerOverlay(onScanned: (String) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var handled by remember { mutableStateOf(false) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val reader = remember {
        MultiFormatReader().apply {
            setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
        }
    }
    DisposableEffect(Unit) { onDispose { executor.shutdown() } }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val previewView = PreviewView(ctx)
                val future = ProcessCameraProvider.getInstance(ctx)
                future.addListener({
                    val provider = future.get()
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setTargetResolution(Size(1280, 720))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(executor) { proxy ->
                        if (!handled) {
                            decodeQr(reader, proxy)?.let { text ->
                                if (text.startsWith("herdr://pair", ignoreCase = true) ||
                                    text.startsWith("https://", ignoreCase = true) ||
                                    IrohTransport.isIrohEndpoint(text)) {
                                    handled = true
                                    ContextCompat.getMainExecutor(ctx).execute { onScanned(text) }
                                }
                            }
                        }
                        proxy.close()
                    }
                    try {
                        provider.unbindAll()
                        provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    } catch (_: Exception) {}
                }, ContextCompat.getMainExecutor(ctx))
                previewView
            }
        )
        Box(Modifier.size(250.dp).align(Alignment.Center)
            .border(2.dp, Paper.copy(alpha = 0.85f), RoundedCornerShape(18.dp)))
        Row(Modifier.fillMaxWidth().padding(16.dp).align(Alignment.TopStart),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose,
                modifier = Modifier.background(Color.Black.copy(alpha = 0.55f), CircleShape)) {
                Icon(Icons.Rounded.Close, "Close scanner", tint = Paper)
            }
            Spacer(Modifier.width(12.dp))
            Text("Scan QR from herdr-bridge pair", color = Paper, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
    }
}

private fun decodeQr(reader: MultiFormatReader, image: ImageProxy): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val buf = plane.buffer
    val data = ByteArray(buf.remaining())
    buf.get(data)
    val source = PlanarYUVLuminanceSource(data, image.width, image.height, 0, 0, image.width, image.height, false)
    return try {
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: Exception) {
        null
    } finally {
        reader.reset()
    }
}

@Composable
fun MachinesSheet(
    activeOnline: Boolean,
    dismiss: () -> Unit,
    onSelect: (Machine) -> Unit,
    onLinkNew: () -> Unit
) {
    val machines = MachineStore.machines.toList()
    val activeId = MachineStore.activeId
    var editingFallback by remember { mutableStateOf<Machine?>(null) }

    Sheet(dismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Heading("Machines", Modifier.weight(1f))
                Caption("${machines.size} linked", Dim)
            }

            if (editingFallback != null) {
                val target = editingFallback!!
                Caption("Fallback when ${target.name} is offline", Paper)
                val options = listOf<Machine?>(null) + machines.filter { it.id != target.id }
                options.forEach { fb ->
                    val chosen = target.fallbackId == fb?.id
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .background(if (chosen) Color(0xFF1A1D26) else Color.Transparent)
                        .clickable {
                            MachineStore.setFallback(target.id, fb?.id)
                            editingFallback = null
                        }
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(fb?.name ?: "None", Modifier.weight(1f), color = Paper, fontSize = 14.5.sp)
                        if (chosen) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = Paper)
                    }
                }
                TextButton(onClick = { editingFallback = null }) { Text("Back") }
            } else {
                machines.forEachIndexed { idx, m ->
                    val isCurrent = m.id == activeId
                    val fallbackName = m.fallbackId?.let { id -> machines.find { it.id == id }?.name }
                    val summary = buildList {
                        add(if (m.endpoints.size == 1) "1 endpoint" else "${m.endpoints.size} endpoints")
                        if (m.hasIroh) add("P2P QUIC")
                        if (m.certSha256.isNotEmpty() && m.endpoints.any { it.startsWith("https://", ignoreCase = true) }) add("pinned TLS")
                        if (fallbackName != null) add("fallback: $fallbackName")
                    }.joinToString(" · ")
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .background(if (isCurrent) Color(0xFF1A1D26) else Color.Transparent)
                        .clickable {
                            MachineStore.select(m.id)
                            onSelect(m)
                        }
                        .padding(horizontal = 10.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(8.dp).background(
                            when {
                                isCurrent && activeOnline -> OnlineGreen
                                isCurrent -> Amber
                                else -> Dim
                            }, CircleShape
                        ))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(m.name, color = Paper, fontSize = 15.sp,
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(summary, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (machines.size > 1) {
                            IconButton(onClick = { editingFallback = m }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.AutoMirrored.Rounded.AltRoute, "Set fallback", Modifier.size(18.dp), tint = Muted)
                            }
                        }
                        IconButton(onClick = {
                            MachineStore.remove(m.id)
                            if (MachineStore.machines.isEmpty()) dismiss()
                        }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Rounded.DeleteOutline, "Remove machine", Modifier.size(18.dp), tint = Dim)
                        }
                    }
                    if (idx < machines.lastIndex) Rule()
                }

                Spacer(Modifier.height(4.dp))
                Button(onClick = onLinkNew, shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(46.dp)) {
                    Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Link another machine", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
