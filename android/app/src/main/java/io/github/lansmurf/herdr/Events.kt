package io.github.lansmurf.herdr

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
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
    data class Spaces(val tree: Tree) : Event
    data class Thread(val transcript: Transcript) : Event
    data class Disconnected(val detail: String) : Event
    data object Heartbeat : Event
}

private fun Context.networks() = callbackFlow<Network?> {
    val manager = requireNotNull(getSystemService(ConnectivityManager::class.java))
    var last: Network? = manager.activeNetwork
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (last != null && last != network) {
                IrohTransport.onNetworkChanged()
                Bridge.onNetworkChanged()
            }
            last = network
            trySend(network)
        }
    }
    manager.registerDefaultNetworkCallback(callback)
    trySend(last)
    awaitClose { manager.unregisterNetworkCallback(callback) }
}.distinctUntilChanged()

private fun stream(target: Bridge.Target, terminal: String?, fastConnect: Boolean) = callbackFlow<Event> {
    val pathAndQuery = "/api/events" + if (terminal == null) "" else "?terminal=" + URLEncoder.encode(terminal, "UTF-8")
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
    val req = Request.Builder().url(url).header("Accept", "text/event-stream").apply {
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
                if (!response.isSuccessful) throw IOException("Events · HTTP ${response.code}")
                check(response.header("Content-Type")?.startsWith("text/event-stream") == true) { "Expected event stream" }
                val source = requireNotNull(response.body).source()
                var name = ""
                val data = StringBuilder()
                while (isActive) {
                    val line = source.readUtf8Line() ?: throw IOException("Event stream closed")
                    received = true
                    firstFrameWatch.cancel()
                    when {
                        line.startsWith(':') -> send(Event.Heartbeat)
                        line.startsWith("event:") -> name = line.substringAfter(':').trim()
                        line.startsWith("data:") -> data.appendLine(line.substringAfter(':').removePrefix(" "))
                        line.isEmpty() -> {
                            if (data.isNotEmpty()) {
                                val root = JSONObject(data.toString())
                                when (name) {
                                    "spaces" -> {
                                        val tree = root.tree(target.machine.name)
                                        Bridge.recordSuccess(target.machine.id, target.endpoint, tree.lanEndpoints)
                                        send(Event.Spaces(tree))
                                    }
                                    "transcript" -> send(Event.Thread(root.transcript(requireNotNull(terminal))))
                                    "error" -> throw IOException(root.getString("error"))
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
            if (isIroh) IrohTransport.evictEndpoint(target.endpoint)
            if (isLan && !received) Bridge.recordLanFailure(target.machine.id, target.endpoint)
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
internal fun Context.events(terminal: String?) = networks().flatMapLatest {
    flow {
        var backoff = 500L
        while (currentCoroutineContext().isActive) {
            val targets = Bridge.targetsFor()
            if (targets.isEmpty()) {
                delay(2000L)
                continue
            }
            val errors = mutableListOf<String>()
            for ((idx, target) in targets.withIndex()) {
                val started = SystemClock.elapsedRealtime()
                stream(target, terminal, fastConnect = idx == 0 && targets.size > 1)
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
