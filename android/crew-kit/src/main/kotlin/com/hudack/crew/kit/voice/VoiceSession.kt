package com.hudack.crew.kit.voice

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.Executor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

/** WebSocket to Gemini Live. Callbacks may arrive on any thread; after [onClose], nothing more. */
interface VoiceSocket {
    fun open(onMessage: (ByteArray) -> Unit, onClose: (code: Int?, reason: String?) -> Unit)
    fun send(text: String)
    fun close()
}

/**
 * Fast streaming text client (Gemini `streamGenerateContent?alt=sse`) used for typed
 * Supervisor turns when voice is off and for stateless streaming TTS. Returns a cancel closure.
 */
interface VoiceTextClient {
    fun stream(
        apiKey: String,
        body: JsonObject,
        onEvent: (JsonObject) -> Unit,
        onComplete: (Result<Unit>) -> Unit,
    ): () -> Unit

    fun warmUp() {}
}

/** What the Supervisor / voice indicator shows. */
sealed class VoiceState {
    data object Off : VoiceState()
    data object Connecting : VoiceState()
    data object Listening : VoiceState()
    data object Speaking : VoiceState()
    data object Thinking : VoiceState()
    data class Error(val reason: String) : VoiceState()
}

/** A line of the transcript. */
data class VoiceLine(
    val id: Int,
    val role: Role,
    val text: String,
    /** More may be added (transcription arrives in pieces). */
    val open: Boolean = false,
    /** When it was said, in milliseconds since 1970. */
    val at: Double = round(System.currentTimeMillis().toDouble()),
    /** Its key in the Supervisor's stream, once it's there. */
    val key: String? = null,
) {
    enum class Role {
        YOU,
        SUPERVISOR,
        ACTION,
        NOTICE,
    }

    /** Its kind in the stream, the same as desktop & iOS. */
    val kind: String
        get() = when (role) {
            Role.YOU -> "you"
            Role.SUPERVISOR -> "crew"
            Role.ACTION -> "action"
            Role.NOTICE -> "note"
        }

    companion object {
        fun roleFromKind(kind: String): Role? = when (kind) {
            "you" -> Role.YOU
            "crew" -> Role.SUPERVISOR
            "action" -> Role.ACTION
            "note" -> Role.NOTICE
            else -> null
        }
    }
}

/**
 * The conversation with the Supervisor: Gemini Live voice (or thin voice bridge to the
 * headless Supervisor), streaming text mode with `@mentions`, tools, announcements, live
 * terminal screen awareness, and staying connected (resumption, goAway, backoff).
 *
 * Use on one executor (the main thread on Android); callbacks arrive there too.
 */
class VoiceSession(
    val tools: VoiceTools,
    private val executor: Executor? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val scheduleAfter: (delayMs: Long, block: () -> Unit) -> Unit,
    private val textClient: VoiceTextClient? = null,
    private val ttsClient: VoiceTextClient? = null,
    private val makeSocket: (apiKey: String) -> VoiceSocket,
) {
    data class Configuration(
        val apiKey: String,
        val voice: String,
        /** share/voice/prompt.md. */
        val prompt: String,
        /** Tool declarations from SPEC.md; null uses built-in copy. */
        val declarations: JsonArray? = null,
        /** BCP-47, e.g. "en-GB"; null follows the device locale. */
        val language: String? = null,
    )

    var state: VoiceState = VoiceState.Off
        private set
    private val _transcript = ArrayList<VoiceLine>()
    val transcript: List<VoiceLine> get() = _transcript.toList()
    var muted: Boolean = false
        private set
    var paused: Boolean = false
        private set
    /** Microphone and speaker are active. When false, typed replies stay silent in transcript. */
    var voiceOn: Boolean = true
        private set
    var panelOpen: Boolean = false
        private set

    var onState: ((VoiceState) -> Unit)? = null
    var onTranscript: (() -> Unit)? = null
    /** A finished conversation line for the shared Supervisor stream. */
    var onLine: ((VoiceLine) -> Unit)? = null
    /**
     * Thin voice bridge: when set (and [useSupervisorBridge] returns true), Gemini Live
     * acts as pure STT and forwards spoken requests into the shared stream; stateless TTS
     * speaks the Supervisor's reply.
     */
    var onAskSupervisor: ((message: String, reply: (String) -> Unit) -> Unit)? = null
    /**
     * Streaming variant: invoked with progressive `status == "streaming"` text (`isFinal == false`)
     * and once with the final reply (`isFinal == true`) so stateless TTS can pipeline
     * sentence-by-sentence while text is still streaming.
     */
    var onAskSupervisorStreaming: ((message: String, update: (text: String, isFinal: Boolean) -> Unit) -> Unit)? = null
    var useSupervisorBridge: (() -> Boolean)? = null
    /** 24 kHz mono s16le PCM to play, in order. */
    var onAudio: ((ByteArray) -> Unit)? = null
    /** The person talked over the supervisor: stop playing and flush queued audio. */
    var onInterrupted: (() -> Unit)? = null

    /** Diagnostics counters. */
    var audioSent: Int = 0
        private set
    var messagesReceived: Int = 0
        private set
    var heardPieces: Int = 0
        private set

    private val supervisorBridgeActive: Boolean
        get() = (onAskSupervisorStreaming != null || onAskSupervisor != null) && (useSupervisorBridge?.invoke() ?: true)

    private var configuration: Configuration? = null
    private var socket: VoiceSocket? = null
    private var generation = 0
    private var ready = false
    private var handle: String? = null
    private var usedHandle = false
    private var failures = 0
    private var cancelText: (() -> Unit)? = null
    private var textBusy = false
    private var textGen = 0
    private var textDepth = 0
    private val chatHistory = ArrayList<JsonObject>()
    private val turnModelParts = ArrayList<JsonObject>()

    private val pendingCalls = LinkedHashMap<String, String>()
    private var awaitingReplySinceMs: Long? = null
    private var modelTurn = false
    private var playing = false
    private var lastSpeechMs: Long = Long.MIN_VALUE / 4
    private var lastSupervisorMs: Long = Long.MIN_VALUE / 4
    private var retriedFresh = false
    private var announcements = AnnouncementQueue()
    private val outbox = ArrayList<String>()
    private var nextLine = 0
    private val lineIds = HashMap<String, Int>()
    private val noticedWaiting = HashSet<String>()
    private val dirtyScreens = LinkedHashMap<String, Long>()
    private val lastSentScreen = HashMap<String, String>()
    private val lastSilentAtMs = HashMap<String, Long>()
    private var silentSinceTurn = 0
    private var lastFocusedAgent: String? = null
    private var readingAnnouncement = false
    private var readingScreenUpdate = false
    // Bridged pure-I/O voice state: Gemini Live is strictly STT (VAD +
    // inputAudioTranscription with customVocabulary); the CLI Supervisor is the
    // only reasoning system; stateless TTS reads its exact reply aloud.
    private var sessionBridged = false
    private var bridgedWaiting = 0
    private var bridgedActivityEnded = false
    private var bridgedHeard = ""
    private var bridgedFlushScheduled = false
    private var bridgedFlushToken = 0
    private var cancelTts: (() -> Unit)? = null
    private val ttsQueue = ArrayDeque<String>()
    private var ttsSpokenPrefix = ""
    private var ttsSpokenLen = 0
    private var ttsTurnId = 0
    private var activeTtsTurn = 0
    private var abortedTtsTurn = 0
    private var ttsBusy = false
    private var ttsPlaying = false
    private var ttsGen = 0

    val isOn: Boolean get() = configuration != null
    val pendingAnnouncements: Int get() = announcements.items.size

    init {
        tools.onAction = { text -> append(VoiceLine.Role.ACTION, text, open = false) }
        tools.onActed = { id -> scheduleScreenUpdate(id, SCREEN_SETTLE_DELAY_MS) }
    }

    // Starting & stopping

    fun start(configuration: Configuration, voiceOn: Boolean = true) {
        stop()
        if (configuration.apiKey.trim().isEmpty()) {
            setState(VoiceState.Error("Add your Gemini API key in Settings."))
            return
        }
        this.configuration = configuration
        this.voiceOn = voiceOn
        failures = 0
        retriedFresh = false
        handle = null
        dirtyScreens.clear()
        lastSentScreen.clear()
        lastSilentAtMs.clear()
        silentSinceTurn = 0
        lastFocusedAgent = tools.source?.focusedAgent
        readingAnnouncement = false
        readingScreenUpdate = false
        tools.update()
        if (voiceOn || textClient == null) {
            connect()
        } else {
            updateState()
        }
    }

    fun stop() {
        configuration = null
        abortTextRequest()
        abortTtsRequest()
        chatHistory.clear()
        dropSocket()
        handle = null
        pendingCalls.clear()
        bridgedWaiting = 0
        cancelBridgedFlush()
        bridgedActivityEnded = false
        bridgedHeard = ""
        announcements = AnnouncementQueue()
        outbox.clear()
        dirtyScreens.clear()
        lastSentScreen.clear()
        lastSilentAtMs.clear()
        silentSinceTurn = 0
        lastFocusedAgent = null
        readingAnnouncement = false
        readingScreenUpdate = false
        voiceOn = false
        awaitingReplySinceMs = null
        modelTurn = false
        if (playing || state == VoiceState.Speaking) onInterrupted?.invoke()
        playing = false
        closeLines()
        setState(VoiceState.Off)
    }

    private fun dropSocket() {
        generation++
        ready = false
        bridgedWaiting = 0
        cancelBridgedFlush()
        bridgedActivityEnded = false
        bridgedHeard = ""
        socket?.close()
        socket = null
    }

    private fun connect() {
        val cfg = configuration ?: return
        dropSocket()
        val current = generation
        setState(VoiceState.Connecting)
        val s = makeSocket(cfg.apiKey)
        socket = s
        s.open(
            onMessage = { data -> onExecutor { received(data, current) } },
            onClose = { code, reason -> onExecutor { closed(code, reason, current) } },
        )
        usedHandle = handle != null
        val (langCode, langName) = cfg.language?.let { GeminiLive.languageForCode(it) } ?: GeminiLive.language()
        val instruction: String
        val declarations: JsonArray
        sessionBridged = supervisorBridgeActive
        if (sessionBridged) {
            // Pure STT input layer: Gemini Live provides VAD and customVocabulary
            // inputAudioTranscription only. It gets zero tools, never reasons, and
            // any audio/text it generates is ignored; stateless TTS speaks the
            // headless CLI Supervisor's exact reply.
            instruction = "You are a silent speech transcriber. Never answer, converse, or explain. End each turn immediately in silence."
            declarations = JsonArray(emptyList())
            ttsClient?.warmUp()
        } else {
            val sb = StringBuilder()
            sb.append(cfg.prompt)
            sb.append("\n\n").append(tools.roster())
            sb.append("\n\nNote: The roster above is only the initial snapshot when this voice session started. Call list_agents for current agent states unless a recent [crew] update just told you.")
            sb.append("\n\nAlways speak $langName ($langCode), and expect the person to speak it too.")
            if (handle == null) {
                val recent = recentTranscriptContext()
                if (recent.isNotEmpty()) {
                    sb.append("\n\nRecent conversation context:\n").append(recent)
                }
            }
            instruction = sb.toString()
            declarations = cfg.declarations ?: GeminiLive.toolDeclarations
        }
        send(
            GeminiLive.setup(
                instruction = instruction,
                voice = cfg.voice,
                vocabulary = tools.vocabulary(),
                handle = handle,
                declarations = declarations,
                language = langCode,
                outputTranscription = !sessionBridged,
            )
        )
    }

    private fun onExecutor(block: () -> Unit) {
        val exec = executor
        if (exec != null) exec.execute(block) else block()
    }

    private fun send(message: JsonObject) {
        socket?.send(message.toString())
    }

    private fun closed(code: Int?, reasonRaw: String?, gen: Int) {
        if (gen != generation || configuration == null) return
        val wasReady = ready
        dropSocket()
        pendingCalls.clear()
        awaitingReplySinceMs = null
        modelTurn = false
        readingAnnouncement = false
        readingScreenUpdate = false
        val reason = reasonRaw?.trim() ?: ""

        if (!wasReady) {
            val refusal = refusal(code, reason)
            if (refusal != null) {
                if (usedHandle && !retriedFresh) {
                    handle = null
                    lastSentScreen.clear()
                    retriedFresh = true
                    append(VoiceLine.Role.NOTICE, "Couldn't resume the conversation; starting a new one.", open = false)
                    connect()
                    return
                }
                append(VoiceLine.Role.NOTICE, refusal, open = false)
                configuration = null
                setState(VoiceState.Error(refusal))
                return
            }
        }

        failures++
        val delaySec = min(30.0, 2.0.pow(failures - 1))
        val note = if (reason.isEmpty()) {
            "Lost the connection. Trying again."
        } else {
            "Lost the connection ($reason). Trying again."
        }
        append(VoiceLine.Role.NOTICE, note, open = false)
        setState(VoiceState.Error("Reconnecting\u2026"))
        val current = generation
        scheduleAfter((delaySec * 1000).toLong()) {
            if (configuration != null && generation == current) {
                connect()
            }
        }
    }

    // Receiving

    private fun received(data: ByteArray, gen: Int) {
        if (gen != generation) return
        messagesReceived++
        val events = runCatching { GeminiLive.events(data) }.getOrNull() ?: return
        for (event in events) {
            if (gen != generation) return
            handle(event)
        }
    }

    private fun handle(event: GeminiLive.Event) {
        val bridged = sessionBridged || supervisorBridgeActive
        when (event) {
            GeminiLive.Event.SetupComplete -> {
                ready = true
                failures = 0
                retriedFresh = false
                if (!voiceOn || muted || paused) send(GeminiLive.AUDIO_STREAM_END)
                if (!bridged) {
                    if (outbox.isNotEmpty()) {
                        val queued = outbox.toList()
                        outbox.clear()
                        for (message in queued) {
                            send(GeminiLive.text(message))
                            awaitingReplySinceMs = nowMs()
                        }
                    }
                    if (voiceOn && !usedHandle) {
                        seedWaitingAnnouncements()
                    }
                    val focused = tools.source?.focusedAgent
                    if (!focused.isNullOrEmpty() && focused !in lastSentScreen) {
                        scheduleScreenUpdate(focused, 300L)
                    }
                } else {
                    outbox.clear()
                }
                updateState()
            }
            is GeminiLive.Event.Audio -> {
                if (bridged) {
                    scheduleBridgedFlushIfHeard()
                    return
                }
                lastSupervisorMs = nowMs()
                modelTurn = true
                awaitingReplySinceMs = null
                if (voiceOn) onAudio?.invoke(event.pcm)
                updateState()
            }
            is GeminiLive.Event.OutputTranscription -> {
                if (bridged) {
                    scheduleBridgedFlushIfHeard()
                    return
                }
                lastSupervisorMs = nowMs()
                modelTurn = true
                awaitingReplySinceMs = null
                append(VoiceLine.Role.SUPERVISOR, event.text, open = true)
                updateState()
            }
            GeminiLive.Event.VoiceActivityStart -> {
                if (bridged) {
                    bridgedActivityEnded = false
                    cancelBridgedFlush()
                    if (ttsBusy || ttsPlaying || ttsQueue.isNotEmpty() || activeTtsTurn > 0 || playing) {
                        abortTtsRequest()
                        if (playing || state == VoiceState.Speaking) onInterrupted?.invoke()
                        playing = false
                        updateState()
                    }
                    lastSpeechMs = nowMs()
                }
            }
            GeminiLive.Event.VoiceActivityEnd -> {
                if (bridged) {
                    bridgedActivityEnded = true
                    scheduleBridgedFlush(restart = true)
                }
            }
            is GeminiLive.Event.InputTranscription -> {
                lastSpeechMs = nowMs()
                silentSinceTurn = 0
                heardPieces++
                if (bridged) {
                    if (ttsBusy || ttsPlaying || ttsQueue.isNotEmpty() || activeTtsTurn > 0 || playing) {
                        abortTtsRequest()
                        if (playing || state == VoiceState.Speaking) onInterrupted?.invoke()
                        playing = false
                        updateState()
                    }
                    bridgedHeard += event.text
                    if (bridgedActivityEnded) {
                        scheduleBridgedFlush(restart = true)
                    }
                } else {
                    append(VoiceLine.Role.YOU, event.text, open = true)
                }
            }
            GeminiLive.Event.Interrupted -> {
                modelTurn = false
                if (bridged) {
                    abortTtsRequest()
                    playing = false
                }
                onInterrupted?.invoke()
                if (!bridged) closeLines()
                updateState()
            }
            GeminiLive.Event.GenerationComplete -> {}
            GeminiLive.Event.TurnComplete -> {
                modelTurn = false
                if (bridged) {
                    flushBridgedHeard()
                } else {
                    closeLines()
                }
                updateState()
            }
            is GeminiLive.Event.ToolCall -> {
                closeLines()
                for (call in event.calls) runCall(call)
            }
            is GeminiLive.Event.ToolCallCancellation -> {
                for (id in event.ids) pendingCalls.remove(id)
                updateState()
            }
            is GeminiLive.Event.ResumptionHandle -> {
                handle = event.handle
            }
            GeminiLive.Event.GoAway -> {
                if (configuration != null) connect()
            }
            is GeminiLive.Event.Error -> {
                append(VoiceLine.Role.NOTICE, event.message, open = false)
            }
        }
    }

    private fun runCall(call: GeminiLive.FunctionCall) {
        pendingCalls[call.id] = call.name
        updateState()
        val current = generation
        val finish: (JsonObject) -> Unit = { response ->
            if (current == generation && pendingCalls.remove(call.id) != null) {
                send(GeminiLive.toolResponse(call.id, call.name, response))
                awaitingReplySinceMs = nowMs()
                updateState()
            }
        }
        if (sessionBridged || supervisorBridgeActive) {
            finish(buildJsonObject { put("error", "Tools are disabled in bridged voice mode.") })
            return
        }
        tools.run(call.name, call.args, finish)
    }

    // Audio, voice toggle & typed text

    fun sendAudio(pcm: ByteArray) {
        if (!ready || !voiceOn || muted || paused || pcm.isEmpty()) return
        audioSent++
        send(GeminiLive.audio(pcm))
    }

    /** Toggles voice (mic + speaker) on the active conversation without closing the session. */
    fun setVoiceOn(on: Boolean) {
        if (on == voiceOn) return
        voiceOn = on
        if (on) {
            abortTextRequest()
            if (supervisorBridgeActive) {
                ttsClient?.warmUp()
            }
            if (socket == null && configuration != null) {
                connect()
            }
        } else {
            abortTtsRequest()
            cancelBridgedFlush()
            bridgedActivityEnded = false
            bridgedHeard = ""
            if (playing || state == VoiceState.Speaking) onInterrupted?.invoke()
            playing = false
            if (ready) send(GeminiLive.AUDIO_STREAM_END)
            syncChatHistoryFromTranscript()
        }
        updateState()
    }

    /**
     * Sends a typed message to the supervisor, expanding `@mentions` and attaching the
     * current screen tail when changed. Uses the fast streaming text client when voice is
     * off (if configured), otherwise sends over the active Live session.
     */
    fun sendText(typed: String) {
        val text = typed.trim()
        if (text.isEmpty()) return
        silentSinceTurn = 0
        val allAgents = tools.source?.voiceAgents ?: emptyList()
        val (baseMessage, mentionedIds) = resolveMentions(text, allAgents)
        if (supervisorBridgeActive) {
            if (!voiceOn) {
                val askStream = onAskSupervisorStreaming
                if (askStream != null) {
                    askStream(baseMessage) { _, _ -> }
                } else {
                    onAskSupervisor?.invoke(baseMessage) { _ -> }
                }
                return
            }
            forwardToSupervisor(baseMessage)
            return
        }
        append(VoiceLine.Role.YOU, text, open = false)
        val target = when {
            mentionedIds.isNotEmpty() -> allAgents.firstOrNull { it.id == mentionedIds.first() }
            tools.source?.focusedAgent != null -> allAgents.firstOrNull { it.id == tools.source?.focusedAgent }
            else -> null
        }

        val useFastText = !voiceOn && textClient != null
        val dispatch: (String) -> Unit = { message ->
            if (isOn) {
                if (useFastText) {
                    sendTextHttp(message)
                } else if (ready) {
                    send(GeminiLive.text(message))
                    awaitingReplySinceMs = nowMs()
                    updateState()
                } else {
                    outbox.add(message)
                }
            }
        }

        val src = tools.source
        if (target == null || src == null) {
            dispatch(baseMessage)
            return
        }
        val current = generation
        var fired = false
        val finish: (List<String>?) -> Unit = { lines ->
            if (!fired) {
                fired = true
                if (isOn && generation == current) {
                    var message = baseMessage
                    val tail = VoiceTools.lastLines(lines ?: emptyList(), 30)
                    if (tail.isNotEmpty() && tail != lastSentScreen[target.id]) {
                        lastSentScreen[target.id] = tail
                        dirtyScreens.remove(target.id)
                        lastSilentAtMs.remove(target.id)
                        message += "\n\n[crew] Current screen of ${target.name} (on ${target.computer}):\n$tail"
                    }
                    dispatch(message)
                }
            }
        }
        scheduleAfter(SCREEN_ATTACH_TIMEOUT_MS) { finish(null) }
        src.readScreen(target.id, finish)
    }

    private fun abortTextRequest() {
        textGen++
        textBusy = false
        turnModelParts.clear()
        val cancel = cancelText
        cancelText = null
        cancel?.invoke()
    }

    private fun syncChatHistoryFromTranscript() {
        val seeded = ArrayList<JsonObject>()
        for (line in _transcript.takeLast(12)) {
            val text = line.text.trim()
            if (text.isEmpty()) continue
            val role = when (line.role) {
                VoiceLine.Role.YOU -> "user"
                VoiceLine.Role.SUPERVISOR -> "model"
                VoiceLine.Role.ACTION, VoiceLine.Role.NOTICE -> continue
            }
            if (seeded.isEmpty() && role != "user") continue
            seeded.add(buildJsonObject {
                put("role", role)
                put("parts", buildJsonArray { add(buildJsonObject { put("text", text) }) })
            })
        }
        if (seeded.isNotEmpty()) {
            chatHistory.clear()
            chatHistory.addAll(seeded)
        }
    }

    private fun recentTranscriptContext(): String =
        _transcript.takeLast(8).mapNotNull { line ->
            val text = line.text.trim()
            if (text.isEmpty()) return@mapNotNull null
            when (line.role) {
                VoiceLine.Role.YOU -> "User: $text"
                VoiceLine.Role.SUPERVISOR -> "Supervisor: $text"
                VoiceLine.Role.ACTION, VoiceLine.Role.NOTICE -> null
            }
        }.joinToString("\n")

    private fun sendTextHttp(message: String) {
        val cfg = configuration ?: return
        if (textClient == null) return
        abortTextRequest()
        if (socket != null && !voiceOn) {
            dropSocket()
            handle = null
        }
        chatHistory.add(buildJsonObject {
            put("role", "user")
            put("parts", buildJsonArray { add(buildJsonObject { put("text", message) }) })
        })
        if (chatHistory.size > 24) {
            chatHistory.subList(0, chatHistory.size - 24).clear()
        }
        while (chatHistory.isNotEmpty()) {
            val first = chatHistory.first()
            val parts = first["parts"] as? JsonArray
            val firstPart = parts?.firstOrNull() as? JsonObject
            val isFuncResp = firstPart?.get("functionResponse") != null && firstPart["functionResponse"] != JsonNull
            if (first["role"].stringOrNull() == "user" && !isFuncResp) break
            chatHistory.removeAt(0)
        }
        textBusy = true
        textDepth = 0
        updateState()
        startTextRequest(textGen, cfg)
    }

    private fun startTextRequest(gen: Int, cfg: Configuration) {
        if (gen != textGen || textClient == null) return
        val (langCode, langName) = cfg.language?.let { GeminiLive.languageForCode(it) } ?: GeminiLive.language()
        val allAgents = tools.source?.voiceAgents ?: emptyList()
        val pendingBlock = buildString {
            for (agent in allAgents) {
                val req = (agent.observation as? JsonObject)?.get("request")
                if (agent.state == VoiceAgent.State.NEEDS_YOU && req != null && req != JsonNull) {
                    append("\n[crew] Pending request for ${agent.name}: $req")
                }
            }
        }
        val instruction = cfg.prompt + "\n\n" + tools.roster() +
            "\n\nNote: The roster above is a live, authoritative snapshot captured right now for this turn (superseding earlier turns in this chat).$pendingBlock" +
            "\n\nAlways reply in $langName ($langCode)."
        val decls = GeminiLive.textDeclarations(cfg.declarations ?: GeminiLive.toolDeclarations)
        val body = buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray { add(buildJsonObject { put("text", instruction) }) })
            })
            put("tools", buildJsonArray {
                add(buildJsonObject { put("functionDeclarations", decls) })
            })
            put("contents", JsonArray(chatHistory.toList()))
            put("generationConfig", buildJsonObject {
                put("thinkingConfig", buildJsonObject { put("thinkingLevel", "MINIMAL") })
            })
        }
        turnModelParts.clear()
        cancelText = textClient.stream(
            apiKey = cfg.apiKey,
            body = body,
            onEvent = { event ->
                onExecutor {
                    if (textGen == gen) handleTextEvent(event)
                }
            },
            onComplete = { result ->
                onExecutor {
                    if (textGen == gen) {
                        cancelText = null
                        handleTextComplete(result, gen, cfg)
                    }
                }
            },
        )
    }

    private fun handleTextEvent(event: JsonObject) {
        val candidates = event["candidates"] as? JsonArray ?: return
        val content = (candidates.firstOrNull() as? JsonObject)?.get("content") as? JsonObject ?: return
        val parts = content["parts"] as? JsonArray ?: return
        for (el in parts) {
            val part = el as? JsonObject ?: continue
            val isThought = part["thought"].boolOrNull() == true
            val text = part["text"].stringOrNull()
            if (text != null && !isThought) {
                if (text.isNotEmpty()) append(VoiceLine.Role.SUPERVISOR, text, open = true)
                val hasThoughtSig = part["thoughtSignature"] != null && part["thoughtSignature"] != JsonNull
                val last = turnModelParts.lastOrNull()
                val prevText = last?.get("text").stringOrNull()
                val prevIsThought = last?.get("thought").boolOrNull() == true
                val prevHasSig = last?.get("thoughtSignature") != null && last["thoughtSignature"] != JsonNull
                if (!hasThoughtSig && last != null && prevText != null && !prevIsThought && !prevHasSig) {
                    turnModelParts[turnModelParts.lastIndex] = buildJsonObject { put("text", prevText + text) }
                    continue
                }
            }
            turnModelParts.add(part)
        }
    }

    private fun handleTextComplete(result: Result<Unit>, gen: Int, cfg: Configuration) {
        result.onFailure { err ->
            textBusy = false
            closeLines()
            setState(VoiceState.Error(err.message ?: err.toString()))
            return
        }
        if (turnModelParts.isNotEmpty()) {
            chatHistory.add(buildJsonObject {
                put("role", "model")
                put("parts", JsonArray(turnModelParts.toList()))
            })
        }
        val calls = turnModelParts.mapNotNull { part -> part["functionCall"] as? JsonObject }
        if (calls.isEmpty() || textDepth >= 6) {
            textBusy = false
            closeLines()
            updateState()
            if (!voiceOn && socket == null && textClient != null && !announcements.isEmpty &&
                (panelOpen || chatHistory.isNotEmpty())
            ) {
                deliverTyped()
            }
            return
        }
        textDepth++
        val responses = arrayOfNulls<JsonObject>(calls.size)
        var remaining = calls.size
        for ((index, fc) in calls.withIndex()) {
            val name = fc["name"].stringOrNull() ?: ""
            val args = fc["args"] as? JsonObject ?: JsonObject(emptyMap())
            val callId = fc["id"].stringOrNull()
            tools.run(name, args) { response ->
                onExecutor {
                    if (textGen != gen) return@onExecutor
                    val fr = buildJsonObject {
                        put("name", name)
                        put("response", response)
                        if (!callId.isNullOrEmpty()) put("id", callId)
                    }
                    responses[index] = buildJsonObject { put("functionResponse", fr) }
                    remaining--
                    if (remaining == 0) {
                        chatHistory.add(buildJsonObject {
                            put("role", "user")
                            put("parts", JsonArray(responses.filterNotNull()))
                        })
                        startTextRequest(gen, cfg)
                    }
                }
            }
        }
    }

    fun setMuted(muted: Boolean) {
        if (muted == this.muted) return
        this.muted = muted
        if (muted && ready && !paused) send(GeminiLive.AUDIO_STREAM_END)
        updateState()
    }

    fun setPaused(paused: Boolean) {
        if (paused == this.paused) return
        this.paused = paused
        if (paused) {
            abortTtsRequest()
            if (ready && !muted) send(GeminiLive.AUDIO_STREAM_END)
            onInterrupted?.invoke()
            playing = false
        }
        updateState()
    }

    fun playbackChanged(playing: Boolean) {
        if (playing == this.playing) return
        this.playing = playing
        lastSupervisorMs = nowMs()
        updateState()
    }

    fun heardSpeech() {
        lastSpeechMs = nowMs()
    }

    // Agents & announcements

    fun setPanelOpen(open: Boolean) {
        if (open == panelOpen) return
        panelOpen = open
        if (open && !voiceOn) {
            noticeAlreadyWaiting()
        }
    }

    private fun noticeAlreadyWaiting() {
        if (supervisorBridgeActive) return
        val all = tools.source?.voiceAgents ?: emptyList()
        for (agent in all) {
            if (agent.state == VoiceAgent.State.NEEDS_YOU && noticedWaiting.add(agent.id)) {
                val name = tools.spokenName(agent, all)
                val question = agent.questionText
                append(
                    VoiceLine.Role.NOTICE,
                    if (question.isEmpty()) "$name needs you" else "$name needs you: $question",
                    open = false,
                )
            }
        }
    }

    private fun seedWaitingAnnouncements() {
        val all = tools.source?.voiceAgents ?: emptyList()
        for (agent in all) {
            if (agent.state == VoiceAgent.State.NEEDS_YOU) {
                val name = tools.spokenName(agent, all)
                val question = agent.questionText
                announcements.add(
                    Announcement(
                        id = agent.id,
                        reason = Announcement.Reason.NEEDS_YOU,
                        text = if (question.isEmpty()) "$name needs you" else "$name needs you: $question",
                    )
                )
            }
        }
    }

    fun agentsChanged() {
        val all = tools.source?.voiceAgents ?: emptyList()
        for (agent in all) {
            if (agent.state != VoiceAgent.State.NEEDS_YOU) noticedWaiting.remove(agent.id)
        }
        if (!isOn) return
        syncBridgeMode()
        if (supervisorBridgeActive) {
            announcements.takeItems { false }
            return
        }
        for (a in tools.update()) announcements.add(a)
        if (!voiceOn && textClient != null && socket == null) {
            if (!panelOpen && chatHistory.isEmpty()) {
                announcements.takeItems { false }
                return
            }
            if (!textBusy && !readingAnnouncement) {
                deliverTyped()
            }
            return
        }
        focusChanged()
        deliver()
    }

    private fun deliverTyped() {
        if (supervisorBridgeActive) {
            announcements.takeItems { false }
            return
        }
        if (textBusy || readingAnnouncement || announcements.isEmpty) return
        val ordered = announcements.takeItems(tools::stillTrue)
        if (ordered.isEmpty()) return
        val baseText = ordered.joinToString("\n") { "[crew] ${it.text}" }
        append(VoiceLine.Role.NOTICE, ordered.joinToString("\n") { it.text }, open = false)
        for (item in ordered) {
            if (item.reason == Announcement.Reason.NEEDS_YOU) noticedWaiting.add(item.id)
        }
        val src = tools.source ?: return
        if (textClient == null) return

        val targets = ArrayList<Pair<String, VoiceAgent?>>()
        val seen = HashSet<String>()
        for (item in ordered) {
            if (seen.add(item.id) && targets.size < 4) {
                targets.add(item.id to src.voiceAgents.firstOrNull { it.id == item.id })
            }
        }
        if (targets.isEmpty()) return

        readingAnnouncement = true
        val current = generation
        val screens = arrayOfNulls<List<String>>(targets.size)
        var remaining = targets.size
        var fired = false
        val finish: () -> Unit = {
            if (!fired) {
                fired = true
                readingAnnouncement = false
                if (isOn && !voiceOn && !textBusy && generation == current) {
                    val sb = StringBuilder(baseText)
                    for ((index, pair) in targets.withIndex()) {
                        val (id, agent) = pair
                        val req = (agent?.observation as? JsonObject)?.get("request")
                        if (agent != null && agent.state == VoiceAgent.State.NEEDS_YOU && req != null && req != JsonNull) {
                            sb.append("\n[crew] Pending request for ${agent.name}: $req")
                        }
                        val tail = VoiceTools.lastLines(screens[index] ?: emptyList(), 30)
                        if (tail.isNotEmpty()) {
                            lastSentScreen[id] = tail
                            val label = agent?.name?.takeIf { it.isNotEmpty() } ?: id
                            val wherePart = agent?.computer?.takeIf { it.isNotEmpty() }?.let { " (on $it)" } ?: ""
                            sb.append("\n\n[crew] Current screen of $label$wherePart:\n$tail")
                        }
                    }
                    sendTextHttp(sb.toString())
                }
            }
        }
        scheduleAfter(SCREEN_ATTACH_TIMEOUT_MS, finish)
        for ((index, pair) in targets.withIndex()) {
            src.readScreen(pair.first) { lines ->
                if (!fired) {
                    screens[index] = lines
                    remaining--
                    if (remaining == 0) finish()
                }
            }
        }
    }

    fun screenChanged(id: String) {
        if (!isOn || id.isEmpty() || supervisorBridgeActive) return
        if (id == tools.source?.focusedAgent || id == tools.lastActedOn) {
            scheduleScreenUpdate(id, SCREEN_SETTLE_DELAY_MS)
        }
    }

    fun focusChanged() {
        if (!isOn || supervisorBridgeActive) return
        val focused = tools.source?.focusedAgent
        if (focused == lastFocusedAgent) return
        lastFocusedAgent = focused
        if (!focused.isNullOrEmpty()) {
            lastSilentAtMs.remove(focused)
            silentSinceTurn = 0
            scheduleScreenUpdate(focused, 300L)
        }
    }

    private fun scheduleScreenUpdate(id: String, delayMs: Long) {
        if (!isOn || id.isEmpty()) return
        dirtyScreens[id] = nowMs() + delayMs
    }

    fun tick() {
        syncBridgeMode()
        val since = awaitingReplySinceMs
        if (since != null && pendingCalls.isEmpty() && bridgedWaiting == 0 && !ttsBusy &&
            nowMs() - since > REPLY_TIMEOUT_MS
        ) {
            awaitingReplySinceMs = null
            updateState()
        }
        deliver()
        flushScreenUpdates()
    }

    private fun syncBridgeMode() {
        if (!isOn || socket == null || !ready || pendingCalls.isNotEmpty() || bridgedWaiting > 0) return
        if (sessionBridged == supervisorBridgeActive) return
        abortTtsRequest()
        handle = null
        lastSentScreen.clear()
        if (playing || state == VoiceState.Speaking) onInterrupted?.invoke()
        playing = false
        connect()
    }

    private fun cancelBridgedFlush() {
        bridgedFlushScheduled = false
        bridgedFlushToken++
    }

    private fun scheduleBridgedFlush(restart: Boolean) {
        if (!restart && bridgedFlushScheduled) return
        bridgedFlushScheduled = true
        bridgedFlushToken++
        val token = bridgedFlushToken
        val delayMs = if (bridgedHeard.trim().isEmpty()) BRIDGED_SETTLE_DELAY_MS else BRIDGED_SETTLE_FAST_DELAY_MS
        scheduleAfter(delayMs) {
            if (bridgedFlushToken == token) {
                flushBridgedHeard()
            }
        }
    }

    private fun scheduleBridgedFlushIfHeard() {
        if (bridgedHeard.trim().isEmpty()) return
        scheduleBridgedFlush(restart = false)
    }

    private fun flushBridgedHeard() {
        cancelBridgedFlush()
        bridgedActivityEnded = false
        val heard = bridgedHeard.trim()
        bridgedHeard = ""
        if (heard.isEmpty() || !supervisorBridgeActive) return
        forwardToSupervisor(heard)
    }

    private fun forwardToSupervisor(message: String) {
        val clean = message.trim()
        if (clean.isEmpty() || !supervisorBridgeActive) return
        ttsClient?.warmUp()
        val current = generation
        ttsTurnId++
        val turnId = ttsTurnId
        bridgedWaiting++
        updateState()
        val onUpdate: (String, Boolean) -> Unit = { text, isFinal ->
            onExecutor {
                if (generation != current) return@onExecutor
                if (isFinal && bridgedWaiting > 0) bridgedWaiting--
                if (!isOn || !voiceOn || !supervisorBridgeActive) {
                    updateState()
                    return@onExecutor
                }
                handleSupervisorUpdate(turnId, text, isFinal)
            }
        }
        val askStream = onAskSupervisorStreaming
        if (askStream != null) {
            askStream(clean, onUpdate)
        } else {
            onAskSupervisor?.invoke(clean) { reply -> onUpdate(reply, true) }
        }
    }

    private fun handleSupervisorUpdate(turnId: Int, text: String, isFinal: Boolean) {
        if (turnId == abortedTtsTurn) return
        if (text.trim().isEmpty()) {
            updateState()
            return
        }
        if (turnId != activeTtsTurn) {
            abortTtsRequest()
            if (playing || state == VoiceState.Speaking) onInterrupted?.invoke()
            playing = false
            activeTtsTurn = turnId
            ttsSpokenLen = 0
            ttsSpokenPrefix = ""
        } else if (ttsSpokenPrefix.isNotEmpty() && !text.startsWith(ttsSpokenPrefix)) {
            abortTtsRequest()
            if (playing || state == VoiceState.Speaking) onInterrupted?.invoke()
            playing = false
            activeTtsTurn = turnId
            ttsSpokenLen = 0
            ttsSpokenPrefix = ""
        }
        val (chunks, nextConsumed) = takeSpeakableSentences(text, ttsSpokenLen, isFinal)
        ttsSpokenLen = nextConsumed
        ttsSpokenPrefix = text.take(ttsSpokenLen)
        ttsQueue.addAll(chunks)
        if (!ttsBusy && ttsQueue.isNotEmpty()) {
            pumpTtsQueue()
        } else {
            updateState()
        }
    }

    private fun abortTtsRequest() {
        ttsGen++
        if (activeTtsTurn > 0) abortedTtsTurn = activeTtsTurn
        activeTtsTurn = 0
        ttsBusy = false
        ttsPlaying = false
        ttsQueue.clear()
        ttsSpokenLen = 0
        ttsSpokenPrefix = ""
        val cancel = cancelTts
        cancelTts = null
        cancel?.invoke()
    }

    private fun pumpTtsQueue() {
        if (ttsBusy || ttsQueue.isEmpty()) {
            updateState()
            return
        }
        val cfg = configuration
        val client = ttsClient
        if (!isOn || !voiceOn || paused || cfg == null || client == null) {
            ttsQueue.clear()
            updateState()
            return
        }
        val clean = ttsQueue.removeFirst().trim()
        if (clean.isEmpty()) {
            pumpTtsQueue()
            return
        }
        ttsGen++
        val gen = ttsGen
        ttsBusy = true
        updateState()
        val body = GeminiLive.ttsBody(clean, cfg.voice)
        cancelTts = client.stream(
            apiKey = cfg.apiKey,
            body = body,
            onEvent = { event ->
                onExecutor {
                    if (ttsGen == gen) handleTtsEvent(event)
                }
            },
            onComplete = { result ->
                onExecutor {
                    if (ttsGen != gen) return@onExecutor
                    cancelTts = null
                    ttsBusy = false
                    result.onFailure { err ->
                        ttsQueue.clear()
                        ttsPlaying = false
                        val msg = err.message ?: err.toString()
                        if (msg.lowercase().contains("api key")) {
                            configuration = null
                            setState(VoiceState.Error(msg))
                            return@onExecutor
                        }
                        append(VoiceLine.Role.NOTICE, "Couldn't speak reply: $msg", open = false)
                        updateState()
                        return@onExecutor
                    }
                    if (ttsQueue.isNotEmpty()) {
                        pumpTtsQueue()
                        return@onExecutor
                    }
                    ttsPlaying = false
                    updateState()
                }
            },
        )
    }

    private fun handleTtsEvent(event: JsonObject) {
        val candidates = event["candidates"] as? JsonArray ?: return
        val content = (candidates.firstOrNull() as? JsonObject)?.get("content") as? JsonObject ?: return
        val parts = content["parts"] as? JsonArray ?: return
        for (el in parts) {
            val inline = (el as? JsonObject)?.get("inlineData") as? JsonObject ?: continue
            val mime = inline["mimeType"].stringOrNull() ?: continue
            val b64 = inline["data"].stringOrNull() ?: continue
            val raw = runCatching { java.util.Base64.getDecoder().decode(b64) }.getOrNull() ?: continue
            val pcm = GeminiLive.extractPCM(mime, raw) ?: continue
            if (pcm.isEmpty()) continue
            lastSupervisorMs = nowMs()
            ttsPlaying = true
            if (voiceOn && !paused) onAudio?.invoke(pcm)
            updateState()
        }
    }

    private val canAnnounce: Boolean
        get() {
            val now = nowMs()
            return ready && !paused && !playing && !modelTurn && pendingCalls.isEmpty() &&
                awaitingReplySinceMs == null &&
                now - lastSpeechMs >= QUIET_BEFORE_ANNOUNCING_MS &&
                now - lastSupervisorMs >= QUIET_AFTER_SUPERVISOR_MS
        }

    private fun deliver() {
        if (supervisorBridgeActive) {
            announcements.takeItems { false }
            return
        }
        if (announcements.isEmpty || !canAnnounce || readingAnnouncement) return
        val ordered = announcements.takeItems(tools::stillTrue)
        if (ordered.isEmpty()) return
        val baseText = ordered.joinToString("\n") { "[crew] ${it.text}" }
        append(VoiceLine.Role.NOTICE, ordered.joinToString("\n") { it.text }, open = false)

        val src = tools.source
        if (src == null) {
            send(GeminiLive.text(baseText))
            awaitingReplySinceMs = nowMs()
            updateState()
            return
        }
        val targets = ArrayList<Pair<String, VoiceAgent?>>()
        val seen = HashSet<String>()
        for (item in ordered) {
            if (seen.add(item.id) && targets.size < 4) {
                targets.add(item.id to src.voiceAgents.firstOrNull { it.id == item.id })
            }
        }
        if (targets.isEmpty()) {
            send(GeminiLive.text(baseText))
            awaitingReplySinceMs = nowMs()
            updateState()
            return
        }
        readingAnnouncement = true
        val current = generation
        val screens = arrayOfNulls<List<String>>(targets.size)
        var remaining = targets.size
        for ((index, pair) in targets.withIndex()) {
            src.readScreen(pair.first) { lines ->
                screens[index] = lines
                remaining--
                if (remaining > 0) return@readScreen
                readingAnnouncement = false
                if (!ready || generation != current) return@readScreen
                val sb = StringBuilder(baseText)
                for ((i, t) in targets.withIndex()) {
                    val (tid, agent) = t
                    val req = (agent?.observation as? JsonObject)?.get("request")
                    if (agent != null && agent.state == VoiceAgent.State.NEEDS_YOU && req != null && req != JsonNull) {
                        sb.append("\n[crew] Pending request for ${agent.name}: $req")
                    }
                    val tail = VoiceTools.lastLines(screens[i] ?: emptyList(), 30)
                    if (tail.isNotEmpty()) {
                        lastSentScreen[tid] = tail
                        dirtyScreens.remove(tid)
                        val label = agent?.name?.takeIf { it.isNotEmpty() } ?: tid
                        val wherePart = agent?.computer?.takeIf { it.isNotEmpty() }?.let { " (on $it)" } ?: ""
                        sb.append("\n\n[crew] Current screen of $label$wherePart:\n$tail")
                    }
                }
                send(GeminiLive.text(sb.toString()))
                awaitingReplySinceMs = nowMs()
                updateState()
            }
        }
    }

    private fun flushScreenUpdates() {
        if (supervisorBridgeActive) {
            dirtyScreens.clear()
            return
        }
        if (!ready || paused || playing || modelTurn || pendingCalls.isNotEmpty() ||
            awaitingReplySinceMs != null || readingAnnouncement || readingScreenUpdate || dirtyScreens.isEmpty()
        ) return
        if (silentSinceTurn >= 3) return
        val currentTime = nowMs()
        val readyId = dirtyScreens.entries.firstOrNull { (id, due) ->
            if (due > currentTime) return@firstOrNull false
            val last = lastSilentAtMs[id]
            last == null || currentTime - last >= SILENT_SCREEN_COOLDOWN_MS
        }?.key ?: return
        dirtyScreens.remove(readyId)
        val src = tools.source ?: return
        val target = src.voiceAgents.firstOrNull { it.id == readyId } ?: return
        readingScreenUpdate = true
        val current = generation
        src.readScreen(readyId) { lines ->
            readingScreenUpdate = false
            if (!ready || generation != current) return@readScreen
            var tail = VoiceTools.lastLines(lines ?: emptyList(), 15)
            if (tail.length > 1200) tail = tail.takeLast(1200)
            if (tail.isEmpty() || tail == lastSentScreen[target.id]) return@readScreen
            lastSentScreen[target.id] = tail
            lastSilentAtMs[target.id] = nowMs()
            silentSinceTurn++
            send(GeminiLive.context("[crew] Screen update for ${target.name} (on ${target.computer}):\n$tail"))
        }
    }

    // State & transcript

    private fun updateState() {
        if (configuration == null) return
        if (textBusy) {
            setState(VoiceState.Thinking)
            return
        }
        if (socket == null) {
            setState(VoiceState.Off)
            return
        }
        val next = when {
            !ready -> VoiceState.Connecting
            playing || ttsPlaying -> VoiceState.Speaking
            pendingCalls.isNotEmpty() || bridgedWaiting > 0 || ttsBusy || ttsQueue.isNotEmpty() ||
                awaitingReplySinceMs != null || modelTurn -> VoiceState.Thinking
            else -> VoiceState.Listening
        }
        setState(next)
    }

    private fun setState(newState: VoiceState) {
        if (newState == state) return
        state = newState
        onState?.invoke(newState)
    }

    private fun append(role: VoiceLine.Role, text: String, open: Boolean) {
        val finished = ArrayList<VoiceLine>()
        val last = _transcript.lastOrNull()
        if (open && last != null && last.open && last.role == role) {
            _transcript[_transcript.lastIndex] = last.copy(text = last.text + text)
        } else {
            if (last != null && last.open) {
                val closedLine = last.copy(open = false)
                _transcript[_transcript.lastIndex] = closedLine
                finished.add(closedLine)
            }
            val cleaned = if (open) text.dropWhile { it == ' ' } else text
            val line = VoiceLine(
                id = nextLine++,
                role = role,
                text = cleaned,
                open = open,
                at = round(nowMs().toDouble()),
            )
            _transcript.add(line)
            if (_transcript.size > 500) {
                _transcript.subList(0, _transcript.size - 500).clear()
            }
            if (!open) finished.add(line)
        }
        onTranscript?.invoke()
        finishLines(finished)
    }

    private fun closeLines() {
        val last = _transcript.lastOrNull()
        if (last != null && last.open) {
            val closedLine = last.copy(open = false)
            _transcript[_transcript.lastIndex] = closedLine
            onTranscript?.invoke()
            finishLines(listOf(closedLine))
        }
    }

    private fun finishLines(lines: List<VoiceLine>) {
        for (line in lines) {
            if (line.role != VoiceLine.Role.NOTICE && line.key == null && line.text.trim().isNotEmpty()) {
                onLine?.invoke(line)
            }
        }
    }

    fun clearTranscript() {
        _transcript.clear()
        onTranscript?.invoke()
    }

    /**
     * Adopts the conversation from the Supervisor's shared stream, keeping any still-open
     * local transcription and recent local notices at the end.
     */
    fun adoptTranscript(entries: List<JsonObject>) {
        val lines = ArrayList<VoiceLine>()
        for (entry in entries) {
            val kind = entry["kind"].stringOrNull() ?: continue
            val role = VoiceLine.roleFromKind(kind) ?: continue
            val key = entry["key"].stringOrNull() ?: continue
            val id = lineIds.getOrPut(key) { nextLine++ }
            val at = entry["at"]?.doubleOrNull() ?: round(nowMs().toDouble())
            lines.add(
                VoiceLine(
                    id = id,
                    role = role,
                    text = entry["text"].stringOrNull() ?: "",
                    open = false,
                    at = at,
                    key = key,
                )
            )
        }
        val newest = lines.lastOrNull()?.at ?: 0.0
        val local = _transcript.filter { it.key == null && (it.open || (it.role == VoiceLine.Role.NOTICE && it.at >= newest)) }
        lines.addAll(local)
        if (lines.size > 500) {
            lines.subList(0, lines.size - 500).clear()
        }
        if (lines == _transcript) return
        _transcript.clear()
        _transcript.addAll(lines)
        onTranscript?.invoke()
    }

    companion object {
        const val BRIDGED_SETTLE_DELAY_MS = 250L
        const val BRIDGED_SETTLE_FAST_DELAY_MS = 60L
        const val QUIET_BEFORE_ANNOUNCING_MS = 1_500L
        const val QUIET_AFTER_SUPERVISOR_MS = 500L
        const val SCREEN_SETTLE_DELAY_MS = 2_500L
        const val SCREEN_ATTACH_TIMEOUT_MS = 150L
        const val SILENT_SCREEN_COOLDOWN_MS = 10_000L
        const val REPLY_TIMEOUT_MS = 12_000L

        private val ABBREVIATIONS = listOf("mr.", "mrs.", "ms.", "dr.", "st.", "vs.", "e.g.", "i.e.", "etc.")

        private fun isAbbreviationBoundary(segment: String): Boolean {
            val low = segment.trim().lowercase()
            if (low.length < 12) return true
            for (abbr in ABBREVIATIONS) {
                if (low.endsWith(abbr)) {
                    if (low.length == abbr.length) return true
                    val prev = low[low.length - abbr.length - 1]
                    if (!prev.isLetterOrDigit()) return true
                }
            }
            return false
        }

        internal fun takeSpeakableSentences(
            fullText: String,
            consumed: Int,
            isFinal: Boolean,
        ): Pair<List<String>, Int> {
            val safeConsumed = consumed.coerceAtMost(fullText.length)
            if (isFinal) {
                val rest = fullText.substring(safeConsumed).trim()
                return (if (rest.isEmpty()) emptyList() else listOf(rest)) to fullText.length
            }
            val out = ArrayList<String>()
            var pos = safeConsumed
            var i = safeConsumed
            while (i < fullText.length) {
                val ch = fullText[i]
                var split = false
                if (ch == '\n') {
                    val candidate = fullText.substring(pos, i).trim()
                    split = candidate.length >= 12
                } else if ((ch == '.' || ch == '!' || ch == '?') && i + 1 < fullText.length && fullText[i + 1].isWhitespace()) {
                    val candidate = fullText.substring(pos, i + 1).trim()
                    split = candidate.isNotEmpty() && (ch != '.' || !isAbbreviationBoundary(candidate))
                }
                if (split) {
                    var end = i + 1
                    while (end < fullText.length && fullText[end].isWhitespace()) end++
                    val sentence = fullText.substring(pos, end).trim()
                    if (sentence.isNotEmpty()) out.add(sentence)
                    pos = end
                    i = end
                    continue
                }
                i++
            }
            return out to pos
        }

        /** Expands `@agent` mentions into trailing `[crew]` lines, matching desktop & iOS. */
        fun withMentions(text: String, agents: List<VoiceAgent>): String =
            resolveMentions(text, agents).first

        internal fun resolveMentions(text: String, agents: List<VoiceAgent>): Pair<String, List<String>> {
            if (agents.isEmpty() || !text.contains('@')) return text to emptyList()
            val byLength = agents.withIndex()
                .sortedWith(compareByDescending<IndexedValue<VoiceAgent>> { it.value.name.length }.thenBy { it.index })
                .map { it.value }
            val candidates = agents.map { NameMatcher.Candidate(it.id, it.name, it.folder, it.computer) }
            val byId = agents.associateBy { it.id }

            val lines = ArrayList<String>()
            val ids = ArrayList<String>()
            val seen = HashSet<String>()
            var idx = 0
            while (idx < text.length) {
                if (text[idx] != '@') {
                    idx++
                    continue
                }
                val precededByWord = idx > 0 && text[idx - 1].isLetterOrDigit()
                val afterAt = idx + 1
                idx = afterAt
                if (precededByWord || afterAt >= text.length) continue
                val rest = text.substring(afterAt)

                var found: VoiceAgent? = null
                var typedAs = ""
                for (agent in byLength) {
                    if (agent.name.isEmpty()) continue
                    if (rest.length >= agent.name.length) {
                        val prefix = rest.substring(0, agent.name.length)
                        if (prefix.equals(agent.name, ignoreCase = true)) {
                            val boundary = agent.name.length == rest.length || !rest[agent.name.length].isLetterOrDigit()
                            if (boundary) {
                                found = agent
                                typedAs = prefix
                                break
                            }
                        }
                    }
                }
                if (found == null) {
                    var end = 0
                    while (end < rest.length) {
                        val ch = rest[end]
                        if (ch.isLetterOrDigit() || ch == '_' || ch == '.' || ch == '@' || ch == '-') {
                            end++
                        } else {
                            break
                        }
                    }
                    typedAs = rest.substring(0, end).trimEnd('.', '-')
                    if (typedAs.isNotEmpty()) {
                        val m = NameMatcher.match(typedAs, candidates)
                        if (m is NameMatcher.Result.Agent) {
                            found = byId[m.id]
                        }
                    }
                }
                if (found != null && seen.add(found.id)) {
                    ids.add(found.id)
                    lines.add("[crew] @$typedAs is the agent ${found.name} (${found.agent}, ${found.folder}, on ${found.computer}).")
                }
            }
            val resultText = if (lines.isEmpty()) text else "$text\n\n${lines.joinToString("\n")}"
            return resultText to ids
        }

        internal fun refusal(code: Int?, reason: String): String? {
            val lower = reason.lowercase()
            val badKey = lower.contains("api key") || lower.contains("api_key") ||
                lower.contains("unauthenticated") || lower.contains("permission denied")
            if (!badKey && code != 1007 && code != 1008) return null
            if (badKey) return "Gemini didn't accept the API key. Check it in Settings."
            return if (reason.isEmpty()) "Gemini refused the session." else "Gemini refused the session: $reason"
        }
    }
}
