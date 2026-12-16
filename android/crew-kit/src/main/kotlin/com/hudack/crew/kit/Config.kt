package com.hudack.crew.kit

import com.hudack.crew.kit.voice.GeminiLive
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.nio.charset.StandardCharsets
import kotlin.math.truncate

/** Validation error for a Crew configuration change. */
class ConfigError(override val message: String) : Exception(message)

/**
 * Shared flat-file configuration schema, defaults, validation, and dotted-key
 * manipulation for desktop (`config.json`) and mobile (`ios.json`). Matches
 * `crewd/config.cpp` and `ios/CrewKit/Sources/CrewKit/Config.swift`.
 */
object CrewConfig {
    private val json = Json { ignoreUnknownKeys = true }

    fun validTarget(target: String): Boolean = target == "desktop" || target == "ios"

    fun fileName(target: String): String = if (target == "ios") "ios.json" else "config.json"

    fun defaults(target: String): JsonObject = if (target == "ios") {
        buildJsonObject {
            put("display", buildJsonObject { put("fontSize", 13) })
            put("voice", buildJsonObject { put("voice", "Puck"); put("language", "") })
            put("supervisor", buildJsonObject { put("primary", ""); put("agent", "claude"); put("model", "") })
            put("agents", buildJsonObject { put("askBeforeMessages", true) })
        }
    } else {
        buildJsonObject {
            put("display", buildJsonObject { put("fontSize", 14); put("scrollSpeed", 1.0); put("tabs", "vertical") })
            put("voice", buildJsonObject { put("voice", "Puck"); put("language", ""); put("bargeIn", false) })
            put("updates", buildJsonObject { put("channel", "stable"); put("autoCheck", true) })
            put("supervisor", buildJsonObject { put("primary", ""); put("agent", "claude"); put("model", "") })
            put("agents", buildJsonObject { put("askBeforeMessages", true) })
        }
    }

    fun mergeDefaults(target: String, raw: JsonElement): JsonObject {
        val override = raw as? JsonObject ?: JsonObject(emptyMap())
        return mergeObjects(defaults(target), override)
    }

    private fun mergeObjects(base: JsonObject, override: JsonObject): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(base)
        for ((k, ov) in override) {
            val bv = base[k]
            out[k] = if (bv is JsonObject && ov is JsonObject) {
                mergeObjects(bv, ov)
            } else {
                ov
            }
        }
        return JsonObject(out)
    }

    fun canonicalVoice(raw: String): String? {
        val want = raw.trim().lowercase()
        return GeminiLive.VOICES.firstOrNull { it.lowercase() == want }
    }

    fun canonicalSupervisorAgent(raw: String): String? {
        val want = raw.trim().lowercase()
        return if (want in listOf("claude", "codex", "agy")) want else null
    }

    fun validLanguage(code: String): Boolean {
        if (code.isEmpty()) return true
        val parts = code.split('-')
        if (parts.size != 2) return false
        if (parts[0].length !in 2..3 || parts[1].length != 2) return false
        return parts[0].all { it in 'a'..'z' } && parts[1].all { it in 'A'..'Z' }
    }

    fun parseCLIValue(raw: String): JsonElement {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return JsonPrimitive("")
        if (trimmed == "true") return JsonPrimitive(true)
        if (trimmed == "false") return JsonPrimitive(false)
        if (trimmed == "null") return JsonNull
        if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.startsWith("\"")) {
            runCatching { json.parseToJsonElement(trimmed) }.getOrNull()?.let { return it }
        }
        trimmed.toLongOrNull()?.let { return JsonPrimitive(it) }
        trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return JsonPrimitive(it) }
        return JsonPrimitive(raw)
    }

    fun getKey(doc: JsonObject, dottedKey: String): JsonElement? {
        val parts = dottedKey.split('.')
        if (parts.isEmpty() || parts.any { it.isEmpty() }) return null
        var cur: JsonElement = doc
        for (part in parts) {
            cur = (cur as? JsonObject)?.get(part) ?: return null
        }
        return cur
    }

    fun setKey(target: String, doc: JsonObject, dottedKey: String, value: JsonElement): Result<JsonObject> {
        if (!validTarget(target)) {
            return Result.failure(ConfigError("target must be 'desktop' or 'ios'"))
        }
        val parts = dottedKey.split('.')
        if (parts.isEmpty() || parts.any { it.isEmpty() }) {
            return Result.failure(ConfigError("invalid config key"))
        }

        val normalized: JsonElement = when (dottedKey) {
            "display.fontSize" -> {
                val minSize = if (target == "ios") 8 else 9
                val maxSize = if (target == "ios") 22 else 32
                val intVal = parseInt(value)
                if (intVal == null || intVal < minSize || intVal > maxSize) {
                    return Result.failure(ConfigError("display.fontSize must be an integer between $minSize and $maxSize"))
                }
                JsonPrimitive(intVal)
            }
            "display.scrollSpeed" -> {
                val speed = (value as? JsonPrimitive)?.doubleOrNull
                if (speed == null || !speed.isFinite() || speed < 0.25 || speed > 5.0) {
                    return Result.failure(ConfigError("display.scrollSpeed must be a number between 0.25 and 5.0"))
                }
                JsonPrimitive(speed)
            }
            "display.tabs" -> {
                if (target != "desktop") {
                    return Result.failure(ConfigError("display.tabs is only valid for desktop config"))
                }
                val raw = ((value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").trim().lowercase()
                if (raw != "vertical" && raw != "horizontal") {
                    return Result.failure(ConfigError("display.tabs must be 'vertical' or 'horizontal'"))
                }
                JsonPrimitive(raw)
            }
            "updates.channel" -> {
                if (target != "desktop") {
                    return Result.failure(ConfigError("updates.channel is only valid for desktop config"))
                }
                val raw = ((value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").trim().lowercase()
                if (raw != "stable" && raw != "edge") {
                    return Result.failure(ConfigError("updates.channel must be 'stable' or 'edge'"))
                }
                JsonPrimitive(raw)
            }
            "updates.autoCheck" -> {
                if (target != "desktop") {
                    return Result.failure(ConfigError("updates.autoCheck is only valid for desktop config"))
                }
                val flag = parseBool(value)
                    ?: return Result.failure(ConfigError("updates.autoCheck must be true or false"))
                JsonPrimitive(flag)
            }
            "agents.askBeforeMessages" -> {
                val flag = parseBool(value)
                    ?: return Result.failure(ConfigError("agents.askBeforeMessages must be true or false"))
                JsonPrimitive(flag)
            }
            "voice.voice" -> {
                val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                val canonical = raw?.let(::canonicalVoice)
                    ?: return Result.failure(ConfigError("voice.voice must be one of: ${GeminiLive.VOICES.joinToString(", ")}"))
                JsonPrimitive(canonical)
            }
            "voice.language" -> {
                val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return Result.failure(ConfigError("voice.language must be empty (automatic) or a BCP-47 code like en-US or da-DK"))
                val code = raw.trim()
                if (!validLanguage(code)) {
                    return Result.failure(ConfigError("voice.language must be empty (automatic) or a BCP-47 code like en-US or da-DK"))
                }
                JsonPrimitive(code)
            }
            "voice.bargeIn" -> {
                val flag = parseBool(value)
                    ?: return Result.failure(ConfigError("voice.bargeIn must be true or false"))
                JsonPrimitive(flag)
            }
            "supervisor.agent" -> {
                val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                val canonical = raw?.let(::canonicalSupervisorAgent)
                    ?: return Result.failure(ConfigError("supervisor.agent must be 'claude', 'codex', or 'agy'"))
                JsonPrimitive(canonical)
            }
            "supervisor.model" -> {
                val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return Result.failure(ConfigError("supervisor.model must be a string"))
                val cleaned = raw.trim()
                if (cleaned.length > 128) {
                    return Result.failure(ConfigError("supervisor.model must be at most 128 characters"))
                }
                JsonPrimitive(cleaned)
            }
            else -> value
        }

        val merged = mergeDefaults(target, doc)
        return Result.success(setPath(merged, parts, 0, normalized))
    }

    data class HandleOutcome(
        val response: JsonObject,
        val updatedDesktop: JsonObject? = null,
        val updatedIos: JsonObject? = null,
    )

    /**
     * Unified `get`/`set` handler shared by the `crewd --config` relay and
     * the Supervisor `config` tool.
     */
    fun handleRequest(
        action: String,
        target: String,
        key: String,
        value: JsonElement,
        desktop: JsonObject,
        ios: JsonObject,
    ): HandleOutcome {
        val desktopMerged = mergeDefaults("desktop", desktop)
        val iosMerged = mergeDefaults("ios", ios)

        return when (action) {
            "get" -> {
                if (target.isEmpty() || target == "all") {
                    return HandleOutcome(
                        buildJsonObject {
                            put("ok", true)
                            put("config", buildJsonObject {
                                put("desktop", desktopMerged)
                                put("ios", iosMerged)
                            })
                        }
                    )
                }
                if (!validTarget(target)) {
                    return HandleOutcome(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "target must be 'desktop', 'ios', or 'all'")
                        }
                    )
                }
                val doc = if (target == "ios") iosMerged else desktopMerged
                if (key.isNotEmpty()) {
                    val found = getKey(doc, key)
                        ?: return HandleOutcome(
                            buildJsonObject {
                                put("ok", false)
                                put("error", "no key '$key' in $target config")
                            }
                        )
                    return HandleOutcome(buildJsonObject { put("ok", true); put("value", found) })
                }
                HandleOutcome(buildJsonObject { put("ok", true); put("config", doc) })
            }
            "set" -> {
                if (!validTarget(target)) {
                    return HandleOutcome(
                        buildJsonObject { put("ok", false); put("error", "target must be 'desktop' or 'ios'") }
                    )
                }
                if (key.isEmpty()) {
                    return HandleOutcome(buildJsonObject { put("ok", false); put("error", "key is required") })
                }
                val current = if (target == "ios") iosMerged else desktopMerged
                setKey(target, current, key, value).fold(
                    onFailure = { err ->
                        HandleOutcome(
                            buildJsonObject { put("ok", false); put("error", err.message ?: "config failed") }
                        )
                    },
                    onSuccess = { updated ->
                        val res = buildJsonObject { put("ok", true); put("config", updated) }
                        if (target == "ios") {
                            HandleOutcome(res, updatedIos = updated)
                        } else {
                            HandleOutcome(res, updatedDesktop = updated)
                        }
                    },
                )
            }
            else -> HandleOutcome(
                buildJsonObject { put("ok", false); put("error", "unknown config action '$action'") }
            )
        }
    }

    private fun parseInt(v: JsonElement): Int? {
        val p = v as? JsonPrimitive ?: return null
        if (p.isString) return p.content.trim().toIntOrNull()
        val d = p.doubleOrNull ?: return null
        return if (d.isFinite() && d == truncate(d)) d.toInt() else null
    }

    private fun parseBool(v: JsonElement): Boolean? {
        val p = v as? JsonPrimitive ?: return null
        if (!p.isString) return p.booleanOrNull
        return when (p.content.trim().lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> null
        }
    }

    private fun setPath(node: JsonObject, parts: List<String>, index: Int, value: JsonElement): JsonObject {
        val map = LinkedHashMap<String, JsonElement>(node)
        val part = parts[index]
        if (index + 1 == parts.size) {
            map[part] = value
        } else {
            val child = map[part] as? JsonObject ?: JsonObject(emptyMap())
            map[part] = setPath(child, parts, index + 1, value)
        }
        return JsonObject(map)
    }

    internal fun sortKeys(el: JsonElement): JsonElement = when (el) {
        is JsonObject -> JsonObject(el.entries.sortedBy { it.key }.associate { it.key to sortKeys(it.value) })
        is JsonArray -> JsonArray(el.map(::sortKeys))
        else -> el
    }
}

/** Flat-file JSON persistence for `config.json` (desktop) and `ios.json` (mobile). */
class FlatConfigStore(val directory: File) {
    private val prettyJson = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun fileFor(target: String): File = File(directory, CrewConfig.fileName(target))

    fun exists(target: String): Boolean = fileFor(target).exists()

    fun read(target: String): JsonObject {
        val file = fileFor(target)
        val parsed = runCatching {
            val text = file.readText(StandardCharsets.UTF_8)
            prettyJson.parseToJsonElement(text) as? JsonObject
        }.getOrNull() ?: return CrewConfig.defaults(target)
        return CrewConfig.mergeDefaults(target, parsed)
    }

    fun write(target: String, doc: JsonObject): Boolean {
        val merged = CrewConfig.sortKeys(CrewConfig.mergeDefaults(target, doc))
        val file = fileFor(target)
        return runCatching {
            directory.mkdirs()
            val tmp = File(directory, "${file.name}.tmp")
            val text = prettyJson.encodeToString(JsonElement.serializer(), merged) + "\n"
            tmp.writeText(text, StandardCharsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, StandardCharsets.UTF_8)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }
}
