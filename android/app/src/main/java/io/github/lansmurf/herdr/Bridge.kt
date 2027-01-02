package io.github.lansmurf.herdr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

fun date(value: String): String = try {
    OffsetDateTime.parse(value).atZoneSameInstant(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("MMM d · HH:mm"))
} catch (_: java.time.format.DateTimeParseException) { value }

data class Binding(val label: String, val todo: String = "", val question: String = "",
                   val doc: String = "", val revision: String = "", val terminal: String = "") {
    val ref get() = if (question.isNotEmpty()) "todo=$todo&question_id=$question" else doc
    val key get() = doc.ifBlank { question }
}

data class Question(val binding: Binding, val area: String, val owner: String, val critical: Boolean,
                    val body: String, val recommendation: String, val docs: List<String>)
data class Doc(val name: String, val id: String, val at: String, val body: String = "") {
    val title get() = name.removeSuffix("-design").replace('-', ' ').replaceFirstChar { it.uppercase() }
}
enum class ActivityState(val label: String) {
    Blocked("Blocked"), Asks("Asks you"), Working("Working"), Waiting("Waiting"), Quiet("")
}

data class Helper(
    val address: String,
    val name: String,
    val app: String,
    val status: String,
    val host: String,
    val title: String,
    val kind: String
) {
    val activity = when (status) {
        "blocked" -> ActivityState.Blocked
        "working" -> ActivityState.Working
        "waiting" -> ActivityState.Waiting
        else -> ActivityState.Quiet
    }
}

data class Peer(
    val space: String, val name: String, val terminal: String, val app: String,
    val status: String, val pinned: Boolean, val turn: Long, val seen: Long, val asks: Boolean,
    val statusMs: Long, val title: String, val preview: String,
    val focus: String = "", val summary: String = "", val lastPrompt: String = "",
    val helpers: Int = 0, val waitingCount: Int = 0, val waitingTitles: List<String> = emptyList(),
    val goal: Boolean = false
) {
    val activity = when (status) {
        "blocked" -> ActivityState.Blocked
        "working" -> ActivityState.Working
        "waiting" -> ActivityState.Waiting
        "done", "idle" -> if (asks) ActivityState.Asks else ActivityState.Quiet
        else -> ActivityState.Quiet
    }
    val running get() = activity == ActivityState.Working || activity == ActivityState.Waiting
    val priority get() = when (activity) {
        ActivityState.Blocked, ActivityState.Asks -> 0
        ActivityState.Working -> 1
        ActivityState.Waiting -> 2
        ActivityState.Quiet -> 3
    }
}

data class TaskStep(
    val num: Int,
    val text: String,
    val detail: String = "",
    val ticket: String = "",
    val prs: List<Int> = emptyList(),
    val done: Boolean = false
) {
    val tickets: List<String> get() = ticket.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val hasMore: Boolean get() = detail.isNotEmpty() || prs.isNotEmpty() || tickets.isNotEmpty() || text.length > 52
}

data class TaskItem(
    val id: String,
    val title: String,
    val saga: String,
    val priority: String,
    val phase: String,
    val note: String,
    val ticket: String,
    val prs: List<Int>,
    val dueAt: String,
    val doneAt: String,
    val at: String,
    val peerRef: String,
    val live: Boolean,
    val sharedTab: Boolean,
    val exclusiveWorking: Boolean,
    val resumable: Boolean,
    val agent: String,
    val steps: List<TaskStep>
) {
    val isDone get() = doneAt.isNotEmpty()
    val openStepCount get() = steps.count { !it.done }
    val doneStepCount get() = steps.count { it.done }
}

data class TaskBoard(
    val at: String,
    val canWrite: Boolean,
    val orchestrators: Map<String, Boolean>,
    val items: List<TaskItem>
)

data class CaptureMedia(val file: String, val url: String = "")

data class CaptureItem(
    val id: String,
    val url: String,
    val rawText: String,
    val note: String,
    val author: String,
    val title: String,
    val summary: String,
    val area: String,
    val kind: String,
    val tags: List<String>,
    val media: List<CaptureMedia>,
    val status: String,
    val at: String
)

data class CaptureBoard(
    val at: String,
    val canWrite: Boolean,
    val items: List<CaptureItem>
)

data class SpaceInfo(val id: String, val name: String, val folder: String = "", val machine: String = "", val active: Boolean = false)

data class Tree(val host: String, val online: Boolean, val offlineReason: String, val at: String,
                val waiting: List<Question>, val spaces: List<String>, val peers: List<Peer>,
                val spaceInfos: List<SpaceInfo> = emptyList(),
                val hcMachines: List<String> = emptyList(),
                val extensions: List<String> = emptyList(),
                val lanEndpoints: List<String> = emptyList()) {
    fun peer(terminal: String) = peers.find { it.terminal == terminal }
    val hasTasksExtension get() = "tasks" in extensions
    val hasCapturesExtension get() = "captures" in extensions
}
data class Entry(val id: String, val role: String, val text: String, val tools: List<String>, val at: String)
data class Transcript(val turn: Long, val messages: List<Entry>,
                      val waiting: List<Question>, val docs: List<String>,
                      val goal: Boolean = false, val helpers: List<Helper> = emptyList())
data class Turn(val target: String, val ref: String, val revision: String, val id: String = UUID.randomUUID().toString()) {
    fun envelope() = JSONObject().put("turn_id", id).put("target", target)
        .put("context_ref", ref).put("question_rev", revision)
}

data class ProbeResult(
    val endpoint: String,
    val machineId: String,
    val host: String,
    val quic: Boolean,
    val hasCtx: Boolean,
    val iroh: Boolean = false,
    val irohId: String = "",
    val extensions: List<String> = emptyList(),
    val lanEndpoints: List<String> = emptyList()
)

private fun <T> JSONArray.objects(read: (JSONObject) -> T) = List(length()) { read(getJSONObject(it)) }
private fun JSONObject.strings(key: String) = optJSONArray(key)?.let { List(it.length(), it::getString) }.orEmpty()
private fun JSONObject.questions() = optJSONArray("waiting")?.objects {
    val binding = Binding(it.optString("title"), it.optString("todo"), it.optString("question_id"),
        revision = it.optString("updated_at"), terminal = it.optString("terminal"))
    Question(binding, it.optString("saga"), it.optString("owner"), it.optString("priority") == "critical",
        it.optString("question"), it.optString("recommendation"), it.strings("linked_docs"))
}.orEmpty()

private fun JSONObject.peer() = Peer(
    getString("space"), getString("name"), getString("terminal"), optString("app"),
    optString("status", "idle"), optBoolean("pinned", false), optLong("turn", 0L), optLong("seen", 0L),
    optBoolean("asks", false), optLong("status_ms", 0L), optString("title"), optString("preview"),
    optString("focus"), optString("summary"), optString("last_prompt"),
    optInt("helper_count"), optInt("waiting_count"),
    optJSONArray("waiting_titles")?.let { arr -> List(arr.length(), arr::getString) }.orEmpty(),
    optBoolean("goal", false)
)

internal fun JSONObject.tree(host: String): Tree {
    val spaceInfos = optJSONArray("spaces")?.objects {
        val name = it.getString("name")
        SpaceInfo(
            id = it.optString("id").ifBlank { name },
            name = name,
            folder = it.optString("folder"),
            machine = it.optString("machine"),
            active = it.optBoolean("active", false)
        )
    }.orEmpty()
    return Tree(
        optString("host").ifBlank { host },
        optBoolean("online", true), optString("offline_reason"), optString("at"),
        questions(),
        spaceInfos.map { it.name }.distinct(),
        optJSONArray("peers")?.objects { it.peer() }.orEmpty(),
        spaceInfos.distinctBy { it.name },
        strings("hc_machines"),
        strings("extensions"),
        strings("lan_endpoints")
    )
}

private fun JSONObject.ints(key: String) = optJSONArray(key)?.let { arr -> List(arr.length(), arr::getInt) }.orEmpty()

internal fun JSONObject.taskBoard(): TaskBoard {
    val orchObj = optJSONObject("orchestrators")
    val orchMap = buildMap {
        if (orchObj != null) {
            val keys = orchObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (orchObj.optBoolean(k, false)) put(k, true)
            }
        }
    }
    val items = optJSONArray("items")?.objects { it ->
        val steps = it.optJSONArray("steps")?.objects { s ->
            TaskStep(
                num = s.optInt("num", 0),
                text = s.optString("text"),
                detail = s.optString("detail"),
                ticket = s.optString("ticket"),
                prs = s.ints("prs"),
                done = s.optBoolean("done", false)
            )
        }.orEmpty()
        TaskItem(
            id = it.getString("id"),
            title = it.optString("title"),
            saga = it.optString("saga"),
            priority = it.optString("priority", "core").ifBlank { "core" },
            phase = it.optString("phase"),
            note = it.optString("note"),
            ticket = it.optString("ticket"),
            prs = it.ints("prs"),
            dueAt = it.optString("due_at"),
            doneAt = it.optString("done_at"),
            at = it.optString("at"),
            peerRef = it.optString("peer_ref"),
            live = it.optBoolean("live", false),
            sharedTab = it.optBoolean("shared_tab", false),
            exclusiveWorking = it.optBoolean("exclusive_working", false),
            resumable = it.optBoolean("resumable", false),
            agent = it.optString("agent"),
            steps = steps
        )
    }.orEmpty()
    return TaskBoard(
        at = optString("at"),
        canWrite = optBoolean("can_write", false),
        orchestrators = orchMap,
        items = items
    )
}

internal fun JSONObject.captureBoard(): CaptureBoard {
    val items = optJSONArray("items")?.objects { it ->
        val media = it.optJSONArray("media")?.objects { m ->
            CaptureMedia(m.optString("file"), m.optString("url"))
        }.orEmpty()
        CaptureItem(
            id = it.getString("id"),
            url = it.optString("url"),
            rawText = it.optString("raw_text"),
            note = it.optString("note"),
            author = it.optString("author"),
            title = it.optString("title"),
            summary = it.optString("summary"),
            area = it.optString("area"),
            kind = it.optString("kind"),
            tags = it.strings("tags"),
            media = media,
            status = it.optString("status", "pending"),
            at = it.optString("at")
        )
    }.orEmpty()
    return CaptureBoard(
        at = optString("at"),
        canWrite = optBoolean("can_write", false),
        items = items
    )
}

internal fun JSONObject.transcript(terminal: String): Transcript {
    check(getString("terminal") == terminal) { "Transcript belongs to another tab" }
    val helpers = optJSONArray("helpers")?.objects {
        Helper(
            it.optString("address"), it.optString("name"), it.optString("app"),
            it.optString("status"), it.optString("host"), it.optString("title"),
            it.optString("kind")
        )
    }.orEmpty()
    return Transcript(
        optLong("turn", 0L),
        optJSONArray("messages")?.objects {
            Entry(it.getString("id"), it.getString("role"), it.optString("text"), it.strings("tools"), it.optString("at"))
        }.orEmpty(),
        questions(),
        strings("docs"),
        optBoolean("goal", false),
        helpers
    )
}

internal fun JSONObject.buildInfo(): BuildInfo {
    check(optBoolean("exists", true)) { "No build available" }
    return BuildInfo(
        sha = getString("sha256"),
        size = getLong("size_bytes"),
        code = getLong("version_code"),
        name = getString("version_name"),
        url = optString("url").ifBlank {
            "https://github.com/${BuildConfig.RELEASES_REPO}/releases/latest/download/herdr-android.apk"
        }
    )
}

private fun certSha256Hex(cert: X509Certificate): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
    return digest.joinToString("") { "%02x".format(it) }
}

private fun defaultTrustManager(): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
}

object Bridge {
    val publicClient: OkHttpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .followRedirects(true)
        .callTimeout(75, TimeUnit.SECONDS)
        .build()

    private val pinnedClients = ConcurrentHashMap<String, OkHttpClient>()

    internal fun clientFor(endpoint: String, certSha256: String, connectTimeoutMs: Long = 2500L,
                           readTimeoutMs: Long = 30000L, callTimeoutMs: Long = 75000L): OkHttpClient {
        IrohTransport.parseEndpointId(endpoint)?.let { id ->
            return IrohTransport.clientFor(id, connectTimeoutMs, readTimeoutMs, callTimeoutMs)
        }
        return clientFor(certSha256, connectTimeoutMs, readTimeoutMs, callTimeoutMs)
    }

    internal fun clientFor(certSha256: String, connectTimeoutMs: Long = 2500L, readTimeoutMs: Long = 30000L,
                           callTimeoutMs: Long = 75000L): OkHttpClient {
        val pin = certSha256.trim().lowercase()
        val base = if (pin.isEmpty()) {
            publicClient
        } else {
            pinnedClients.computeIfAbsent(pin) { wantPin ->
                val systemTm = defaultTrustManager()
                val tm = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                        systemTm.checkClientTrusted(chain, authType)
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                        val leaf = chain.firstOrNull() ?: throw CertificateException("Empty server certificate chain")
                        if (certSha256Hex(leaf) == wantPin) return
                        systemTm.checkServerTrusted(chain, authType)
                    }
                    override fun getAcceptedIssuers(): Array<X509Certificate> = systemTm.acceptedIssuers
                }
                val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
                val defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                val verifier = HostnameVerifier { hostname, session ->
                    val leaf = session.peerCertificates.firstOrNull() as? X509Certificate
                    if (leaf != null && certSha256Hex(leaf) == wantPin) true
                    else defaultVerifier.verify(hostname, session)
                }
                OkHttpClient.Builder()
                    .sslSocketFactory(ssl.socketFactory, tm)
                    .hostnameVerifier(verifier)
                    .retryOnConnectionFailure(false)
                    .followRedirects(false)
                    .build()
            }
        }
        return base.newBuilder()
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .build()
    }

    internal data class Target(val machine: Machine, val endpoint: String)

    private val preferredEndpoints = ConcurrentHashMap<String, String>()
    private val lanRetryAfterMs = ConcurrentHashMap<String, Long>()

    internal fun recordSuccess(machineId: String, endpoint: String, lanEndpoints: List<String> = emptyList()) {
        preferredEndpoints[machineId] = endpoint
        if (MachineStore.isPrivateLanEndpoint(endpoint)) {
            lanRetryAfterMs.remove(machineId)
        }
        if (lanEndpoints.isNotEmpty()) {
            MachineStore.updateLanEndpoints(machineId, lanEndpoints)
        }
    }

    internal fun recordLanFailure(machineId: String, endpoint: String) {
        if (!MachineStore.isPrivateLanEndpoint(endpoint)) return
        lanRetryAfterMs[machineId] = System.currentTimeMillis() + 30_000L
        preferredEndpoints.remove(machineId, endpoint)
    }

    internal fun onNetworkChanged() {
        preferredEndpoints.clear()
        lanRetryAfterMs.clear()
    }

    internal fun targetsFor(primary: Machine? = MachineStore.active): List<Target> {
        val now = System.currentTimeMillis()
        return MachineStore.routeChain(primary).flatMap { m ->
            val lan = m.endpoints.filter { MachineStore.isPrivateLanEndpoint(it) }
            val iroh = m.endpoints.filter { IrohTransport.isIrohEndpoint(it) }
            val other = m.endpoints.filterNot { MachineStore.isPrivateLanEndpoint(it) || IrohTransport.isIrohEndpoint(it) }
            val pref = preferredEndpoints[m.id]?.takeIf { it in m.endpoints }
            val allowLanFirst = now >= (lanRetryAfterMs[m.id] ?: 0L)
            val ordered = when {
                pref != null && MachineStore.isPrivateLanEndpoint(pref) ->
                    listOf(pref) + lan.filterNot { it == pref } + iroh + other
                pref != null && allowLanFirst && lan.isNotEmpty() ->
                    lan + listOf(pref) + (iroh + other).filterNot { it == pref }
                pref != null ->
                    listOf(pref) + (iroh + other).filterNot { it == pref } + lan
                allowLanFirst ->
                    lan + iroh + other
                else ->
                    iroh + other + lan
            }
            ordered.distinct().map { ep -> Target(m, ep) }
        }
    }

    suspend fun probe(machine: Machine): ProbeResult = withContext(Dispatchers.IO) {
        val errors = mutableListOf<String>()
        for (ep in machine.endpoints) {
            try {
                val isIroh = IrohTransport.isIrohEndpoint(ep)
                val client = clientFor(
                    endpoint = ep,
                    certSha256 = machine.certSha256,
                    connectTimeoutMs = if (isIroh) 12000L else 2500L,
                    readTimeoutMs = if (isIroh) 12000L else 5000L,
                    callTimeoutMs = if (isIroh) 20000L else 8000L
                )
                val reqBuilder = Request.Builder().url(IrohTransport.httpUrl(ep, "/api/health"))
                if (machine.token.isNotBlank()) reqBuilder.header("Authorization", "Bearer ${machine.token}")
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.code == 401) throw Rejected("Unauthorized · check pairing token")
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val json = JSONObject(raw)
                    if (!json.optBoolean("ok", false)) throw Rejected(json.optString("error", "Bridge health failed"))
                    val res = ProbeResult(
                        endpoint = ep,
                        machineId = json.optString("machine_id"),
                        host = json.optString("host"),
                        quic = json.optBoolean("quic", false),
                        hasCtx = json.optBoolean("ctx", false),
                        iroh = json.optBoolean("iroh", false),
                        irohId = json.optString("iroh_id"),
                        extensions = json.strings("extensions"),
                        lanEndpoints = json.strings("lan_endpoints")
                    )
                    recordSuccess(machine.id, ep, res.lanEndpoints)
                    return@withContext res
                }
            } catch (e: Rejected) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (IrohTransport.isIrohEndpoint(ep)) IrohTransport.evictEndpoint(ep)
                errors.add("$ep · ${e.message}")
            }
        }
        throw IOException(errors.joinToString(" | ").ifBlank { "No endpoints configured" })
    }

    private suspend fun <T> request(path: String, configure: Request.Builder.() -> Unit = {},
                                    read: (JSONObject, String) -> T): T = withContext(Dispatchers.IO) {
        val targets = targetsFor()
        if (targets.isEmpty()) throw IOException("No linked machine")

        val errors = mutableListOf<String>()
        for ((idx, target) in targets.withIndex()) {
            val reqBuilder = Request.Builder().url(IrohTransport.httpUrl(target.endpoint, "/api/$path")).apply(configure)
            if (target.machine.token.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${target.machine.token}")
            }
            val req = reqBuilder.build()
            var transmitted = false
            val isIroh = IrohTransport.isIrohEndpoint(target.endpoint)
            val isLan = MachineStore.isPrivateLanEndpoint(target.endpoint)
            val baseClient = clientFor(
                endpoint = target.endpoint,
                certSha256 = target.machine.certSha256,
                connectTimeoutMs = when {
                    isIroh -> 12000L
                    isLan && targets.size > 1 -> 1200L
                    idx == 0 && targets.size > 1 -> 1800L
                    else -> 3500L
                }
            )
            val route = if (req.method == "GET") baseClient else baseClient.newBuilder().addNetworkInterceptor {
                transmitted = true
                it.proceed(it.request())
            }.build()
            try {
                val res = execute(route, req, path, target.machine.name, read)
                val freshLan = (res as? Tree)?.lanEndpoints.orEmpty()
                recordSuccess(target.machine.id, target.endpoint, freshLan)
                return@withContext res
            } catch (e: IOException) {
                ensureActive()
                if (isIroh) IrohTransport.evictEndpoint(target.endpoint)
                if (isLan) recordLanFailure(target.machine.id, target.endpoint)
                if (transmitted || e is Rejected) throw e
                errors.add("${target.machine.name} · ${e.message}")
            }
        }
        throw IOException(errors.joinToString(" · "))
    }

    private class Rejected(message: String) : IOException(message)

    private fun <T> execute(client: OkHttpClient, req: Request, path: String, host: String,
                            read: (JSONObject, String) -> T): T =
        client.newCall(req).execute().use {
            val raw = requireNotNull(it.body).string()
            if (!it.isSuccessful) {
                val reason = try { JSONObject(raw).optString("error") } catch (_: org.json.JSONException) { "" }
                val message = "${path.substringBefore('?')} · HTTP ${it.code} $reason".trim()
                if (it.code in 502..504) throw IOException(message)
                throw Rejected(message)
            }
            val json = JSONObject(raw)
            if (req.method == "POST" && !json.optBoolean("ok", true)) {
                throw Rejected(json.optString("error", "Bridge rejected $path"))
            }
            read(json, host)
        }

    suspend fun spaces() = request("spaces") { root, host -> root.tree(host) }

    suspend fun seen(terminal: String, turn: Long) {
        val body = JSONObject().put("terminal", terminal).put("turn", turn)
        request("seen", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { _, _ -> Unit }
    }

    suspend fun transcript(terminal: String) =
        request("transcript?terminal=" + URLEncoder.encode(terminal, "UTF-8") + "&limit=60") { root, _ ->
            root.transcript(terminal)
        }

    suspend fun tail(terminal: String): String =
        request("tail?terminal=" + URLEncoder.encode(terminal, "UTF-8")) { root, _ ->
            root.optString("tail")
        }

    suspend fun deskSignals() = request("waiting") { data, _ ->
        data.optJSONArray("desk_signals")?.objects { it.optString("doc").ifBlank { it.optString("question_id") } }?.toSet().orEmpty()
    }

    suspend fun docs() = request("docs") { data, _ ->
        data.optJSONArray("docs")?.objects { Doc(it.getString("name"), it.getString("id"), it.getString("at")) }.orEmpty()
    }

    suspend fun doc(name: String) = request("doc?name=" + URLEncoder.encode(name, "UTF-8")) { it, _ ->
        Doc(it.getString("name"), it.getString("id"), it.getString("at"), it.getString("body"))
    }

    suspend fun desk(binding: Binding, reason: String) {
        val body = JSONObject().put("todo", binding.todo).put("question_id", binding.question)
            .put("doc", binding.doc).put("terminal", binding.terminal).put("reason", reason)
        request("desk-signal", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { _, _ -> Unit }
    }

    suspend fun sendText(message: Message): JSONObject {
        val turn = message.turn
        return request("send", {
            val note = if (turn.ref.isEmpty()) "" else "${turn.ref} rev=${turn.revision}"
            val body = JSONObject().put("terminal", turn.target).put("turn_id", turn.id)
                .put("text", if (note.isEmpty()) message.text else "$note\n\n${message.text}")
            post(body.toString().toRequestBody("application/json".toMediaType()))
        }) { it, _ ->
            check(it.getString("turn_id") == turn.id && it.getString("terminal") == turn.target &&
                it.getString("mode") == "text") { "Send receipt does not match this turn" }
            it
        }
    }

    suspend fun sendFile(turn: Turn, caption: String, attachment: Attachment): JSONObject {
        val note = if (turn.ref.isEmpty()) "" else "${turn.ref} rev=${turn.revision}"
        val fullCaption = listOf(note, caption.trim()).filter(String::isNotBlank).joinToString("\n\n")
        return request("upload", {
            val mediaType = attachment.mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("terminal", turn.target)
                .addFormDataPart("turn_id", turn.id)
                .addFormDataPart("text", fullCaption)
                .addFormDataPart("file", attachment.name, attachment.file.asRequestBody(mediaType))
                .build()
            post(body)
        }) { it, _ ->
            check(it.getString("turn_id") == turn.id && it.getString("terminal") == turn.target &&
                it.getString("mode") == "file") { "Upload receipt does not match this turn" }
            it
        }
    }

    suspend fun createPeer(space: String, name: String, agent: String, prompt: String,
                           turnId: String = UUID.randomUUID().toString()): Peer {
        val body = JSONObject()
            .put("turn_id", turnId)
            .put("space", space)
            .put("name", name.trim())
            .put("agent", agent)
            .put("prompt", prompt.trim())
        return request("peers", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { it, _ ->
            val terminal = it.getString("terminal")
            val sp = it.optString("space", space)
            val peerName = it.optString("name", name.ifBlank { agent })
            val app = it.optString("app", "antigravity")
            val status = if (prompt.isNotBlank()) "working" else "idle"
            Peer(sp, peerName, terminal, app, status, false, 0L, 0L, false,
                System.currentTimeMillis(), "", prompt.trim())
        }
    }

    suspend fun createSpace(name: String, folder: String = "", machine: String = "",
                            turnId: String = UUID.randomUUID().toString()): SpaceInfo {
        val body = JSONObject()
            .put("turn_id", turnId)
            .put("name", name.trim())
            .put("folder", folder.trim())
            .put("machine", machine.trim())
        return request("spaces", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { it, _ ->
            val spName = it.optString("name").ifBlank { name.trim() }
            val spId = it.optString("id").ifBlank { spName }
            SpaceInfo(spId, spName, folder.trim(), machine.trim())
        }
    }

    suspend fun renameSpace(id: String, name: String) {
        val body = JSONObject().put("id", id).put("name", name.trim())
        request("spaces/rename", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { _, _ -> Unit }
    }

    suspend fun closeSpace(id: String) {
        val body = JSONObject().put("id", id).put("confirmed", true)
        request("spaces/close", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { _, _ -> Unit }
    }

    suspend fun tasks(): TaskBoard = request("ext/tasks") { root, _ -> root.taskBoard() }

    suspend fun taskStep(id: String, action: String, num: Int = 0, text: String = ""): TaskBoard {
        val body = JSONObject().put("id", id).put("action", action)
        if (num > 0) body.put("num", num)
        if (text.isNotBlank()) body.put("text", text.trim())
        return request("ext/tasks/step", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { root, _ ->
            root.taskBoard()
        }
    }

    suspend fun taskSet(id: String, action: String, priority: String = "", due: String = ""): TaskBoard {
        val body = JSONObject().put("id", id).put("action", action)
        if (priority.isNotBlank()) body.put("priority", priority)
        if (action == "due") body.put("due", due)
        return request("ext/tasks/set", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { root, _ ->
            root.taskBoard()
        }
    }

    suspend fun taskAdd(title: String, saga: String = "", priority: String = "core", due: String = ""): TaskBoard {
        val body = JSONObject().put("title", title.trim()).put("priority", priority)
        if (saga.isNotBlank()) body.put("saga", saga.trim())
        if (due.isNotBlank()) body.put("due", due.trim())
        return request("ext/tasks/add", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { root, _ ->
            root.taskBoard()
        }
    }

    suspend fun captures(): CaptureBoard = request("ext/captures") { root, _ -> root.captureBoard() }

    suspend fun captureAdd(url: String = "", text: String = "", note: String = "", image: Attachment? = null): JSONObject {
        if (image != null) {
            return request("ext/captures", {
                val mediaType = image.mimeType.toMediaTypeOrNull() ?: "image/jpeg".toMediaType()
                val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
                if (url.isNotBlank()) mb.addFormDataPart("url", url.trim())
                if (text.isNotBlank()) mb.addFormDataPart("text", text.trim())
                if (note.isNotBlank()) mb.addFormDataPart("note", note.trim())
                mb.addFormDataPart("file", image.name, image.file.asRequestBody(mediaType))
                post(mb.build())
            }) { root, _ -> root }
        }
        val body = JSONObject()
            .put("url", url.trim())
            .put("text", text.trim())
            .put("note", note.trim())
        return request("ext/captures", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { root, _ -> root }
    }

    suspend fun captureAction(id: String, action: String, tags: String = ""): CaptureBoard {
        val body = JSONObject().put("id", id).put("action", action)
        if (tags.isNotBlank()) body.put("tags", tags.trim())
        return request("ext/captures/action", { post(body.toString().toRequestBody("application/json".toMediaType())) }) { root, _ ->
            root.captureBoard()
        }
    }

    suspend fun captureMediaBytes(id: String, file: String): ByteArray = withContext(Dispatchers.IO) {
        val path = "ext/captures/media?id=${URLEncoder.encode(id, "UTF-8")}&file=${URLEncoder.encode(file, "UTF-8")}"
        val targets = targetsFor()
        if (targets.isEmpty()) throw IOException("No linked machine")
        var lastErr: Exception? = null
        for (target in targets) {
            try {
                val isIroh = IrohTransport.isIrohEndpoint(target.endpoint)
                val client = clientFor(
                    endpoint = target.endpoint,
                    certSha256 = target.machine.certSha256,
                    connectTimeoutMs = if (isIroh) 15000L else 4000L,
                    readTimeoutMs = 15000L,
                    callTimeoutMs = 25000L
                )
                val rb = Request.Builder().url(IrohTransport.httpUrl(target.endpoint, "/api/$path"))
                if (target.machine.token.isNotBlank()) rb.header("Authorization", "Bearer ${target.machine.token}")
                client.newCall(rb.build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    return@withContext requireNotNull(resp.body).bytes()
                }
            } catch (e: Exception) {
                ensureActive()
                lastErr = e
            }
        }
        throw lastErr ?: IOException("Media unavailable")
    }

    suspend fun apk(): BuildInfo = withContext(Dispatchers.IO) {
        val manifestUrl = "https://github.com/${BuildConfig.RELEASES_REPO}/releases/latest/download/apk-info.json"
        val req = Request.Builder().url(manifestUrl).header("Accept", "application/json").build()
        publicClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Releases · HTTP ${resp.code}")
            val raw = requireNotNull(resp.body).string()
            JSONObject(raw).buildInfo()
        }
    }
}
