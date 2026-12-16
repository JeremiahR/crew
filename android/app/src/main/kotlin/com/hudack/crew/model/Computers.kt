package com.hudack.crew.model

import android.content.Context
import com.hudack.crew.kit.ssh.SSHEndpoint
import com.hudack.crew.kit.ssh.SSHKeys
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** A computer the phone connects to. */
@Serializable
data class Computer(
    val id: String = UUID.randomUUID().toString(),
    /** Display name, such as "Hetzner". */
    val name: String,
    /** `user@host` or `user@host:port`. */
    val address: String,
    /** The host key presented on the first connection, pinned. */
    val hostKey: String? = null,
) {
    val endpoint: SSHEndpoint? get() = SSHEndpoint.parse(address)
    val hostKeyFingerprint: String? get() = hostKey?.let { SSHKeys.fingerprint(it) }
}

/** Computers persisted in SharedPreferences (host keys are public; phone key is in Android Keystore). */
class ComputerStore(context: Context) {
    private val prefs = context.getSharedPreferences("crew_computers", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): List<Computer> {
        val raw = prefs.getString(KEY_COMPUTERS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<Computer>>(raw) }.getOrDefault(emptyList())
    }

    fun save(computers: List<Computer>) {
        prefs.edit().putString(KEY_COMPUTERS, json.encodeToString(computers)).apply()
    }

    var lastAgent: String
        get() = prefs.getString(KEY_LAST_AGENT, "claude") ?: "claude"
        set(value) = prefs.edit().putString(KEY_LAST_AGENT, value).apply()

    var lastComputer: String
        get() = prefs.getString(KEY_LAST_COMPUTER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_COMPUTER, value).apply()

    var fontSizeSp: Float
        get() = prefs.getFloat(KEY_FONT_SIZE, 13f)
        set(value) = prefs.edit().putFloat(KEY_FONT_SIZE, value.coerceIn(8f, 22f)).apply()

    companion object {
        private const val KEY_COMPUTERS = "computers"
        private const val KEY_LAST_AGENT = "last_agent"
        private const val KEY_LAST_COMPUTER = "last_computer"
        private const val KEY_FONT_SIZE = "font_size_sp"
    }
}

/** Identifies one agent on one computer. */
data class AgentRef(
    val computerId: String,
    val agentId: String,
)
