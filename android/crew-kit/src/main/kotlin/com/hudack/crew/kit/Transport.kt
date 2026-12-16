package com.hudack.crew.kit

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A byte stream to `crewd --stdio`: over ssh in the app, a local process in tests,
 * and later the hub's relay.
 *
 * Callbacks may arrive on any thread. After `onClose`, nothing more is delivered.
 */
interface Transport {
    fun start(onReceive: (ByteArray) -> Unit, onClose: (reason: String?) -> Unit)
    fun send(bytes: ByteArray)
    fun close()
}

/**
 * The command that runs crewd's relay on another computer, exactly as the desktop window
 * and iPhone app run it (Backend::remoteCommand in src/backend.cpp): crewd on the PATH
 * the person's own login shell gives, as a hint only, so a broken profile can't keep the
 * computer out of reach, plus ~/.local/bin and Crew.app on macOS.
 */
const val CREWD_REMOTE_COMMAND =
    """sh -c 'p=${'$'}("${'$'}{SHELL:-sh}" -lc env </dev/null 2>/dev/null | sed -n "s/^PATH=//p" | tail -n 1); [ -n "${'$'}p" ] && PATH=${'$'}p; PATH="${'$'}HOME/.local/bin:/Applications/Crew.app/Contents/MacOS:${'$'}PATH"; export PATH; exec crewd --stdio'"""

/** Tells, from what a failed connection wrote on stderr, that crewd isn't installed there. */
fun crewdIsMissing(errors: String): Boolean {
    val lower = errors.lowercase()
    return lower.contains("crewd") && (lower.contains("not found") || lower.contains("no such file"))
}

/** Runs crewd (or any process speaking its protocol) locally, for JVM tests. */
class ProcessTransport(
    private val executable: String,
    private val arguments: List<String> = listOf("--stdio"),
    private val environment: Map<String, String>? = null,
) : Transport {
    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val errorLock = Any()
    private val errorBuf = ByteArrayOutputStream()
    @Volatile
    private var process: Process? = null

    override fun start(onReceive: (ByteArray) -> Unit, onClose: (String?) -> Unit) {
        val builder = ProcessBuilder(listOf(executable) + arguments)
        if (environment != null) {
            builder.environment().clear()
            builder.environment().putAll(environment)
        }
        val proc = try {
            builder.start()
        } catch (e: IOException) {
            finish(onClose, e.message ?: e.toString())
            return
        }
        process = proc

        val stderrThread = Thread({
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val n = proc.errorStream.read(buf)
                    if (n < 0) break
                    synchronized(errorLock) { errorBuf.write(buf, 0, n) }
                }
            } catch (_: IOException) {
            }
        }, "crew-process-stderr").apply {
            isDaemon = true
            start()
        }

        Thread({
            val buf = ByteArray(16384)
            try {
                while (true) {
                    val n = proc.inputStream.read(buf)
                    if (n < 0) break
                    if (n > 0) onReceive(buf.copyOf(n))
                }
            } catch (_: IOException) {
            } finally {
                try {
                    stderrThread.join(100)
                } catch (_: InterruptedException) {
                }
                finish(onClose, null)
            }
        }, "crew-process-stdout").apply {
            isDaemon = true
            start()
        }
    }

    private fun finish(onClose: (String?) -> Unit, reason: String?) {
        if (!closed.compareAndSet(false, true)) return
        val stderr = synchronized(errorLock) {
            String(errorBuf.toByteArray(), StandardCharsets.UTF_8).trim()
        }
        onClose(reason ?: stderr.ifEmpty { null })
    }

    override fun send(bytes: ByteArray) {
        if (closed.get()) return
        synchronized(writeLock) {
            if (closed.get()) return
            try {
                process?.outputStream?.apply {
                    write(bytes)
                    flush()
                }
            } catch (_: IOException) {
            }
        }
    }

    override fun close() {
        closed.set(true)
        synchronized(writeLock) {
            try {
                process?.outputStream?.close()
            } catch (_: IOException) {
            }
        }
        process?.destroy()
    }
}
