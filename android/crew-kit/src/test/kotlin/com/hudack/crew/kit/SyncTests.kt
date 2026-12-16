package com.hudack.crew.kit

import com.hudack.crew.kit.ssh.SSHKeys
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/** Mirrors ios/CrewKit/Tests/CrewKitTests/SyncTests.swift. */
class SyncTests {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun welcomeDecodesIdAndCapabilities() {
        val withId = Welcome(
            CBOR.map(
                "t" to CBOR.of("welcome"),
                "v" to CBOR.of(1),
                "version" to CBOR.of("0.5.0"),
                "id" to CBOR.of("550e8400-e29b-41d4-a716-446655440000"),
                "peek" to CBOR.of(true),
                "events" to CBOR.of(true),
                "messages" to CBOR.of(true),
                "actions" to CBOR.of(true),
                "stream" to CBOR.of(true),
                "supervisor" to CBOR.of(true),
                "host" to CBOR.of("mini"),
                "home" to CBOR.of("/home/mike"),
            )
        )
        assertEquals(1, withId.version)
        assertEquals("0.5.0", withId.crewdVersion)
        assertEquals("550e8400-e29b-41d4-a716-446655440000", withId.id)
        assertTrue(withId.supportsPeek)
        assertTrue(withId.supportsEvents)
        assertTrue(withId.supportsMessages)
        assertTrue(withId.supportsActions)
        assertTrue(withId.supportsStream)
        assertTrue(withId.supportsSupervisor)

        val legacy = Welcome(
            CBOR.map(
                "t" to CBOR.of("welcome"),
                "v" to CBOR.of(1),
                "version" to CBOR.of("0.4.0"),
                "host" to CBOR.of("old"),
                "home" to CBOR.of("/home/old"),
            )
        )
        assertEquals("", legacy.id)
        assertEquals("old", legacy.host)
    }

    @Test
    fun remoteCommandMatchesDesktopAndIOS() {
        assertEquals(
            """sh -c 'p=${'$'}("${'$'}{SHELL:-sh}" -lc env </dev/null 2>/dev/null | sed -n "s/^PATH=//p" | tail -n 1); [ -n "${'$'}p" ] && PATH=${'$'}p; PATH="${'$'}HOME/.local/bin:/Applications/Crew.app/Contents/MacOS:${'$'}PATH"; export PATH; exec crewd --stdio'""",
            CREWD_REMOTE_COMMAND,
        )
    }

    @Test
    fun directoryRoundTripsUnknownFields() {
        val raw = """
            {
              "version": 4,
              "computers": [
                {
                  "id": "comp-1",
                  "name": "Mini PC",
                  "address": "mike@mini.tail8ec48c.ts.net",
                  "push": { "enabled": true, "debounce": 5 },
                  "tags": ["home", "linux"],
                  "note": null,
                  "futureFlag": false
                }
              ]
            }
        """.trimIndent()

        val directory = json.decodeFromString(Directory.serializer(), raw)
        assertEquals(4, directory.version)
        assertEquals(1, directory.computers.size)
        val c = directory.computers[0]
        assertEquals("comp-1", c.id)
        assertEquals("Mini PC", c.name)
        assertEquals(JsonNull, c.extra["note"])
        assertEquals(JsonPrimitive(false), c.extra["futureFlag"])

        val mutated = directory.copy(computers = listOf(c.copy(name = "Office Mini")))
        val encoded = json.encodeToString(Directory.serializer(), mutated)
        val roundTripped = json.decodeFromString(Directory.serializer(), encoded)
        assertEquals(mutated, roundTripped)

        val parsed = json.parseToJsonElement(encoded).jsonObject
        val first = parsed["computers"]!!.jsonArray[0].jsonObject
        assertEquals("Office Mini", first["name"]!!.jsonPrimitive.content)
        assertEquals(true, first["push"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        assertEquals(5, first["push"]!!.jsonObject["debounce"]!!.jsonPrimitive.int)
        assertEquals(listOf("home", "linux"), first["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(first.containsKey("note"))
        assertEquals(JsonNull, first["note"])
        assertEquals(false, first["futureFlag"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun hubUrlNormalizationAndLoginUrl() {
        assertEquals("https://hub.example.com", SyncClient.parseHubUrl("  hub.example.com/  "))
        assertEquals("https://hub.example.com", SyncClient.parseHubUrl("https://hub.example.com///"))
        assertEquals("http://127.0.0.1:8787", SyncClient.parseHubUrl("http://127.0.0.1:8787/"))
        assertNull(SyncClient.parseHubUrl(""))
        assertNull(SyncClient.parseHubUrl("   "))
        assertNull(SyncClient.parseHubUrl("ftp://hub.example.com"))

        val client = SyncClient("https://hub.example.com///")
        assertEquals("https://hub.example.com", client.hubUrl)
        val login = client.loginUrl("crew://auth", "abc123")
        assertEquals("https://hub.example.com/auth/login?redirect_uri=crew%3A%2F%2Fauth&state=abc123", login)
    }

    private class MockHttp(responses: List<Pair<Int, String>>) {
        private val queue = ArrayDeque(responses)
        val requests = ArrayList<SyncHttpRequest>()
        val transport = SyncHttpTransport { req ->
            requests.add(req)
            val (status, body) = queue.removeFirst()
            SyncHttpResponse(status, body.toByteArray(StandardCharsets.UTF_8))
        }
    }

    @Test
    fun syncClientDirectoryAndConflictRetry() {
        val mock = MockHttp(
            listOf(
                409 to """{"version":2,"computers":[{"id":"remote","name":"Remote","address":"u@remote","keep":true}]}""",
                200 to """{"version":3,"computers":[{"id":"remote","name":"Remote","address":"u@remote","keep":true},{"id":"local","name":"Phone","address":"u@local"}]}""",
            )
        )
        val client = SyncClient("https://hub.example.com", token = "tok", transport = mock.transport)
        val result = client.mutateDirectory(Directory(version = 1, computers = emptyList())) { list ->
            list + DirectoryComputer("local", "Phone", "u@local")
        }
        assertEquals(3, result.version)
        assertEquals(listOf("remote", "local"), result.computers.map { it.id })
        assertEquals(JsonPrimitive(true), result.computers[0].extra["keep"])
        assertEquals(2, mock.requests.size)

        val noToken = SyncClient("https://hub.example.com", token = null, transport = MockHttp(emptyList()).transport)
        assertThrows(SyncError.MissingToken::class.java) { noToken.fetchDirectory() }
    }

    @Test
    fun flatConfigStoreValidationAndSync() {
        val dir = Files.createTempDirectory("crew-cfg-test").toFile()
        try {
            val store = FlatConfigStore(dir)
            assertEquals(13, store.read("ios")["display"]!!.jsonObject["fontSize"]!!.jsonPrimitive.int)
            assertEquals(14, store.read("desktop")["display"]!!.jsonObject["fontSize"]!!.jsonPrimitive.int)

            val res = CrewConfig.handleRequest(
                action = "set",
                target = "ios",
                key = "display.fontSize",
                value = JsonPrimitive(16),
                desktop = store.read("desktop"),
                ios = store.read("ios"),
            )
            assertEquals(true, res.response["ok"]!!.jsonPrimitive.boolean)
            assertNotNull(res.updatedIos)
            assertTrue(store.write("ios", res.updatedIos!!))
            assertEquals(16, store.read("ios")["display"]!!.jsonObject["fontSize"]!!.jsonPrimitive.int)

            val bad = CrewConfig.handleRequest(
                action = "set",
                target = "ios",
                key = "display.fontSize",
                value = JsonPrimitive(99),
                desktop = store.read("desktop"),
                ios = store.read("ios"),
            )
            assertEquals(false, bad.response["ok"]!!.jsonPrimitive.boolean)
            assertTrue(bad.response["error"]!!.jsonPrimitive.content.contains("8 and 22"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun installCommandsFormatAndExecuteCleanly() {
        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val pub = kpg.generateKeyPair().public as ECPublicKey
        val authKey = SSHKeys.authorizedKey(pub, comment = "crew-android")

        val restricted = SSHKeys.installCommand(authKey)
        assertTrue(restricted.startsWith("mkdir -p ~/.ssh && chmod 700 ~/.ssh && sh -c '"))
        assertTrue(restricted.contains("'$authKey'"))
        assertTrue(!restricted.contains("'\\''"))
        assertTrue(!restricted.contains("sh -lc"))

        val unrestricted = SSHKeys.unrestrictedInstallCommand(authKey)
        assertEquals(
            "mkdir -p ~/.ssh && chmod 700 ~/.ssh && echo '$authKey' >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys",
            unrestricted,
        )

        val tmpHome = Files.createTempDirectory("crew-key-test").toFile()
        try {
            val pb = ProcessBuilder("/bin/sh", "-c", restricted)
            pb.environment()["HOME"] = tmpHome.absolutePath
            pb.environment()["PATH"] = "/usr/bin:/bin"
            assertEquals(0, pb.start().waitFor())

            val authFile = File(tmpHome, ".ssh/authorized_keys")
            val content = authFile.readText(StandardCharsets.UTF_8)
            var expectedPath = "\$HOME/.local/bin"
            for (dir in listOf("/Applications/Crew.app/Contents/MacOS", "/opt/homebrew/bin", "/usr/local/bin")) {
                val candidate = File(dir, "crewd")
                if (candidate.exists() && candidate.canExecute()) {
                    expectedPath += ":$dir"
                }
            }
            assertEquals(
                """restrict,command="sh -c 'PATH=$expectedPath:${'$'}PATH exec crewd --stdio'" $authKey""" + "\n",
                content,
            )

            // When ~/Applications/Crew.app/Contents/MacOS/crewd exists, it is included automatically.
            val userAppDir = File(tmpHome, "Applications/Crew.app/Contents/MacOS").apply { mkdirs() }
            val fakeCrewd = File(userAppDir, "crewd")
            fakeCrewd.writeText("#!/bin/sh\n")
            fakeCrewd.setExecutable(true)
            authFile.delete()

            val macPb = ProcessBuilder("/bin/sh", "-c", restricted)
            macPb.environment()["HOME"] = tmpHome.absolutePath
            macPb.environment()["PATH"] = "/usr/bin:/bin"
            assertEquals(0, macPb.start().waitFor())
            val macContent = authFile.readText(StandardCharsets.UTF_8)
            assertTrue(macContent.contains("\$HOME/.local/bin:\$HOME/Applications/Crew.app/Contents/MacOS"))
        } finally {
            tmpHome.deleteRecursively()
        }
    }
}
