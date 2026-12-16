package com.hudack.crew.kit.voice

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Mirrors ios/CrewKit/Tests/CrewKitTests/StreamTests.swift. */
class StreamTests {
    @Test
    fun keysRanksAndOnce() {
        val stream = SupervisorStream()
        assertTrue(stream.apply(buildJsonObject {
            put("key", "d/1"); put("kind", "decision"); put("state", "open"); put("rank", 0); put("at", 100)
        }))
        // Decided elsewhere: it's ended, and keeps when it was asked.
        assertTrue(stream.apply(buildJsonObject {
            put("key", "d/1"); put("kind", "decision"); put("state", "answered"); put("rank", 2); put("at", 500)
        }))
        assertEquals("answered", stream.entries[0]["state"]?.stringOrNull())
        assertEquals(100.0, stream.entries[0]["at"]?.doubleOrNull())
        // A device that hasn't heard can't reopen it, or guess another end.
        assertFalse(stream.apply(buildJsonObject {
            put("key", "d/1"); put("kind", "decision"); put("state", "open"); put("rank", 0)
        }))
        assertFalse(stream.apply(buildJsonObject {
            put("key", "d/1"); put("kind", "decision"); put("state", "closed"); put("rank", 1)
        }))
        // The same news from two devices is one entry.
        assertTrue(stream.apply(buildJsonObject { put("key", "e/a/1"); put("once", "c/s/finished"); put("at", 1000) }))
        assertFalse(stream.apply(buildJsonObject { put("key", "e/b/1"); put("once", "c/s/finished"); put("at", 20_000) }))
        assertTrue(stream.apply(buildJsonObject { put("key", "e/b/2"); put("once", "c/s/finished"); put("at", 200_000) }))
        assertFalse(stream.apply(buildJsonObject { put("kind", "you"); put("text", "no key") }))
        assertEquals(3, stream.entries.size)
    }

    @Test
    fun postsWaitForThePrimary() {
        val stream = SupervisorStream()
        val posted = stream.post(mapOf("kind" to JsonPrimitive("you"), "text" to JsonPrimitive("hello")), device = "phone")
        assertNotNull(posted)
        assertEquals(1, stream.outbox.size)
        // Primary's stream doesn't have it yet: stays on show and waiting.
        stream.arrived(
            listOf(buildJsonObject { put("key", "other"); put("kind", "crew"); put("text", "hi"); put("at", 1) }),
            reset = true,
        )
        assertEquals(listOf("hi", "hello"), stream.entries.map { it["text"]?.stringOrNull() })
        assertEquals(1, stream.outbox.size)
        // Back from primary: no longer waiting.
        stream.arrived(listOf(posted!!), reset = false)
        assertTrue(stream.outbox.isEmpty())
        assertEquals(2, stream.entries.size)
        // Left out by primary as nothing new: confirmed via `seen`.
        val again = stream.post(mapOf("kind" to JsonPrimitive("you"), "text" to JsonPrimitive("again")), device = "phone")!!
        stream.arrived(emptyList(), reset = false, seen = listOf(again["key"]?.stringOrNull()!!))
        assertTrue(stream.outbox.isEmpty())
    }

    @Test
    fun keptForTheSamePrimary() {
        val stream = SupervisorStream()
        stream.post(mapOf("kind" to JsonPrimitive("you"), "text" to JsonPrimitive("offline")), device = "phone")
        val data = stream.encoded(primary = "hetzner")
        assertEquals(stream, SupervisorStream.decoded(data, primary = "hetzner"))
        assertNull(SupervisorStream.decoded(data, primary = "laptop"))
    }
}
