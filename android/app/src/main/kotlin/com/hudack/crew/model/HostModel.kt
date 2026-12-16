package com.hudack.crew.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hudack.crew.kit.Agent
import com.hudack.crew.kit.Connection
import com.hudack.crew.kit.Key
import com.hudack.crew.kit.Modifiers
import com.hudack.crew.kit.Rows
import com.hudack.crew.kit.Screen
import com.hudack.crew.kit.Transport
import com.hudack.crew.kit.crewdIsMissing
import com.hudack.crew.kit.ssh.HostKeyPin
import com.hudack.crew.kit.ssh.SSHTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.min
import kotlin.math.pow

/**
 * One computer's crewd for Compose: wraps a crew-kit [Connection] over SSH,
 * copying what views read into Compose snapshot state.
 */
class HostModel(
    initialComputer: Computer,
    private val key: PhoneKey,
    private val mainExecutor: Executor,
    private val scope: CoroutineScope,
    private val onHostKey: (String) -> Unit,
    private val onChange: () -> Unit,
) {
    var computer by mutableStateOf(initialComputer)
        private set
    var state by mutableStateOf<Connection.State>(Connection.State.Disconnected)
        private set
    var agents by mutableStateOf<List<Agent>>(emptyList())
        private set
    var recent by mutableStateOf<List<String>>(emptyList())
        private set
    var messages by mutableStateOf<List<JsonObject>>(emptyList())
        private set
    var supervisorState by mutableStateOf("")
        private set
    var supervisorError by mutableStateOf("")
        private set

    /** Draft text in each agent's message sheet, not sent yet. */
    val drafts = mutableStateMapOf<String, String>()

    /** Pending agent-to-agent messages changed. */
    var onMessages: (() -> Unit)? = null
    /** An agent's rendered terminal screen changed (qualified id: "computer/agent"). */
    var onScreenChange: ((String) -> Unit)? = null
    /** Relayed `crewd --config` request from an agent on this computer. */
    var onConfigRequest: ((JsonObject) -> JsonObject)? = null
    /** Relayed `crewd --agents` fleet snapshot request from an agent on this computer. */
    var onFleetRequest: (() -> JsonObject)? = null
    /** Called when crewd toggles fleet event streaming on or off. */
    var onFleetWatch: ((Boolean) -> Unit)? = null
    /** Relayed `crewd --send` request from an agent on this computer. */
    var onAgentSendRequest: ((JsonObject, (JsonObject) -> Unit) -> Unit)? = null
    /** Relayed fleet action request (`fleet_action_req`). */
    var onFleetActionRequest: ((JsonObject, (JsonObject) -> Unit) -> Unit)? = null
    /** The Supervisor's stream, from this computer's crewd. */
    var onStream: ((List<JsonObject>, Boolean, List<String>) -> Unit)? = null

    val connection: Connection
    private val screenWatchers = HashMap<String, () -> Unit>()
    private var retryJob: Job? = null
    private var failures = 0
    private var wantConnected = false

    private val viewAttached = HashSet<String>()
    private val voiceReading = HashMap<String, Int>()

    init {
        val pin = HostKeyPin(initialComputer.hostKey) { learned ->
            mainExecutor.execute { onHostKey(learned) }
        }
        connection = Connection(mainExecutor) {
            val ep = computer.endpoint
            if (ep != null) {
                SSHTransport(endpoint = ep, keyPair = key.keyPair, checkHostKey = pin::check)
            } else {
                UnreachableTransport(
                    mainExecutor,
                    "${computer.address} isn't an address: use user@host or user@host:port.",
                )
            }
        }
        connection.onChange = { changed() }
        connection.onMessages = {
            messages = connection.messages
            onMessages?.invoke()
        }
        connection.onSupervisorStatus = { status ->
            supervisorState = (status["state"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            supervisorError = (status["error"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        }
        connection.onScreen = { id ->
            screenWatchers[id]?.invoke()
            onScreenChange?.invoke("${computer.id}/$id")
        }
        connection.onConfigRequest = { req ->
            onConfigRequest?.invoke(req) ?: buildJsonObject {
                put("ok", false)
                put("error", "config isn't available")
            }
        }
        connection.onFleetRequest = {
            onFleetRequest?.invoke() ?: buildJsonObject {
                put("scope", "fleet")
                put("agents", kotlinx.serialization.json.JsonArray(emptyList()))
            }
        }
        connection.onFleetWatch = { active ->
            onFleetWatch?.invoke(active)
        }
        connection.onAgentSendRequest = { req, reply ->
            val handler = onAgentSendRequest
            if (handler != null) {
                handler(req, reply)
            } else {
                reply(buildJsonObject { put("ok", false); put("error", "Messaging isn't available.") })
            }
        }
        connection.onFleetActionRequest = { req, reply ->
            val handler = onFleetActionRequest
            if (handler != null) {
                handler(req, reply)
            } else {
                reply(buildJsonObject { put("ok", false); put("error", "Fleet actions aren't available.") })
            }
        }
        connection.onStream = { entries, reset, seen ->
            onStream?.invoke(entries, reset, seen)
        }
    }

    val name: String get() = computer.name

    fun agent(id: String): Agent? = agents.firstOrNull { it.id == id }
    fun screen(id: String): Screen? = connection.screens[id]
    fun displayPath(path: String): String = connection.displayPath(path)

    /** Registers a direct callback when agent [id]'s screen changes, bypassing Compose recomposition. */
    fun watchScreen(id: String, watcher: (() -> Unit)?) {
        if (watcher == null) screenWatchers.remove(id) else screenWatchers[id] = watcher
    }

    fun connect() {
        wantConnected = true
        retryJob?.cancel()
        connection.connect()
    }

    fun disconnect() {
        wantConnected = false
        retryJob?.cancel()
        connection.disconnect()
    }

    val problem: String?
        get() = when (val s = state) {
            Connection.State.Connected, Connection.State.Connecting, Connection.State.Disconnected -> null
            is Connection.State.Incompatible ->
                "crewd on $name is a different version from this app's. Update it from Crew on your computer."
            is Connection.State.Failed -> {
                val reason = s.reason
                when {
                    reason == null -> "$name closed the connection."
                    crewdIsMissing(reason) ->
                        "crewd isn't installed on $name. Add $name in Crew on your computer first: it installs crewd."
                    else -> reason
                }
            }
        }

    private val isLasting: Boolean
        get() = when (val s = state) {
            is Connection.State.Incompatible -> true
            is Connection.State.Failed -> {
                val r = s.reason ?: ""
                crewdIsMissing(r) || r.contains("host key") || r.contains("didn't accept")
            }
            else -> false
        }

    private fun changed() {
        state = connection.state
        agents = connection.agents
        recent = connection.recent
        if (state == Connection.State.Connected) failures = 0
        if (state is Connection.State.Failed && wantConnected && !isLasting) {
            failures++
            val delaySec = min(30.0, 2.0.pow(min(failures, 5)))
            retryJob?.cancel()
            retryJob = scope.launch {
                delay((delaySec * 1000).toLong())
                if (wantConnected) connection.connect()
            }
        }
        onChange()
    }

    // Agents & terminals

    fun attach(id: String, rows: Int, columns: Int) {
        viewAttached.add(id)
        connection.attach(id, rows, columns)
    }

    fun detach(id: String) {
        viewAttached.remove(id)
        if (id !in voiceReading) connection.detach(id)
    }

    /**
     * Visible screen + scrollback lines for the Supervisor. Prefers `peek` RPC when supported
     * (no resize, no redraw wait), falling back to temporary attach on older crewds.
     */
    suspend fun readScreen(id: String): List<String>? {
        val found = agent(id) ?: return null
        if (state != Connection.State.Connected) return null
        connection.screens[id]?.takeIf { it.hasContent }?.let { return extractLines(it, limit = 200) }
        if (!found.started) return emptyList()

        if (connection.welcome?.supportsPeek == true) {
            return suspendCancellableCoroutine { cont ->
                connection.peek(id, lines = 120) { lines ->
                    if (cont.isActive) cont.resume(lines)
                }
            }
        }

        val count = (voiceReading[id] ?: 0) + 1
        voiceReading[id] = count
        try {
            if (id !in viewAttached && count == 1) {
                connection.attach(id, READING_ROWS, READING_COLUMNS)
            }
            repeat(15) {
                if (connection.screens[id]?.hasContent == true) return@repeat
                delay(50)
            }
            if (connection.screens[id]?.hasContent != true) return null
            delay(150)
            return connection.screens[id]?.let { extractLines(it, limit = 200) }
        } finally {
            val remaining = (voiceReading[id] ?: 1) - 1
            if (remaining <= 0) {
                voiceReading.remove(id)
                if (id !in viewAttached) connection.detach(id)
            } else {
                voiceReading[id] = remaining
            }
        }
    }

    fun view(id: String) = connection.view(id)
    fun unview(id: String) = connection.unview(id)
    fun say(id: String, text: String) = connection.say(id, text)
    fun paste(id: String, text: String) = connection.paste(id, text)
    fun key(id: String, key: Key, modifiers: Modifiers = Modifiers.NONE) = connection.key(id, key, modifiers)
    fun character(id: String, codePoint: Int, modifiers: Modifiers = Modifiers.NONE) =
        connection.character(id, codePoint, modifiers)

    fun restart(id: String) = connection.restart(id)
    fun close(id: String) = connection.close(id)
    fun rename(id: String, to: String) = connection.rename(id, to)

    suspend fun create(
        agent: String,
        directory: String,
        name: String = "",
        skipPermissions: Boolean,
    ): Result<String> = suspendCancellableCoroutine { cont ->
        connection.create(agent = agent, directory = directory, name = name, skipPermissions = skipPermissions) { res ->
            if (cont.isActive) cont.resume(res)
        }
    }

    suspend fun complete(partial: String): List<String> =
        suspendCancellableCoroutine { cont ->
            connection.complete(partial) { list ->
                if (cont.isActive) cont.resume(list)
            }
        }

    fun update(updated: Computer) {
        computer = updated
    }

    fun sendFleetSnapshot(agents: List<JsonObject>) = connection.sendFleetSnapshot(agents)

    fun sendFleetEvent(event: String, agent: JsonObject, prevState: String? = null, prevPhase: String? = null) =
        connection.sendFleetEvent(event, agent, prevState, prevPhase)

    companion object {
        const val READING_ROWS = 50
        const val READING_COLUMNS = 100

        private fun extractLines(screen: Screen, limit: Int): List<String> {
            val collected = ArrayList<String>()
            val allRows = screen.scrollback + screen.screen
            for (i in allRows.lastIndex downTo 0) {
                val line = Rows.text(allRows[i]).trimEnd()
                if (line.trim().isNotEmpty()) {
                    collected.add(line)
                    if (collected.size >= limit) break
                }
            }
            collected.reverse()
            return collected
        }
    }
}

private class UnreachableTransport(
    private val executor: Executor,
    private val reason: String,
) : Transport {
    override fun start(onReceive: (ByteArray) -> Unit, onClose: (String?) -> Unit) {
        executor.execute { onClose(reason) }
    }

    override fun send(bytes: ByteArray) {}
    override fun close() {}
}
