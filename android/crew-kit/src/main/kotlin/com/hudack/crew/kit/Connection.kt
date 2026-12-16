package com.hudack.crew.kit

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.Executor

/**
 * A connection to one computer's crewd: its agents, terminals, config/fleet relays,
 * agent messages, headless Supervisor status, and Supervisor stream.
 * Does what the desktop window's Host and Session do (src/host.cpp, src/session.cpp).
 *
 * Use only on [executor] (the main thread on Android); its callbacks are invoked there too.
 */
class Connection(
    private val executor: Executor,
    private val makeTransport: () -> Transport,
) {
    sealed class State {
        data object Disconnected : State()
        data object Connecting : State()
        data object Connected : State()
        /** crewd there speaks another version of the protocol. */
        data class Incompatible(val version: Int) : State()
        /** It went away, or couldn't be reached; [reason] is what ssh or crewd said. */
        data class Failed(val reason: String?) : State()
    }

    var state: State = State.Disconnected
        private set
    var welcome: Welcome? = null
        private set
    /** Every agent, in the order the user put them in. */
    var agents: List<Agent> = emptyList()
        private set
    /** Folders agents were last started in, newest first. */
    var recent: List<String> = emptyList()
        private set
    private val _screens = LinkedHashMap<String, Screen>()
    val screens: Map<String, Screen> get() = _screens
    /** Pending or queued agent-to-agent messages reported by this crewd. */
    var messages: List<JsonObject> = emptyList()
        private set
    /** Live status of the headless Supervisor agent running on this crewd. */
    var supervisorStatus: JsonObject = JsonObject(emptyMap())
        private set
    var isFleetWatchActive: Boolean = false
        private set

    /** State, agents or recent changed. */
    var onChange: (() -> Unit)? = null
    /** The list of pending agent messages changed. */
    var onMessages: (() -> Unit)? = null
    /** The headless Supervisor status on this crewd changed. */
    var onSupervisorStatus: ((status: JsonObject) -> Unit)? = null
    /** A terminal's screen changed. */
    var onScreen: ((id: String) -> Unit)? = null
    var onBell: ((id: String) -> Unit)? = null
    /** Handles a relayed `crewd --config` request. Set before `connect()` so `hello` advertises `config: true`. */
    var onConfigRequest: ((request: JsonObject) -> JsonObject)? = null
    /** Handles a relayed `crewd --agents` snapshot request. Set before `connect()` so `hello` advertises `fleet: true`. */
    var onFleetRequest: (() -> JsonObject)? = null
    /** Called when crewd toggles fleet event streaming (`fleet_watch`), and with `false` if closed while active. */
    var onFleetWatch: ((active: Boolean) -> Unit)? = null
    /** Handles a relayed `crewd --send` request. Set before `connect()` so `hello` advertises `messages: true`. */
    var onAgentSendRequest: ((request: JsonObject, reply: (JsonObject) -> Unit) -> Unit)? = null
    /** Handles a relayed fleet action request (`fleet_action_req`). Set before `connect()` so `hello` advertises `actions: true`. */
    var onFleetActionRequest: ((request: JsonObject, reply: (JsonObject) -> Unit) -> Unit)? = null
    /** Supervisor stream entries from this crewd; set before `connect()` so `hello` asks for it. */
    var onStream: ((entries: List<JsonObject>, reset: Boolean, seen: List<String>) -> Unit)? = null

    private var transport: Transport? = null
    private var generation = 0
    private var decoder = FrameDecoder()
    private var nextRequest = 1L
    private val replies = LinkedHashMap<Long, (CBOR) -> Unit>()
    /** Size each attached terminal was asked for. */
    private val wanted = LinkedHashMap<String, Pair<Int, Int>>()
    private var viewing: String? = null

    val isConnected: Boolean get() = state == State.Connected

    fun agent(id: String): Agent? = agents.firstOrNull { it.id == id }

    /** Shows [path] with `~` for the home folder there. */
    fun displayPath(path: String): String {
        val home = welcome?.home ?: return path
        if (home.isEmpty() || home == "/") return path
        if (path == home) return "~"
        if (path.startsWith("$home/")) return "~" + path.substring(home.length)
        return path
    }

    // Connecting

    /** Connects, or connects again. Attached terminals re-attach once connected. */
    fun connect() {
        dropTransport()
        generation++
        val current = generation
        decoder = FrameDecoder()
        setState(State.Connecting)
        val t = makeTransport()
        transport = t
        t.start(
            onReceive = { bytes -> executor.execute { received(bytes, current) } },
            onClose = { reason -> executor.execute { closed(reason, current) } },
        )
        val hello = LinkedHashMap<String, CBOR>()
        hello["t"] = CBOR.of("hello")
        hello["v"] = CBOR.of(PROTOCOL_VERSION)
        if (onConfigRequest != null) hello["config"] = CBOR.of(true)
        if (onFleetRequest != null || onFleetWatch != null) hello["fleet"] = CBOR.of(true)
        if (onAgentSendRequest != null) hello["messages"] = CBOR.of(true)
        if (onFleetActionRequest != null) hello["actions"] = CBOR.of(true)
        if (onStream != null) hello["stream"] = CBOR.of(true)
        t.send(Frame.encode(CBOR.map(hello)))
    }

    fun disconnect() {
        dropTransport()
        generation++
        failReplies()
        if (isFleetWatchActive) {
            isFleetWatchActive = false
            onFleetWatch?.invoke(false)
        }
        if (messages.isNotEmpty()) {
            messages = emptyList()
            onMessages?.invoke()
        }
        setState(State.Disconnected)
    }

    private fun dropTransport() {
        transport?.close()
        transport = null
    }

    private fun setState(newState: State) {
        if (newState == state) return
        state = newState
        onChange?.invoke()
    }

    private fun closed(reason: String?, gen: Int) {
        if (gen != generation) return
        generation++
        transport = null
        failReplies()
        if (isFleetWatchActive) {
            isFleetWatchActive = false
            onFleetWatch?.invoke(false)
        }
        if (messages.isNotEmpty()) {
            messages = emptyList()
            onMessages?.invoke()
        }
        if (state is State.Incompatible) return
        setState(State.Failed(reason))
    }

    private fun failReplies() {
        val waiting = replies.values.toList()
        replies.clear()
        for (reply in waiting) reply(CBOR.NullValue)
    }

    private fun send(message: CBOR) {
        val t = transport ?: return
        if (state != State.Connected && message["t"].stringValue != "hello") return
        t.send(Frame.encode(message))
    }

    private fun request(fields: Map<String, CBOR>, reply: (CBOR) -> Unit) {
        if (state != State.Connected) {
            reply(CBOR.NullValue)
            return
        }
        val r = nextRequest++
        replies[r] = reply
        val map = LinkedHashMap<String, CBOR>(fields.size + 1)
        map.putAll(fields)
        map["r"] = CBOR.of(r)
        send(CBOR.map(map))
    }

    // Receiving

    private fun received(bytes: ByteArray, gen: Int) {
        if (gen != generation) return
        val messages = try {
            decoder.push(bytes)
        } catch (_: FrameDecoder.Failure) {
            dropTransport()
            closed("What came back isn't crewd's language.", gen)
            return
        }
        for (message in messages) {
            if (gen != generation) return
            handle(message)
        }
    }

    private fun handle(message: CBOR) {
        when (message["t"].stringValue) {
            "welcome" -> {
                welcome = Welcome(message)
                setState(State.Connected)
                viewing?.let { id ->
                    send(CBOR.map("t" to CBOR.of("view"), "id" to CBOR.of(id)))
                }
                for ((id, size) in wanted) {
                    send(
                        CBOR.map(
                            "t" to CBOR.of("attach"),
                            "id" to CBOR.of(id),
                            "rows" to CBOR.of(size.first),
                            "cols" to CBOR.of(size.second),
                        )
                    )
                }
            }
            "incompatible" -> {
                setState(State.Incompatible(message["v"].intValue))
                dropTransport()
            }
            "sessions" -> {
                agents = message["list"].arrayValue.map(::Agent)
                recent = message["recent"].arrayValue.map { it.stringValue }
                val ids = agents.mapTo(HashSet()) { it.id }
                val gone = _screens.keys.filter { it !in ids }
                for (id in gone) {
                    _screens.remove(id)
                    wanted.remove(id)
                }
                onChange?.invoke()
            }
            "meta" -> {
                val updated = Agent(message)
                val index = agents.indexOfFirst { it.id == updated.id }
                if (index >= 0) {
                    val mutable = agents.toMutableList()
                    mutable[index] = updated
                    agents = mutable
                    onChange?.invoke()
                }
            }
            "snapshot" -> {
                val id = message["id"].stringValue
                if (id !in wanted) return
                val screen = _screens.getOrPut(id) { Screen() }
                screen.applySnapshot(message)
                onScreen?.invoke(id)
            }
            "update" -> {
                val id = message["id"].stringValue
                val screen = _screens[id] ?: return
                if (!screen.applyUpdate(message)) {
                    val size = wanted[id]
                    if (size != null) {
                        send(
                            CBOR.map(
                                "t" to CBOR.of("attach"),
                                "id" to CBOR.of(id),
                                "rows" to CBOR.of(size.first),
                                "cols" to CBOR.of(size.second),
                            )
                        )
                    }
                }
                onScreen?.invoke(id)
            }
            "bell" -> onBell?.invoke(message["id"].stringValue)
            "reply" -> {
                val r = message["r"].longOrNull ?: return
                replies.remove(r)?.invoke(message)
            }
            "config_req" -> {
                val handler = onConfigRequest ?: return
                val reqObj = message.toJsonElement() as? JsonObject ?: JsonObject(emptyMap())
                val res = handler(reqObj)
                val map = LinkedHashMap<String, CBOR>()
                CBOR.fromJsonElement(res).mapValue?.let { map.putAll(it) }
                map["t"] = CBOR.of("config_res")
                map["r"] = message["r"]
                send(CBOR.map(map))
            }
            "fleet_req" -> {
                val handler = onFleetRequest ?: return
                val res = handler()
                val map = LinkedHashMap<String, CBOR>()
                CBOR.fromJsonElement(res).mapValue?.let { map.putAll(it) }
                map["t"] = CBOR.of("fleet_res")
                map["r"] = message["r"]
                map["ok"] = CBOR.of(true)
                send(CBOR.map(map))
            }
            "stream" -> {
                val list = message["list"].arrayValue.mapNotNull { it.toJsonElement() as? JsonObject }
                val reset = message["reset"].boolValue
                val seen = message["seen"].arrayValue.map { it.stringValue }
                onStream?.invoke(list, reset, seen)
            }
            "messages" -> {
                messages = message["list"].arrayValue.mapNotNull { it.toJsonElement() as? JsonObject }
                onMessages?.invoke()
            }
            "supervisor_status" -> {
                val statusObj = message.toJsonElement() as? JsonObject ?: JsonObject(emptyMap())
                supervisorStatus = statusObj
                onSupervisorStatus?.invoke(statusObj)
            }
            "agent_send_req" -> {
                val handler = onAgentSendRequest ?: return
                val reqId = message["r"]
                val reqObj = message.toJsonElement() as? JsonObject ?: JsonObject(emptyMap())
                handler(reqObj) { res ->
                    val map = LinkedHashMap<String, CBOR>()
                    CBOR.fromJsonElement(res).mapValue?.let { map.putAll(it) }
                    map["t"] = CBOR.of("agent_send_res")
                    map["r"] = reqId
                    send(CBOR.map(map))
                }
            }
            "fleet_action_req" -> {
                val handler = onFleetActionRequest ?: return
                val reqId = message["r"]
                val reqObj = message.toJsonElement() as? JsonObject ?: JsonObject(emptyMap())
                handler(reqObj) { res ->
                    val map = LinkedHashMap<String, CBOR>()
                    CBOR.fromJsonElement(res).mapValue?.let { map.putAll(it) }
                    map["t"] = CBOR.of("fleet_action_res")
                    map["r"] = reqId
                    send(CBOR.map(map))
                }
            }
            "fleet_watch" -> {
                val active = message["active"].boolValue
                isFleetWatchActive = active
                onFleetWatch?.invoke(active)
            }
        }
    }

    // Agents

    fun create(
        agent: String,
        directory: String,
        name: String = "",
        skipPermissions: Boolean = false,
        completion: (Result<String>) -> Unit,
    ) {
        request(
            mapOf(
                "t" to CBOR.of("create"),
                "agent" to CBOR.of(agent),
                "dir" to CBOR.of(directory),
                "name" to CBOR.of(name),
                "skip" to CBOR.of(skipPermissions),
            )
        ) { reply ->
            val id = reply["id"]
            when {
                id is CBOR.TextValue -> completion(Result.success(id.value))
                reply.containsKey("problem") -> completion(
                    Result.failure(
                        CreateProblem(
                            code = reply["problem"]["code"].stringValue,
                            argument = reply["problem"]["arg"].stringValue,
                        )
                    )
                )
                else -> completion(Result.failure(CreateProblem("unreachable", "")))
            }
        }
    }

    fun complete(partial: String, completion: (List<String>) -> Unit) {
        request(mapOf("t" to CBOR.of("complete"), "partial" to CBOR.of(partial))) { reply ->
            completion(reply["list"].arrayValue.map { it.stringValue })
        }
    }

    /**
     * Reads the last [lines] non-blank lines across scrollback + screen without
     * attaching, resizing, or starting the agent.
     */
    fun peek(id: String, lines: Int = 120, history: Boolean = false, completion: (List<String>?) -> Unit) {
        val clamped = lines.coerceIn(1, 200)
        val msg = LinkedHashMap<String, CBOR>()
        msg["t"] = CBOR.of("peek")
        msg["id"] = CBOR.of(id)
        msg["lines"] = CBOR.of(clamped)
        if (history) msg["history"] = CBOR.of(true)
        request(msg) { reply ->
            if (!reply.containsKey("lines")) {
                completion(null)
            } else {
                completion(reply["lines"].arrayValue.map { it.stringValue })
            }
        }
    }

    /** Reads the last [lines] non-blank lines plus optional observer history. */
    fun peekDetail(
        id: String,
        lines: Int = 60,
        history: Boolean = false,
        completion: (lines: List<String>?, history: JsonElement?) -> Unit,
    ) {
        val clamped = lines.coerceIn(1, 200)
        val msg = LinkedHashMap<String, CBOR>()
        msg["t"] = CBOR.of("peek")
        msg["id"] = CBOR.of(id)
        msg["lines"] = CBOR.of(clamped)
        if (history) msg["history"] = CBOR.of(true)
        request(msg) { reply ->
            if (!reply.containsKey("lines")) {
                completion(null, null)
            } else {
                val hist = if (reply.containsKey("history")) reply["history"].toJsonElement() else null
                completion(reply["lines"].arrayValue.map { it.stringValue }, hist)
            }
        }
    }

    /** Delivers a relayed agent/supervisor message to an agent on this crewd. */
    fun agentMessage(from: JsonObject, to: String, text: String, completion: (JsonObject) -> Unit) {
        request(
            mapOf(
                "t" to CBOR.of("agent_message"),
                "from" to CBOR.fromJsonElement(from),
                "to" to CBOR.of(to),
                "text" to CBOR.of(text),
            )
        ) { reply ->
            if (reply.isNull) {
                completion(
                    buildJsonObject {
                        put("ok", false)
                        put("error", "Lost the connection. The message may not have been sent.")
                    }
                )
            } else {
                completion(reply.toJsonElement() as? JsonObject ?: buildJsonObject { put("ok", false) })
            }
        }
    }

    /** Answers a verified prompt on an agent. */
    fun answer(id: String, requestId: String, choice: String, completion: (Boolean) -> Unit) {
        if (requestId.isEmpty()) {
            completion(false)
            return
        }
        request(
            mapOf(
                "t" to CBOR.of("answer"),
                "id" to CBOR.of(id),
                "request" to CBOR.of(requestId),
                "choice" to CBOR.of(choice),
            )
        ) { reply ->
            completion(reply["ok"].boolValue)
        }
    }

    fun close(id: String) = send(CBOR.map("t" to CBOR.of("close"), "id" to CBOR.of(id)))

    // The Supervisor's stream (docs/protocol.md)

    fun postToStream(entries: List<JsonObject>) {
        send(
            CBOR.map(
                "t" to CBOR.of("stream_post"),
                "entries" to CBOR.array(entries.map(CBOR::fromJsonElement)),
            )
        )
    }

    fun getStream() = send(CBOR.map("t" to CBOR.of("stream_get")))
    fun clearStream() = send(CBOR.map("t" to CBOR.of("stream_clear")))

    /** Configures whether this crewd runs the headless Supervisor and with which CLI/model. */
    fun configureSupervisor(primary: Boolean, agent: String, model: String) {
        send(
            CBOR.map(
                "t" to CBOR.of("supervisor_config"),
                "primary" to CBOR.of(primary),
                "agent" to CBOR.of(agent),
                "model" to CBOR.of(model),
            )
        )
    }

    /** Sends, or declines, a message one agent wrote to another. */
    fun approveMessage(id: String, ok: Boolean) {
        send(CBOR.map("t" to CBOR.of("approve_message"), "id" to CBOR.of(id), "ok" to CBOR.of(ok)))
    }

    /** Approves or declines a destructive action proposed by the Supervisor. */
    fun approveAction(id: String, ok: Boolean) {
        send(CBOR.map("t" to CBOR.of("approve_action"), "id" to CBOR.of(id), "ok" to CBOR.of(ok)))
    }

    fun restart(id: String) = send(CBOR.map("t" to CBOR.of("restart"), "id" to CBOR.of(id)))
    fun rename(id: String, to: String) =
        send(CBOR.map("t" to CBOR.of("rename"), "id" to CBOR.of(id), "name" to CBOR.of(to)))

    fun move(id: String, to: Int) =
        send(CBOR.map("t" to CBOR.of("move"), "id" to CBOR.of(id), "to" to CBOR.of(to)))

    fun shutdown() = send(CBOR.map("t" to CBOR.of("shutdown")))

    /** Pushes a full fleet agent snapshot to crewd while `fleet_watch` is active. */
    fun sendFleetSnapshot(agents: List<JsonObject>) {
        send(
            CBOR.map(
                "t" to CBOR.of("fleet_snapshot"),
                "agents" to CBOR.fromJsonElement(JsonArray(agents)),
            )
        )
    }

    /** Pushes a single fleet state-change event (`added`, `state`, or `removed`) to crewd. */
    fun sendFleetEvent(event: String, agent: JsonObject, prevState: String? = null, prevPhase: String? = null) {
        val map = LinkedHashMap<String, CBOR>()
        map["t"] = CBOR.of("fleet_event")
        map["event"] = CBOR.of(event)
        map["agent"] = CBOR.fromJsonElement(agent)
        if (!prevState.isNullOrEmpty()) map["prev_state"] = CBOR.of(prevState)
        if (!prevPhase.isNullOrEmpty()) map["prev_phase"] = CBOR.of(prevPhase)
        send(CBOR.map(map))
    }

    // Terminals

    fun attach(id: String, rows: Int, columns: Int) {
        val current = wanted[id]
        if (current != null) {
            if (current.first == rows && current.second == columns) return
            wanted[id] = rows to columns
            send(
                CBOR.map(
                    "t" to CBOR.of("resize"),
                    "id" to CBOR.of(id),
                    "rows" to CBOR.of(rows),
                    "cols" to CBOR.of(columns),
                )
            )
            return
        }
        wanted[id] = rows to columns
        send(
            CBOR.map(
                "t" to CBOR.of("attach"),
                "id" to CBOR.of(id),
                "rows" to CBOR.of(rows),
                "cols" to CBOR.of(columns),
            )
        )
    }

    fun detach(id: String) {
        if (wanted.remove(id) == null) return
        _screens.remove(id)
        send(CBOR.map("t" to CBOR.of("detach"), "id" to CBOR.of(id)))
    }

    fun view(id: String) {
        if (viewing == id) return
        viewing = id
        send(CBOR.map("t" to CBOR.of("view"), "id" to CBOR.of(id)))
    }

    fun unview(id: String) {
        if (viewing != id) return
        viewing = null
        send(CBOR.map("t" to CBOR.of("unview"), "id" to CBOR.of(id)))
    }

    // Input

    private fun input(id: String, key: String, value: CBOR) {
        val size = wanted[id]
        val screen = _screens[id]
        if (size != null && screen != null && screen.hasContent &&
            (screen.rows != size.first || screen.columns != size.second)
        ) {
            send(
                CBOR.map(
                    "t" to CBOR.of("resize"),
                    "id" to CBOR.of(id),
                    "rows" to CBOR.of(size.first),
                    "cols" to CBOR.of(size.second),
                )
            )
        }
        send(CBOR.map("t" to CBOR.of("input"), "id" to CBOR.of(id), key to value))
    }

    fun key(id: String, key: Key, modifiers: Modifiers = Modifiers.NONE) {
        input(id, "k", CBOR.array(CBOR.of(key.code), CBOR.of(modifiers.bits)))
    }

    fun functionKey(id: String, n: Int, modifiers: Modifiers = Modifiers.NONE) {
        input(id, "k", CBOR.array(CBOR.of(Key.function(n)), CBOR.of(modifiers.bits)))
    }

    fun character(id: String, codePoint: Int, modifiers: Modifiers = Modifiers.NONE) {
        input(id, "c", CBOR.array(CBOR.of(codePoint), CBOR.of(modifiers.bits)))
    }

    fun paste(id: String, text: String) = input(id, "paste", CBOR.of(text))

    fun say(id: String, text: String) {
        if (text.isNotEmpty()) paste(id, text)
        key(id, Key.ENTER)
    }

    fun raw(id: String, bytes: ByteArray) = input(id, "raw", CBOR.of(bytes))
}
