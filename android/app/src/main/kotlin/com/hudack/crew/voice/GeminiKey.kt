package com.hudack.crew.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.hudack.crew.kit.voice.GeminiLive
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The person's own Gemini API key, encrypted with an Android Keystore AES-256-GCM key.
 * Never leaves this phone except to Google, and is never logged.
 */
class GeminiKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences("crew_voice_secrets", Context.MODE_PRIVATE)

    fun load(): String? {
        val blob = prefs.getString(PREF_KEY, null) ?: return null
        val parts = blob.split(':', limit = 2)
        if (parts.size != 2) return null
        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(128, iv))
            val plain = String(cipher.doFinal(ct), StandardCharsets.UTF_8)
            plain.ifEmpty { null }
        }.getOrNull()
    }

    fun save(rawKey: String): Boolean {
        val cleaned = clean(rawKey)
        if (cleaned.isEmpty()) return false
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val ct = cipher.doFinal(cleaned.toByteArray(StandardCharsets.UTF_8))
            val iv = cipher.iv
            val encoded = Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(ct, Base64.NO_WRAP)
            prefs.edit().putString(PREF_KEY, encoded).apply()
            true
        }.getOrDefault(false)
    }

    fun delete() {
        prefs.edit().remove(PREF_KEY).apply()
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
        private const val ALIAS = "crew_gemini_api_key_aes"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREF_KEY = "gemini_api_key_enc"

        /** Removes spaces, line breaks and quotes that pasting can carry. */
        fun clean(key: String): String =
            key.filterNot { it.isWhitespace() || it == '"' || it == '\'' }

        /** Enough of the key to recognize: the last four characters. */
        fun hint(key: String): String = "\u2026" + key.takeLast(4)
    }
}

/** Non-secret voice preferences. */
class VoiceSettings(context: Context) {
    private val prefs = context.getSharedPreferences("crew_voice_settings", Context.MODE_PRIVATE)

    var voice: String
        get() = prefs.getString(KEY_VOICE, GeminiLive.DEFAULT_VOICE) ?: GeminiLive.DEFAULT_VOICE
        set(value) = prefs.edit().putString(KEY_VOICE, value).apply()

    /** BCP-47 language code, or empty string to follow the device's language. */
    var language: String
        get() = prefs.getString(KEY_LANGUAGE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LANGUAGE, value).apply()

    companion object {
        private const val KEY_VOICE = "voice_name"
        private const val KEY_LANGUAGE = "voice_language"
    }
}
