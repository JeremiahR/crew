package com.hudack.crew.model

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hudack.crew.kit.Agent
import com.hudack.crew.kit.Connection
import com.hudack.crew.kit.voice.SupervisorStream
import com.hudack.crew.kit.voice.VoiceLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID
import kotlin.math.round

/**
 * The Supervisor's stream on this phone: a copy of the one the primary computer's crewd
 * keeps (docs/protocol.md), so Android shows the same conversation, agent news, and
 * decisions as every desktop window and iPhone. Kept on disk when the primary is offline.
 */
class StreamModel(
    context: Context,
    private val app: AppModel,
    private val config: ConfigModel,
) {
    enum class Place {
        CONNECTED,
        OFFLINE,
        /** Its crewd is too old to keep history. */
        OLD,
    }

    private val stream = SupervisorStream()
    var entries by mutableStateOf<List<JsonObject>>(emptyList())
        private set

    /** The conversation changed: for the Supervisor to carry on from. */
    var onChange: (() -> Unit)? = null

    private val cacheFile = File(File(context.filesDir, "crew"), "supervisor-stream.json")
    private val device: String
    private var keptFor: String = ""
    private var savingJob: Job? = null
    private val lastPhases = HashMap<String, String>()
    private val workingSince = HashMap<String, Double>()
    private val connectedAt = HashMap<String, Double>()
    private val blockedJobs = HashMap<String, Job>()
    private data class PendingReply(
        val progress: ((String) -> Unit)?,
        val reply: ((String) -> Unit)?,
    )
    private val pendingReplies = HashMap<String, PendingReply>()

    init {
        val prefs = context.getSharedPreferences("crew_supervisor_stream", Context.MODE_PRIVATE)
        device = prefs.getString("device_id", null) ?: UUID.randomUUID().toString().take(8).lowercase().also {
            prefs.edit().putString("device_id", it).apply()
        }
        keptFor = primaryId
        runCatching {
            if (cacheFile.exists()) {
                val saved = SupervisorStream.decoded(cacheFile.readBytes(), primary = keptFor)
                if (saved != null) {
                    stream.arrived(saved.entries, reset = true)
                    entries = stream.entries
                }
            }
        }
        app.onStream = { computerId, incoming, reset, seen ->
            arrived(computerId, incoming, reset, seen)
        }
        app.onFleetChanged = {
            syncSupervisorConfig()
            noteFleetChanges()
        }
    }

    // Where it's kept

    /** The computer that keeps it: the one chosen, else the first. */
    val primaryId: String
        get() {
            val chosen = config.supervisorPrimary
            if (chosen.isNotEmpty()) return chosen
            return app.computers.firstOrNull()?.id ?: ""
        }

    val primary: HostModel? get() = app.host(primaryId)

    val computerName: String get() = primary?.name ?: "a computer that isn't in your list"

    val place: Place
        get() {
            val p = primary
            if (p == null || p.state != Connection.State.Connected) return Place.OFFLINE
            return if (p.connection.welcome?.supportsStream == true) Place.CONNECTED else Place.OLD
        }

    val primarySupportsSupervisor: Boolean
        get() {
            val p = primary ?: return false
            return p.state == Connection.State.Connected && p.connection.welcome?.supportsSupervisor == true
        }

    val supervisorState: String
        get() {
            val p = primary
            if (p == null || p.state != Connection.State.Connected) return "offline"
            if (p.connection.welcome?.supportsSupervisor != true) return "old"
            return p.supervisorState.ifEmpty { "idle" }
        }

    val supervisorError: String
        get() {
            val p = primary ?: return ""
            return if (p.state == Connection.State.Connected) p.supervisorError else ""
        }

    /** Sends `supervisor_config` to every connected host that supports the headless Supervisor. */
    fun syncSupervisorConfig() {
        val primaryHost = primary
        val agent = config.supervisorAgent
        val model = config.supervisorModel
        for (host in app.orderedHosts) {
            if (host.state == Connection.State.Connected && host.connection.welcome?.supportsSupervisor == true) {
                host.connection.configureSupervisor(
                    primary = host.computer.id == primaryHost?.computer?.id,
                    agent = agent,
                    model = model,
                )
            }
        }
    }

    /** Another computer keeps it now: start from what that one has. */
    fun checkPrimary() {
        val now = primaryId
        if (now != keptFor) {
            keptFor = now
            stream.reset()
            changed()
            if (place == Place.CONNECTED) primary?.connection?.getStream()
        }
        syncSupervisorConfig()
    }

    // Posting & receiving

    fun post(entry: Map<String, JsonElement>) {
        checkPrimary()
        val posted = stream.post(entry, device = device) ?: return
        changed()
        if (place == Place.CONNECTED) primary?.connection?.postToStream(listOf(posted))
    }

    fun post(line: VoiceLine) {
        post(
            mapOf(
                "kind" to JsonPrimitive(line.kind),
                "text" to JsonPrimitive(line.text),
                "at" to JsonPrimitive(line.at),
            )
        )
    }

    /**
     * Posts a user message to the primary stream, invoking [progress] on streaming
     * updates (`status == "streaming"`) and [reply] once the headless Supervisor
     * posts its final reply (`status == "done" | "error"`).
     */
    fun askSupervisor(
        text: String,
        progress: ((String) -> Unit)? = null,
        reply: ((String) -> Unit)? = null,
    ) {
        checkPrimary()
        val posted = stream.post(
            mapOf("kind" to JsonPrimitive("you"), "text" to JsonPrimitive(text)),
            device = device,
        )
        if (posted == null) {
            reply?.invoke("Couldn't send message to the Supervisor.")
            return
        }
        val key = posted["key"]?.jsonString() ?: ""
        if ((progress != null || reply != null) && key.isNotEmpty()) {
            pendingReplies[key] = PendingReply(progress = progress, reply = reply)
            app.scope.launch {
                delay(180_000L)
                pendingReplies.remove(key)?.reply?.invoke("The Supervisor didn't reply in time.")
            }
        }
        changed()
        if (place == Place.CONNECTED) primary?.connection?.postToStream(listOf(posted))
    }

    private fun arrived(computerId: String, incoming: List<JsonObject>, reset: Boolean, seen: List<String>) {
        checkPrimary()
        if (computerId != keptFor) return
        val changedAny = stream.arrived(incoming, reset = reset, seen = seen)
        for (entry in incoming) {
            val replyTo = entry["replyTo"]?.jsonString() ?: ""
            val status = entry["status"]?.jsonString() ?: ""
            if (replyTo.isNotEmpty()) {
                if (status == "done" || status == "error") {
                    pendingReplies.remove(replyTo)?.reply?.invoke(entry["text"]?.jsonString() ?: "")
                } else if (status == "streaming") {
                    pendingReplies[replyTo]?.progress?.invoke(entry["text"]?.jsonString() ?: "")
                }
            }
        }
        if (reset && stream.outbox.isNotEmpty() && place == Place.CONNECTED) {
            primary?.connection?.postToStream(stream.outbox)
        }
        if (changedAny || reset) changed()
    }

    fun clear() {
        stream.reset()
        changed()
        if (place == Place.CONNECTED) primary?.connection?.clearStream()
    }

    private fun changed() {
        entries = stream.entries
        onChange?.invoke()
        savingJob?.cancel()
        val data = stream.encoded(primary = keptFor)
        savingJob = app.scope.launch {
            delay(1_000L)
            withContext(Dispatchers.IO) {
                runCatching {
                    cacheFile.parentFile?.mkdirs()
                    val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
                    tmp.writeBytes(data)
                    if (!tmp.renameTo(cacheFile)) {
                        cacheFile.writeBytes(data)
                        tmp.delete()
                    }
                }
            }
        }
    }

    // Decisions

    private fun hostByCrewd(crewdId: String): HostModel? =
        app.orderedHosts.firstOrNull {
            it.connection.welcome?.id == crewdId && it.state == Connection.State.Connected
        }

    fun canAnswer(item: JsonObject): Boolean = hostByCrewd(item["host"]?.jsonString() ?: "") != null

    /** Answers an agent's question with one of its own choices. */
    fun answer(decision: JsonObject, choice: JsonObject) {
        val item = decision["item"] as? JsonObject ?: return
        val host = hostByCrewd(item["host"]?.jsonString() ?: "") ?: return
        val sessionId = item["session"]?.jsonString() ?: ""
        val reqId = item["request"]?.jsonString() ?: ""
        val choiceStr = choice["choice"]?.jsonString() ?: ""
        host.connection.answer(sessionId, reqId, choiceStr) { ok ->
            if (!ok) return@answer
            val ended = LinkedHashMap<String, JsonElement>(decision)
            ended["state"] = JsonPrimitive("answered")
            ended["detail"] = choice["label"] ?: JsonPrimitive(choiceStr)
            ended["ended"] = JsonPrimitive(round(System.currentTimeMillis().toDouble()))
            ended["rank"] = JsonPrimitive(2)
            post(ended)
        }
    }

    /** Sends a message one agent wrote to another, or declines/cancels it. */
    fun approve(decision: JsonObject, ok: Boolean) {
        val item = decision["item"] as? JsonObject ?: return
        val host = hostByCrewd(item["host"]?.jsonString() ?: "") ?: return
        val msgId = item["id"]?.jsonString() ?: ""
        host.connection.approveMessage(msgId, ok)
        val entry = LinkedHashMap<String, JsonElement>(decision)
        if (ok) {
            entry["state"] = JsonPrimitive("queued")
        } else {
            val prevState = decision["state"]?.jsonString() ?: ""
            entry["state"] = JsonPrimitive(if (prevState == "queued") "cancelled" else "declined")
            entry["ended"] = JsonPrimitive(round(System.currentTimeMillis().toDouble()))
            entry["rank"] = JsonPrimitive(2)
        }
        post(entry)
    }

    /** Approves or declines a destructive action proposed by the Supervisor. */
    fun approveAction(decision: JsonObject, ok: Boolean) {
        val item = decision["item"] as? JsonObject ?: return
        val host = hostByCrewd(item["host"]?.jsonString() ?: "") ?: primary ?: return
        if (host.state != Connection.State.Connected) return
        host.connection.approveAction(item["id"]?.jsonString() ?: "", ok)
    }

    fun show(item: JsonObject) {
        val host = hostByCrewd(item["host"]?.jsonString() ?: "") ?: return
        val session = item["session"]?.jsonString() ?: return
        app.currentAgent = AgentRef(host.computer.id, session)
    }

    // Agent Events & Decisions from Phone

    private fun noteFleetChanges() {
        val now = round(System.currentTimeMillis().toDouble())
        for (host in app.orderedHosts) {
            val crewd = host.connection.welcome?.id ?: ""
            if (host.state == Connection.State.Connected) {
                if (host.computer.id !in connectedAt) connectedAt[host.computer.id] = now
            } else {
                connectedAt.remove(host.computer.id)
            }
            if (host.state != Connection.State.Connected || crewd.isEmpty()) continue
            for (agent in host.agents) {
                notePhase(host, crewd, agent, now)
            }
        }
        syncDecisions(now)
    }

    private fun notePhase(host: HostModel, crewd: String, agent: Agent, now: Double) {
        val key = "${host.computer.id}/${agent.id}"
        val phase = agent.phase.rawValue
        val prev = lastPhases[key]
        lastPhases[key] = phase
        val started = workingSince[key] ?: 0.0
        if (phase == "working" && prev != "working") {
            workingSince[key] = now
        } else if (phase != "working") {
            workingSince.remove(key)
        }
        if (prev == null || prev == phase || prev == "offline" || phase == "offline") return

        fun postNews(event: String, detail: String) {
            post(
                mapOf(
                    "kind" to JsonPrimitive("event"),
                    "host" to JsonPrimitive(crewd),
                    "computer" to JsonPrimitive(host.name),
                    "session" to JsonPrimitive(agent.id),
                    "agent" to JsonPrimitive(agent.name),
                    "event" to JsonPrimitive(event),
                    "detail" to JsonPrimitive(detail),
                    "once" to JsonPrimitive("$crewd/${agent.id}/$event"),
                )
            )
        }

        when {
            phase == "failed" -> postNews("failed", agent.message)
            prev == "working" && (phase == "idle" || phase == "unread") &&
                (agent.activity == "done" || (started > 0.0 && now - started >= 15_000.0)) ->
                postNews("finished", agent.title)
            phase == "blocked" -> {
                blockedJobs[key]?.cancel()
                blockedJobs[key] = app.scope.launch {
                    delay(1_500L)
                    val currentHost = app.host(host.computer.id) ?: return@launch
                    val currentAgent = currentHost.agent(agent.id) ?: return@launch
                    if (currentAgent.phase != Agent.Phase.BLOCKED) return@launch
                    val req = (currentAgent.observation as? JsonObject)?.get("request") as? JsonObject
                    val reqId = req?.get("id")?.jsonString() ?: ""
                    val choices = req?.get("choices") as? JsonArray
                    if (reqId.isNotEmpty() && !choices.isNullOrEmpty()) return@launch
                    postNews("needsYou", currentAgent.message)
                }
            }
        }
    }

    private fun syncDecisions(now: Double) {
        val live = LinkedHashMap<String, JsonObject>()
        val order = ArrayList<String>()
        for (host in app.orderedHosts) {
            if (host.state != Connection.State.Connected) continue
            val crewd = host.connection.welcome?.id ?: ""
            if (crewd.isEmpty()) continue

            for (msg in host.messages) {
                val id = msg["id"]?.jsonString() ?: ""
                if (id.isEmpty()) continue
                val from = msg["from"] as? JsonObject
                val to = msg["to"] as? JsonObject
                val item = buildJsonObject {
                    put("kind", "message")
                    put("host", crewd)
                    put("computer", host.name)
                    put("id", id)
                    put("from", from?.get("name")?.jsonString() ?: "")
                    put("fromComputer", from?.get("computer")?.jsonString() ?: "")
                    put("to", to?.get("name")?.jsonString() ?: "")
                    put("text", msg["text"]?.jsonString() ?: "")
                    put("reason", msg["reason"]?.jsonString() ?: "")
                    put("queued", (msg["approved"] as? JsonPrimitive)?.booleanOrNull ?: false)
                }
                val key = "m/$crewd/$id"
                live[key] = item
                order.add(key)
            }

            for (agent in host.agents) {
                if (!agent.running || agent.kind == "auth") continue
                val req = (agent.observation as? JsonObject)?.get("request") as? JsonObject ?: continue
                val reqId = req["id"]?.jsonString() ?: ""
                val choices = req["choices"] as? JsonArray ?: continue
                if (reqId.isEmpty() || choices.isEmpty()) continue
                val item = buildJsonObject {
                    put("kind", "question")
                    put("host", crewd)
                    put("computer", host.name)
                    put("session", agent.id)
                    put("agent", agent.name)
                    put("request", reqId)
                    put("question", req["question"]?.jsonString() ?: "")
                    put("choices", choices)
                }
                val key = "q/$crewd/${agent.id}/$reqId"
                live[key] = item
                order.add(key)
            }
        }

        val posted = HashSet<String>()
        val updates = ArrayList<Map<String, JsonElement>>()
        for (entry in stream.entries) {
            if (entry["kind"]?.jsonString() != "decision") continue
            val itemObj = entry["item"] as? JsonObject ?: continue
            val itemKind = itemObj["kind"]?.jsonString() ?: ""
            if (itemKind == "action") continue
            val key = entry["key"]?.jsonString() ?: ""
            posted.add(key)
            val state = entry["state"]?.jsonString() ?: ""
            if (state != "open" && state != "queued") continue

            val liveItem = live[key]
            if (liveItem != null) {
                val queued = (liveItem["queued"] as? JsonPrimitive)?.booleanOrNull ?: false
                val nextState = if (queued) "queued" else "open"
                if (nextState != state || liveItem != itemObj) {
                    val updated = LinkedHashMap<String, JsonElement>(entry)
                    updated["state"] = JsonPrimitive(nextState)
                    updated["item"] = liveItem
                    updated["rank"] = JsonPrimitive(0)
                    updates.add(updated)
                }
            } else {
                val host = hostByCrewd(itemObj["host"]?.jsonString() ?: "")
                val since = host?.let { connectedAt[it.computer.id] }
                if (host != null && since != null && now - since >= 3_000.0) {
                    val isMsg = itemKind == "message"
                    val updated = LinkedHashMap<String, JsonElement>(entry)
                    updated["state"] = JsonPrimitive(if (isMsg && state == "queued") "delivered" else "closed")
                    updated["ended"] = JsonPrimitive(now)
                    updated["rank"] = JsonPrimitive(1)
                    updates.add(updated)
                }
            }
        }

        for (update in updates) post(update)
        for (key in order) {
            if (key in posted) continue
            val item = live[key] ?: continue
            val queued = (item["queued"] as? JsonPrimitive)?.booleanOrNull ?: false
            post(
                mapOf(
                    "kind" to JsonPrimitive("decision"),
                    "key" to JsonPrimitive(key),
                    "item" to item,
                    "rank" to JsonPrimitive(0),
                    "state" to JsonPrimitive(if (queued) "queued" else "open"),
                )
            )
        }
    }
}

private fun JsonElement.jsonString(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
