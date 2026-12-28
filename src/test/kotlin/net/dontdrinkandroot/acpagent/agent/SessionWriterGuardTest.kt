package net.dontdrinkandroot.acpagent.agent

import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.STALE_TEMP_AGE_MILLIS
import net.dontdrinkandroot.acpagent.tools.sweepStaleTempFiles
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Pins("session-lifecycle", "A session record has one live writer at a time")
@Pins("session-lifecycle", "A lease that cannot be taken refuses the open")
@Pins("session-lifecycle", "A missing, corrupt or dead writer frees the session")
class SessionWriterGuardTest {

    private val sessionId = "sess_0000000000000001"
    private val first = ProcessIdentity(100, 1000, "boot-a")
    private val second = ProcessIdentity(200, 2000, "boot-a")

    private fun probe(current: ProcessIdentity, vararg live: ProcessIdentity) =
        FakeProcessProbe(current, live.associateBy { it.pid }.toMutableMap())

    private fun leaseFile(dir: Path) = dir.resolve("$sessionId.lease")

    @Test
    fun `claim writes the lease and release removes it`() {
        val dir = Files.createTempDirectory("writer-guard")
        val guard = SessionWriterGuard(dir, probe(first, first))

        assertEquals(WriterClaim.Acquired(first), guard.claim(sessionId))

        val lease = leaseFile(dir)
        assertTrue(Files.isRegularFile(lease))
        assertEquals("""{"pid":100,"start_time":1000,"boot_id":"boot-a"}""", Files.readString(lease))
        assertEquals("[OWNER_READ, OWNER_WRITE]", Files.getPosixFilePermissions(lease).toString())
        assertNull(guard.holder(sessionId), "the own lease is no foreign holder")

        guard.release(sessionId)
        assertFalse(Files.exists(lease))
    }

    @Test
    fun `a second live writer gets the holder and the foreign lease survives a release`() {
        val dir = Files.createTempDirectory("writer-guard")
        assertEquals(WriterClaim.Acquired(first), SessionWriterGuard(dir, probe(first, first)).claim(sessionId))

        val secondProbe = probe(second, first, second)
        val secondGuard = SessionWriterGuard(dir, secondProbe)
        assertEquals(WriterClaim.HeldByOther(first), secondGuard.claim(sessionId))
        assertEquals(first, secondGuard.holder(sessionId))
        secondGuard.release(sessionId)
        assertTrue(Files.exists(leaseFile(dir)), "a release must never remove a live foreign lease")
    }

    @Test
    fun `a dead holder frees the session and the next open claims it`() {
        val dir = Files.createTempDirectory("writer-guard")
        SessionWriterGuard(dir, probe(first, first)).claim(sessionId)

        val next = SessionWriterGuard(dir, probe(second, second))
        assertEquals(WriterClaim.Acquired(second), next.claim(sessionId))
        assertTrue(Files.readString(leaseFile(dir)).contains("\"pid\":200"))
    }

    @Test
    fun `a reused pid with another start time is stale`() {
        val dir = Files.createTempDirectory("writer-guard")
        SessionWriterGuard(dir, probe(first, first)).claim(sessionId)

        val reused = ProcessIdentity(100, 9999, "boot-a")
        val next = SessionWriterGuard(dir, probe(second, reused, second))
        assertEquals(WriterClaim.Acquired(second), next.claim(sessionId))
        assertTrue(Files.readString(leaseFile(dir)).contains("\"pid\":200"))
    }

    @Test
    fun `a lease from another boot is stale`() {
        val dir = Files.createTempDirectory("writer-guard")
        SessionWriterGuard(dir, probe(first, first)).claim(sessionId)

        val rebooted = ProcessIdentity(100, 1000, "boot-b")
        val next = SessionWriterGuard(dir, probe(second, rebooted, second))
        assertEquals(WriterClaim.Acquired(second), next.claim(sessionId))
        assertTrue(Files.readString(leaseFile(dir)).contains("\"pid\":200"))
    }

    @Test
    fun `a corrupt lease is replaced`() {
        val dir = Files.createTempDirectory("writer-guard")
        Files.writeString(leaseFile(dir), "not a lease")

        val guard = SessionWriterGuard(dir, probe(first, first))
        assertEquals(WriterClaim.Acquired(first), guard.claim(sessionId))
        assertEquals("""{"pid":100,"start_time":1000,"boot_id":"boot-a"}""", Files.readString(leaseFile(dir)))
    }

    @Test
    fun `deleteLeaseIfNotHeld removes a stale or own lease and keeps a live foreign one`() {
        val dir = Files.createTempDirectory("writer-guard")
        SessionWriterGuard(dir, probe(first, first)).claim(sessionId)

        val liveForeign = SessionWriterGuard(dir, probe(second, first, second))
        liveForeign.deleteLeaseIfNotHeld(sessionId)
        assertTrue(Files.exists(leaseFile(dir)), "a live foreign lease must survive")

        val deadForeign = SessionWriterGuard(dir, probe(second, second))
        deadForeign.deleteLeaseIfNotHeld(sessionId)
        assertFalse(Files.exists(leaseFile(dir)), "a stale lease is removed")

        SessionWriterGuard(dir, probe(second, second)).claim(sessionId)
        SessionWriterGuard(dir, probe(second, second)).deleteLeaseIfNotHeld(sessionId)
        assertFalse(Files.exists(leaseFile(dir)), "the own lease is removed")
    }

    @Test
    fun `the lease and the lock are invisible to the session store and the temp sweep`() {
        val dir = Files.createTempDirectory("writer-guard")
        SessionWriterGuard(dir, probe(first, first)).claim(sessionId)
        assertTrue(Files.exists(dir.resolve(WRITER_LOCK_FILE_NAME)))
        assertTrue(Files.exists(leaseFile(dir)))

        assertTrue(SessionStore(dir).list().isEmpty(), "list() must only read *.json records")
        sweepStaleTempFiles(dir, "session-", System.currentTimeMillis() + 2 * STALE_TEMP_AGE_MILLIS)
        assertTrue(Files.exists(leaseFile(dir)), "the temp sweep must not treat the lease as debris")
        assertTrue(Files.exists(dir.resolve(WRITER_LOCK_FILE_NAME)))
    }

    @Test
    fun `a lease that cannot be written fails closed naming the path`() {
        val dir = Files.createTempDirectory("writer-guard")
        val blockedLease = Files.createDirectory(leaseFile(dir))
        val guard = SessionWriterGuard(dir, probe(first, first))

        val error = assertFailsWith<SessionWriterException> { guard.claim(sessionId) }
        assertTrue(error.message.orEmpty().contains(blockedLease.toString()), error.message)
        assertTrue(Files.isDirectory(blockedLease), "the obstacle is left untouched")
    }

    @Test
    fun `a lock that cannot be opened fails closed naming the path`() {
        val dir = Files.createTempDirectory("writer-guard")
        val blockedLock = Files.createDirectory(dir.resolve(WRITER_LOCK_FILE_NAME))
        val guard = SessionWriterGuard(dir, probe(first, first))

        val error = assertFailsWith<SessionWriterException> { guard.claim(sessionId) }
        assertTrue(error.message.orEmpty().contains(blockedLock.toString()), error.message)
        assertFalse(Files.exists(leaseFile(dir)), "no lease is written without the lock")
    }
}
