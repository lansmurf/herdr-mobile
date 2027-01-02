package io.github.lansmurf.herdr

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap

// Requests keep their original history even if Android switches the default network mid-call.
internal class Routes(val network: Network, val cellular: Boolean) {
    private val preferred = ConcurrentHashMap<String, String>()
    private val retryLan = ConcurrentHashMap<String, Long>()

    fun success(machine: Machine, endpoint: String, lan: List<String>) {
        preferred[machine.id] = endpoint
        if (MachineStore.isPrivateLanEndpoint(endpoint)) retryLan.remove(machine.id)
        if (lan.isNotEmpty() && current.value === this) MachineStore.updateLanEndpoints(machine.id, lan)
    }

    fun failed(machine: Machine, endpoint: String) {
        if (MachineStore.isPrivateLanEndpoint(endpoint)) {
            retryLan[machine.id] = SystemClock.elapsedRealtime() + 30_000L
            preferred.remove(machine.id, endpoint)
        }
    }

    fun targets(primary: Machine?): List<Bridge.Target> = MachineStore.routeChain(primary).flatMap(::endpoints)

    fun endpoints(machine: Machine): List<Bridge.Target> {
        val (lan, remote) = machine.endpoints.partition(MachineStore::isPrivateLanEndpoint)
        val pref = preferred[machine.id]?.takeIf { it in machine.endpoints }
        val remoteFirst = remote.sortedByDescending(IrohTransport::isIrohEndpoint)
        val tryLan = !cellular && SystemClock.elapsedRealtime() >= (retryLan[machine.id] ?: 0L)
        val endpoints = when {
            pref in lan -> listOfNotNull(pref) + lan + remoteFirst
            tryLan -> lan + listOfNotNull(pref) + remoteFirst
            else -> listOfNotNull(pref) + remoteFirst + lan
        }
        return endpoints.distinct().map { Bridge.Target(machine, it, this) }
    }

    companion object {
        val current = MutableStateFlow<Routes?>(null)

        // One process-wide callback also covers shares, reply watches and time outside the UI.
        fun init(context: Context) {
            val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
            fun update(network: Network, caps: NetworkCapabilities?) {
                val cellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                val last = current.value
                if (last?.network == network && last.cellular == cellular) return
                current.value = Routes(network, cellular)
                IrohTransport.onNetworkChanged()
            }
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(network, caps)
                override fun onLost(network: Network) {
                    if (current.value?.network == network) current.value = null
                }
            }, Handler(Looper.getMainLooper()))
            manager.activeNetwork?.let { update(it, manager.getNetworkCapabilities(it)) }
        }
    }
}
