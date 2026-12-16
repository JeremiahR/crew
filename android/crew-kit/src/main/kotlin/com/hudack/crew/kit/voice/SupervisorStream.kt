package com.hudack.crew.kit.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.math.abs
import kotlin.math.round

/**
 * The Supervisor's stream, as one device holds it: what you and the Supervisor said,
 * what it did, what agents did, and decisions with how they ended. One computer's crewd,
 * the primary, keeps the real one (docs/protocol.md, "The Supervisor's stream"); this is
 * a copy of it, with what this device posted that the primary hasn't confirmed yet.
 *
 * Entries have keys. A post with a known key replaces that entry unless it knows less
 * (a lower `rank`), keeping when it was first posted (`at`); a new one with the same
 * `once` as one within a minute is the same news. Matches crewd/stream.cpp & iOS SupervisorStream.swift.
 */
class SupervisorStream {
    private val _entries = ArrayList<JsonObject>()
    val entries: List<JsonObject> get() = _entries.toList()

    /** Posted here, and not yet back from the primary. */
    private val _outbox = ArrayList<JsonObject>()
    val outbox: List<JsonObject> get() = _outbox.toList()

    /** Takes an entry in, by key. Returns true when that changed anything. */
    fun apply(incoming: JsonObject): Boolean {
        val key = incoming["key"]?.stringOrNull()
        if (key.isNullOrEmpty()) return false
        val entry = LinkedHashMap<String, JsonElement>(incoming)

        val existingIdx = _entries.indexOfLast { it["key"]?.stringOrNull() == key }
        if (existingIdx >= 0) {
            val stored = _entries[existingIdx]
            val incomingRank = entry["rank"]?.intOrNull() ?: 0
            val storedRank = stored["rank"]?.intOrNull() ?: 0
            if (incomingRank < storedRank) return false
            val storedAt = stored["at"]?.doubleOrNull()
            if (storedAt != null && storedAt != 0.0) {
                entry["at"] = JsonPrimitive(storedAt)
            }
            val nextObj = JsonObject(entry)
            if (nextObj == stored) return false
            _entries[existingIdx] = nextObj
            return true
        }

        val once = entry["once"]?.stringOrNull()
        if (!once.isNullOrEmpty()) {
            val at = entry["at"]?.doubleOrNull() ?: 0.0
            val dup = _entries.any { existing ->
                existing["once"]?.stringOrNull() == once &&
                    abs((existing["at"]?.doubleOrNull() ?: 0.0) - at) < ONCE_WINDOW_MS
            }
            if (dup) return false
        }

        _entries.add(JsonObject(entry))
        if (_entries.size > LIMIT) {
            _entries.subList(0, _entries.size - LIMIT).clear()
        }
        return true
    }

    /**
     * Something said or done here: shown at once, and kept to send until the primary
     * has it. Returns the entry to send, or null when it said nothing new.
     */
    fun post(entry: Map<String, JsonElement>, device: String, nowMs: Long = System.currentTimeMillis()): JsonObject? {
        val map = LinkedHashMap(entry)
        val ms = round(nowMs.toDouble())
        if ("key" !in map) {
            val suffix = UUID.randomUUID().toString().take(8)
            map["key"] = JsonPrimitive("p/$device/${ms.toLong()}/$suffix")
        }
        if ("at" !in map) {
            map["at"] = JsonPrimitive(ms)
        }
        val posted = JsonObject(map)
        if (!apply(posted)) return null
        _outbox.add(posted)
        if (_outbox.size > 500) {
            _outbox.subList(0, _outbox.size - 500).clear()
        }
        return posted
    }

    /**
     * What the primary sent: all of it when [reset]. What this device posted and the
     * primary hasn't confirmed stays on show.
     */
    fun arrived(incoming: List<JsonObject>, reset: Boolean, seen: List<String> = emptyList()): Boolean {
        var changed = false
        if (reset) {
            changed = _entries.isNotEmpty()
            _entries.clear()
        }
        val confirmed = HashSet(seen)
        for (entry in incoming) {
            entry["key"]?.stringOrNull()?.let { confirmed.add(it) }
            if (apply(entry)) changed = true
        }
        _outbox.removeAll { (it["key"]?.stringOrNull() ?: "") in confirmed }
        for (entry in _outbox) {
            if (apply(entry)) changed = true
        }
        return changed
    }

    /** Kept somewhere else now: start again from what that one has. */
    fun reset() {
        _entries.clear()
        _outbox.clear()
    }

    // Disk persistence for when the primary can't be reached

    fun encoded(primary: String): ByteArray {
        val obj = buildJsonObject {
            put("primary", primary)
            put("feed", JsonArray(_entries))
            put("outbox", JsonArray(_outbox))
        }
        return obj.toString().toByteArray(StandardCharsets.UTF_8)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is SupervisorStream && _entries == other._entries && _outbox == other._outbox)

    override fun hashCode(): Int = 31 * _entries.hashCode() + _outbox.hashCode()

    companion object {
        const val LIMIT = 2000
        internal const val ONCE_WINDOW_MS = 60_000.0
        private val json = Json { ignoreUnknownKeys = true }

        /** What was saved, if it was saved for the same primary. */
        fun decoded(data: ByteArray, primary: String): SupervisorStream? {
            val saved = runCatching {
                json.parseToJsonElement(String(data, StandardCharsets.UTF_8)).jsonObject
            }.getOrNull() ?: return null
            if (saved["primary"]?.stringOrNull() != primary) return null
            val stream = SupervisorStream()
            saved["feed"]?.jsonArray?.mapNotNull { it as? JsonObject }?.let { stream._entries.addAll(it) }
            saved["outbox"]?.jsonArray?.mapNotNull { it as? JsonObject }?.let { stream._outbox.addAll(it) }
            return stream
        }
    }
}

internal fun JsonElement?.doubleOrNull(): Double? = (this as? JsonPrimitive)?.doubleOrNull
