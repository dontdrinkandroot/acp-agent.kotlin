package net.dontdrinkandroot.acpagent.agent

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProcessProbeTest {

    /** A `/proc/<pid>/stat` line with fields 3..21 filled plausibly and [startTime] as field 22. */
    private fun statLine(comm: String, startTime: Long, state: String = "S"): String {
        val fields3to21 = listOf(
            state, "1", "1", "0", "-1", "4194304", "0", "0", "0", "0",
            "0", "0", "0", "0", "0", "20", "0", "1", "0",
        )
        return "4242 ($comm) ${fields3to21.joinToString(" ")} $startTime 0 0"
    }

    @Test
    fun `the start time is field 22 read after the last closing parenthesis`() {
        assertEquals(123456L, parseProcessStartTime(statLine("acp-agent", 123456L)))
        assertEquals(123456L, parseProcessStartTime(statLine("weird (name) with spaces", 123456L)))
        assertEquals(123456L, parseProcessStartTime(statLine(")", 123456L)))
    }

    @Test
    fun `a missing or non-numeric start time field is null`() {
        assertNull(parseProcessStartTime(""))
        assertNull(parseProcessStartTime("4242 (short) S 1 2"))
        assertNull(parseProcessStartTime(statLine("acp-agent", 123456L).replace(" 123456 0 0", " x 0 0")))
    }

    @Test
    fun `the production probe reads the own identity from proc`() {
        val probe = ProcProcessProbe()
        val own = probe.current()
        assertEquals(ProcessHandle.current().pid(), own.pid)
        assertTrue(own.startTime > 0, "the own start time is read from /proc/<pid>/stat")
        assertTrue(probe.isAlive(own))
    }

    @Test
    fun `a spawned child is alive while it runs and gone after it exits`() {
        val probe = ProcProcessProbe()
        val child = ProcessBuilder("sleep", "5").start()
        val stat = Files.readString(Path.of("/proc/${child.pid()}/stat"))
        val startTime = assertNotNull(parseProcessStartTime(stat))
        val identity = ProcessIdentity(child.pid(), startTime, probe.current().bootId)
        try {
            assertTrue(probe.isAlive(identity))
            assertFalse(probe.isAlive(identity.copy(startTime = startTime + 1)), "a reused PID has another start time")
        } finally {
            child.destroyForcibly()
            child.waitFor()
        }
        assertFalse(probe.isAlive(identity), "a dead process is not alive")
    }

    @Test
    fun `a missing stat file means the process is gone`() {
        val emptyProc = Files.createTempDirectory("proc-fixture")
        val probe = ProcProcessProbe(procRoot = emptyProc)
        assertFalse(probe.isAlive(ProcessIdentity(42, 7, "")))
    }

    @Test
    fun `another boot id is stale while an empty one leaves the check to pid and start time`() {
        val root = Files.createTempDirectory("proc-fixture")
        Files.createDirectories(root.resolve("42"))
        Files.writeString(root.resolve("42").resolve("stat"), statLine("x", 7L))
        Files.writeString(root.resolve("boot_id"), "boot-b\n")
        val probe = ProcProcessProbe(procRoot = root, bootIdFile = root.resolve("boot_id"))

        assertTrue(probe.isAlive(ProcessIdentity(42, 7, "boot-b")))
        assertFalse(probe.isAlive(ProcessIdentity(42, 7, "boot-a")), "a lease from another boot is stale")
        assertTrue(probe.isAlive(ProcessIdentity(42, 7, "")), "an empty boot id leaves the check to PID and start time")
    }

    @Test
    fun `an unreadable boot id reads as the empty string and leaves the check to pid and start time`() {
        val probe = ProcProcessProbe(bootIdFile = Path.of("/nonexistent/boot_id"))
        val own = probe.current()
        assertEquals("", own.bootId)
        assertTrue(probe.isAlive(own))
        assertFalse(probe.isAlive(own.copy(startTime = own.startTime + 1)))
    }
}
