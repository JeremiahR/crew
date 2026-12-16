package com.hudack.crew.kit.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale

/**
 * Gemini Live's wire format, as share/voice/SPEC.md describes it:
 * what the supervisor sends, and what comes back.
 */
object GeminiLive {
    const val MODEL = "models/gemini-4-live"
    const val TEXT_MODEL = "models/gemini-3.5-flash-lite"
    const val TTS_MODEL = "models/gemini-3.8-flash-lite-tts"
    const val DEFAULT_VOICE = "Puck"
    const val URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val TEXT_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:streamGenerateContent?alt=sse"
    const val TTS_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash-lite-tts:streamGenerateContent?alt=sse"
    /** The header the key goes in (never in a URL, where it could be logged). */
    const val KEY_HEADER = "x-goog-api-key"

    /** Prebuilt voices to choose from in Settings. */
    val VOICES = listOf("Puck", "Charon", "Kore", "Fenrir", "Aoede", "Leda", "Orus", "Zephyr")

    /** The languages Gemini Live speaks, plus Danish (as the desktop and iOS apps offer). */
    val LANGUAGES = listOf(
        "ar-EG", "bn-IN", "da-DK", "de-DE", "en-AU", "en-GB", "en-IN", "en-US", "es-ES", "es-US",
        "fi-FI", "fr-CA", "fr-FR", "gu-IN", "hi-IN", "id-ID", "it-IT", "ja-JP", "kn-IN", "ko-KR",
        "ml-IN", "mr-IN", "nb-NO", "nl-NL", "pl-PL", "pt-BR", "ru-RU", "sv-SE", "ta-IN", "te-IN",
        "th-TH", "tr-TR", "uk-UA", "vi-VN", "zh-CN",
    )

    val json = Json { ignoreUnknownKeys = true }

    /**
     * Fallback copy of the eight tools from share/voice/SPEC.md's "Declarations" block.
     * The app bundles share/voice/SPEC.md directly and parses it with [declarationsFromSpec];
     * VoiceTests checks that this copy matches share/voice/SPEC.md verbatim.
     */
    const val TOOL_DECLARATIONS_TEXT = """[
 {"name": "list_agents", "behavior": "NON_BLOCKING", "description": "List every agent Crew can see, on every computer, with its state and any question it's waiting on, plus connected computers and their recent folders.", "parameters": {"type": "OBJECT", "properties": {}}},
 {"name": "read", "behavior": "NON_BLOCKING", "description": "Read the end of an agent's terminal screen, to see what it is doing or asking.", "parameters": {"type": "OBJECT", "properties": {"agent": {"type": "STRING", "description": "The agent, as the person said it."}, "lines": {"type": "INTEGER", "description": "How many lines from the bottom, default 40."}}, "required": ["agent"]}},
 {"name": "say", "behavior": "NON_BLOCKING", "description": "Send an instruction or message to an agent, as if typed and submitted.", "parameters": {"type": "OBJECT", "properties": {"agent": {"type": "STRING"}, "text": {"type": "STRING", "description": "What to send, in the person's words."}, "confirmed": {"type": "BOOLEAN", "description": "True only after the person said yes to your read-back of a destructive instruction."}}, "required": ["agent", "text"]}},
 {"name": "answer", "behavior": "NON_BLOCKING", "description": "Answer the question or permission prompt an agent is waiting on.", "parameters": {"type": "OBJECT", "properties": {"agent": {"type": "STRING", "description": "Omit for the agent that asked most recently."}, "request": {"type": "STRING", "description": "Exact observation.request.id returned by read or list_agents for the question the user answered."}, "choice": {"type": "STRING", "description": "An offered choice from observation.request.choices. Never infer a number."}, "confirmed": {"type": "BOOLEAN", "description": "True only after the person said yes to your read-back of a destructive action."}}, "required": ["request", "choice"]}},
 {"name": "focus", "behavior": "NON_BLOCKING", "description": "Show an agent on screen; it becomes the one 'it' refers to.", "parameters": {"type": "OBJECT", "properties": {"agent": {"type": "STRING"}}, "required": ["agent"]}},
 {"name": "close", "behavior": "NON_BLOCKING", "description": "Close an agent: stop it and take it off the list. Always read it back and wait for a yes first.", "parameters": {"type": "OBJECT", "properties": {"agent": {"type": "STRING"}, "confirmed": {"type": "BOOLEAN", "description": "True only after the person said yes to your read-back."}}, "required": ["agent"]}},
 {"name": "create", "behavior": "NON_BLOCKING", "description": "Start a new agent (claude, codex, or agy) in a folder on a computer.", "parameters": {"type": "OBJECT", "properties": {"agent": {"type": "STRING", "description": "claude (Claude Code), codex (Codex), or agy (Antigravity)."}, "folder": {"type": "STRING", "description": "Folder path on that computer (e.g. ~/Work/crew), or a project name from its recent folders; empty for home."}, "computer": {"type": "STRING", "description": "Computer name; omit to use the focused or only connected computer."}, "name": {"type": "STRING", "description": "Optional display name for the agent; defaults to the folder's name."}, "skip_permissions": {"type": "BOOLEAN", "description": "Run without permission prompts. Only set true after the person confirms your read-back."}, "confirmed": {"type": "BOOLEAN", "description": "True only after the person said yes to your read-back of starting with skip_permissions."}}, "required": ["agent"]}},
 {"name": "config", "behavior": "NON_BLOCKING", "description": "Read or update Crew configuration for desktop or ios (e.g. display.fontSize, voice.voice, voice.language, voice.bargeIn). Changes apply live and sync across devices.", "parameters": {"type": "OBJECT", "properties": {"action": {"type": "STRING", "description": "get or set."}, "target": {"type": "STRING", "description": "desktop, ios, or all (for get)."}, "key": {"type": "STRING", "description": "Dotted setting key such as display.fontSize, voice.voice, voice.language, or voice.bargeIn."}, "value": {"type": "STRING", "description": "New value when action is set (e.g. 16, Kore, da-DK, true)."}}, "required": ["action"]}}
]"""

    val toolDeclarations: JsonArray by lazy {
        json.parseToJsonElement(TOOL_DECLARATIONS_TEXT).jsonArray
    }

    /** Declarations formatted for standard generateContent (strips Live-only `behavior`). */
    fun textDeclarations(from: JsonArray = toolDeclarations): JsonArray =
        JsonArray(
            from.map { decl ->
                if (decl is JsonObject) JsonObject(decl.filterKeys { it != "behavior" }) else decl
            }
        )

    /** Parses the tool declarations verbatim from share/voice/SPEC.md. */
    fun declarationsFromSpec(spec: String): JsonArray? {
        val marker = spec.indexOf("Declarations, given to the model verbatim")
        if (marker < 0) return null
        val open = spec.indexOf("```json\n", startIndex = marker)
        if (open < 0) return null
        val bodyStart = open + "```json\n".length
        val close = spec.indexOf("```", startIndex = bodyStart)
        if (close < 0) return null
        val block = spec.substring(bodyStart, close)
        val parsed = runCatching { json.parseToJsonElement(block) as? JsonArray }.getOrNull() ?: return null
        return if (parsed.isEmpty()) null else parsed
    }

    /** The first message sent on a Gemini Live WebSocket. */
    fun setup(
        instruction: String,
        voice: String,
        vocabulary: List<String>,
        handle: String?,
        declarations: JsonArray = toolDeclarations,
        language: String = "en-US",
        outputTranscription: Boolean = true,
    ): JsonObject = buildJsonObject {
        put("setup", buildJsonObject {
            put("model", MODEL)
            put("generationConfig", buildJsonObject {
                put("responseModalities", buildJsonArray { add(JsonPrimitive("AUDIO")) })
                put("thinkingConfig", buildJsonObject { put("thinkingLevel", "MINIMAL") })
                put("speechConfig", buildJsonObject {
                    put("languageCode", language)
                    put("voiceConfig", buildJsonObject {
                        put("prebuiltVoiceConfig", buildJsonObject {
                            put("voiceName", voice.ifEmpty { DEFAULT_VOICE })
                        })
                    })
                })
            })
            put("realtimeInputConfig", buildJsonObject {
                put("automaticActivityDetection", buildJsonObject {
                    put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                    put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                    put("silenceDurationMs", 350)
                })
            })
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", instruction) })
                })
            })
            if (declarations.isNotEmpty()) {
                put("tools", buildJsonArray {
                    add(buildJsonObject { put("functionDeclarations", declarations) })
                })
            }
            put("inputAudioTranscription", buildJsonObject {
                put("customVocabulary", buildJsonArray {
                    for (word in vocabulary) add(JsonPrimitive(word))
                })
                put("languageCodes", buildJsonArray { add(JsonPrimitive(language)) })
            })
            if (outputTranscription) {
                put("outputAudioTranscription", buildJsonObject {})
            }
            put("sessionResumption", buildJsonObject {
                if (handle != null) put("handle", handle)
            })
            put("contextWindowCompression", buildJsonObject {
                put("slidingWindow", buildJsonObject {})
            })
        })
    }

    /** Stateless TTS request body: reads [text] verbatim using [voice] (24 kHz mono PCM). */
    fun ttsBody(text: String, voice: String): JsonObject = buildJsonObject {
        put("contents", buildJsonArray {
            add(buildJsonObject {
                put("role", "user")
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", text) })
                })
            })
        })
        put("generationConfig", buildJsonObject {
            put("responseModalities", buildJsonArray { add(JsonPrimitive("AUDIO")) })
            put("speechConfig", buildJsonObject {
                put("voiceConfig", buildJsonObject {
                    put("prebuiltVoiceConfig", buildJsonObject {
                        put("voiceName", voice.ifEmpty { DEFAULT_VOICE })
                    })
                })
            })
        })
    }

    /**
     * Extracts 24 kHz mono s16le PCM bytes from a Gemini TTS `inlineData` part
     * (supports raw `audio/pcm`, `audio/L16`, and RIFF/WAVE-wrapped `audio/wav`).
     */
    fun extractPCM(mimeType: String, data: ByteArray): ByteArray? {
        if (data.isEmpty()) return null
        val low = mimeType.lowercase()
        if (low.startsWith("audio/pcm") || low.startsWith("audio/l16")) {
            return data
        }
        val isWav = low.startsWith("audio/wav") || (
            data.size >= 12 &&
                data[0] == 'R'.code.toByte() && data[1] == 'I'.code.toByte() &&
                data[2] == 'F'.code.toByte() && data[3] == 'F'.code.toByte() &&
                data[8] == 'W'.code.toByte() && data[9] == 'A'.code.toByte() &&
                data[10] == 'V'.code.toByte() && data[11] == 'E'.code.toByte()
            )
        if (isWav) {
            for (i in 12..data.size - 8) {
                if (data[i] == 'd'.code.toByte() && data[i + 1] == 'a'.code.toByte() &&
                    data[i + 2] == 't'.code.toByte() && data[i + 3] == 'a'.code.toByte()
                ) {
                    return data.copyOfRange(i + 8, data.size)
                }
            }
            return if (data.size > 44) data.copyOfRange(44, data.size) else null
        }
        return null
    }

    /** Device's language as BCP-47 ("en-US") and its English name. */
    fun language(locale: Locale = Locale.getDefault()): Pair<String, String> {
        val lang = locale.language
        val country = locale.country
        if (lang.isEmpty() || country.isEmpty()) return "en-US" to "English"
        return languageForCode("$lang-$country")
    }

    /** Chosen BCP-47 code (such as "da-DK") and its English name. */
    fun languageForCode(code: String): Pair<String, String> {
        val lang = code.substringBefore('-')
        val name = Locale.forLanguageTag(lang).getDisplayLanguage(Locale.ENGLISH).ifEmpty { "English" }
        return code to name
    }

    /** 16 kHz mono s16le PCM from the microphone. */
    fun audio(pcm: ByteArray): JsonObject = buildJsonObject {
        put("realtimeInput", buildJsonObject {
            put("audio", buildJsonObject {
                put("mimeType", "audio/pcm;rate=16000")
                put("data", Base64.getEncoder().encodeToString(pcm))
            })
        })
    }

    /** The microphone stopped (muted or paused). */
    val AUDIO_STREAM_END: JsonObject = buildJsonObject {
        put("realtimeInput", buildJsonObject {
            put("audioStreamEnd", true)
        })
    }

    /** Text from Crew as a turn of its own, such as an announcement. */
    fun text(text: String): JsonObject = buildJsonObject {
        put("clientContent", buildJsonObject {
            put("turns", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", text) })
                    })
                })
            })
            put("turnComplete", true)
        })
    }

    /** Background context from Crew (e.g. a silent terminal screen update) without triggering a reply. */
    fun context(text: String): JsonObject = buildJsonObject {
        put("clientContent", buildJsonObject {
            put("turns", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", text) })
                    })
                })
            })
            put("turnComplete", false)
        })
    }

    fun toolResponse(
        id: String,
        name: String,
        response: JsonObject,
        scheduling: String? = "WHEN_IDLE",
    ): JsonObject = buildJsonObject {
        put("toolResponse", buildJsonObject {
            put("functionResponses", buildJsonArray {
                add(buildJsonObject {
                    put("id", id)
                    put("name", name)
                    put("response", response)
                    if (scheduling != null) put("scheduling", scheduling)
                })
            })
        })
    }

    data class FunctionCall(
        val id: String,
        val name: String,
        val args: JsonObject,
    )

    sealed class Event {
        data object SetupComplete : Event()
        /** 24 kHz mono s16le PCM to play. */
        class Audio(val pcm: ByteArray) : Event() {
            override fun equals(other: Any?): Boolean =
                this === other || (other is Audio && pcm.contentEquals(other.pcm))

            override fun hashCode(): Int = pcm.contentHashCode()
        }

        data class OutputTranscription(val text: String) : Event()
        data class InputTranscription(val text: String) : Event()
        data object VoiceActivityStart : Event()
        data object VoiceActivityEnd : Event()
        data object Interrupted : Event()
        data object GenerationComplete : Event()
        data object TurnComplete : Event()
        data class ToolCall(val calls: List<FunctionCall>) : Event()
        data class ToolCallCancellation(val ids: List<String>) : Event()
        data class ResumptionHandle(val handle: String) : Event()
        data object GoAway : Event()
        data class Error(val message: String) : Event()
    }

    fun events(data: ByteArray): List<Event> {
        val text = String(data, StandardCharsets.UTF_8)
        val element = json.parseToJsonElement(text)
        return events(element as? JsonObject ?: return emptyList())
    }

    fun events(message: JsonObject): List<Event> {
        val out = ArrayList<Event>()
        if (message.containsKey("setupComplete")) out.add(Event.SetupComplete)

        val vaType = (message["voiceActivity"] as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
        if (vaType == "ACTIVITY_START") {
            out.add(Event.VoiceActivityStart)
        } else if (vaType == "ACTIVITY_END") {
            out.add(Event.VoiceActivityEnd)
        }

        val content = message["serverContent"] as? JsonObject
        if (content != null) {
            val parts = (content["modelTurn"] as? JsonObject)?.get("parts") as? JsonArray
            if (parts != null) {
                for (part in parts) {
                    val inline = (part as? JsonObject)?.get("inlineData") as? JsonObject ?: continue
                    val mime = inline["mimeType"]?.jsonPrimitive?.contentOrNull ?: continue
                    val b64 = inline["data"]?.jsonPrimitive?.contentOrNull ?: continue
                    if (mime.startsWith("audio/pcm")) {
                        val pcm = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                        if (pcm != null && pcm.isNotEmpty()) out.add(Event.Audio(pcm))
                    }
                }
            }
            val inputText = (content["inputTranscription"] as? JsonObject)
                ?.get("text")?.jsonPrimitive?.contentOrNull
            if (!inputText.isNullOrEmpty()) out.add(Event.InputTranscription(inputText))

            val outputText = (content["outputTranscription"] as? JsonObject)
                ?.get("text")?.jsonPrimitive?.contentOrNull
            if (!outputText.isNullOrEmpty()) out.add(Event.OutputTranscription(outputText))

            if (content["interrupted"]?.jsonPrimitive?.booleanOrNull == true) out.add(Event.Interrupted)
            if (content["generationComplete"]?.jsonPrimitive?.booleanOrNull == true) out.add(Event.GenerationComplete)
            if (content["turnComplete"]?.jsonPrimitive?.booleanOrNull == true) out.add(Event.TurnComplete)
        }

        val fnCalls = (message["toolCall"] as? JsonObject)?.get("functionCalls") as? JsonArray
        if (fnCalls != null) {
            val calls = fnCalls.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: ""
                val args = obj["args"] as? JsonObject ?: JsonObject(emptyMap())
                FunctionCall(id, name, args)
            }
            if (calls.isNotEmpty()) out.add(Event.ToolCall(calls))
        }

        val cancelledIds = (message["toolCallCancellation"] as? JsonObject)?.get("ids") as? JsonArray
        if (cancelledIds != null) {
            val ids = cancelledIds.mapNotNull { it.jsonPrimitive.contentOrNull }
            if (ids.isNotEmpty()) out.add(Event.ToolCallCancellation(ids))
        }

        val update = message["sessionResumptionUpdate"] as? JsonObject
        if (update != null && update["resumable"]?.jsonPrimitive?.booleanOrNull == true) {
            val handle = update["newHandle"]?.jsonPrimitive?.contentOrNull
            if (!handle.isNullOrEmpty()) out.add(Event.ResumptionHandle(handle))
        }

        if (message.containsKey("goAway")) out.add(Event.GoAway)

        val errorMsg = (message["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
        if (errorMsg != null) out.add(Event.Error(errorMsg))

        return out
    }
}

internal fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonElement?.intOrNull(): Int? = (this as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
internal fun JsonElement?.boolOrNull(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
