package io.github.lansmurf.herdr

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import kotlin.time.Duration.Companion.seconds

internal sealed interface Event {
    data class Spaces(val tree: Tree, val shelfEvents: Boolean) : Event
    data class ShelfChanged(val error: String?) : Event
    data object Connecting : Event
    data object Offline : Event
    data class Thread(val transcript: Transcript) : Event
    data class Disconnected(val detail: String) : Event
    data object Heartbeat : Event
}

private fun stream(target: Bridge.Target, terminal: String?, shelf: Shelf?, fastConnect: Boolean) = callbackFlow<Event> {
    val pathAndQuery = buildString {
        append("/api/events?compact=1")
        if (terminal != null) append("&terminal=").append(URLEncoder.encode(terminal, "UTF-8"))
        if (shelf != null) append("&shelf=").append(shelf.name.lowercase())
    }
    val url = IrohTransport.httpUrl(target.endpoint, pathAndQuery)
    val isIroh = IrohTransport.isIrohEndpoint(target.endpoint)
    val isLan = MachineStore.isPrivateLanEndpoint(target.endpoint)
    val connectMs = when {
        isIroh -> 12000L
        isLan && fastConnect -> 1200L
        fastConnect -> 1800L
        else -> 3500L
    }
    val headerDeadlineMs = when {
        isIroh -> 12000L
        isLan && fastConnect -> 1800L
        fastConnect -> 2500L
        else -> 4500L
    }
    val client = Bridge.clientFor(
        endpoint = target.endpoint,
        certSha256 = target.machine.certSha256,
        connectTimeoutMs = connectMs,
        readTimeoutMs = 0L,
        callTimeoutMs = 0L
    )
    val req = Request.Builder().url(url).tag(IrohTransport.Attempt::class.java, target.attempt)
        .header("Accept", "text/event-stream").apply {
            if (target.machine.token.isNotBlank()) header("Authorization", "Bearer ${target.machine.token}")
        }.build()
    val call = client.newCall(req)
    // Cancel stale/half-open sockets if response headers + first frame do not arrive promptly.
    val firstFrameWatch = launch(Dispatchers.IO) {
        delay(headerDeadlineMs + 3000L)
        call.cancel()
    }
    val headerWatch = launch(Dispatchers.IO) {
        delay(headerDeadlineMs)
        call.cancel()
    }
    launch(Dispatchers.IO) {
        var received = false
        try {
            call.execute().use { response ->
                headerWatch.cancel()
                if (!response.isSuccessful) throw Bridge.HttpFailure("Events · HTTP ${response.code}")
                check(response.header("Content-Type")?.startsWith("text/event-stream") == true) { "Expected event stream" }
                val source = requireNotNull(response.body).source()
                var name = ""
                val data = StringBuilder()
                while (isActive) {
                    val line = source.readUtf8Line() ?: throw IOException("Event stream closed")
                    when {
                        line.startsWith(':') -> send(Event.Heartbeat)
                        line.startsWith("event:") -> name = line.substringAfter(':').trim()
                        line.startsWith("data:") -> data.appendLine(line.substringAfter(':').removePrefix(" "))
                        line.isEmpty() -> {
                            if (data.isNotEmpty()) {
                                val root = JSONObject(data.toString())
                                when (name) {
                                    "spaces" -> {
                                        check(root.optJSONArray("spaces") != null && root.optJSONArray("peers") != null) {
                                            "Incomplete spaces snapshot"
                                        }
                                        val tree = root.tree(target.machine.name)
                                        ensureActive()
                                        received = true
                                        firstFrameWatch.cancel()
                                        target.success(tree.lanEndpoints)
                                        send(Event.Spaces(tree, root.optBoolean("shelf_events")))
                                    }
                                    "transcript" -> send(Event.Thread(root.transcript(requireNotNull(terminal))))
                                    "shelf" -> send(Event.ShelfChanged(root.optString("error").ifBlank { null }))
                                    "error" -> throw Bridge.HttpFailure(root.getString("error"))
                                }
                            }
                            name = ""
                            data.clear()
                        }
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            ensureActive()
            if (e is IOException && e !is Bridge.HttpFailure && (!received || isIroh)) target.failed()
            close(e)
        } finally {
            headerWatch.cancel()
            firstFrameWatch.cancel()
        }
    }
    awaitClose {
        headerWatch.cancel()
        firstFrameWatch.cancel()
        call.cancel()
    }
}

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
internal fun Context.events(terminal: String?, shelf: Shelf? = null, machineId: String? = MachineStore.active?.id) =
    Routes.current.flatMapLatest { routes ->
        if (routes == null) return@flatMapLatest flowOf<Event>(Event.Offline)

        flow<Event> {
            emit(Event.Connecting)
            var backoff = 500L
            while (currentCoroutineContext().isActive) {
                val targets = routes.targets(MachineStore.machines.find { it.id == machineId })
                if (targets.isEmpty()) {
                    delay(2000L)
                    continue
                }
                val errors = mutableListOf<String>()
                for ((idx, target) in targets.withIndex()) {
                    val started = SystemClock.elapsedRealtime()
                    stream(target, terminal, shelf, fastConnect = targets.size > 1 &&
                        (idx == 0 || MachineStore.isPrivateLanEndpoint(target.endpoint)))
                        .timeout(35.seconds)
                        .catch { e ->
                            Log.w("Herdr", "Lost events from ${target.endpoint}", e)
                            errors.add("${target.machine.name} · ${e.message}")
                        }
                        .collect { if (it != Event.Heartbeat) emit(it) }
                    if (SystemClock.elapsedRealtime() - started >= 20000L) backoff = 500L
                }
                emit(Event.Disconnected(errors.joinToString(" · ")))
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(10000L)
            }
        }
    }
