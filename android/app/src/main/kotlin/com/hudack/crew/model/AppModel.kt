package com.hudack.crew.model

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.hudack.crew.kit.Agent
import com.hudack.crew.kit.Connection
import com.hudack.crew.kit.CreateProblem
import com.hudack.crew.kit.DirectoryComputer
import com.hudack.crew.kit.voice.VoiceAgent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * Everything the app shows: computers, a connection to each, this device's SSH key,
 * the currently open agent, fleet event/action relays, and sync reconciliation.
 */
class AppModel(context: Context) {
    val store = ComputerStore(context)
    val mainExecutor = ContextCompat.getMainExecutor(context)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    var computers by mutableStateOf<List<Computer>>(emptyList())
        private set
    private val hosts = mutableStateMapOf<String, HostModel>()

    var key: PhoneKey? = null
        private set
    var keyError: String? = null
        private set

    private var _currentAgent by mutableStateOf<AgentRef?>(null)
    var currentAgent: AgentRef?
        get() = _currentAgent
        set(value) {
            if (_currentAgent != value) {
                _currentAgent = value
                onFocusChanged?.invoke()
            }
        }

    var onAgentsChanged: (() -> Unit)? = null
    var onScreenChanged: ((String) -> Unit)? = null
    var onFocusChanged: (() -> Unit)? = null
    var onConfigRequest: ((JsonObject) -> JsonObject)? = null
    var onStream: ((String, List<JsonObject>, Boolean, List<String>) -> Unit)? = null
    var onFleetChanged: (() -> Unit)? = null

    var sync: SyncModel? = null

    private val fleetWatchers = HashSet<String>()
    private var fleetTracked = LinkedHashMap<String, JsonObject>()

    init {
        try {
            key = PhoneKey.loadOrCreate()
        } catch (e: Exception) {
            keyError = e.message ?: e.toString()
        }
        computers = store.load()
        for (c in computers) makeHost(c)
    }

    private fun makeHost(computer: Computer) {
        val phoneKey = key ?: return
        val host = HostModel(
            initialComputer = computer,
            key = phoneKey,
            mainExecutor = mainExecutor,
            scope = scope,
            onHostKey = { hostKey -> pin(computer.id, hostKey) },
            onChange = {
                onAgentsChanged?.invoke()
                onFleetChanged?.invoke()
                publishFleetDiff()
            },
        )
        host.onMessages = { onFleetChanged?.invoke() }
        host.onScreenChange = { id -> onScreenChanged?.invoke(id) }
        host.onConfigRequest = { req ->
            onConfigRequest?.invoke(req) ?: buildJsonObject {
                put("ok", false)
                put("error", "config isn't available")
            }
        }
        host.onFleetRequest = { fleetSnapshotResponse() }
        host.onFleetWatch = { active -> setHostFleetWatch(computer.id, active) }
        host.onAgentSendRequest = { req, reply -> handleAgentSend(computer.id, req, reply) }
        host.onFleetActionRequest = { req, reply -> handleFleetAction(computer.id, req, reply) }
        host.onStream = { entries, reset, seen -> onStream?.invoke(computer.id, entries, reset, seen) }
        hosts[computer.id] = host
    }

    val orderedHosts: List<HostModel>
        get() = computers.mapNotNull { hosts[it.id] }

    val connectedHosts: List<HostModel>
        get() = orderedHosts.filter { it.state == Connection.State.Connected }

    fun host(id: String): HostModel? = hosts[id]

    // Computers

    fun add(name: String, address: String): Computer {
        val trimmedName = name.trim()
        val trimmedAddress = address.trim()
        val computer = Computer(name = trimmedName.ifEmpty { trimmedAddress }, address = trimmedAddress)
        computers = computers + computer
        store.save(computers)
        makeHost(computer)
        hosts[computer.id]?.connect()
        val entry = DirectoryComputer(id = computer.id, name = computer.name, address = computer.address)
        sync?.enqueueMutation { list ->
            if (list.any { it.id == entry.id }) list else list + entry
        }
        return computer
    }

    fun remove(id: String) {
        hosts.remove(id)?.disconnect()
        fleetWatchers.remove(id)
        if (fleetWatchers.isEmpty()) fleetTracked.clear()
        computers = computers.filterNot { it.id == id }
        onAgentsChanged?.invoke()
        onFleetChanged?.invoke()
        publishFleetDiff()
        if (currentAgent?.computerId == id) currentAgent = null
        store.save(computers)
        sync?.enqueueMutation { list -> list.filterNot { it.id == id } }
    }

    fun rename(id: String, to: String) {
        val trimmed = to.trim()
        val existing = computers.firstOrNull { it.id == id } ?: return
        if (trimmed.isEmpty() || existing.name == trimmed) return
        computers = computers.map { if (it.id == id) it.copy(name = trimmed) else it }
        store.save(computers)
        computers.firstOrNull { it.id == id }?.let { hosts[id]?.update(it) }
        publishFleetDiff()
        sync?.enqueueMutation { list ->
            list.map { item -> if (item.id == id) item.copy(name = trimmed) else item }
        }
    }

    fun move(fromIndex: Int, toIndex: Int) {
        if (fromIndex !in computers.indices || toIndex !in computers.indices || fromIndex == toIndex) return
        val mutable = computers.toMutableList()
        val item = mutable.removeAt(fromIndex)
        mutable.add(toIndex, item)
        computers = mutable
        store.save(computers)
        val orderedIds = computers.map { it.id }
        sync?.enqueueMutation { list ->
            val byId = list.associateBy { it.id }
            val result = ArrayList<DirectoryComputer>()
            val seen = HashSet<String>()
            for (cid in orderedIds) {
                val entry = byId[cid]
                if (entry != null && seen.add(cid)) result.add(entry)
            }
            for (entry in list) {
                if (entry.id !in seen) result.add(entry)
            }
            result
        }
    }

    /**
     * Reconciles the local computers with the synced hub directory, preserving local
     * host key pins and keeping unchanged connections alive.
     */
    fun reconcile(remote: List<DirectoryComputer>) {
        val existingById = computers.associateBy { it.id }
        val hostKeyByAddress = HashMap<String, String>()
        for (existing in computers) {
            if (existing.hostKey != null && existing.address !in hostKeyByAddress) {
                hostKeyByAddress[existing.address] = existing.hostKey
            }
        }

        val next = ArrayList<Computer>()
        val seenIds = HashSet<String>()
        for (entry in remote) {
            if (!seenIds.add(entry.id)) continue
            val pinned = existingById[entry.id]?.hostKey ?: hostKeyByAddress[entry.address]
            next.add(Computer(id = entry.id, name = entry.name, address = entry.address, hostKey = pinned))
        }

        val removedIds = hosts.keys.filter { it !in seenIds }
        for (id in removedIds) {
            hosts.remove(id)?.disconnect()
            fleetWatchers.remove(id)
        }
        if (fleetWatchers.isEmpty()) fleetTracked.clear()
        if (currentAgent?.computerId in removedIds) currentAgent = null

        val changed = next != computers || removedIds.isNotEmpty()
        computers = next
        if (changed) store.save(computers)

        var hostsChanged = removedIds.isNotEmpty()
        for (computer in computers) {
            val existing = hosts[computer.id]
            if (existing != null) {
                if (existing.computer.address != computer.address || existing.computer.hostKey != computer.hostKey) {
                    existing.disconnect()
                    hosts.remove(computer.id)
                    makeHost(computer)
                    hosts[computer.id]?.connect()
                    hostsChanged = true
                } else if (existing.computer != computer) {
                    existing.update(computer)
                    hostsChanged = true
                }
            } else {
                makeHost(computer)
                hosts[computer.id]?.connect()
                hostsChanged = true
            }
        }

        if (hostsChanged) {
            onAgentsChanged?.invoke()
            onFleetChanged?.invoke()
            publishFleetDiff()
        }
    }

    private fun pin(id: String, hostKey: String) {
        val existing = computers.firstOrNull { it.id == id } ?: return
        if (existing.hostKey != null) return
        val updated = existing.copy(hostKey = hostKey)
        computers = computers.map { if (it.id == id) updated else it }
        store.save(computers)
        hosts[id]?.update(updated)
        publishFleetDiff()
    }

    fun connectAll() {
        for (host in hosts.values) host.connect()
    }

    fun disconnectAll() {
        for (host in hosts.values) host.disconnect()
    }

    data class Entry(
        val host: HostModel,
        val agent: Agent,
    ) {
        val ref: AgentRef get() = AgentRef(host.computer.id, agent.id)
    }

    /** Agents waiting for you, across every computer. */
    val waiting: List<Entry>
        get() = orderedHosts.flatMap { host ->
            host.agents.filter { it.attention || it.needsYou }.map { Entry(host, it) }
        }

    // Fleet Events (`crewd --agents` / `crewd --events`)

    private fun fleetAgentInfo(host: HostModel, agent: Agent): JsonObject {
        val reachable = host.state == Connection.State.Connected
        val state = VoiceAgent.stateOf(agent, reachable).wireValue
        val phase = if (reachable) agent.phase.rawValue else "offline"
        var question = agent.message
        if (question.isEmpty() && state == "needs you") {
            question = when (agent.kind) {
                "permission" -> "permission to go on"
                "auth" -> "signing in"
                else -> "an answer"
            }
        }
        val focused = currentAgent == AgentRef(host.computer.id, agent.id)
        val req = (agent.observation as? JsonObject)?.get("request") as? JsonObject
        return buildJsonObject {
            put("id", agent.id)
            put("host", host.computer.id)
            put("computer", host.name)
            put("name", agent.name)
            put("agent", agent.agent)
            put("folder", host.displayPath(agent.directory))
            put("state", state)
            put("phase", phase)
            put("activity", agent.activity)
            put("running", agent.running)
            put("busy", agent.busy)
            put("attention", agent.attention)
            put("failed", agent.failed)
            put("reachable", reachable)
            put("focused", focused)
            if (agent.kind.isNotEmpty()) put("kind", agent.kind)
            if (question.isNotEmpty()) put("question", question)
            if (agent.title.isNotEmpty()) put("title", agent.title)
            if (req != null) put("request", req)
            host.connection.screens[agent.id]?.let { screen ->
                val tail = screen.text
                    .split('\n')
                    .map { it.trimEnd() }
                    .filter { it.isNotBlank() }
                    .takeLast(10)
                    .joinToString("\n")
                if (tail.isNotEmpty()) put("screen_tail", tail)
            }
        }
    }

    private fun fleetAgentsJson(): List<JsonObject> =
        orderedHosts.flatMap { host -> host.agents.map { fleetAgentInfo(host, it) } }

    private fun fleetComputersJson(): List<JsonObject> =
        orderedHosts.map { host ->
            buildJsonObject {
                put("id", host.connection.welcome?.id?.takeIf { it.isNotEmpty() } ?: host.computer.id)
                put("key", host.computer.id)
                put("name", host.name)
                put("local", false)
                put("connected", host.state == Connection.State.Connected)
                put("recent", JsonArray(host.recent.map(::JsonPrimitive)))
            }
        }

    private fun fleetSnapshotResponse(): JsonObject = buildJsonObject {
        put("scope", "fleet")
        put("agents", JsonArray(fleetAgentsJson()))
        put("computers", JsonArray(fleetComputersJson()))
    }

    private fun setHostFleetWatch(hostId: String, active: Boolean) {
        if (active) {
            if (fleetWatchers.isEmpty()) {
                fleetTracked.clear()
                for (host in orderedHosts) {
                    for (agent in host.agents) {
                        fleetTracked["${host.computer.id}/${agent.id}"] = fleetAgentInfo(host, agent)
                    }
                }
            }
            fleetWatchers.add(hostId)
            hosts[hostId]?.sendFleetSnapshot(fleetAgentsJson())
        } else {
            fleetWatchers.remove(hostId)
            if (fleetWatchers.isEmpty()) fleetTracked.clear()
        }
    }

    private fun fleetAgentChanged(prev: JsonObject, next: JsonObject): Boolean {
        fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun bool(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.booleanOrNull
        if (str(prev, "state") != str(next, "state") ||
            str(prev, "phase") != str(next, "phase") ||
            str(prev, "question") != str(next, "question") ||
            str(prev, "kind") != str(next, "kind") ||
            str(prev, "name") != str(next, "name") ||
            bool(prev, "running") != bool(next, "running") ||
            bool(prev, "failed") != bool(next, "failed") ||
            bool(prev, "reachable") != bool(next, "reachable")
        ) return true
        val prevReqId = (prev["request"] as? JsonObject)?.let { str(it, "id") }
        val nextReqId = (next["request"] as? JsonObject)?.let { str(it, "id") }
        return prevReqId != nextReqId
    }

    private fun publishFleetDiff() {
        if (fleetWatchers.isEmpty()) return
        val next = LinkedHashMap<String, JsonObject>()
        data class FleetEv(val event: String, val agent: JsonObject, val prevState: String?, val prevPhase: String?)
        val events = ArrayList<FleetEv>()
        for (host in orderedHosts) {
            for (agent in host.agents) {
                val key = "${host.computer.id}/${agent.id}"
                val info = fleetAgentInfo(host, agent)
                val prev = fleetTracked[key]
                if (prev != null) {
                    if (fleetAgentChanged(prev, info)) {
                        val ps = (prev["state"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        val pp = (prev["phase"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        events.add(FleetEv("state", info, ps, pp))
                    }
                } else {
                    events.add(FleetEv("added", info, null, null))
                }
                next[key] = info
            }
        }
        for ((key, prev) in fleetTracked) {
            if (key !in next) events.add(FleetEv("removed", prev, null, null))
        }
        fleetTracked = next
        if (events.isEmpty()) return
        for (watcherId in fleetWatchers) {
            val watcher = hosts[watcherId]
            if (watcher != null && watcher.state == Connection.State.Connected) {
                for (e in events) watcher.sendFleetEvent(e.event, e.agent, e.prevState, e.prevPhase)
            }
        }
    }

    // Relayed Agent Messaging & Fleet Actions

    private fun hostMatches(host: HostModel, computer: String): Boolean {
        if (computer.isEmpty()) return true
        val lower = computer.lowercase()
        return host.computer.id.lowercase() == lower ||
            host.connection.welcome?.id?.lowercase() == lower ||
            host.name.lowercase().contains(lower)
    }

    private fun handleAgentSend(sourceId: String, request: JsonObject, reply: (JsonObject) -> Unit) {
        val sourceHost = hosts[sourceId]
        val fromObj = LinkedHashMap<String, JsonElement>((request["from"] as? JsonObject) ?: emptyMap())
        sourceHost?.name?.let { fromObj["computer"] = JsonPrimitive(it) }
        val fromId = (fromObj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        val to = ((request["to"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").trim()
        val computer = ((request["computer"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").trim()

        val found = ArrayList<Pair<HostModel, Agent>>()
        for (host in orderedHosts) {
            if (!hostMatches(host, computer)) continue
            for (agent in host.agents) {
                if (host.computer.id == sourceId && agent.id == fromId) continue
                if (agent.id == to || agent.name.equals(to, ignoreCase = true)) {
                    found.add(host to agent)
                }
            }
        }
        if (found.isEmpty()) {
            val suffix = if (computer.isEmpty()) "" else " on $computer"
            reply(errorJson("No agent called \"$to\"$suffix. `crewd --agents` lists them."))
            return
        }
        if (found.size > 1) {
            val list = found.joinToString(", ") { "${it.second.name} on ${it.first.name} (${it.second.id})" }
            reply(errorJson("Several agents are called \"$to\": $list. Use the id, or --computer."))
            return
        }
        val (dest, target) = found[0]
        if (dest.state != Connection.State.Connected) {
            reply(errorJson("${target.name} is on ${dest.name}, which isn't connected."))
            return
        }
        if (dest.connection.welcome?.supportsMessages != true) {
            reply(errorJson("${target.name} is on ${dest.name}, whose crewd is too old for messages."))
            return
        }
        val text = (request["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        dest.connection.agentMessage(JsonObject(fromObj), target.id, text) { result ->
            val out = LinkedHashMap<String, JsonElement>(result)
            val toMap = (out["to"] as? JsonObject)?.let { LinkedHashMap(it) }
            if (toMap != null) {
                toMap["computer"] = JsonPrimitive(dest.name)
                out["to"] = JsonObject(toMap)
            }
            out.remove("t")
            out.remove("r")
            reply(JsonObject(out))
        }
    }

    private fun handleFleetAction(sourceId: String, request: JsonObject, reply: (JsonObject) -> Unit) {
        fun str(k: String) = ((request[k] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").trim()
        val action = str("action")
        val computer = str("computer")
        val confirmed = (request["confirmed"] as? JsonPrimitive)?.booleanOrNull ?: false

        if (action == "start") {
            val dest: HostModel? = if (computer.isEmpty()) {
                hosts[sourceId]
            } else {
                val matched = orderedHosts.filter { hostMatches(it, computer) }
                when {
                    matched.isEmpty() -> return reply(errorJson("No computer called \"$computer\"."))
                    matched.size > 1 -> return reply(errorJson("Several computers match \"$computer\". Be more specific."))
                    else -> matched[0]
                }
            }
            if (dest == null || dest.state != Connection.State.Connected) {
                return reply(errorJson("${dest?.name ?: computer} isn't connected."))
            }
            val agentType = str("agent")
            val dir = str("dir")
            val name = str("name")
            val skip = (request["skip"] as? JsonPrimitive)?.booleanOrNull ?: false
            val crewdId = dest.connection.welcome?.id ?: ""
            if (skip && !confirmed) {
                val label = name.ifEmpty { agentType }
                return reply(buildJsonObject {
                    put("ok", true)
                    put("needsApproval", true)
                    put("reason", "unprompted")
                    put("summary", "Start $label without permission prompts on ${dest.name} in $dir")
                    put("target", buildJsonObject {
                        put("host", crewdId)
                        put("computer", dest.name)
                        put("agent", label)
                    })
                })
            }
            dest.connection.create(agent = agentType, directory = dir, name = name, skipPermissions = skip) { res ->
                res.fold(
                    onSuccess = { id ->
                        reply(buildJsonObject {
                            put("ok", true)
                            put("id", id)
                            put("name", name.ifEmpty { agentType })
                            put("agent", agentType)
                            put("dir", dir)
                            put("host", crewdId)
                            put("computer", dest.name)
                        })
                    },
                    onFailure = { err ->
                        val msg = if (err is CreateProblem) {
                            "Couldn't start agent: ${err.code} ${err.argument}".trim()
                        } else {
                            "Couldn't start agent: ${err.message ?: err}"
                        }
                        reply(errorJson(msg))
                    },
                )
            }
            return
        }

        val spec = str("agent")
        if (spec.isEmpty()) return reply(errorJson("Specify which agent."))
        val found = ArrayList<Pair<HostModel, Agent>>()
        val normSpec = spec.lowercase().filter { it.isLetterOrDigit() }
        for (host in orderedHosts) {
            if (!hostMatches(host, computer)) continue
            for (agent in host.agents) {
                if (agent.id == spec || agent.name.equals(spec, ignoreCase = true)) {
                    found.add(host to agent)
                }
            }
        }
        if (found.isEmpty() && normSpec.isNotEmpty()) {
            for (host in orderedHosts) {
                if (!hostMatches(host, computer)) continue
                for (agent in host.agents) {
                    val normName = agent.name.lowercase().filter { it.isLetterOrDigit() }
                    val normDir = agent.directory.trimEnd('/').substringAfterLast('/').lowercase().filter { it.isLetterOrDigit() }
                    if (normName == normSpec || normDir == normSpec || normName.contains(normSpec)) {
                        found.add(host to agent)
                    }
                }
            }
        }
        if (found.isEmpty()) {
            val suffix = if (computer.isEmpty()) "" else " on $computer"
            return reply(errorJson("No agent called \"$spec\"$suffix."))
        }
        if (found.size > 1) {
            val list = found.joinToString(", ") { "${it.second.name} on ${it.first.name} (${it.second.id})" }
            return reply(errorJson("Several agents are called \"$spec\": $list. Use the id or computer."))
        }
        val (host, target) = found[0]
        if (host.state != Connection.State.Connected) {
            return reply(errorJson("${target.name} is on ${host.name}, which isn't connected."))
        }
        val crewdId = host.connection.welcome?.id ?: ""
        val targetMeta = buildJsonObject {
            put("host", crewdId)
            put("computer", host.name)
            put("session", target.id)
            put("agent", target.name)
        }

        when (action) {
            "peek" -> {
                val lines = ((request["lines"] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: 60).coerceIn(1, 200)
                val includeHistory = (request["history"] as? JsonPrimitive)?.booleanOrNull ?: false
                host.connection.peekDetail(target.id, lines = lines, history = includeHistory) { peekLines, history ->
                    if (peekLines == null) {
                        reply(errorJson("Lost connection while reading the screen."))
                    } else {
                        reply(buildJsonObject {
                            put("ok", true)
                            put("lines", JsonArray(peekLines.map(::JsonPrimitive)))
                            put("id", target.id)
                            put("name", target.name)
                            put("host", crewdId)
                            put("computer", host.name)
                            put("running", target.running)
                            put("busy", target.busy)
                            put("phase", target.phase.rawValue)
                            put("activity", target.activity)
                            put("observation", target.observation)
                            if (history != null) put("history", history)
                        })
                    }
                }
            }
            "answer" -> {
                val reqId = str("request")
                val choice = str("choice")
                if (reqId.isEmpty() || choice.isEmpty()) {
                    return reply(errorJson("Both request and choice are required."))
                }
                host.connection.answer(target.id, reqId, choice) { ok ->
                    if (ok) {
                        reply(buildJsonObject {
                            put("ok", true)
                            put("id", target.id)
                            put("name", target.name)
                            put("host", crewdId)
                            put("computer", host.name)
                        })
                    } else {
                        reply(errorJson("That prompt is no longer waiting or the choice didn't match."))
                    }
                }
            }
            "close" -> {
                if (target.running && !confirmed) {
                    return reply(buildJsonObject {
                        put("ok", true)
                        put("needsApproval", true)
                        put("reason", "running")
                        put("summary", "Close running agent ${target.name} on ${host.name}")
                        put("target", targetMeta)
                    })
                }
                host.connection.close(target.id)
                reply(buildJsonObject {
                    put("ok", true)
                    put("id", target.id)
                    put("name", target.name)
                    put("host", crewdId)
                    put("computer", host.name)
                })
            }
            "restart" -> {
                if (target.busy && !confirmed) {
                    return reply(buildJsonObject {
                        put("ok", true)
                        put("needsApproval", true)
                        put("reason", "busy")
                        put("summary", "Restart busy agent ${target.name} on ${host.name}")
                        put("target", targetMeta)
                    })
                }
                host.connection.restart(target.id)
                reply(buildJsonObject {
                    put("ok", true)
                    put("id", target.id)
                    put("name", target.name)
                    put("host", crewdId)
                    put("computer", host.name)
                })
            }
            "rename" -> {
                val newName = str("name")
                if (newName.isEmpty()) return reply(errorJson("New name can't be empty."))
                host.connection.rename(target.id, newName)
                reply(buildJsonObject {
                    put("ok", true)
                    put("id", target.id)
                    put("name", newName)
                    put("host", crewdId)
                    put("computer", host.name)
                })
            }
            "focus" -> {
                currentAgent = AgentRef(host.computer.id, target.id)
                reply(buildJsonObject {
                    put("ok", true)
                    put("id", target.id)
                    put("name", target.name)
                    put("host", crewdId)
                    put("computer", host.name)
                })
            }
            else -> reply(errorJson("Unknown fleet action \"$action\"."))
        }
    }

    companion object {
        private fun errorJson(msg: String): JsonObject = buildJsonObject {
            put("ok", false)
            put("error", msg)
        }
    }
}
