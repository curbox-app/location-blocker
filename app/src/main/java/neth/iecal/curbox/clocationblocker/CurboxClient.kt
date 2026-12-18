package neth.iecal.curbox.clocationblocker

import android.content.*
import android.os.*
import androidx.compose.runtime.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import neth.iecal.curbox.api.ICurboxApi
import org.json.JSONArray

class CurboxClient(private val context: Context, private val scope: CoroutineScope) {
    enum class State { Disconnected, Connecting, NeedsApproval, Outdated, Ready }

    var state by mutableStateOf(State.Disconnected)
        private set
    /** Requirement IDs this app currently has registered in the connected Curbox. */
    var registered by mutableStateOf(emptySet<String>())
        private set
    private var api: ICurboxApi? = null
    private var bound = false
    private var connection: ServiceConnection? = null
    private var reconnects = 0

    fun installations(): List<Pair<String, String>> = context.packageManager
        .queryIntentServices(Intent("neth.iecal.curbox.api.BIND"), 0)
        .distinctBy { it.serviceInfo.packageName }.map { it.serviceInfo.packageName to it.loadLabel(context.packageManager).toString() }

    fun connect(pkg: String) { reconnects = 0; bind(pkg) }

    private fun bind(pkg: String) {
        close()
        state = State.Connecting
        val next = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                api = ICurboxApi.Stub.asInterface(binder); scope.launch { refresh() }
            }
            override fun onServiceDisconnected(name: ComponentName) { api = null; state = State.Disconnected }
            // Curbox was updated or force-stopped. Android won't revive a dead binding, so bind again.
            override fun onBindingDied(name: ComponentName) {
                close()
                if (reconnects++ < MAX_RECONNECTS) scope.launch { delay(1_000); if (connection == null) bind(pkg) }
            }
            override fun onNullBinding(name: ComponentName) { close() }
        }
        connection = next
        try {
            bound = context.bindService(Intent("neth.iecal.curbox.api.BIND").setPackage(pkg), next, Context.BIND_AUTO_CREATE)
            if (!bound) close()
        } catch (_: Exception) { close() }
        // A service that never answers would otherwise leave the app on "Connecting…" with no way to retry.
        if (bound) scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (connection === next && state == State.Connecting) close()
        }
    }

    /** Re-reads version, approval, and registrations. Safe to call whenever the app returns to the front. */
    suspend fun refresh() {
        val remote = api ?: return
        val (next, ids) = withContext(Dispatchers.IO) {
            try {
                when {
                    remote.apiVersion() < 3 -> State.Outdated to emptySet<String>()
                    !remote.isGranted() -> State.NeedsApproval to emptySet<String>()
                    else -> State.Ready to registeredIds(remote)
                }
            } catch (_: Exception) { State.Disconnected to emptySet<String>() }
        }
        if (api === remote) {
            state = next
            // A failed listing says nothing about what's registered, so keep what was last known.
            registered = ids ?: registered
            if (next == State.Ready) reconnects = 0
        }
    }

    /** Null when Curbox couldn't list them: `list` returns null on denial or an internal failure. */
    private fun registeredIds(remote: ICurboxApi): Set<String>? = runCatching {
        val array = JSONArray(remote.list("UNLOCK_CONDITIONS") ?: return null)
        (0 until array.length()).map { array.getJSONObject(it) }
            .filter { it.optString("packageName") == context.packageName }
            .map { it.getString("id") }.toSet()
    }.getOrNull()

    suspend fun register(place: Place): String {
        val remote = api ?: return "DISCONNECTED"
        val result = withContext(Dispatchers.IO) {
            runCatching {
                if (remote.apiVersion() < 3) "UNKNOWN_COMMAND"
                else if (!remote.isGranted()) "DENIED"
                else remote.execute("REGISTER_UNLOCK_CONDITION", Bundle().apply {
                    putString("id", place.id); putString("label", "${if (place.inverse) "Away from" else "At"} ${place.name}".take(100))
                    putString("activity", "${context.packageName}.CheckLocationActivity")
                }) ?: "FAILED"
            }.getOrDefault("FAILED")
        }
        refresh()
        return result
    }

    suspend fun remove(place: Place): String = removeId(place.id).also { refresh() }

    private suspend fun removeId(id: String): String {
        val remote = api ?: return "DISCONNECTED"
        return withContext(Dispatchers.IO) {
            runCatching { remote.execute("REMOVE_UNLOCK_CONDITION", Bundle().apply { putString("id", id) }) ?: "FAILED" }
                .getOrDefault("FAILED")
        }
    }

    /**
     * Removes this app's registrations that no saved place backs any more, such as a place removed
     * while Curbox was unreachable, or ones left from before a reinstall. They count toward Curbox's
     * limit of 50 and can never pass a check. Groups that used one stay locked either way.
     */
    suspend fun removeOrphans(keep: () -> Set<String>) {
        if (state != State.Ready) return
        val remote = api ?: return
        val ids = withContext(Dispatchers.IO) { runCatching { registeredIds(remote) }.getOrNull() } ?: return
        // Read what to keep only now: a place saved locally while Curbox was listing must not count as an orphan.
        val orphans = ids - keep()
        orphans.forEach { removeId(it) }
        if (orphans.isNotEmpty()) refresh()
    }

    fun close() {
        if (bound) connection?.let { runCatching { context.unbindService(it) } }
        bound = false; api = null; connection = null
        state = State.Disconnected; registered = emptySet()
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val MAX_RECONNECTS = 3
    }
}
