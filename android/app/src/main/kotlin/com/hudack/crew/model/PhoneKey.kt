package com.hudack.crew.model

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import com.hudack.crew.kit.ssh.SSHKeys
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * This device's SSH key: a P-256 ECDSA key generated inside Android Keystore
 * (StrongBox / TEE when available), so the private key never leaves the device.
 */
class PhoneKey private constructor(
    val keyPair: KeyPair,
    val hardwareBacked: Boolean,
) {
    private val ecPublic: ECPublicKey get() = keyPair.public as ECPublicKey

    /** The line to add to `~/.ssh/authorized_keys`. */
    val authorizedKey: String get() = SSHKeys.authorizedKey(ecPublic, comment = "crew-android")

    val fingerprint: String get() = SSHKeys.fingerprint(ecPublic)

    /** The shell command that authorizes this key on a computer (restricted to crewd --stdio). */
    val installCommand: String
        get() = SSHKeys.installCommand(authorizedKey)

    /** The shell command that authorizes this key without command restrictions. */
    val unrestrictedInstallCommand: String
        get() = SSHKeys.unrestrictedInstallCommand(authorizedKey)

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val ALIAS = "crew_phone_ssh_p256"

        fun loadOrCreate(): PhoneKey {
            val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
            val existing = if (ks.containsAlias(ALIAS)) {
                val entry = ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
                entry?.let { KeyPair(it.certificate.publicKey, it.privateKey) }
            } else {
                null
            }
            val pair = existing ?: generate()
            return PhoneKey(pair, isHardwareBacked(pair))
        }

        private fun generate(): KeyPair {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    return generateWith(strongBox = true)
                } catch (_: StrongBoxUnavailableException) {
                    // Fall back to standard TEE AndroidKeyStore.
                } catch (_: Exception) {
                    // Some devices throw ProviderException instead of StrongBoxUnavailableException.
                }
            }
            return generateWith(strongBox = false)
        }

        private fun generateWith(strongBox: Boolean): KeyPair {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
            val builder = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
            if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                builder.setIsStrongBoxBacked(true)
            }
            kpg.initialize(builder.build())
            return kpg.generateKeyPair()
        }

        @Suppress("DEPRECATION")
        private fun isHardwareBacked(pair: KeyPair): Boolean = runCatching {
            val factory = KeyFactory.getInstance(pair.private.algorithm, PROVIDER)
            val info = factory.getKeySpec(pair.private, KeyInfo::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                    info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
            } else {
                info.isInsideSecureHardware
            }
        }.getOrDefault(false)
    }
}
