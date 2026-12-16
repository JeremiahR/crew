package com.hudack.crew.kit.voice

import com.hudack.crew.kit.CodingTests
import com.hudack.crew.kit.CrewConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale

class VoiceTests {
    private val shareVoice: File = CodingTests.findRepoRoot().resolve("share/voice")

    private fun cases(): JsonObject =
        GeminiLive.json.parseToJsonElement(shareVoice.resolve("cases.json").readText()).jsonObject

    @Test
    fun namesMatchAllSharedCases() {
        val root = cases()
        val candidates = root["agents"]!!.jsonArray.map { el ->
            val obj = el.jsonObject
            NameMatcher.Candidate(
                id = obj["id"]!!.jsonPrimitive.content,
                name = obj["name"]!!.jsonPrimitive.content,
                folder = obj["folder"]!!.jsonPrimitive.content,
                computer = obj["computer"]!!.jsonPrimitive.content,
            )
        }
        val matchCases = root["match"]!!.jsonArray
        assertTrue(matchCases.isNotEmpty())
        for (item in matchCases) {
            val pair = item.jsonArray
            val spoken = pair[0].jsonPrimitive.content
            val expected = pair[1]
            val got = NameMatcher.match(spoken, candidates)
            when {
                expected is JsonNull -> assertEquals(NameMatcher.Result.None, got, spoken)
                expected.jsonPrimitive.content == "ambiguous" ->
                    assertTrue(got is NameMatcher.Result.Ambiguous, "$spoken -> $got")
                else -> assertEquals(NameMatcher.Result.Agent(expected.jsonPrimitive.content), got, spoken)
            }
        }
    }

    @Test
    fun destructiveMatchesAllSharedCases() {
        val root = cases()
        val destructiveCases = root["destructive"]!!.jsonArray
        assertTrue(destructiveCases.isNotEmpty())
        for (item in destructiveCases) {
            val pair = item.jsonArray
            val text = pair[0].jsonPrimitive.content
            val expected = pair[1].jsonPrimitive.boolean
            assertEquals(expected, Destructive.isDestructive(text), text)
        }
        for (text in listOf(
            "git push origin main --force-with-lease", "rm -R node_modules", "rm build -rf",
            "delete the logs folder", "Bash(terraform destroy -auto-approve)", "cargo publish",
            "twine upload dist/*", "DROP DATABASE prod", "TRUNCATE TABLE users",
            "git clean -f", "git branch -d merged",
        )) {
            assertTrue(Destructive.isDestructive(text), text)
        }
        for (text in listOf("git branch feature", "rmdir_safe", "permission to read", "Bash(npm test)", "git push")) {
            assertFalse(Destructive.isDestructive(text), text)
        }
    }

    @Test
    fun declarationsMatchSpecVerbatimAndPromptExists() {
        val spec = shareVoice.resolve("SPEC.md").readText()
        val fromSpec = GeminiLive.declarationsFromSpec(spec)
        assertNotNull(fromSpec)
        assertEquals(GeminiLive.toolDeclarations, fromSpec)
        assertNull(GeminiLive.declarationsFromSpec("no declarations here"))
        assertEquals(
            listOf("list_agents", "read", "say", "answer", "focus", "close", "create", "config"),
            fromSpec!!.map { it.jsonObject["name"]!!.jsonPrimitive.content },
        )
        for (tool in fromSpec) {
            assertEquals("NON_BLOCKING", tool.jsonObject["behavior"]!!.jsonPrimitive.content)
        }
        // textDeclarations strips Live-only behavior field.
        val textDecls = GeminiLive.textDeclarations(fromSpec)
        assertEquals(8, textDecls.size)
        for (tool in textDecls) {
            assertFalse(tool.jsonObject.containsKey("behavior"))
        }
        val prompt = shareVoice.resolve("prompt.md").readText()
        assertTrue(prompt.contains("[crew]"))
    }

    @Test
    fun geminiLiveSetupAndEvents() {
        val setup = GeminiLive.setup(
            instruction = "prompt\n\nAgents right now: none.",
            voice = "Kore",
            vocabulary = listOf("crew", "auneme"),
            handle = null,
            language = "da-DK",
        )["setup"]!!.jsonObject

        assertEquals("models/gemini-4-live", setup["model"]!!.jsonPrimitive.content)
        assertEquals(
            "Kore",
            setup["generationConfig"]!!.jsonObject["speechConfig"]!!.jsonObject["voiceConfig"]!!
                .jsonObject["prebuiltVoiceConfig"]!!.jsonObject["voiceName"]!!.jsonPrimitive.content,
        )
        assertEquals("da-DK", setup["generationConfig"]!!.jsonObject["speechConfig"]!!.jsonObject["languageCode"]!!.jsonPrimitive.content)
        assertEquals("Danish", GeminiLive.languageForCode("da-DK").second)
        assertEquals("pt-BR", GeminiLive.language(Locale.forLanguageTag("pt-BR")).first)

        val events = GeminiLive.events(
            """{"setupComplete":{},"serverContent":{"inputTranscription":{"text":"hello"},"outputTranscription":{"text":"hi"},"turnComplete":true},"sessionResumptionUpdate":{"resumable":true,"newHandle":"h99"}}"""
                .toByteArray(StandardCharsets.UTF_8)
        )
        assertEquals(
            listOf(
                GeminiLive.Event.SetupComplete,
                GeminiLive.Event.InputTranscription("hello"),
                GeminiLive.Event.OutputTranscription("hi"),
                GeminiLive.Event.TurnComplete,
                GeminiLive.Event.ResumptionHandle("h99"),
            ),
            events,
        )
    }

    private class FakeSource : VoiceAgentSource {
        override var voiceAgents: List<VoiceAgent> = listOf(
            VoiceAgent("a1", "crew", "Claude Code", "~/Work/crew", "omarchy", VoiceAgent.State.WORKING),
            VoiceAgent(
                id = "a2",
                name = "auneme",
                agent = "Codex",
                folder = "~/Work/auneme",
                computer = "omarchy",
                state = VoiceAgent.State.NEEDS_YOU,
                question = "Allow Bash(rm -rf build)?",
                observation = buildJsonObject {
                    put("request", buildJsonObject {
                        put("id", "req-rm")
                        put("question", "Allow Bash(rm -rf build)?")
                    })
                },
            ),
            VoiceAgent(
                id = "a3",
                name = "api",
                agent = "Claude Code",
                folder = "~/Work/api",
                computer = "devbox",
                state = VoiceAgent.State.NEEDS_YOU,
                question = "Run tests? (y/n)",
                observation = buildJsonObject {
                    put("request", buildJsonObject {
                        put("id", "req-tests")
                        put("question", "Run tests? (y/n)")
                    })
                },
            ),
        )
        override var voiceComputers: List<VoiceComputer> = listOf(
            VoiceComputer("c1", "omarchy", connected = true, recent = listOf("~/Work/crew", "~/Work/FullDNA")),
            VoiceComputer("c2", "devbox", connected = true, recent = listOf("~/Work/api")),
        )
        override var focusedAgent: String? = "a1"
        val typed = ArrayList<Pair<String, String>>()
        val pressed = ArrayList<Pair<String, AnswerInput>>()
        val submitted = ArrayList<Triple<String, String, String>>()
        val focused = ArrayList<String>()
        val closed = ArrayList<String>()
        val created = ArrayList<List<Any>>()
        var desktopCfg = CrewConfig.defaults("desktop")
        var iosCfg = CrewConfig.defaults("ios")

        var screens = mutableMapOf(
            "a1" to listOf("line 1", "line 2   ", ""),
            "a2" to listOf("Allow Bash(rm -rf build)?", "1. Yes", "2. No"),
            "a3" to listOf("Run tests? (y/n)"),
        )

        override fun readScreen(id: String, completion: (List<String>?) -> Unit) = completion(screens[id])
        override fun type(id: String, text: String) { typed.add(id to text) }
        override fun press(id: String, input: AnswerInput) { pressed.add(id to input) }
        override fun submit(id: String, request: String, choice: String, completion: (Boolean) -> Unit) {
            submitted.add(Triple(id, request, choice))
            completion(true)
        }
        override fun focus(id: String) { focused.add(id); focusedAgent = id }
        override fun close(id: String) { closed.add(id) }
        override fun createAgent(
            computerId: String,
            agent: String,
            folder: String,
            name: String,
            skipPermissions: Boolean,
            completion: (VoiceCreateResult) -> Unit,
        ) {
            created.add(listOf(computerId, agent, folder, name, skipPermissions))
            completion(VoiceCreateResult.Created(name.ifEmpty { NameMatcher.basename(folder.ifEmpty { "~" }) }))
        }
        override fun config(action: String, target: String, key: String, value: JsonElement): JsonObject {
            val out = CrewConfig.handleRequest(action, target, key, value, desktopCfg, iosCfg)
            out.updatedDesktop?.let { desktopCfg = it }
            out.updatedIos?.let { iosCfg = it }
            return out.response
        }
    }

    @Test
    fun voiceToolsAndDestructiveConfirmation() {
        val source = FakeSource()
        var now = 10_000L
        val tools = VoiceTools(source, nowMs = { now })

        // Destructive say requires confirmation.
        var res: JsonObject? = null
        tools.run("say", buildJsonObject { put("agent", "crew"); put("text", "git push --force") }) { res = it }
        assertEquals(true, res!!["needs_confirmation"]?.boolOrNull())
        assertTrue(source.typed.isEmpty())

        // Confirmed say proceeds.
        tools.run("say", buildJsonObject { put("agent", "crew"); put("text", "git push --force"); put("confirmed", true) }) { res = it }
        assertEquals(true, res!!["ok"]?.boolOrNull())
        assertEquals(listOf("a1" to "git push --force"), source.typed)

        // Answer rejects missing or stale request id.
        tools.run("answer", buildJsonObject { put("agent", "auneme"); put("request", "stale"); put("choice", "yes") }) { res = it }
        assertTrue(res!!["error"]?.stringOrNull()?.contains("stale") == true)

        // Destructive answer requires confirmation and reads back nicely.
        tools.run("answer", buildJsonObject { put("agent", "auneme"); put("request", "req-rm"); put("choice", "yes") }) { res = it }
        assertEquals(true, res!!["needs_confirmation"]?.boolOrNull())
        assertEquals("auneme wants to run rm -rf build", res!!["readback"]?.stringOrNull())
        assertTrue(source.submitted.isEmpty())

        // Denying a destructive prompt does not need confirmation.
        tools.run("answer", buildJsonObject { put("agent", "auneme"); put("request", "req-rm"); put("choice", "no") }) { res = it }
        assertEquals(true, res!!["ok"]?.boolOrNull())
        assertEquals(listOf(Triple("a2", "req-rm", "no")), source.submitted)

        // Verified answer submits choice directly.
        tools.run("answer", buildJsonObject { put("agent", "api"); put("request", "req-tests"); put("choice", "y") }) { res = it }
        assertEquals(true, res!!["ok"]?.boolOrNull())
        assertEquals(Triple("a3", "req-tests", "yes"), source.submitted.last())

        // Close always asks for confirmation first.
        tools.run("close", buildJsonObject { put("agent", "crew") }) { res = it }
        assertEquals(true, res!!["needs_confirmation"]?.boolOrNull())
        assertTrue(source.closed.isEmpty())
        tools.run("close", buildJsonObject { put("agent", "crew"); put("confirmed", true) }) { res = it }
        assertEquals(true, res!!["ok"]?.boolOrNull())
        assertEquals(listOf("a1"), source.closed)

        // Create resolves bare project name against recent folders and confirms skip_permissions.
        tools.run("create", buildJsonObject {
            put("agent", "claude")
            put("folder", "FullDNA")
            put("skip_permissions", true)
        }) { res = it }
        assertEquals(true, res!!["needs_confirmation"]?.boolOrNull())
        assertTrue(source.created.isEmpty())

        tools.run("create", buildJsonObject {
            put("agent", "claude")
            put("folder", "FullDNA")
            put("skip_permissions", true)
            put("confirmed", true)
        }) { res = it }
        assertEquals(true, res!!["ok"]?.boolOrNull())
        assertEquals("~/Work/FullDNA", res!!["folder"]?.stringOrNull())
        assertEquals(1, source.created.size)

        // Config tool reads & updates settings.
        tools.run("config", buildJsonObject {
            put("action", "set")
            put("target", "ios")
            put("key", "display.fontSize")
            put("value", "17")
        }) { res = it }
        assertEquals(true, res!!["ok"]?.boolOrNull())
        assertEquals(17, source.iosCfg["display"]!!.jsonObject["fontSize"]!!.intOrNull())

        // Focus changes focused agent.
        tools.run("focus", buildJsonObject { put("agent", "auneme") }) { res = it }
        assertEquals(true, res!!["ok"]?.boolOrNull())
        assertEquals("a2", source.focusedAgent)
    }

    @Test
    fun mentionsExpandToExactAgents() {
        val agents = listOf(
            VoiceAgent("1", "Crew", "Claude Code", "~/Work/crew", "omarchy", VoiceAgent.State.WORKING),
            VoiceAgent("2", "Crew iOS", "Codex", "~/Work/crew/ios", "mac", VoiceAgent.State.IDLE),
        )
        val expanded = VoiceSession.withMentions("Ask @Crew iOS to check tests and @Crew too", agents)
        assertTrue(expanded.contains("[crew] @Crew iOS is the agent Crew iOS (Codex, ~/Work/crew/ios, on mac)."))
        assertTrue(expanded.contains("[crew] @Crew is the agent Crew (Claude Code, ~/Work/crew, on omarchy)."))
    }

    private class FakeSocket : VoiceSocket {
        val sent = ArrayList<String>()
        var closed = false
        private var onMsg: ((ByteArray) -> Unit)? = null
        private var onClose: ((Int?, String?) -> Unit)? = null

        override fun open(onMessage: (ByteArray) -> Unit, onClose: (Int?, String?) -> Unit) {
            onMsg = onMessage
            this.onClose = onClose
        }

        override fun send(text: String) { sent.add(text) }
        override fun close() { closed = true }
        fun deliver(json: String) { onMsg?.invoke(json.toByteArray(StandardCharsets.UTF_8)) }
        fun drop(code: Int? = null, reason: String? = null) { onClose?.invoke(code, reason) }
    }

    private class FakeTextClient : VoiceTextClient {
        val bodies = ArrayList<JsonObject>()
        var lastOnEvent: ((JsonObject) -> Unit)? = null
        var lastOnComplete: ((Result<Unit>) -> Unit)? = null

        override fun stream(
            apiKey: String,
            body: JsonObject,
            onEvent: (JsonObject) -> Unit,
            onComplete: (Result<Unit>) -> Unit,
        ): () -> Unit {
            bodies.add(body)
            lastOnEvent = onEvent
            lastOnComplete = onComplete
            return {}
        }
    }

    @Test
    fun voiceSessionHandlesToolsAnnouncementsAndResumption() {
        val source = FakeSource()
        var now = 10_000L
        val tools = VoiceTools(source, nowMs = { now })
        val sockets = ArrayList<FakeSocket>()
        val scheduled = ArrayList<Pair<Long, () -> Unit>>()

        val session = VoiceSession(
            tools = tools,
            executor = null,
            nowMs = { now },
            scheduleAfter = { delay, block -> scheduled.add(delay to block) },
            makeSocket = { FakeSocket().also { sockets.add(it) } },
        )

        session.start(VoiceSession.Configuration(apiKey = "test-key", voice = "Puck", prompt = "You are Crew."))
        assertEquals(VoiceState.Connecting, session.state)
        assertEquals(1, sockets.size)

        sockets[0].deliver("""{"setupComplete":{}}""")
        assertEquals(VoiceState.Listening, session.state)

        // Tool call runs and sends toolResponse.
        sockets[0].deliver("""{"toolCall":{"functionCalls":[{"id":"c1","name":"list_agents","args":{}}]}}""")
        assertTrue(sockets[0].sent.last().contains("toolResponse"))
        assertTrue(sockets[0].sent.last().contains("auneme"))

        // Turn completes -> back to listening.
        sockets[0].deliver("""{"serverContent":{"outputTranscription":{"text":"Auneme needs you."},"turnComplete":true}}""")
        assertEquals(VoiceState.Listening, session.state)
        assertEquals("Auneme needs you.", session.transcript.last().text)

        // Agent finishes -> announcement waits until quiet, then delivers.
        now += 2_000L
        source.voiceAgents = source.voiceAgents.map {
            if (it.id == "a1") it.copy(state = VoiceAgent.State.DONE) else it
        }
        session.agentsChanged()
        assertTrue(sockets[0].sent.last().contains("[crew] crew is done"))

        // Resumption handle + goAway reconnects with handle.
        sockets[0].deliver("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"resume-42"}}""")
        sockets[0].deliver("""{"goAway":{}}""")
        assertEquals(2, sockets.size)
        assertTrue(sockets[1].sent.first().contains("resume-42"))

        // Bad key refusal before setup stops session without retrying.
        session.start(VoiceSession.Configuration(apiKey = "bad", voice = "Puck", prompt = "prompt"))
        sockets.last().drop(1008, "API key not valid")
        assertTrue(session.state is VoiceState.Error)
        assertFalse(session.isOn)
    }

    @Test
    fun typedStreamingModeAndThinVoiceBridge() {
        val source = FakeSource()
        val tools = VoiceTools(source)
        val textClient = FakeTextClient()
        val sockets = ArrayList<FakeSocket>()

        val session = VoiceSession(
            tools = tools,
            executor = null,
            scheduleAfter = { _, _ -> },
            textClient = textClient,
            makeSocket = { FakeSocket().also { sockets.add(it) } },
        )

        // Start in typed mode (voiceOn = false): no WebSocket opened.
        session.start(VoiceSession.Configuration(apiKey = "k", voice = "Puck", prompt = "prompt"), voiceOn = false)
        assertTrue(sockets.isEmpty())
        session.sendText("How is @crew?")
        assertEquals(1, textClient.bodies.size)
        textClient.lastOnEvent?.invoke(buildJsonObject {
            put("candidates", buildJsonArray {
                add(buildJsonObject {
                    put("content", buildJsonObject {
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", "Crew is working.") })
                        })
                    })
                })
            })
        })
        textClient.lastOnComplete?.invoke(Result.success(Unit))
        assertEquals("Crew is working.", session.transcript.last().text)

        // Pure-I/O bridged voice: Gemini Live has zero tools (STT-only), raw inputTranscription
        // forwards verbatim to headless Supervisor, and stateless TTS speaks the exact reply.
        val ttsClient = FakeTextClient()
        val bridgedSockets = ArrayList<FakeSocket>()
        val scheduled = ArrayList<() -> Unit>()
        var bridgeEnabled = true
        val bridged = VoiceSession(
            tools = tools,
            executor = null,
            scheduleAfter = { _, block -> scheduled.add(block) },
            textClient = textClient,
            ttsClient = ttsClient,
            makeSocket = { FakeSocket().also { bridgedSockets.add(it) } },
        )
        val asked = ArrayList<String>()
        val pendingReplies = ArrayList<(String) -> Unit>()
        val playedPcm = ArrayList<ByteArray>()
        bridged.useSupervisorBridge = { bridgeEnabled }
        bridged.onAskSupervisor = { msg, reply ->
            asked.add(msg)
            pendingReplies.add(reply)
        }
        bridged.onAudio = { playedPcm.add(it) }

        bridged.start(VoiceSession.Configuration(apiKey = "k", voice = "Puck", prompt = "prompt"), voiceOn = true)
        assertEquals(1, bridgedSockets.size)
        val setup = GeminiLive.json.parseToJsonElement(bridgedSockets[0].sent.first()) as JsonObject
        assertFalse((setup["setup"] as JsonObject).containsKey("tools"))
        assertFalse((setup["setup"] as JsonObject).containsKey("outputAudioTranscription"))
        bridgedSockets[0].deliver("""{"setupComplete":{}}""")

        // Spoken inputTranscription + ACTIVITY_END flushes verbatim to Supervisor.
        bridgedSockets[0].deliver("""{"serverContent":{"inputTranscription":{"text":"how is crew?"}}}""")
        bridgedSockets[0].deliver("""{"voiceActivity":{"type":"ACTIVITY_END"}}""")
        scheduled.removeLast().invoke()
        assertEquals(listOf("how is crew?"), asked)
        pendingReplies.removeFirst()("Crew is idle.")
        assertEquals(1, ttsClient.bodies.size)
        val ttsPrompt = ((ttsClient.bodies[0]["contents"] as JsonArray)[0] as JsonObject)["parts"] as JsonArray
        assertEquals("Crew is idle.", (ttsPrompt[0] as JsonObject)["text"]?.jsonPrimitive?.content)

        // Stray tool call is refused while bridged.
        bridgedSockets[0].deliver("""{"toolCall":{"functionCalls":[{"id":"bad1","name":"list_agents","args":{}}]}}""")
        assertTrue(bridgedSockets[0].sent.last().contains("error"))

        // Bridge flip reconnects with standalone declarations.
        bridgeEnabled = false
        bridged.tick()
        assertEquals(2, bridgedSockets.size)
        assertTrue(bridgedSockets[1].sent.first().contains("list_agents"))
    }

    @Test
    fun bridgedVoicePipelinesStreamingSentencesWithoutDuplication() {
        val source = FakeSource()
        val tools = VoiceTools(source)
        val ttsBodies = ArrayList<JsonObject>()
        var ttsCancelled = 0
        val ttsCompletes = ArrayList<(Result<Unit>) -> Unit>()
        val ttsClient = object : VoiceTextClient {
            override fun stream(
                apiKey: String,
                body: JsonObject,
                onEvent: (JsonObject) -> Unit,
                onComplete: (Result<Unit>) -> Unit,
            ): () -> Unit {
                ttsBodies.add(body)
                ttsCompletes.add(onComplete)
                return { ttsCancelled++ }
            }
        }
        val sockets = ArrayList<FakeSocket>()
        val bridged = VoiceSession(
            tools = tools,
            executor = null,
            scheduleAfter = { _, _ -> },
            ttsClient = ttsClient,
            makeSocket = { FakeSocket().also { sockets.add(it) } },
        )
        val streamUpdates = ArrayList<(String, Boolean) -> Unit>()
        var interruptions = 0
        bridged.onInterrupted = { interruptions++ }
        bridged.useSupervisorBridge = { true }
        bridged.onAskSupervisorStreaming = { _, update -> streamUpdates.add(update) }

        bridged.start(VoiceSession.Configuration(apiKey = "k", voice = "Puck", prompt = "prompt"), voiceOn = true)
        sockets.last().deliver("""{"setupComplete":{}}""")

        bridged.sendText("status of everything")
        assertEquals(1, streamUpdates.size)
        val update = streamUpdates.removeFirst()

        // Incomplete sentence does not fire TTS yet.
        update("Weight is still running", false)
        assertEquals(0, ttsBodies.size)

        // Sentence 1 completes while sentence 2 starts streaming -> TTS #1 fires immediately!
        update("Weight is still running tests. Peloton is", false)
        assertEquals(1, ttsBodies.size)
        val s1 = (((ttsBodies[0]["contents"] as JsonArray)[0] as JsonObject)["parts"] as JsonArray)[0] as JsonObject
        assertEquals("Weight is still running tests.", s1["text"]?.jsonPrimitive?.content)

        // Final update arrives while TTS #1 HTTP is still open -> queues sentence 2.
        update("Weight is still running tests. Peloton is also done.", true)
        assertEquals(1, ttsBodies.size)

        // TTS #1 finishes -> pipelines sentence 2 without interrupting playback.
        val interruptionsBeforeSecond = interruptions
        ttsCompletes[0](Result.success(Unit))
        assertEquals(2, ttsBodies.size)
        val s2 = (((ttsBodies[1]["contents"] as JsonArray)[0] as JsonObject)["parts"] as JsonArray)[0] as JsonObject
        assertEquals("Peloton is also done.", s2["text"]?.jsonPrimitive?.content)
        assertEquals(interruptionsBeforeSecond, interruptions)
        ttsCompletes[1](Result.success(Unit))

        // Barge-in mid-stream cancels active TTS and silences late chunks.
        bridged.sendText("another check")
        val aborted = streamUpdates.removeFirst()
        aborted("First sentence finished. More", false)
        assertEquals(3, ttsBodies.size)
        sockets.last().deliver("""{"voiceActivity":{"type":"ACTIVITY_START"}}""")
        assertEquals(1, ttsCancelled)
        aborted("First sentence finished. More text that must not speak.", true)
        assertEquals(3, ttsBodies.size)
    }
}
