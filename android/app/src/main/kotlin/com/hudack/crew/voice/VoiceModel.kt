package com.hudack.crew.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.hudack.crew.kit.Connection
import com.hudack.crew.kit.CreateProblem
import com.hudack.crew.kit.Key
import com.hudack.crew.kit.Rows
import com.hudack.crew.kit.voice.AnswerInput
import com.hudack.crew.kit.voice.GeminiLive
import com.hudack.crew.kit.voice.NameMatcher
import com.hudack.crew.kit.voice.VoiceAgent
import com.hudack.crew.kit.voice.VoiceAgentSource
import com.hudack.crew.kit.voice.VoiceComputer
import com.hudack.crew.kit.voice.VoiceCreateResult
import com.hudack.crew.kit.voice.VoiceLine
import com.hudack.crew.kit.voice.VoiceSession
import com.hudack.crew.kit.voice.VoiceState
import com.hudack.crew.kit.voice.VoiceTools
import com.hudack.crew.model.AgentRef
import com.hudack.crew.model.AppModel
import com.hudack.crew.model.ConfigModel
import com.hudack.crew.model.HostModel
import com.hudack.crew.model.StreamModel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The Supervisor (typed + live voice) for Compose: joins crew-kit's [VoiceSession],
 * [StreamModel], Android audio, the foreground service, and [AppModel]'s connected
 * computers (share/voice/SPEC.md). Matches iOS VoiceModel.swift.
 */
class VoiceModel(
    private val context: Context,
    private val app: AppModel,
    val config: ConfigModel,
) {
    val keyStore = GeminiKeyStore(context)
    val stream = StreamModel(context, app, config)

    var state by mutableStateOf<VoiceState>(VoiceState.Off)
        private set
    var transcript by mutableStateOf<List<VoiceLine>>(emptyList())
        private set
    private var _voiceOn by mutableStateOf(false)
    val voiceOn: Boolean get() = _voiceOn
    var muted by mutableStateOf(false)
        private set
    var hasKey by mutableStateOf(keyStore.load() != null)
        private set
    var diagnostics by mutableStateOf("")
        private set

    var showingTranscript by mutableStateOf(false)
    var showingSettings by mutableStateOf(false)

    /** Set by MainActivity so starting voice can prompt for RECORD_AUDIO permission if needed. */
    var requestMicPermission: ((onResult: (Boolean) -> Unit) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audio = VoiceAudio(context)
    private val source = AppAgents(app, config, mainHandler)
    private val session: VoiceSession
    private var tickerRunning = false
    private var starting = false

    private val promptText: String by lazy {
        runCatching { context.assets.open("prompt.md").bufferedReader().use { it.readText().trim() } }
            .getOrDefault("You are Crew's voice supervisor. Use the tools for anything about the agents.")
    }

    private val declarationsFromSpec: JsonArray? by lazy {
        runCatching { context.assets.open("SPEC.md").bufferedReader().use { it.readText() } }
            .getOrNull()
            ?.let { GeminiLive.declarationsFromSpec(it) }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!tickerRunning) return
            session.tick()
            if (voiceOn) updateDiagnostics()
            mainHandler.postDelayed(this, 250)
        }
    }

    init {
        session = VoiceSession(
            tools = VoiceTools(source),
            executor = app.mainExecutor,
            scheduleAfter = { delayMs, block -> mainHandler.postDelayed(block, delayMs) },
            textClient = GeminiTextClient(GeminiLive.TEXT_URL),
            ttsClient = GeminiTextClient(GeminiLive.TTS_URL),
            makeSocket = { key -> GeminiSocket(key) },
        )

        session.onState = { newState -> stateChanged(newState) }
        session.onTranscript = { transcript = session.transcript }
        session.onLine = { line -> stream.post(line) }
        session.useSupervisorBridge = { stream.primarySupportsSupervisor }
        session.onAskSupervisorStreaming = { message, update ->
            stream.askSupervisor(
                text = message,
                progress = { update(it, false) },
                reply = { update(it, true) },
            )
        }
        stream.onChange = { session.adoptTranscript(stream.entries) }
        session.adoptTranscript(stream.entries)

        session.onAudio = { pcm -> audio.play(pcm) }
        session.onInterrupted = { audio.flush() }

        audio.onChunk = { pcm -> session.sendAudio(pcm) }
        audio.onSpeech = { session.heardSpeech() }
        audio.onPlaying = { playing -> session.playbackChanged(playing) }
        audio.onInterrupted = { began -> session.setPaused(began) }
        audio.onProblem = { problem -> state = VoiceState.Error(problem) }

        app.onAgentsChanged = {
            session.agentsChanged()
            stream.checkPrimary()
        }
        app.onScreenChanged = { id -> session.screenChanged(id) }
        app.onFocusChanged = { session.focusChanged() }
    }

    val isOn: Boolean get() = session.isOn

    /** Current agents across all computers, for `@mention` suggestions. */
    val agents: List<VoiceAgent> get() = source.voiceAgents

    /** Keeps computer connections ready and activates typed-mode announcements while Supervisor sheet is open. */
    fun warmUp() {
        app.connectAll()
        if (!session.isOn && keyStore.load() != null) {
            startSession(voiceOn = false)
        }
        session.setPanelOpen(true)
    }

    fun panelClosed() {
        session.setPanelOpen(false)
    }

    fun toggle() = setVoiceOn(!voiceOn)

    fun start() = setVoiceOn(true)

    /**
     * Sends a typed message to the Supervisor. When the primary computer runs the headless
     * Supervisor, posts straight to the shared stream with no Gemini API key needed;
     * otherwise falls back to the legacy Gemini session.
     */
    fun send(typed: String) {
        val text = typed.trim()
        if (text.isEmpty()) return
        if (!voiceOn && stream.primarySupportsSupervisor) {
            val expanded = VoiceSession.withMentions(text, source.voiceAgents)
            stream.askSupervisor(expanded)
            return
        }
        if (!session.isOn) {
            if (!startSession(voiceOn = false)) return
        }
        session.sendText(text)
    }

    /** Turns microphone and spoken replies on or off without ending the ongoing conversation. */
    fun setVoiceOn(on: Boolean) {
        if (on) {
            if (starting || (voiceOn && session.isOn)) return
            val apiKey = keyStore.load()
            if (apiKey == null) {
                hasKey = false
                state = VoiceState.Error("Add your Gemini API key to talk to your agents.")
                openSettings()
                return
            }
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) {
                startVoiceAudio()
            } else {
                val requester = requestMicPermission
                if (requester == null) {
                    state = VoiceState.Error("Crew needs microphone permission. Allow it in Android Settings.")
                    return
                }
                starting = true
                requester { allowed ->
                    starting = false
                    if (allowed) {
                        startVoiceAudio()
                    } else {
                        state = VoiceState.Error("Crew can't use the microphone. Allow it in App Settings \u2192 Permissions \u2192 Microphone.")
                    }
                }
            }
        } else {
            audio.stop()
            runCatching { VoiceService.stop(context) }
            _voiceOn = false
            muted = false
            diagnostics = ""
            session.setMuted(false)
            session.setVoiceOn(false)
        }
    }

    private fun startVoiceAudio() {
        try {
            audio.start()
        } catch (e: Exception) {
            state = VoiceState.Error("The audio couldn't start: ${e.message ?: e}")
            return
        }
        runCatching { VoiceService.start(context) }
        app.connectAll()
        _voiceOn = true
        if (session.isOn) {
            session.setVoiceOn(true)
        } else if (!startSession(voiceOn = true)) {
            audio.stop()
            runCatching { VoiceService.stop(context) }
            _voiceOn = false
        }
    }

    private fun startSession(voiceOn: Boolean): Boolean {
        val apiKey = keyStore.load()
        if (apiKey == null) {
            hasKey = false
            state = VoiceState.Error("Add your Gemini API key in Settings.")
            openSettings()
            return false
        }
        app.connectAll()
        session.start(
            VoiceSession.Configuration(
                apiKey = apiKey,
                voice = config.voiceName,
                prompt = promptText,
                declarations = declarationsFromSpec,
                language = config.voiceLanguage.ifEmpty { null },
            ),
            voiceOn = voiceOn,
        )
        tickerRunning = true
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.postDelayed(tickRunnable, 250)
        return true
    }

    fun stop() {
        tickerRunning = false
        mainHandler.removeCallbacks(tickRunnable)
        session.stop()
        audio.stop()
        runCatching { VoiceService.stop(context) }
        _voiceOn = false
        muted = false
        session.setMuted(false)
        diagnostics = ""
        state = VoiceState.Off
    }

    fun toggleMute() {
        muted = !muted
        session.setMuted(muted)
    }

    private fun stateChanged(newState: VoiceState) {
        state = newState
        if (newState is VoiceState.Error && !session.isOn) {
            tickerRunning = false
            mainHandler.removeCallbacks(tickRunnable)
            audio.stop()
            runCatching { VoiceService.stop(context) }
            _voiceOn = false
        }
    }

    private fun updateDiagnostics() {
        val bars = min(5, (sqrt(audio.level * 100.0) * 1.2).toInt())
        val meter = "\u25ae".repeat(bars) + "\u25af".repeat(5 - bars)
        diagnostics = "mic ${audio.inputDescription} $meter \u00b7 sent ${session.audioSent} \u00b7 got ${session.messagesReceived} \u00b7 heard ${session.heardPieces}"
    }

    /** Clears the history for every device, on the computer that keeps it. */
    fun clearTranscript() {
        stream.clear()
        session.clearTranscript()
    }

    fun openSettings() {
        showingTranscript = false
        showingSettings = true
    }

    // API Key

    fun saveKey(key: String): Boolean {
        val saved = keyStore.save(key)
        hasKey = keyStore.load() != null
        if (saved && state is VoiceState.Error && !session.isOn) state = VoiceState.Off
        return saved
    }

    fun removeKey() {
        stop()
        keyStore.delete()
        hasKey = false
    }

    val keyHint: String?
        get() = keyStore.load()?.let(GeminiKeyStore::hint)
}

/** Exposes every agent and computer to crew-kit's [VoiceTools]. */
private class AppAgents(
    private val app: AppModel,
    private val configModel: ConfigModel,
    private val mainHandler: Handler,
) : VoiceAgentSource {
    private fun find(id: String): Pair<HostModel, String>? {
        val slash = id.indexOf('/')
        if (slash <= 0) return null
        val host = app.host(id.substring(0, slash)) ?: return null
        return host to id.substring(slash + 1)
    }

    override val voiceAgents: List<VoiceAgent>
        get() = app.orderedHosts.flatMap { host ->
            val reachable = host.state == Connection.State.Connected
            val tellsWaiting = tellsWaiting(host.connection.welcome?.crewdVersion ?: "")
            host.agents.map { agent ->
                val screen = host.connection.screens[agent.id]
                val screenTail = if (screen != null && screen.hasContent) {
                    val allRows = (screen.scrollback + screen.screen).takeLast(120).map(Rows::text)
                    val tail = VoiceTools.lastLines(allRows, 8)
                    if (tail.length > 600) tail.takeLast(600) else tail
                } else {
                    ""
                }
                VoiceAgent(
                    id = "${host.computer.id}/${agent.id}",
                    name = agent.name,
                    agent = agent.agentName,
                    folder = host.displayPath(agent.directory),
                    computer = host.name,
                    state = VoiceAgent.stateOf(agent, reachable),
                    question = agent.message,
                    kind = agent.kind,
                    failed = agent.failed,
                    tellsWaiting = tellsWaiting,
                    observation = agent.observation,
                    screenTail = screenTail,
                )
            }
        }

    override val focusedAgent: String?
        get() = app.currentAgent?.let { "${it.computerId}/${it.agentId}" }

    override fun readScreen(id: String, completion: (List<String>?) -> Unit) {
        val (host, agentId) = find(id) ?: return completion(null)
        app.scope.launch {
            completion(host.readScreen(agentId))
        }
    }

    override fun type(id: String, text: String) {
        val (host, agentId) = find(id) ?: return
        // Paste text, then send Enter 100 ms later if still running and not blocked.
        host.paste(agentId, text)
        mainHandler.postDelayed({
            val current = host.agent(agentId)
            if (current != null && current.running && !current.needsYou) {
                host.key(agentId, Key.ENTER)
            }
        }, 100)
    }

    override fun submit(id: String, request: String, choice: String, completion: (Boolean) -> Unit) {
        val (host, agentId) = find(id) ?: return completion(false)
        host.connection.answer(agentId, request, choice, completion)
    }

    override fun press(id: String, input: AnswerInput) {
        val (host, agentId) = find(id) ?: return
        when (input) {
            is AnswerInput.Characters -> {
                var i = 0
                while (i < input.text.length) {
                    val cp = Character.codePointAt(input.text, i)
                    host.character(agentId, cp)
                    i += Character.charCount(cp)
                }
            }
            AnswerInput.Enter -> host.key(agentId, Key.ENTER)
            AnswerInput.Escape -> host.key(agentId, Key.ESCAPE)
        }
    }

    override fun focus(id: String) {
        val (host, agentId) = find(id) ?: return
        app.currentAgent = AgentRef(host.computer.id, agentId)
    }

    override fun close(id: String) {
        val (host, agentId) = find(id) ?: return
        host.close(agentId)
        if (app.currentAgent?.agentId == agentId) app.currentAgent = null
    }

    override val voiceComputers: List<VoiceComputer>
        get() = app.orderedHosts.map { host ->
            VoiceComputer(
                id = host.computer.id,
                name = host.name,
                connected = host.state == Connection.State.Connected,
                recent = host.recent.map(host::displayPath),
            )
        }

    override fun createAgent(
        computerId: String,
        agent: String,
        folder: String,
        name: String,
        skipPermissions: Boolean,
        completion: (VoiceCreateResult) -> Unit,
    ) {
        app.scope.launch {
            val host = app.host(computerId)
            if (host == null) {
                completion(VoiceCreateResult.Failed("That computer isn't connected."))
                return@launch
            }
            val result = host.create(agent = agent, directory = folder, name = name, skipPermissions = skipPermissions)
            result.fold(
                onSuccess = { id ->
                    val created = host.agents.firstOrNull { it.id == id }?.name
                        ?: name.ifEmpty { NameMatcher.basename(folder.ifEmpty { "~" }) }
                    completion(VoiceCreateResult.Created(created))
                },
                onFailure = { err ->
                    val msg = (err as? CreateProblem)?.message ?: err.message ?: "Couldn't create agent."
                    completion(VoiceCreateResult.Failed(msg))
                },
            )
        }
    }

    override fun config(action: String, target: String, key: String, value: JsonElement): JsonObject =
        configModel.handleRequest(action, target, key, value)

    companion object {
        private fun tellsWaiting(version: String): Boolean {
            val parts = version.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size < 2) return false
            return parts[0] > 0 || parts[1] >= 4
        }
    }
}
