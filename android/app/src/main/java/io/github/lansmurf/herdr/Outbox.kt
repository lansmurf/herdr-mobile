package io.github.lansmurf.herdr

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.util.AtomicFile
import android.webkit.MimeTypeMap
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

data class Attachment(val file: File, val name: String, val sizeBytes: Long, val mimeType: String)

data class Message(val turn: Turn, val text: String, val receipt: JSONObject? = null, val attachment: Attachment? = null) {
    val legacyClip get() = text.isEmpty() && attachment == null
    val delivered get() = receipt?.has("terminal") == true
}

class Outbox(app: Application) : AndroidViewModel(app) {
    private val directory = File(app.filesDir, "outbox")
    private val attachDir = File(app.cacheDir, "attachments")
    val lastSent = mutableStateMapOf<String, Long>()
    val sentTimes = mutableStateMapOf<String, Long>()
    var notice by mutableStateOf<String?>(null)
    var binding by mutableStateOf<Binding?>(null)
        private set
    var target by mutableStateOf<String?>(null)
        private set
    var draft by mutableStateOf("")
    var attachment by mutableStateOf<Attachment?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    var ready by mutableStateOf(false)
        private set
    val messages = mutableStateListOf<Message>()
    val sending = mutableStateListOf<String>()
    private val drafts = mutableMapOf<Pair<String?, Binding?>, String>()

    init {
        viewModelScope.launch {
            try {
                val restored = withContext(Dispatchers.IO) {
                    check(directory.isDirectory || directory.mkdirs()) { "Couldn’t create the outbox" }
                    val files = directory.listFiles() ?: throw IOException("Couldn’t read the outbox")
                    files.filter { it.extension == "json" }.sortedBy { it.lastModified() }.map { file ->
                        val data = JSONObject(AtomicFile(file).readFully().decodeToString())
                        val turn = Turn(data.getString("target"), data.getString("context_ref"),
                            data.getString("question_rev"), data.getString("turn_id"))
                        Message(turn, data.getString("text"), data.optJSONObject("receipt"))
                    }
                }
                messages.addAll(restored)
                ready = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = "Couldn’t open the outbox · ${e.message}" }
        }
    }

    private suspend fun persist(message: Message) = withContext(Dispatchers.IO) {
        val data = message.turn.envelope().put("text", message.text).put("receipt", message.receipt)
        val file = AtomicFile(File(directory, "${message.turn.id}.json"))
        val stream = file.startWrite()
        try {
            stream.write(data.toString().encodeToByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    private fun change(address: String?, context: Binding?) {
        drafts[target to binding] = draft
        if (target != address) {
            notice = null
            clearAttachment()
        }
        target = address
        binding = context
        draft = drafts[address to context].orEmpty()
    }

    fun select(address: String, context: Binding? = null) {
        if (address != target || context != binding) change(address, context)
    }

    fun clearAttachment() {
        val old = attachment
        attachment = null
        if (old != null) viewModelScope.launch(Dispatchers.IO) { old.file.delete() }
    }

    fun attachFromUri(uri: Uri) {
        error = null
        val app = getApplication<Application>()
        viewModelScope.launch {
            try {
                val picked = withContext(Dispatchers.IO) {
                    val resolver = app.contentResolver
                    val mime = resolver.getType(uri) ?: "application/octet-stream"
                    var displayName = ""
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) displayName = c.getString(0).orEmpty()
                    }
                    if (displayName.isBlank()) {
                        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime).orEmpty()
                        displayName = if (ext.isNotBlank()) "attachment.$ext" else "attachment.bin"
                    }
                    attachDir.mkdirs()
                    val dest = File(attachDir, "${UUID.randomUUID()}-${displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
                    var total = 0L
                    val maxBytes = 25L * 1024L * 1024L
                    resolver.openInputStream(uri)?.use { input ->
                        dest.outputStream().use { out ->
                            val buf = ByteArray(32768)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                total += n
                                if (total > maxBytes) {
                                    dest.delete()
                                    throw IOException("File exceeds 25 MB limit")
                                }
                                out.write(buf, 0, n)
                            }
                        }
                    } ?: throw IOException("Couldn’t read selected file")
                    Attachment(dest, displayName, total, mime)
                }
                val prev = attachment
                attachment = picked
                if (prev != null) withContext(Dispatchers.IO) { prev.file.delete() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Couldn’t attach file" }
        }
    }

    val canSend get() = draft.isNotBlank() || attachment != null

    fun sendText(peer: Peer) {
        if (!canSend || !ready || sending.isNotEmpty()) return
        val att = attachment
        val caption = draft.trim()
        val displayText = when {
            att == null -> caption
            caption.isBlank() -> "[Attached: ${att.name}]"
            else -> "$caption\n[Attached: ${att.name}]"
        }
        val turn = Turn(requireNotNull(target), binding?.ref.orEmpty(), binding?.revision.orEmpty())
        upload(Message(turn, displayText, attachment = att), peer, caption)
    }

    fun upload(message: Message, peer: Peer, rawCaption: String = message.text) {
        val turn = message.turn
        if (turn.target != peer.terminal || turn.target != target || turn.id in sending || message.receipt != null || message.legacyClip) return
        val isDraft = message !in messages
        val oldBinding = binding
        val att = message.attachment
        error = null
        notice = null
        viewModelScope.launch {
            sending.add(turn.id)
            try {
                persist(message)
                if (isDraft) {
                    messages.add(message)
                    val key = turn.target to oldBinding
                    if (oldBinding == binding && turn.target == target) {
                        if (draft.trim() == rawCaption) draft = ""
                        if (att != null && attachment == att) attachment = null
                    } else if (drafts[key]?.trim() == rawCaption) drafts.remove(key)
                }
                val receipt = if (att != null) {
                    Bridge.sendFile(turn, rawCaption, att)
                } else {
                    Bridge.sendText(message)
                }
                val sent = message.copy(receipt = receipt, attachment = null)
                val idx = messages.indexOf(message)
                if (idx >= 0) messages[idx] = sent
                val now = android.os.SystemClock.elapsedRealtime()
                lastSent[turn.target] = now
                sentTimes[turn.id] = now
                ReplyWatches.sent(getApplication(), peer)
                if (target == turn.target) {
                    notice = if (att != null) "Uploaded ${att.name}" else "Sent · waiting for reply"
                    if (binding == oldBinding && binding?.ref == turn.ref && draft.isEmpty()) change(target, null)
                }
                persist(sent)
                if (att != null) withContext(Dispatchers.IO) { att.file.delete() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val stage = when {
                    messages.any { it.turn == turn && it.delivered } -> "Sent, couldn’t save receipt"
                    message !in messages -> "Couldn’t save draft"
                    else -> "Delivery unconfirmed"
                }
                error = "$stage · ${turn.target} · ${e.message}"
            } finally { sending.remove(turn.id) }
        }
    }

    fun discard(message: Message) {
        if (message.turn.id in sending) return
        try {
            val meta = File(directory, "${message.turn.id}.json")
            if (message.legacyClip) {
                val clip = File(directory, "${message.turn.id}.m4a")
                if (clip.exists() && !clip.delete()) throw IOException("Couldn’t remove clip")
            }
            message.attachment?.file?.delete()
            if (meta.exists() && !meta.delete()) throw IOException("Couldn’t remove message details")
            messages.remove(message)
            error = null
        } catch (e: Exception) { error = e.message }
    }
}
