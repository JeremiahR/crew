package com.hudack.crew.kit

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

/**
 * Integration tests against a real crewd binary (`$CREWD`, or `<repo>/build/crewd` if built).
 */
class CrewdTests {
    private val fakeClaude =
        """printf 'hello from the fake agent\n'; while IFS= read -r line; do printf 'got: %s\n' "${'$'}line"; done"""

    private var folder: File? = null
    private val executor = Executors.newSingleThreadExecutor()
    private var connection: Connection? = null

    private fun findCrewd(): String? {
        System.getenv("CREWD")?.takeIf { it.isNotEmpty() && File(it).canExecute() }?.let { return it }
        val local = CodingTests.findRepoRoot().resolve("build/crewd")
        return if (local.canExecute()) local.absolutePath else null
    }

    @BeforeEach
    fun setUp() {
        val crewd = findCrewd()
        assumeTrue(crewd != null, "Build crewd or set CREWD to run integration tests against crewd.")

        val tmp = Files.createTempDirectory("crewkit-android-").toFile()
        File(tmp, "project").mkdirs()
        folder = tmp

        val env = HashMap(System.getenv())
        env["HOME"] = tmp.absolutePath
        env["CREW_SOCKET"] = File(tmp, "crewd.sock").absolutePath
        env["CREW_STATE"] = File(tmp, "state").absolutePath
        env["CREW_SCOPE"] = "0"
        env["CREW_PROGRAM_CLAUDE"] = fakeClaude

        connection = Connection(executor) { ProcessTransport(crewd!!, environment = env) }
    }

    @AfterEach
    fun tearDown() {
        val conn = connection
        if (conn != null) {
            on { conn.shutdown() }
            Thread.sleep(300)
            on { conn.disconnect() }
        }
        executor.shutdownNow()
        folder?.deleteRecursively()
    }

    private fun <T> on(block: () -> T): T {
        val task = FutureTask(block)
        executor.execute(task)
        return task.get()
    }

    private fun waitFor(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (on(condition)) return
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    private fun create(dir: String): Result<String> {
        var res: Result<String>? = null
        on { connection!!.create(agent = "claude", directory = dir) { res = it } }
        waitFor("create reply") { res != null }
        return res!!
    }

    @Test
    fun talksToAnAgentThroughCrewd() {
        val conn = connection!!
        on { conn.connect() }
        waitFor("welcome") { conn.isConnected }
        assertEquals(PROTOCOL_VERSION, on { conn.welcome?.version })
        assertEquals(folder!!.absolutePath, on { conn.welcome?.home })

        val id = create("~/project").getOrThrow()
        waitFor("agent in list") { conn.agent(id) != null }
        assertEquals("project", on { conn.agent(id)?.name })
        assertEquals("~/project", on { conn.displayPath(conn.agent(id)!!.directory) })
        assertEquals("~/project", on { conn.recent.firstOrNull()?.let(conn::displayPath) })

        on { conn.attach(id, rows = 12, columns = 50) }
        waitFor("agent greeting") { conn.screens[id]?.text?.contains("hello from the fake agent") == true }
        assertEquals(50, on { conn.screens[id]?.columns })
        waitFor("running") { conn.agent(id)?.running == true }

        on { conn.say(id, "approve it") }
        waitFor("say echo") { conn.screens[id]?.text?.contains("got: approve it") == true }

        on {
            conn.character(id, 'y'.code)
            conn.key(id, Key.ENTER)
        }
        waitFor("typed y") { conn.screens[id]?.text?.contains("got: y") == true }

        on { conn.attach(id, rows = 8, columns = 30) }
        waitFor("resized") { conn.screens[id]?.columns == 30 && conn.screens[id]?.rows == 8 }

        on { conn.rename(id, to = "Renamed") }
        waitFor("renamed") { conn.agent(id)?.name == "Renamed" }

        on { conn.close(id) }
        waitFor("closed") { conn.agent(id) == null && conn.screens[id] == null }
    }

    @Test
    fun catchesUpAfterReconnecting() {
        val conn = connection!!
        on { conn.connect() }
        waitFor("welcome") { conn.isConnected }
        val id = create("~/project").getOrThrow()
        on {
            conn.attach(id, rows = 10, columns = 40)
            conn.view(id)
        }
        waitFor("greeting") { conn.screens[id]?.text?.contains("hello from the fake agent") == true }

        // Reconnect; the agent stays alive in crewd.
        on { conn.connect() }
        waitFor("welcome again") { conn.isConnected }
        on { conn.say(id, "still here") }
        waitFor("answer after reconnect") { conn.screens[id]?.text?.contains("got: still here") == true }
    }

    @Test
    fun saysWhyCreateFailed() {
        val conn = connection!!
        on { conn.connect() }
        waitFor("welcome") { conn.isConnected }
        val result = create("~/nowhere")
        assertTrue(result.isFailure)
        val problem = result.exceptionOrNull() as CreateProblem
        assertEquals("missing", problem.code)
        assertNotNull(problem.message)
        assertNull(on { conn.agents.firstOrNull() })
    }
}
