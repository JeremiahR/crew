package com.hudack.crew.kit.ssh

import com.hudack.crew.kit.CREWD_REMOTE_COMMAND
import com.hudack.crew.kit.Transport
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs a command on a computer over ssh, and is its stdin and stdout: by default
 * `crewd --stdio`, as the desktop window runs it.
 *
 * Uses mwiede/jsch with a custom JCA [Identity] so hardware-backed Android Keystore
 * ECDSA P-256 keys can sign SSH auth without ever exposing private key material.
 * All socket reads and writes run off the caller thread (required on Android).
 */
class SSHTransport(
    private val endpoint: SSHEndpoint,
    private val keyPair: KeyPair,
    private val command: String = CREWD_REMOTE_COMMAND,
    private val checkHostKey: (presented: String) -> Boolean,
) : Transport {
    sealed class Failure(override val message: String) : Exception(message) {
        class HostKeyChanged(presented: String) : Failure(
            "The computer's host key isn't the one it had (${SSHKeys.fingerprint(presented)}). " +
                "If you replaced it, remove the computer and add it again."
        )

        data object Refused : Failure("The computer didn't accept this phone's key.")
    }

    private val closed = AtomicBoolean(false)
    private val writeQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile
    private var session: Session? = null
    @Volatile
    private var channel: ChannelExec? = null
    @Volatile
    private var writerThread: Thread? = null
    @Volatile
    private var onCloseCallback: ((String?) -> Unit)? = null

    override fun start(onReceive: (ByteArray) -> Unit, onClose: (String?) -> Unit) {
        onCloseCallback = onClose
        Thread({
            runSsh(onReceive)
        }, "crew-ssh-${endpoint.host}").apply {
            isDaemon = true
            start()
        }
    }

    private fun runSsh(onReceive: (ByteArray) -> Unit) {
        var hostKeyFailure: String? = null
        try {
            val jsch = JSch()
            jsch.addIdentity(EcdsaKeyPairIdentity(keyPair), null)
            jsch.hostKeyRepository = object : HostKeyRepository {
                override fun check(host: String, key: ByteArray): Int {
                    val presented = SSHKeys.openSshPublicKey(key)
                    return if (checkHostKey(presented)) {
                        HostKeyRepository.OK
                    } else {
                        hostKeyFailure = Failure.HostKeyChanged(presented).message
                        HostKeyRepository.CHANGED
                    }
                }

                override fun add(hostkey: HostKey?, ui: UserInfo?) {}
                override fun remove(host: String?, type: String?) {}
                override fun remove(host: String?, type: String?, key: ByteArray?) {}
                override fun getKnownHostsRepositoryID(): String = "crew-pin"
                override fun getHostKey(): Array<HostKey> = emptyArray()
                override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
            }

            val s = jsch.getSession(endpoint.user, endpoint.host, endpoint.port)
            s.setConfig("StrictHostKeyChecking", "yes")
            s.setConfig("PreferredAuthentications", "publickey")
            s.setConfig("PubkeyAcceptedAlgorithms", "${SSHKeys.ECDSA_P256_ALG},ssh-ed25519,rsa-sha2-512,rsa-sha2-256")
            // Keepalive every 15s, 3 misses -> close (same as OpenSSH ServerAliveInterval=15).
            s.serverAliveInterval = 15_000
            s.serverAliveCountMax = 3
            session = s

            if (closed.get()) {
                s.disconnect()
                return
            }

            s.connect(15_000)

            if (closed.get()) {
                s.disconnect()
                return
            }

            val ch = s.openChannel("exec") as ChannelExec
            ch.setPty(false)
            ch.setCommand(command)
            val errBuf = ByteArrayOutputStream()
            ch.setErrStream(object : OutputStream() {
                override fun write(b: Int) {
                    synchronized(errBuf) { if (errBuf.size() < 8192) errBuf.write(b) }
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    synchronized(errBuf) {
                        val space = 8192 - errBuf.size()
                        if (space > 0) errBuf.write(b, off, minOf(len, space))
                    }
                }
            })

            val out = ch.outputStream
            val input = ch.inputStream
            channel = ch
            ch.connect(15_000)

            if (closed.get()) {
                ch.disconnect()
                s.disconnect()
                return
            }

            val writer = Thread({
                try {
                    while (!closed.get()) {
                        val chunk = writeQueue.take()
                        if (closed.get()) break
                        out.write(chunk)
                        // Batch any immediately queued writes before flushing.
                        while (!closed.get()) {
                            val next = writeQueue.poll() ?: break
                            out.write(next)
                        }
                        out.flush()
                    }
                } catch (_: InterruptedException) {
                    // Normal shutdown.
                } catch (e: IOException) {
                    if (!closed.get()) finish(describe(e), report = true)
                }
            }, "crew-ssh-write-${endpoint.host}").apply {
                isDaemon = true
                start()
            }
            writerThread = writer

            val buf = ByteArray(16384)
            while (!closed.get()) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) onReceive(buf.copyOf(n))
            }

            // Wait briefly for exit status and stderr to flush.
            var waited = 0
            while (!ch.isClosed && waited < 10) {
                Thread.sleep(20)
                waited++
            }
            val stderr = synchronized(errBuf) {
                String(errBuf.toByteArray(), StandardCharsets.UTF_8).trim()
            }
            val exitStatus = ch.exitStatus
            val reason = when {
                stderr.isNotEmpty() -> stderr
                exitStatus > 0 -> "crewd stopped, with exit code $exitStatus."
                else -> null
            }
            finish(reason, report = true)
        } catch (e: Exception) {
            val reason = hostKeyFailure ?: describe(e)
            finish(reason, report = true)
        }
    }

    override fun send(bytes: ByteArray) {
        if (closed.get() || bytes.isEmpty()) return
        writeQueue.offer(bytes)
    }

    override fun close() {
        finish(null, report = false)
    }

    private fun finish(reason: String?, report: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        val cb = onCloseCallback
        onCloseCallback = null
        writerThread?.interrupt()
        writerThread = null
        writeQueue.clear()
        try {
            channel?.disconnect()
        } catch (_: Exception) {
        }
        try {
            session?.disconnect()
        } catch (_: Exception) {
        }
        channel = null
        session = null
        if (report) cb?.invoke(reason)
    }

    companion object {
        internal fun describe(error: Throwable): String {
            if (error is Failure) return error.message
            val msg = error.message ?: ""
            val lower = msg.lowercase()
            return when {
                lower.contains("auth fail") || lower.contains("auth cancel") ->
                    Failure.Refused.message
                error is UnknownHostException || error.cause is UnknownHostException ->
                    "Couldn't find the computer: ${error.cause?.message ?: msg}"
                error is SocketTimeoutException || error.cause is SocketTimeoutException || lower.contains("timeout") ->
                    "Connecting took too long."
                error is JSchException && error.cause != null ->
                    "Couldn't connect: ${error.cause?.message ?: msg}"
                msg.isNotEmpty() -> msg
                else -> error.toString()
            }
        }
    }
}

/** Bridges any JCA ECDSA P-256 [KeyPair] (including Android Keystore) to JSch's [Identity]. */
private class EcdsaKeyPairIdentity(private val keyPair: KeyPair) : Identity {
    private val publicBlob: ByteArray = SSHKeys.publicKeyBlob(keyPair.public as ECPublicKey)

    override fun setPassphrase(passphrase: ByteArray?): Boolean = true
    override fun getPublicKeyBlob(): ByteArray = publicBlob.copyOf()
    override fun getSignature(data: ByteArray): ByteArray = SSHKeys.signEcdsaP256(keyPair, data)
    override fun getSignature(data: ByteArray, alg: String?): ByteArray = SSHKeys.signEcdsaP256(keyPair, data)
    override fun getAlgName(): String = SSHKeys.ECDSA_P256_ALG
    override fun getName(): String = "crew-android"
    override fun isEncrypted(): Boolean = false
    override fun clear() {}
}
