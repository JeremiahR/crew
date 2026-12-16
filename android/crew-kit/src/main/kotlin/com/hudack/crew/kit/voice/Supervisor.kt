package com.hudack.crew.kit.voice

import com.hudack.crew.kit.Agent
import com.hudack.crew.kit.CrewConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A computer as the voice supervisor sees it. */
data class VoiceComputer(
    val id: String,
    val name: String,
    val connected: Boolean,
    val recent: List<String> = emptyList(),
)

/** An agent as the voice supervisor sees it, on any computer. */
data class VoiceAgent(
    /** Unique across computers. */
    val id: String,
    val name: String,
    /** "Claude Code", "Codex" or "Antigravity". */
    val agent: String,
    /** As shown, with `~`. */
    val folder: String,
    val computer: String,
    val state: State,
    /** What it's asking, when it needs you; "" when unreported. */
    val question: String = "",
    /** Why it's blocked: "permission", "question", "auth", or "". */
    val kind: String = "",
    /** Its last report was an error. */
    val failed: Boolean = false,
    /** Its crewd says when an agent is waiting (crewd 0.4+). */
    val tellsWaiting: Boolean = true,
    /** State evidence and the current prompt, if crewd recognized it. */
    val observation: JsonElement = JsonNull,
    /** Short tail of an already-attached terminal screen (sync, zero RPC). */
    val screenTail: String = "",
) {
    /** SPEC.md's states, as list_agents says them. */
    enum class State(val wireValue: String) {
        NEEDS_YOU("needs you"),
        WORKING("working"),
        DONE("done"),
        IDLE("idle"),
        NOT_STARTED("not started"),
        EXITED("exited"),
        UNREACHABLE("unreachable"),
    }

    val questionText: String
        get() = when {
            question.isNotEmpty() -> question
            kind == "permission" -> "it's asking for permission"
            kind == "question" -> "it has a question"
            kind == "auth" -> "it needs you to sign in"
            else -> ""
        }

    val isRunning: Boolean
        get() = state !in setOf(State.NOT_STARTED, State.EXITED, State.UNREACHABLE)

    companion object {
        fun stateOf(agent: Agent, reachable: Boolean): State {
            if (!reachable) return State.UNREACHABLE
            return when (agent.phase) {
                Agent.Phase.NOT_STARTED -> State.NOT_STARTED
                Agent.Phase.FAILED -> if (agent.running) State.DONE else State.EXITED
                Agent.Phase.STOPPED -> State.EXITED
                Agent.Phase.BLOCKED -> State.NEEDS_YOU
                Agent.Phase.WORKING -> State.WORKING
                Agent.Phase.UNREAD -> State.DONE
                Agent.Phase.IDLE -> if (agent.activity == "done") State.DONE else State.IDLE
            }
        }
    }
}

/** What answering a prompt types. */
sealed class AnswerInput {
    data class Characters(val text: String) : AnswerInput()
    data object Enter : AnswerInput()
    data object Escape : AnswerInput()
}

/** Outcome of creating an agent via the supervisor. */
sealed class VoiceCreateResult {
    data class Created(val name: String) : VoiceCreateResult()
    data class Failed(val message: String) : VoiceCreateResult()
}

/** What the supervisor's tools act on: every agent on every computer. */
interface VoiceAgentSource {
    val voiceAgents: List<VoiceAgent>
    /** The agent on screen, which "it" refers to. */
    val focusedAgent: String?
    /** The visible screen, top to bottom, one string per row; null if unavailable. */
    fun readScreen(id: String, completion: (List<String>?) -> Unit)
    /** Types [text] as a paste, then Enter as a separate write. */
    fun type(id: String, text: String)
    fun press(id: String, input: AnswerInput)
    fun submit(id: String, request: String, choice: String, completion: (Boolean) -> Unit)
    fun focus(id: String)
    /** Stops it and takes it off the list. */
    fun close(id: String) {}
    /** Computers Crew knows about, with their recent folders. */
    val voiceComputers: List<VoiceComputer> get() = emptyList()
    /** Starts a new agent on a computer. */
    fun createAgent(
        computerId: String,
        agent: String,
        folder: String,
        name: String,
        skipPermissions: Boolean,
        completion: (VoiceCreateResult) -> Unit,
    ) {
        completion(VoiceCreateResult.Failed("creating agents isn't available"))
    }
    /** Reads or updates Crew configuration (desktop or ios). */
    fun config(action: String, target: String, key: String, value: JsonElement): JsonObject =
        buildJsonObject {
            put("ok", false)
            put("error", "config isn't available")
        }
}

/** Something to tell the person, unasked. */
data class Announcement(
    val id: String,
    val reason: Reason,
    /** One line, without the `[crew] ` prefix. */
    val text: String,
) {
    enum class Reason {
        NEEDS_YOU,
        DONE,
    }
}

/**
 * The eight tools (SPEC.md "Tools"), and the watching of agents that announcements and
 * `answer` need.
 */
class VoiceTools(
    var source: VoiceAgentSource?,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private var states: Map<String, VoiceAgent> = emptyMap()
    /** The agent that most recently started needing the person. */
    var lastAsked: String? = null
        private set
    /** The agent the last `say` or `answer` went to. */
    var lastActedOn: String? = null
        private set
    /** When the person last told each agent something, by id (epoch ms). */
    private val acted = HashMap<String, Long>()

    /** What one of the tools did, for the transcript: one line. */
    var onAction: ((String) -> Unit)? = null
    /** Called with an agent's id after `say` or `answer` acted on it. */
    var onActed: ((String) -> Unit)? = null

    private val agents: List<VoiceAgent> get() = source?.voiceAgents ?: emptyList()

    // Names

    fun spokenName(agent: VoiceAgent, among: List<VoiceAgent>? = null): String {
        val all = among ?: agents
        val same = all.count { it.name.equals(agent.name, ignoreCase = true) }
        return if (same > 1) "${agent.name} on ${agent.computer}" else agent.name
    }

    /** The roster appended to the system instruction. */
    fun roster(): String {
        val all = agents
        if (all.isEmpty()) return "There are no agents right now."
        val focused = source?.focusedAgent
        val parts = all.map { agent ->
            buildString {
                append("${agent.name} (${agent.agent}, ${agent.folder}, on ${agent.computer}): ${agent.state.wireValue}")
                if (agent.state == VoiceAgent.State.NEEDS_YOU && agent.questionText.isNotEmpty()) {
                    append(": \"${agent.questionText}\"")
                }
                if (agent.id == focused) append(" (on screen)")
            }
        }
        return "Agents right now: " + parts.joinToString("; ")
    }

    /** Words speech recognition should expect: "crew", agent/folder/computer names; at most 100. */
    fun vocabulary(): List<String> {
        val raw = ArrayList<String>()
        raw.add("crew")
        for (agent in agents) {
            raw.add(agent.name)
            raw.add(NameMatcher.basename(agent.folder))
            raw.add(agent.computer)
        }
        val seen = HashSet<String>()
        val result = ArrayList<String>()
        for (word in raw) {
            if (word.isNotEmpty() && seen.add(word.lowercase())) {
                result.add(word)
                if (result.size == 100) break
            }
        }
        return result
    }

    // Watching

    /** Takes in the agents' current states and returns what's worth announcing. First call only learns them. */
    fun update(): List<Announcement> {
        val all = agents
        val announcements = ArrayList<Announcement>()
        val next = LinkedHashMap<String, VoiceAgent>()
        val time = nowMs()
        for (agent in all) {
            next[agent.id] = agent
            val before = states[agent.id] ?: continue
            val caused = acted[agent.id]?.let { time - it < 3_000L } ?: false
            if (agent.state == VoiceAgent.State.NEEDS_YOU) {
                val isNew = before.state != VoiceAgent.State.NEEDS_YOU && before.state != VoiceAgent.State.UNREACHABLE
                val newQuestion = before.state == VoiceAgent.State.NEEDS_YOU &&
                    agent.question != before.question && agent.question.isNotEmpty()
                if (isNew || newQuestion) {
                    lastAsked = agent.id
                    if (!caused) {
                        val question = agent.questionText
                        val name = spokenName(agent, all)
                        announcements.add(
                            Announcement(
                                id = agent.id,
                                reason = Announcement.Reason.NEEDS_YOU,
                                text = if (question.isEmpty()) "$name needs you" else "$name needs you: $question",
                            )
                        )
                    }
                }
            } else if (before.state == VoiceAgent.State.WORKING && agent.state == VoiceAgent.State.DONE && !caused) {
                val name = spokenName(agent, all)
                announcements.add(
                    Announcement(
                        id = agent.id,
                        reason = Announcement.Reason.DONE,
                        text = "$name is done",
                    )
                )
            }
        }
        states = next
        if (lastAsked != null && next[lastAsked]?.state != VoiceAgent.State.NEEDS_YOU) {
            lastAsked = null
        }
        return announcements
    }

    fun stillTrue(announcement: Announcement): Boolean {
        val agent = agents.firstOrNull { it.id == announcement.id } ?: return false
        return when (announcement.reason) {
            Announcement.Reason.NEEDS_YOU -> agent.state == VoiceAgent.State.NEEDS_YOU
            Announcement.Reason.DONE -> agent.state == VoiceAgent.State.DONE || agent.state == VoiceAgent.State.IDLE
        }
    }

    // Running tools

    fun run(name: String, args: JsonObject, completion: (JsonObject) -> Unit) {
        when (name) {
            "list_agents" -> completion(listAgents())
            "read" -> read(args, completion)
            "say" -> completion(say(args))
            "answer" -> answer(args, completion)
            "focus" -> completion(focus(args))
            "close" -> completion(close(args))
            "create" -> create(args, completion)
            "config" -> completion(configTool(args))
            else -> completion(errorObj("there's no tool called $name"))
        }
    }

    private fun listAgents(): JsonObject {
        val all = agents
        val focused = source?.focusedAgent
        onAction?.invoke("Looked at the agents")
        val computers = source?.voiceComputers ?: emptyList()
        return buildJsonObject {
            put("agents", buildJsonArray {
                for (agent in all) {
                    add(buildJsonObject {
                        put("name", agent.name)
                        put("agent", agent.agent)
                        put("folder", agent.folder)
                        put("computer", agent.computer)
                        put("state", agent.state.wireValue)
                        put("focused", agent.id == focused)
                        if (agent.observation != JsonNull) put("observation", agent.observation)
                        if (agent.state == VoiceAgent.State.NEEDS_YOU && agent.questionText.isNotEmpty()) {
                            put("question", agent.questionText)
                        }
                        if (agent.screenTail.isNotEmpty()) put("screen_tail", agent.screenTail)
                    })
                }
            })
            if (computers.isNotEmpty()) {
                put("computers", buildJsonArray {
                    for (comp in computers) {
                        add(buildJsonObject {
                            put("name", comp.name)
                            put("connected", comp.connected)
                            put("recent", buildJsonArray { for (r in comp.recent) add(JsonPrimitive(r)) })
                        })
                    }
                })
            }
        }
    }

    private sealed class Resolved {
        data class Found(val agent: VoiceAgent) : Resolved()
        data class Failed(val response: JsonObject) : Resolved()
    }

    private fun resolve(spokenRaw: String?): Resolved {
        val all = agents
        val spoken = spokenRaw?.trim() ?: ""
        if (spoken.isEmpty() || spoken.lowercase() in setOf("it", "that one", "this one")) {
            val focused = source?.focusedAgent
            val found = focused?.let { id -> all.firstOrNull { it.id == id } }
            if (found != null) return Resolved.Found(found)
            return Resolved.Failed(buildJsonObject {
                put("error", "which agent?")
                put("agents", buildJsonArray { for (a in all) add(JsonPrimitive(spokenName(a, all))) })
            })
        }
        val candidates = all.map { NameMatcher.Candidate(it.id, it.name, it.folder, it.computer) }
        return when (val m = NameMatcher.match(spoken, candidates)) {
            is NameMatcher.Result.Agent -> Resolved.Found(all.first { it.id == m.id })
            is NameMatcher.Result.Ambiguous -> {
                val names = m.ids.mapNotNull { id -> all.firstOrNull { it.id == id } }
                    .map { "${it.name} on ${it.computer}" }
                Resolved.Failed(buildJsonObject {
                    put("error", "which one?")
                    put("candidates", buildJsonArray { for (n in names) add(JsonPrimitive(n)) })
                })
            }
            NameMatcher.Result.None -> Resolved.Failed(buildJsonObject {
                put("error", "no agent called $spoken")
                put("agents", buildJsonArray { for (a in all) add(JsonPrimitive(spokenName(a, all))) })
            })
        }
    }

    private fun unreachable(agent: VoiceAgent): JsonObject =
        errorObj("${agent.computer} can't be reached right now")

    private fun read(args: JsonObject, completion: (JsonObject) -> Unit) {
        val agent = when (val r = resolve(args["agent"].stringOrNull())) {
            is Resolved.Found -> r.agent
            is Resolved.Failed -> return completion(r.response)
        }
        val count = (args["lines"].intOrNull() ?: 40).coerceIn(1, 120)
        val base = LinkedHashMap<String, JsonElement>()
        base["name"] = JsonPrimitive(agent.name)
        base["state"] = JsonPrimitive(agent.state.wireValue)
        if (agent.observation != JsonNull) base["observation"] = agent.observation
        if (agent.state == VoiceAgent.State.NEEDS_YOU && agent.questionText.isNotEmpty()) {
            base["question"] = JsonPrimitive(agent.questionText)
        }
        onAction?.invoke("Read ${agent.name}")
        when (agent.state) {
            VoiceAgent.State.UNREACHABLE -> return completion(unreachable(agent))
            VoiceAgent.State.NOT_STARTED -> {
                base["screen"] = JsonPrimitive("")
                return completion(JsonObject(base))
            }
            else -> {}
        }
        val src = source ?: return completion(errorObj("Crew isn't ready"))
        src.readScreen(agent.id) { lines ->
            if (lines == null) {
                completion(errorObj("couldn't read ${agent.name}'s screen"))
            } else {
                base["screen"] = JsonPrimitive(lastLines(lines, count))
                completion(JsonObject(base))
            }
        }
    }

    private fun say(args: JsonObject): JsonObject {
        val agent = when (val r = resolve(args["agent"].stringOrNull())) {
            is Resolved.Found -> r.agent
            is Resolved.Failed -> return r.response
        }
        val text = args["text"].stringOrNull()?.trim() ?: ""
        if (text.isEmpty()) return errorObj("nothing to say")
        if (agent.state == VoiceAgent.State.UNREACHABLE) return unreachable(agent)
        if (!agent.isRunning) return errorObj("${agent.name} isn't running")
        if (agent.state == VoiceAgent.State.NEEDS_YOU) {
            return errorObj("Use answer for a verified prompt, or open the terminal.")
        }
        if (Destructive.isDestructive(text) && args["confirmed"].boolOrNull() != true) {
            onAction?.invoke("Asked before telling ${agent.name}: $text")
            return buildJsonObject {
                put("needs_confirmation", true)
                put("readback", "Tell ${spokenName(agent)}: $text")
            }
        }
        acted[agent.id] = nowMs()
        lastActedOn = agent.id
        source?.type(agent.id, text)
        onActed?.invoke(agent.id)
        onAction?.invoke("Told ${agent.name}: $text")
        return buildJsonObject { put("ok", true) }
    }

    private fun answer(args: JsonObject, completion: (JsonObject) -> Unit) {
        val all = agents
        val spoken = args["agent"].stringOrNull()?.trim() ?: ""
        val agent = when {
            spoken.isNotEmpty() -> when (val r = resolve(spoken)) {
                is Resolved.Found -> r.agent
                is Resolved.Failed -> return completion(r.response)
            }
            lastAsked != null -> all.firstOrNull { it.id == lastAsked && it.state == VoiceAgent.State.NEEDS_YOU }
                ?: pickFirstWaiting(all)
                ?: return completion(errorObj("nothing is waiting for an answer"))
            else -> pickFirstWaiting(all)
                ?: return completion(errorObj("nothing is waiting for an answer"))
        }
        if (agent.state == VoiceAgent.State.UNREACHABLE) return completion(unreachable(agent))
        if (agent.state != VoiceAgent.State.NEEDS_YOU && !(!agent.tellsWaiting && agent.isRunning)) {
            return completion(errorObj("nothing is waiting for an answer"))
        }
        val request = args["request"].stringOrNull() ?: ""
        val expectedRequest = ((agent.observation as? JsonObject)?.get("request") as? JsonObject)
            ?.get("id")?.stringOrNull() ?: ""
        if (request.isEmpty() || request != expectedRequest) {
            return completion(errorObj("Missing or stale request. Read the current prompt and ask again."))
        }
        val rawChoice = (args["choice"].stringOrNull() ?: args["choice"].intOrNull()?.toString() ?: "")
            .trim().lowercase()
        val choice = when (rawChoice) {
            "y" -> "yes"
            "n" -> "no"
            else -> rawChoice
        }
        val src = source ?: return completion(unreachable(agent))
        src.readScreen(agent.id) { screen ->
            val currentSrc = source ?: return@readScreen
            val bottom = (screen ?: emptyList()).map { it.trim() }.filter { it.isNotEmpty() }.takeLast(12)
            if (choice != "no" && bottom.isEmpty()) {
                return@readScreen completion(errorObj("Could not read the prompt. Open the terminal."))
            }
            if (choice != "no" && args["confirmed"].boolOrNull() != true) {
                val risky = when {
                    Destructive.isDestructive(agent.question) -> agent.question
                    else -> bottom.firstOrNull { Destructive.isDestructive(it) }
                }
                if (risky != null) {
                    onAction?.invoke("Asked before answering ${agent.name}")
                    return@readScreen completion(buildJsonObject {
                        put("needs_confirmation", true)
                        put("readback", readback(spokenName(agent), risky))
                    })
                }
            }
            currentSrc.submit(agent.id, request, choice) { ok ->
                if (!ok) {
                    completion(errorObj("Could not verify submission. Inspect the terminal before trying again."))
                } else {
                    acted[agent.id] = nowMs()
                    lastActedOn = agent.id
                    onActed?.invoke(agent.id)
                    onAction?.invoke("Submitted answer to ${agent.name}: $choice")
                    completion(buildJsonObject { put("ok", true) })
                }
            }
        }
    }

    private fun pickFirstWaiting(all: List<VoiceAgent>): VoiceAgent? {
        all.firstOrNull { it.state == VoiceAgent.State.NEEDS_YOU }?.let { return it }
        val focused = source?.focusedAgent ?: return null
        return all.firstOrNull { it.id == focused && !it.tellsWaiting }
    }

    /** Closing stops it, whatever it was doing: always read back first. */
    private fun close(args: JsonObject): JsonObject {
        val agent = when (val r = resolve(args["agent"].stringOrNull())) {
            is Resolved.Found -> r.agent
            is Resolved.Failed -> return r.response
        }
        if (args["confirmed"].boolOrNull() != true) {
            val readback = "Close ${agent.name} on ${agent.computer}? It stops the agent and takes it off the list."
            onAction?.invoke("Asked to confirm: $readback")
            return buildJsonObject {
                put("needs_confirmation", true)
                put("readback", readback)
            }
        }
        source?.close(agent.id)
        onAction?.invoke("Closed ${agent.name}")
        return buildJsonObject { put("ok", true) }
    }

    private fun focus(args: JsonObject): JsonObject {
        val agent = when (val r = resolve(args["agent"].stringOrNull())) {
            is Resolved.Found -> r.agent
            is Resolved.Failed -> return r.response
        }
        source?.focus(agent.id)
        onAction?.invoke("Showed ${agent.name}")
        return buildJsonObject { put("ok", true) }
    }

    private fun configTool(args: JsonObject): JsonObject {
        val src = source ?: return errorObj("Crew isn't ready")
        val action = (args["action"].stringOrNull() ?: "").trim().lowercase()
        val target = (args["target"].stringOrNull() ?: "").trim().lowercase()
        val key = (args["key"].stringOrNull() ?: "").trim()
        val rawValue = args["value"] ?: JsonNull
        val value: JsonElement = rawValue.stringOrNull()?.let(CrewConfig::parseCLIValue) ?: rawValue
        val res = src.config(action, target, key, value)
        if (res["ok"].boolOrNull() != true) {
            return errorObj(res["error"].stringOrNull() ?: "config failed")
        }
        if (action == "set") {
            onAction?.invoke("Updated $target $key")
        } else {
            onAction?.invoke("Checked settings")
        }
        return res
    }

    private fun create(args: JsonObject, completion: (JsonObject) -> Unit) {
        val rawAgent = NameMatcher.normalize(args["agent"].stringOrNull() ?: "")
        val (kind, label) = when (rawAgent) {
            "claude", "claudecode" -> "claude" to "Claude Code"
            "codex" -> "codex" to "Codex"
            "agy", "antigravity" -> "agy" to "Antigravity"
            else -> return completion(errorObj("Crew runs Claude Code, Codex, or agy."))
        }
        val src = source ?: return completion(errorObj("Crew isn't ready"))
        val computers = src.voiceComputers
        val all = agents
        val spokenComputer = (args["computer"].stringOrNull() ?: "").trim()

        val comp: VoiceComputer = if (spokenComputer.isNotEmpty()) {
            val want = NameMatcher.normalize(spokenComputer)
            var hits = computers.filter {
                it.name.equals(spokenComputer, ignoreCase = true) ||
                    it.id.equals(spokenComputer, ignoreCase = true) ||
                    NameMatcher.normalize(it.name) == want
            }
            if (hits.isEmpty()) {
                hits = computers.filter { NameMatcher.normalize(it.name).contains(want) }
            }
            when {
                hits.size == 1 -> hits[0]
                hits.isEmpty() -> return completion(buildJsonObject {
                    put("error", "no computer called $spokenComputer")
                    put("computers", buildJsonArray { for (c in computers) add(JsonPrimitive(c.name)) })
                })
                else -> return completion(buildJsonObject {
                    put("error", "which computer?")
                    put("candidates", buildJsonArray { for (c in hits) add(JsonPrimitive(c.name)) })
                })
            }
        } else {
            val focusedComp = src.focusedAgent?.let { fid ->
                all.firstOrNull { it.id == fid }?.let { fa ->
                    computers.firstOrNull { it.connected && it.name == fa.computer }
                }
            }
            if (focusedComp != null) {
                focusedComp
            } else {
                val connected = computers.filter { it.connected }
                when {
                    connected.size == 1 -> connected[0]
                    connected.isEmpty() -> return completion(errorObj("no computer is connected"))
                    else -> return completion(buildJsonObject {
                        put("error", "which computer?")
                        put("computers", buildJsonArray { for (c in connected) add(JsonPrimitive(c.name)) })
                    })
                }
            }
        }

        if (!comp.connected) {
            return completion(errorObj("${comp.name} can't be reached right now"))
        }

        // Resolve bare project names against recent folders, then existing agents on this computer.
        var folder = (args["folder"].stringOrNull() ?: "").trim()
        if (folder.isNotEmpty() && !folder.startsWith("~") && !folder.startsWith("/") && !folder.contains("/")) {
            val want = NameMatcher.normalize(folder)
            fun matches(pool: List<String>): List<String> = pool.filter { path ->
                val base = NameMatcher.basename(path)
                base.isNotEmpty() && NameMatcher.normalize(base) == want
            }
            val recentHits = matches(comp.recent)
            if (recentHits.size == 1) {
                folder = recentHits[0]
            } else if (recentHits.isEmpty()) {
                val agentFolders = ArrayList<String>()
                for (a in all) {
                    if (a.computer == comp.name && a.folder.isNotEmpty() && a.folder !in agentFolders) {
                        agentFolders.add(a.folder)
                    }
                }
                val agentHits = matches(agentFolders)
                if (agentHits.size == 1) folder = agentHits[0]
            }
        }

        val displayName = (args["name"].stringOrNull() ?: "").trim()
        val skip = args["skip_permissions"].boolOrNull() == true
        val shownFolder = folder.ifEmpty { "~" }
        if (skip && args["confirmed"].boolOrNull() != true) {
            val readback = "Start $label in $shownFolder on ${comp.name} with permission prompts off?"
            onAction?.invoke("Asked to confirm: $readback")
            return completion(buildJsonObject {
                put("needs_confirmation", true)
                put("readback", readback)
            })
        }

        src.createAgent(comp.id, kind, folder, displayName, skip) { result ->
            when (result) {
                is VoiceCreateResult.Failed -> completion(errorObj(result.message))
                is VoiceCreateResult.Created -> {
                    val finalName = result.name.ifEmpty { label }
                    onAction?.invoke("Started $finalName on ${comp.name}")
                    completion(buildJsonObject {
                        put("ok", true)
                        put("name", finalName)
                        put("agent", label)
                        put("folder", shownFolder)
                        put("computer", comp.name)
                    })
                }
            }
        }
    }

    companion object {
        private val allowRegex = Regex("""^(?:allow\s+)?([A-Za-z]+)\((.*)\)\s*\??$""", RegexOption.IGNORE_CASE)

        /** The last [count] non-blank lines, right-trimmed. */
        fun lastLines(lines: List<String>, count: Int): String =
            lines.map { it.trimEnd() }.filter { it.isNotEmpty() }.takeLast(count).joinToString("\n")

        /** "Allow Bash(rm -rf build)?" -> "auneme wants to run rm -rf build". */
        internal fun readback(name: String, prompt: String): String {
            val text = prompt.trim()
            val match = allowRegex.find(text)
            if (match != null) {
                val tool = match.groupValues[1].lowercase()
                val what = match.groupValues[2]
                val verb = if (tool == "bash") "run" else tool
                return "$name wants to $verb $what"
            }
            return "$name wants to $text"
        }

        private fun errorObj(message: String): JsonObject = buildJsonObject { put("error", message) }
    }
}

/** Announcements waiting to be said: needs-you first, one per agent. */
class AnnouncementQueue {
    private val _items = ArrayList<Announcement>()
    val items: List<Announcement> get() = _items.toList()
    val isEmpty: Boolean get() = _items.isEmpty()

    fun add(announcement: Announcement) {
        _items.removeAll { it.id == announcement.id }
        _items.add(announcement)
    }

    /** All still-true announcements, needs-you first; empties the queue. */
    fun takeItems(stillTrue: (Announcement) -> Boolean): List<Announcement> {
        val ready = _items.filter(stillTrue)
        _items.clear()
        return ready.filter { it.reason == Announcement.Reason.NEEDS_YOU } +
            ready.filter { it.reason == Announcement.Reason.DONE }
    }

    /** All still-true announcements, needs-you first, as one `[crew]` message; null when none hold. */
    fun take(stillTrue: (Announcement) -> Boolean): String? {
        val ordered = takeItems(stillTrue)
        if (ordered.isEmpty()) return null
        return ordered.joinToString("\n") { "[crew] ${it.text}" }
    }
}
