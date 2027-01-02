package io.github.lansmurf.herdr

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.*
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class Machine(
    val id: String,
    val name: String,
    val endpoints: List<String>,
    val token: String,
    val certSha256: String = "",
    val fallbackId: String? = null
) {
    val hasIroh: Boolean
        get() = endpoints.any { IrohTransport.isIrohEndpoint(it) }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("endpoints", JSONArray(endpoints))
        .put("token", token)
        .put("cert_sha256", certSha256)
        .put("fallback_id", fallbackId.orEmpty())

    companion object {
        fun fromJson(o: JSONObject): Machine {
            val eps = o.optJSONArray("endpoints")?.let { arr ->
                List(arr.length()) { arr.optString(it).trim().trimEnd('/') }.filter { it.isNotBlank() }
            }.orEmpty()
            return Machine(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(12) },
                name = o.optString("name").ifBlank { "machine" },
                endpoints = eps,
                token = o.optString("token"),
                certSha256 = o.optString("cert_sha256").lowercase(),
                fallbackId = o.optString("fallback_id").takeIf { it.isNotBlank() }
            )
        }
    }
}

object MachineStore {
    private var prefs: android.content.SharedPreferences? = null
    val machines = mutableStateListOf<Machine>()
    var activeId by mutableStateOf<String?>(null)
        private set

    val active: Machine?
        get() = machines.find { it.id == activeId } ?: machines.firstOrNull()

    fun init(context: Context) {
        if (prefs != null) return
        Routes.init(context.applicationContext)
        val p = context.applicationContext.getSharedPreferences("herdr_machines", Context.MODE_PRIVATE)
        prefs = p
        val raw = p.getString("list", null)
        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                val loaded = List(arr.length()) { Machine.fromJson(arr.getJSONObject(it)) }
                    .filter { it.endpoints.isNotEmpty() }
                machines.clear()
                machines.addAll(loaded)
            } catch (_: Exception) {}
        }
        val savedActive = p.getString("active_id", null)
        activeId = machines.find { it.id == savedActive }?.id ?: machines.firstOrNull()?.id
    }

    private fun save() {
        val arr = JSONArray()
        machines.forEach { arr.put(it.toJson()) }
        prefs?.edit {
            putString("list", arr.toString())
            putString("active_id", activeId)
        }
    }

    fun upsert(machine: Machine, makeActive: Boolean = true) {
        val clean = machine.copy(
            name = machine.name.trim().ifBlank { hostLabel(machine.endpoints.firstOrNull().orEmpty()) },
            endpoints = machine.endpoints.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct(),
            token = machine.token.trim(),
            certSha256 = machine.certSha256.trim().lowercase()
        )
        if (clean.endpoints.isEmpty()) return
        val idx = machines.indexOfFirst { it.id == clean.id }
        if (idx >= 0) {
            val prevFallback = machines[idx].fallbackId
            machines[idx] = clean.copy(fallbackId = clean.fallbackId ?: prevFallback)
        } else {
            machines.add(clean)
        }
        if (makeActive || activeId == null) activeId = clean.id
        save()
    }

    fun select(id: String) {
        if (machines.any { it.id == id }) {
            activeId = id
            save()
        }
    }

    fun setFallback(machineId: String, fallbackId: String?) {
        val idx = machines.indexOfFirst { it.id == machineId }
        if (idx < 0) return
        val cleanFallback = fallbackId?.takeIf { it != machineId && machines.any { m -> m.id == it } }
        machines[idx] = machines[idx].copy(fallbackId = cleanFallback)
        save()
    }

    fun remove(id: String) {
        machines.removeAll { it.id == id }
        for (i in machines.indices) {
            if (machines[i].fallbackId == id) machines[i] = machines[i].copy(fallbackId = null)
        }
        if (activeId == id) activeId = machines.firstOrNull()?.id
        save()
    }

    fun routeChain(primary: Machine? = active): List<Machine> {
        val head = primary ?: return emptyList()
        val fb = head.fallbackId?.let { id -> machines.find { it.id == id } }
        return if (fb != null && fb.id != head.id) listOf(head, fb) else listOf(head)
    }

    fun isPrivateLanEndpoint(url: String): Boolean {
        if (!url.startsWith("https://", ignoreCase = true)) return false
        val host = Uri.parse(url).host.orEmpty()
        val parts = host.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        if (parts[2].toIntOrNull() == null || parts[3].toIntOrNull() == null) return false
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    fun updateLanEndpoints(machineId: String, freshLan: List<String>) {
        val cleanLan = freshLan.map { it.trim().trimEnd('/') }.filter { isPrivateLanEndpoint(it) }.distinct()
        if (cleanLan.isEmpty()) return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val idx = machines.indexOfFirst { it.id == machineId }
            if (idx < 0) return@post
            val cur = machines[idx]
            val nonLan = cur.endpoints.filterNot { isPrivateLanEndpoint(it) }
            val merged = (cleanLan + nonLan).distinct()
            if (merged != cur.endpoints) {
                machines[idx] = cur.copy(endpoints = merged)
                save()
            }
        }
    }

    fun parsePairingUri(raw: String): Machine? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("herdr://pair", ignoreCase = true)) {
            val uri = Uri.parse(trimmed)
            val urls = uri.getQueryParameters("u")
                .map { it.trim().trimEnd('/') }
                .filter { it.startsWith("https://", ignoreCase = true) || IrohTransport.isIrohEndpoint(it) }
                .distinct()
            if (urls.isEmpty()) return null
            val id = uri.getQueryParameter("id")?.trim().orEmpty().ifBlank { UUID.randomUUID().toString().take(12) }
            val name = uri.getQueryParameter("name")?.trim().orEmpty().ifBlank { hostLabel(urls.first()) }
            val token = uri.getQueryParameter("t")?.trim().orEmpty()
            val pin = uri.getQueryParameter("p")?.trim().orEmpty().lowercase()
            return Machine(id = id, name = name, endpoints = urls, token = token, certSha256 = pin)
        }
        if (trimmed.startsWith("https://", ignoreCase = true) || IrohTransport.isIrohEndpoint(trimmed)) {
            val clean = trimmed.trimEnd('/')
            return Machine(
                id = UUID.randomUUID().toString().take(12),
                name = hostLabel(clean),
                endpoints = listOf(clean),
                token = ""
            )
        }
        return null
    }

    private fun hostLabel(url: String): String {
        IrohTransport.parseEndpointId(url)?.let { return "iroh-${it.take(8)}" }
        val host = Uri.parse(url).host.orEmpty()
        return host.substringBefore('.').ifBlank { "machine" }
    }
}
