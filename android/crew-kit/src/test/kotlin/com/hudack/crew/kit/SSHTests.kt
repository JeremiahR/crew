package com.hudack.crew.kit.ssh

import com.hudack.crew.kit.Connection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

class SSHTests {
    private fun generateP256(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    @Test
    fun parsesAddresses() {
        assertEquals(SSHEndpoint(host = "box", user = "dev"), SSHEndpoint.parse("dev@box"))
        assertEquals(SSHEndpoint(host = "box", port = 2222, user = "dev"), SSHEndpoint.parse(" dev@box:2222 "))
        assertEquals(SSHEndpoint(host = "::1", port = 2222, user = "dev"), SSHEndpoint.parse("dev@[::1]:2222"))
        assertEquals(SSHEndpoint(host = "fe80::1", user = "dev"), SSHEndpoint.parse("dev@fe80::1"))
        assertNull(SSHEndpoint.parse("box"))
        assertNull(SSHEndpoint.parse("dev@box:0"))
        assertNull(SSHEndpoint.parse("dev@box:70000"))
        assertEquals("dev@[::1]:2222", SSHEndpoint(host = "::1", port = 2222, user = "dev").description)
    }

    @Test
    fun fingerprintsAndSignsP256AsOpenSSHDoes() {
        val kp = generateP256()
        val pub = kp.public as ECPublicKey
        val fp = SSHKeys.fingerprint(pub)
        assertTrue(fp.startsWith("SHA256:"))
        assertEquals(7 + 43, fp.length)
        val authorized = SSHKeys.authorizedKey(pub)
        assertTrue(authorized.startsWith("ecdsa-sha2-nistp256 AAAA"))
        assertTrue(authorized.endsWith(" crew-android"))
        assertEquals(fp, SSHKeys.fingerprint(authorized))

        // Signing produces valid RFC 5656 wire blob starting with algorithm string.
        val sig = SSHKeys.signEcdsaP256(kp, "test payload".toByteArray())
        assertEquals("ecdsa-sha2-nistp256", SSHKeys.readSshString(sig))
    }

    @Test
    fun hostKeyPinLearnsOnceThenEnforces() {
        val learned = ArrayList<String>()
        val pin = HostKeyPin(null) { learned.add(it) }
        assertTrue(pin.check("ssh-ed25519 AAAA1"))
        assertEquals(listOf("ssh-ed25519 AAAA1"), learned)
        assertEquals("ssh-ed25519 AAAA1", pin.pinned)
        assertTrue(pin.check("ssh-ed25519 AAAA1"))
        assertEquals(1, learned.size)
        assertFalse(pin.check("ssh-ed25519 AAAA2"))
    }

    @Test
    fun runsCrewdOverRealSshdWhenConfigured() {
        val target = System.getenv("CREW_SSH_TEST")
        val authFile = System.getenv("CREW_SSH_AUTHORIZED_KEYS")
        assumeTrue(!target.isNullOrEmpty() && !authFile.isNullOrEmpty(), "Set CREW_SSH_TEST and CREW_SSH_AUTHORIZED_KEYS to test over ssh.")

        val command = System.getenv("CREW_SSH_COMMAND")?.takeIf { it.isNotEmpty() }
            ?: com.hudack.crew.kit.CREWD_REMOTE_COMMAND
        val endpoint = SSHEndpoint.parse(target!!)!!
        val kp = generateP256()
        File(authFile!!).writeText(SSHKeys.authorizedKey(kp.public as ECPublicKey) + "\n")

        val executor = Executors.newSingleThreadExecutor()
        try {
            fun <T> on(block: () -> T): T = FutureTask(block).also { executor.execute(it) }.get()
            fun waitFor(what: String, timeoutMs: Long = 15_000, cond: () -> Boolean) {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    if (on(cond)) return
                    Thread.sleep(20)
                }
                throw AssertionError("Timed out waiting for $what")
            }

            val learned = ArrayList<String>()
            val pin = HostKeyPin(null) { learned.add(it) }
            val conn = Connection(executor) {
                SSHTransport(endpoint = endpoint, keyPair = kp, command = command, checkHostKey = pin::check)
            }
            on { conn.connect() }
            waitFor("welcome over ssh") { conn.isConnected }
            assertEquals(1, learned.size)
            assertEquals(pin.pinned, learned.first())

            // Changed host key is refused.
            val badConn = Connection(executor) {
                SSHTransport(endpoint = endpoint, keyPair = kp, command = command) { false }
            }
            on { badConn.connect() }
            waitFor("refused host key") { badConn.state is Connection.State.Failed }
            val reason = (on { badConn.state } as Connection.State.Failed).reason ?: ""
            assertTrue(reason.contains("host key isn't the one it had"), reason)

            // Refused key is reported clearly.
            val otherKp = generateP256()
            val refusedConn = Connection(executor) {
                SSHTransport(endpoint = endpoint, keyPair = otherKp, command = command) { true }
            }
            on { refusedConn.connect() }
            waitFor("refused auth") { refusedConn.state is Connection.State.Failed }
            val authReason = (on { refusedConn.state } as Connection.State.Failed).reason ?: ""
            assertTrue(authReason.contains("didn't accept"), authReason)

            // Missing crewd reports stderr clearly.
            val missingConn = Connection(executor) {
                SSHTransport(endpoint = endpoint, keyPair = kp, command = "sh -lc 'exec nonexistent-crewd --stdio'") { true }
            }
            on { missingConn.connect() }
            waitFor("missing crewd") { missingConn.state is Connection.State.Failed }
            val missingReason = (on { missingConn.state } as Connection.State.Failed).reason ?: ""
            assertTrue(com.hudack.crew.kit.crewdIsMissing(missingReason), missingReason)

            on { conn.shutdown() }
            Thread.sleep(200)
            on { conn.disconnect() }
        } finally {
            executor.shutdownNow()
        }
    }
}
