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
            if (last != null && last != network) IrohTransport.onNetworkChanged()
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
    val client = Bridge.clientFor(
        endpoint = target.endpoint,
        certSha256 = target.machine.certSha256,
        connectTimeoutMs = when {
            isIroh -> 15000L
            fastConnect -> 2000L
            else -> 5000L
        },
        readTimeoutMs = 0L,
        callTimeoutMs = 0L
    )
    val req = Request.Builder().url(url).header("Accept", "text/event-stream").apply {
        if (target.machine.token.isNotBlank()) header("Authorization", "Bearer ${target.machine.token}")
    }.build()
    val call = client.newCall(req)
    launch(Dispatchers.IO) {
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("Events · HTTP ${response.code}")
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
                                    "spaces" -> send(Event.Spaces(root.tree(target.machine.name)))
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
        catch (e: Exception) { close(e) }
    }
    awaitClose { call.cancel() }
}

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
internal fun Context.events(terminal: String?) = networks().flatMapLatest {
    flow {
        var backoff = 1000L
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
                    .timeout(55.seconds)
                    .catch { e ->
                        Log.w("Herdr", "Lost events from ${target.endpoint}", e)
                        errors.add("${target.machine.name} · ${e.message}")
                    }
                    .collect { if (it != Event.Heartbeat) emit(it) }
                if (SystemClock.elapsedRealtime() - started >= 25000L) backoff = 1000L
            }
            emit(Event.Disconnected(errors.joinToString(" · ")))
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(15000L)
        }
    }
}
