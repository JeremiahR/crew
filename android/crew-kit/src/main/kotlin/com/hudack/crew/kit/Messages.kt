package com.hudack.crew.kit

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

/** The protocol version this speaks: crewd/protocol.h's protocolVersion. */
const val PROTOCOL_VERSION = 1

data class Welcome(
    val version: Int,
    /** crewd's own version, such as "0.4.0". Empty from crewds before 0.3.0. */
    val crewdVersion: String,
    /** This computer's stable id, made once by crewd. Empty from older crewds. */
    val id: String = "",
    /** True when crewd supports the non-intrusive `peek` request. */
    val supportsPeek: Boolean = false,
    /** True when crewd supports fleet-wide agent event subscriptions (`crewd --events`). */
    val supportsEvents: Boolean = false,
    /** True when crewd keeps agent-to-agent messages (`crewd --send`). */
    val supportsMessages: Boolean = false,
    /** True when crewd supports fleet-wide Supervisor actions (`fleet_action`). */
    val supportsActions: Boolean = false,
    /** True when crewd can keep the Supervisor's stream, as the primary computer. */
    val supportsStream: Boolean = false,
    /** True when crewd can run the headless Supervisor CLI agent. */
    val supportsSupervisor: Boolean = false,
    val host: String,
    val home: String,
) {
    constructor(message: CBOR) : this(
        version = message["v"].intValue,
        crewdVersion = message["version"].stringValue,
        id = message["id"].stringValue,
        supportsPeek = message["peek"].boolValue,
        supportsEvents = message["events"].boolValue,
        supportsMessages = message["messages"].boolValue,
        supportsActions = message["actions"].boolValue,
        supportsStream = message["stream"].boolValue,
        supportsSupervisor = message["supervisor"].boolValue,
        host = message["host"].stringValue,
        home = message["home"].stringValue,
    )
}

/** An agent, as `sessions` and `meta` describe it. */
data class Agent(
    val id: String,
    /** "claude", "codex" or "agy". */
    val agent: String,
    val directory: String,
    val name: String,
    val title: String,
    val skipPermissions: Boolean,
    val started: Boolean,
    val running: Boolean,
    val exitCode: Int,
    val problem: Problem,
    val detail: String,
    val busy: Boolean,
    val attention: Boolean,
    /** "working", "blocked", "done", "idle", or "" when unreported. */
    val activity: String = "",
    /** Structured observation (including current prompt `request`), or JsonNull. */
    val observation: JsonElement = JsonNull,
    /** Why it's blocked: "permission", "question", "auth", or "". */
    val kind: String = "",
    /** What it says about it, on one line and at most 200 characters. */
    val message: String = "",
    /** Its last report was an error. */
    val failed: Boolean = false,
) {
    enum class Problem(val code: Int) {
        NONE(0),
        CANT_START(1),
        NO_FOLDER(2),
        NOT_INSTALLED(3);

        companion object {
            fun fromCode(code: Int): Problem = entries.firstOrNull { it.code == code } ?: CANT_START
        }
    }

    /** What the status dot shows. */
    enum class Status {
        NOT_STARTED,
        RUNNING,
        BUSY,
        ATTENTION,
        STOPPED,
        FAILED,
    }

    /** The one thing worth knowing about an agent, most pressing first (src/session.cpp). */
    enum class Phase(val rawValue: String) {
        NOT_STARTED("notStarted"),
        FAILED("failed"),
        STOPPED("stopped"),
        BLOCKED("blocked"),
        WORKING("working"),
        /** Finished, and nobody has looked yet. */
        UNREAD("unread"),
        IDLE("idle"),
    }

    constructor(meta: CBOR) : this(
        id = meta["id"].stringValue,
        agent = meta["agent"].stringValue,
        directory = meta["dir"].stringValue,
        name = meta["name"].stringValue,
        title = meta["title"].stringValue,
        skipPermissions = meta["skip"].boolValue,
        started = meta["started"].boolValue,
        running = meta["running"].boolValue,
        exitCode = meta["exit"].intValue,
        problem = Problem.fromCode(meta["problem"].intValue),
        detail = meta["detail"].stringValue,
        busy = meta["busy"].boolValue,
        attention = meta["attention"].boolValue,
        activity = meta["activity"].stringValue,
        observation = meta["observation"].toJsonElement(),
        kind = meta["kind"].stringValue,
        message = oneLine(
            meta["msg"].stringValue.ifEmpty { meta["observation"]["request"]["question"].stringValue }
        ),
        failed = meta["failed"].boolValue,
    )

    val phase: Phase
        get() = when {
            !started -> Phase.NOT_STARTED
            problem != Problem.NONE || failed || (!running && exitCode != 0) -> Phase.FAILED
            !running -> Phase.STOPPED
            activity == "blocked" -> Phase.BLOCKED
            activity == "working" || (activity.isEmpty() && busy) -> Phase.WORKING
            attention -> Phase.UNREAD
            else -> Phase.IDLE
        }

    /** Waiting for the person: a question, a permission, a sign-in. */
    val needsYou: Boolean get() = running && activity == "blocked"

    val agentName: String get() = displayName(agent)

    val status: Status
        get() = when {
            problem != Problem.NONE -> Status.FAILED
            attention || needsYou -> Status.ATTENTION
            running -> when {
                failed -> Status.FAILED
                activity == "working" || (activity.isEmpty() && busy) -> Status.BUSY
                else -> Status.RUNNING
            }
            !started -> Status.NOT_STARTED
            exitCode == 0 -> Status.STOPPED
            else -> Status.FAILED
        }

    /** Why it isn't running, in words; empty when there's nothing to say. */
    val error: String
        get() = when (problem) {
            Problem.NONE -> if (started && !running && exitCode != 0) "It stopped, with exit code $exitCode." else ""
            Problem.CANT_START -> "Couldn't start a terminal: $detail"
            Problem.NO_FOLDER -> "The folder $directory can't be opened."
            Problem.NOT_INSTALLED -> "$detail isn't installed, or isn't on the PATH."
        }

    companion object {
        val KINDS = listOf("claude", "codex", "agy")

        fun displayName(agent: String): String = when (agent) {
            "claude" -> "Claude Code"
            "codex" -> "Codex"
            "agy" -> "Antigravity"
            else -> agent
        }

        internal fun oneLine(text: String): String {
            val line = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
            return if (line.length > 200) line.substring(0, 199) + "\u2026" else line
        }
    }
}

/** Why `create` didn't make an agent. */
data class CreateProblem(
    /** "agent", "missing" or "file"; "unreachable" when crewd went away. */
    val code: String,
    val argument: String,
) : Exception() {
    override val message: String
        get() = when (code) {
            "agent" -> "$argument isn't an agent Crew knows."
            "missing" -> "There's no folder $argument."
            "file" -> "$argument is a file, not a folder."
            else -> "The computer couldn't be reached."
        }
}

/** Keys, as libvterm numbers them. */
enum class Key(val code: Int) {
    ENTER(1),
    TAB(2),
    BACKSPACE(3),
    ESCAPE(4),
    UP(5),
    DOWN(6),
    LEFT(7),
    RIGHT(8),
    INSERT(9),
    DELETE(10),
    HOME(11),
    END(12),
    PAGE_UP(13),
    PAGE_DOWN(14);

    companion object {
        fun function(n: Int): Int = 256 + n
    }
}

/** Modifier bitmask matching docs/protocol.md: 1 Shift, 2 Alt, 4 Ctrl. */
@JvmInline
value class Modifiers(val bits: Int = 0) {
    val shift: Boolean get() = (bits and SHIFT.bits) != 0
    val alt: Boolean get() = (bits and ALT.bits) != 0
    val control: Boolean get() = (bits and CONTROL.bits) != 0

    operator fun plus(other: Modifiers): Modifiers = Modifiers(bits or other.bits)

    companion object {
        val NONE = Modifiers(0)
        val SHIFT = Modifiers(1)
        val ALT = Modifiers(2)
        val CONTROL = Modifiers(4)
    }
}
