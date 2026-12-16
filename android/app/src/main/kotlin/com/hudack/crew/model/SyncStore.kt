package com.hudack.crew.model

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.hudack.crew.kit.Directory
import com.hudack.crew.kit.SyncedConfig
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local storage for Crew sync credentials and metadata.
 * The hub bearer token is encrypted with an Android Keystore AES-256-GCM key;
 * non-secret settings and cached directory/config live in SharedPreferences.
 */
class SyncStore(context: Context) {
    private val prefs = context.getSharedPreferences("crew_sync", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun loadToken(): String? {
        val blob = prefs.getString(KEY_TOKEN_ENC, null) ?: return null
        val parts = blob.split(':', limit = 2)
        if (parts.size != 2) return null
        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8).ifEmpty { null }
        }.getOrNull()
    }

    fun saveToken(raw: String): Boolean {
        val token = cleanToken(raw)
        if (token.isEmpty()) return false
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val ct = cipher.doFinal(token.toByteArray(StandardCharsets.UTF_8))
            val encoded = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(ct, Base64.NO_WRAP)
            prefs.edit().putString(KEY_TOKEN_ENC, encoded).apply()
            true
        }.getOrDefault(false)
    }

    fun deleteToken() {
        prefs.edit().remove(KEY_TOKEN_ENC).apply()
    }

    var hubUrl: String
        get() = prefs.getString(KEY_HUB_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_HUB_URL, value).apply()

    var email: String
        get() = prefs.getString(KEY_EMAIL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_EMAIL, value).apply()

    fun loadDirectory(): Directory? {
        val raw = prefs.getString(KEY_DIRECTORY, null) ?: return null
        return runCatching { json.decodeFromString(Directory.serializer(), raw) }.getOrNull()
    }

    fun saveDirectory(directory: Directory?) {
        if (directory != null) {
            prefs.edit().putString(KEY_DIRECTORY, json.encodeToString(Directory.serializer(), directory)).apply()
        } else {
            prefs.edit().remove(KEY_DIRECTORY).apply()
        }
    }

    fun loadConfig(): SyncedConfig? {
        val raw = prefs.getString(KEY_CONFIG, null) ?: return null
        return runCatching { json.decodeFromString(SyncedConfig.serializer(), raw) }.getOrNull()
    }

    fun saveConfig(config: SyncedConfig?) {
        if (config != null) {
            prefs.edit().putString(KEY_CONFIG, json.encodeToString(SyncedConfig.serializer(), config)).apply()
        } else {
            prefs.edit().remove(KEY_CONFIG).apply()
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val existing = ks.getKey(ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val ALIAS = "crew_sync_hub_token_aes"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_TOKEN_ENC = "sync_token_enc"
        private const val KEY_HUB_URL = "sync_hub_url"
        private const val KEY_EMAIL = "sync_email"
        private const val KEY_DIRECTORY = "sync_directory"
        private const val KEY_CONFIG = "sync_config"

        /** Strips whitespace, line breaks, quotes, and an accidental `Bearer ` prefix. */
        fun cleanToken(raw: String): String {
            var trimmed = raw.trim()
            if (trimmed.lowercase().startsWith("bearer ")) {
                trimmed = trimmed.substring(7)
            }
            return trimmed.filterNot { it.isWhitespace() || it == '"' || it == '\'' }
        }
    }
}
