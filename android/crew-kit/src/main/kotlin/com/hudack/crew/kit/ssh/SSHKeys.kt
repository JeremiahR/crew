package com.hudack.crew.kit.ssh

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.util.Base64

/**
 * OpenSSH key encoding, fingerprinting, and ECDSA P-256 signing (RFC 5656).
 * Works with both standard JCA keys (JVM tests) and non-exportable Android Keystore keys.
 */
object SSHKeys {
    const val ECDSA_P256_ALG = "ecdsa-sha2-nistp256"
    private const val CURVE_NAME = "nistp256"

    /** Encodes a P-256 [ECPublicKey] into its OpenSSH wire blob. */
    fun publicKeyBlob(publicKey: ECPublicKey): ByteArray {
        val point = publicKey.w
        val x = unsignedFixed(point.affineX, 32)
        val y = unsignedFixed(point.affineY, 32)
        val q = ByteArray(65)
        q[0] = 0x04
        System.arraycopy(x, 0, q, 1, 32)
        System.arraycopy(y, 0, q, 33, 32)

        val out = ByteArrayOutputStream()
        writeSshString(out, ECDSA_P256_ALG)
        writeSshString(out, CURVE_NAME)
        writeSshBytes(out, q)
        return out.toByteArray()
    }

    /** Formats a raw OpenSSH key blob as `"<type> <base64>"`. */
    fun openSshPublicKey(blob: ByteArray): String {
        val type = readSshString(blob) ?: ""
        return "$type ${Base64.getEncoder().encodeToString(blob)}"
    }

    /** Formats a P-256 [ECPublicKey] as `"ecdsa-sha2-nistp256 AAAA..."`. */
    fun openSshPublicKey(publicKey: ECPublicKey): String =
        "$ECDSA_P256_ALG ${Base64.getEncoder().encodeToString(publicKeyBlob(publicKey))}"

    /** A public key as a line of `authorized_keys`. */
    fun authorizedKey(publicKey: ECPublicKey, comment: String = "crew-android"): String =
        "${openSshPublicKey(publicKey)} $comment"

    /**
     * The shell command that authorizes [authorizedKey] on a computer, restricted to
     * running `crewd --stdio` with a cross-platform `PATH` (always `~/.local/bin`,
     * plus macOS `Crew.app` / Homebrew / `/usr/local/bin` only when `crewd` is
     * installed there) and safe `~/.ssh` permissions. Avoids `sh -lc` so a broken
     * login profile cannot lock the phone out.
     */
    fun installCommand(authorizedKey: String): String {
        val script =
            "p=\"\\\$HOME/.local/bin\"; " +
                "[ -x \"\$HOME/Applications/Crew.app/Contents/MacOS/crewd\" ] && " +
                "p=\"\$p:\\\$HOME/Applications/Crew.app/Contents/MacOS\"; " +
                "for d in /Applications/Crew.app/Contents/MacOS /opt/homebrew/bin /usr/local/bin; do " +
                "[ -x \"\$d/crewd\" ] && p=\"\$p:\$d\"; done; " +
                "printf \"restrict,command=\\\"sh -c \\047PATH=%s:\\\$PATH exec crewd --stdio\\047\\\" %s\\n\" \"\$p\" \"\$1\""
        return "mkdir -p ~/.ssh && chmod 700 ~/.ssh && sh -c '$script' _ '$authorizedKey' >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"
    }

    /**
     * The shell command that authorizes [authorizedKey] on a computer without command
     * restrictions, with safe `~/.ssh` permissions.
     */
    fun unrestrictedInstallCommand(authorizedKey: String): String =
        "mkdir -p ~/.ssh && chmod 700 ~/.ssh && echo '$authorizedKey' >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"

    /** A key's fingerprint as OpenSSH shows it: `"SHA256:..."`. */
    fun fingerprint(publicKey: ECPublicKey): String = fingerprint(publicKeyBlob(publicKey))

    fun fingerprint(blob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    fun fingerprint(openSSH: String): String {
        val fields = openSSH.trim().split(Regex("\\s+"))
        if (fields.size < 2) return ""
        val blob = try {
            Base64.getDecoder().decode(fields[1])
        } catch (_: IllegalArgumentException) {
            return ""
        }
        return fingerprint(blob)
    }

    /**
     * Signs [data] with an ECDSA P-256 [KeyPair] (including hardware-backed Android Keystore keys)
     * and encodes the signature in RFC 5656 SSH wire format: `string alg || string (mpint r || mpint s)`.
     */
    fun signEcdsaP256(keyPair: KeyPair, data: ByteArray): ByteArray {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(data)
        val der = signer.sign()
        val (r, s) = parseDerSignature(der)

        val inner = ByteArrayOutputStream()
        writeSshBytes(inner, r.toByteArray())
        writeSshBytes(inner, s.toByteArray())

        val outer = ByteArrayOutputStream()
        writeSshString(outer, ECDSA_P256_ALG)
        writeSshBytes(outer, inner.toByteArray())
        return outer.toByteArray()
    }

    /** Parses ASN.1 DER `SEQUENCE { INTEGER r, INTEGER s }`. */
    internal fun parseDerSignature(der: ByteArray): Pair<BigInteger, BigInteger> {
        var i = 0
        require(der.size >= 8 && der[i++].toInt() == 0x30) { "Invalid DER sequence" }
        var seqLen = der[i++].toInt() and 0xff
        if ((seqLen and 0x80) != 0) {
            val count = seqLen and 0x7f
            seqLen = 0
            repeat(count) { seqLen = (seqLen shl 8) or (der[i++].toInt() and 0xff) }
        }
        require(der[i++].toInt() == 0x02) { "Invalid DER r integer" }
        val rLen = der[i++].toInt() and 0xff
        val r = BigInteger(1, der.copyOfRange(i, i + rLen))
        i += rLen
        require(der[i++].toInt() == 0x02) { "Invalid DER s integer" }
        val sLen = der[i++].toInt() and 0xff
        val s = BigInteger(1, der.copyOfRange(i, i + sLen))
        return r to s
    }

    internal fun writeSshString(out: ByteArrayOutputStream, text: String) {
        writeSshBytes(out, text.toByteArray(StandardCharsets.US_ASCII))
    }

    internal fun writeSshBytes(out: ByteArrayOutputStream, bytes: ByteArray) {
        val n = bytes.size
        out.write((n ushr 24) and 0xff)
        out.write((n ushr 16) and 0xff)
        out.write((n ushr 8) and 0xff)
        out.write(n and 0xff)
        out.write(bytes)
    }

    internal fun readSshString(blob: ByteArray): String? {
        if (blob.size < 4) return null
        val len = ((blob[0].toInt() and 0xff) shl 24) or
            ((blob[1].toInt() and 0xff) shl 16) or
            ((blob[2].toInt() and 0xff) shl 8) or
            (blob[3].toInt() and 0xff)
        if (len < 0 || 4 + len > blob.size) return null
        return String(blob, 4, len, StandardCharsets.US_ASCII)
    }

    private fun unsignedFixed(value: BigInteger, size: Int): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(size)
        if (raw.size >= size) {
            System.arraycopy(raw, raw.size - size, out, 0, size)
        } else {
            System.arraycopy(raw, 0, out, size - raw.size, raw.size)
        }
        return out
    }
}
