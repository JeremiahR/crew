package com.hudack.crew.model

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hudack.crew.kit.CrewConfig
import com.hudack.crew.kit.FlatConfigStore
import com.hudack.crew.kit.SyncedConfig
import com.hudack.crew.kit.voice.GeminiLive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.math.roundToInt

/**
 * Manages Crew's flat JSON config files (`ios.json` and `config.json`) on Android,
 * migrates legacy SharedPreferences on first launch, syncs bidirectionally with the
 * Crew Hub, and serves relayed `crewd --config` and Supervisor `config` tool requests live.
 */
class ConfigModel(
    context: Context,
    directory: File = File(context.filesDir, "crew"),
) {
    private val store = FlatConfigStore(directory)

    var desktopConfig by mutableStateOf(CrewConfig.defaults("desktop"))
        private set
    var iosConfig by mutableStateOf(CrewConfig.defaults("ios"))
        private set

    var sync: SyncModel? = null

    init {
        if (!store.exists("ios")) {
            val migrated = migrateLegacyPrefs(context)
            store.write("ios", migrated)
        }
        if (!store.exists("desktop")) {
            store.write("desktop", CrewConfig.defaults("desktop"))
        }
        desktopConfig = store.read("desktop")
        iosConfig = store.read("ios")
    }

    var fontSize: Float
        get() {
            val display = iosConfig["display"] as? JsonObject
            val raw = (display?.get("fontSize") as? JsonPrimitive)?.doubleOrNull ?: 13.0
            return raw.toFloat().coerceIn(8f, 22f)
        }
        set(value) {
            val clamped = value.roundToInt().coerceIn(8, 22)
            if (clamped == fontSize.roundToInt()) return
            handleRequest("set", "ios", "display.fontSize", JsonPrimitive(clamped))
        }

    var voiceName: String
        get() {
            val voice = iosConfig["voice"] as? JsonObject
            val raw = (voice?.get("voice") as? JsonPrimitive)?.takeIf { it.isString }?.content
            return raw?.let(CrewConfig::canonicalVoice) ?: GeminiLive.DEFAULT_VOICE
        }
        set(value) {
            if (value == voiceName) return
            handleRequest("set", "ios", "voice.voice", JsonPrimitive(value))
        }

    var voiceLanguage: String
        get() {
            val voice = iosConfig["voice"] as? JsonObject
            val code = (voice?.get("language") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            return if (CrewConfig.validLanguage(code)) code else ""
        }
        set(value) {
            if (value == voiceLanguage) return
            handleRequest("set", "ios", "voice.language", JsonPrimitive(value))
        }

    /** The computer that keeps the Supervisor's history: its id in the synced list, or empty for the first one. */
    var supervisorPrimary: String
        get() {
            val sup = iosConfig["supervisor"] as? JsonObject
            return (sup?.get("primary") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        }
        set(value) {
            if (value == supervisorPrimary) return
            handleRequest("set", "ios", "supervisor.primary", JsonPrimitive(value))
            if (value.isNotEmpty()) {
                handleRequest("set", "desktop", "supervisor.primary", JsonPrimitive(value))
            }
        }

    var supervisorAgent: String
        get() {
            val sup = iosConfig["supervisor"] as? JsonObject
            val raw = (sup?.get("agent") as? JsonPrimitive)?.takeIf { it.isString }?.content
            return raw?.let(CrewConfig::canonicalSupervisorAgent) ?: "claude"
        }
        set(value) {
            if (value == supervisorAgent) return
            handleRequest("set", "ios", "supervisor.agent", JsonPrimitive(value))
            handleRequest("set", "desktop", "supervisor.agent", JsonPrimitive(value))
        }

    var supervisorModel: String
        get() {
            val sup = iosConfig["supervisor"] as? JsonObject
            return ((sup?.get("model") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").trim()
        }
        set(value) {
            val clean = value.trim()
            if (clean == supervisorModel) return
            handleRequest("set", "ios", "supervisor.model", JsonPrimitive(clean))
            handleRequest("set", "desktop", "supervisor.model", JsonPrimitive(clean))
        }

    fun handleRequest(message: JsonObject): JsonObject {
        val action = (message["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        val target = (message["target"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        val key = (message["key"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        val value = message["value"] ?: JsonNull
        return handleRequest(action, target, key, value)
    }

    fun handleRequest(action: String, target: String, key: String, value: JsonElement): JsonObject {
        val outcome = CrewConfig.handleRequest(
            action = action,
            target = target,
            key = key,
            value = value,
            desktop = desktopConfig,
            ios = iosConfig,
        )
        outcome.updatedDesktop?.let { updated ->
            desktopConfig = updated
            store.write("desktop", updated)
            pushTarget("desktop", updated)
        }
        outcome.updatedIos?.let { updated ->
            iosConfig = updated
            store.write("ios", updated)
            pushTarget("ios", updated)
        }
        return outcome.response
    }

    /** Applies a config snapshot downloaded from the Hub without bouncing it back. */
    fun applySynced(synced: SyncedConfig) {
        val remoteDesktop = synced.desktop
        val remoteIos = synced.ios
        val desktopEmpty = remoteDesktop.isEmpty()
        val iosEmpty = remoteIos.isEmpty()

        if (synced.version == 0 && desktopEmpty && iosEmpty) {
            val localDesktop = desktopConfig
            val localIos = iosConfig
            sync?.enqueueConfigMutation { current ->
                val map = LinkedHashMap<String, JsonElement>(current)
                if ((map["desktop"] as? JsonObject).isNullOrEmpty()) map["desktop"] = localDesktop
                if ((map["ios"] as? JsonObject).isNullOrEmpty()) map["ios"] = localIos
                JsonObject(map)
            }
            return
        }

        if (!desktopEmpty) {
            val merged = CrewConfig.mergeDefaults("desktop", remoteDesktop)
            if (merged != desktopConfig) {
                desktopConfig = merged
                store.write("desktop", merged)
            }
        }
        if (!iosEmpty) {
            val merged = CrewConfig.mergeDefaults("ios", remoteIos)
            if (merged != iosConfig) {
                iosConfig = merged
                store.write("ios", merged)
            }
        }
    }

    private fun pushTarget(target: String, doc: JsonObject) {
        sync?.enqueueConfigMutation { current ->
            val map = LinkedHashMap<String, JsonElement>(current)
            map[target] = doc
            JsonObject(map)
        }
    }

    private fun migrateLegacyPrefs(context: Context): JsonObject {
        var doc = CrewConfig.defaults("ios")
        val voicePrefs = context.getSharedPreferences("crew_voice_settings", Context.MODE_PRIVATE)
        voicePrefs.getString("voice_name", null)?.let { raw ->
            CrewConfig.setKey("ios", doc, "voice.voice", JsonPrimitive(raw)).getOrNull()?.let { doc = it }
        }
        voicePrefs.getString("voice_language", null)?.let { raw ->
            CrewConfig.setKey("ios", doc, "voice.language", JsonPrimitive(raw)).getOrNull()?.let { doc = it }
        }
        val compPrefs = context.getSharedPreferences("crew_computers", Context.MODE_PRIVATE)
        if (compPrefs.contains("font_size_sp")) {
            val size = compPrefs.getFloat("font_size_sp", 13f).roundToInt().coerceIn(8, 22)
            CrewConfig.setKey("ios", doc, "display.fontSize", JsonPrimitive(size)).getOrNull()?.let { doc = it }
        }
        return doc
    }
}
