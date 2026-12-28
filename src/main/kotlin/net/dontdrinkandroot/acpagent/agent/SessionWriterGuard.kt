package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.tools.TEMP_SUFFIX
import net.dontdrinkandroot.acpagent.tools.moveAtomically
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

private val logger = KotlinLogging.logger {}

internal const val WRITER_LEASE_SUFFIX = ".lease"
internal const val WRITER_LOCK_FILE_NAME = ".writer.lock"
internal const val SESSION_WRITER_GUARD_CAPABILITY = "sessionWriterGuard"
internal const val THREAD_ACTIVE_WRITER_REASON = "thread_active_writer"

/** The atomic-write temp prefix shared with the session store; `SessionStore` sweeps these. */
private const val LEASE_TEMP_PREFIX = "session-"

/** The on-disk writer lease: `{pid, start_time, boot_id}` in snake case through [llmWireJson]. */
@Serializable
internal data class WriterLease(val pid: Long, val startTime: Long, val bootId: String) {
    fun toIdentity(): ProcessIdentity = ProcessIdentity(pid, startTime, bootId)

    companion object {
        fun of(identity: ProcessIdentity): WriterLease = WriterLease(identity.pid, identity.startTime, identity.bootId)
    }
}

/** The outcome of a claim: the caller now owns the session, or a live foreign process does. */
internal sealed interface WriterClaim {
    data class Acquired(val identity: ProcessIdentity) : WriterClaim
    data class HeldByOther(val holder: ProcessIdentity) : WriterClaim
}

/**
 * A lease or lock that cannot be written: fail-closed, the message names the path so the open
 * fails instead of serving the session unguarded.
 */
internal class SessionWriterException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * The `-32600` refusal for a session another live process holds. `data.reason` is the Air
 * contract's `thread_active_writer`, `data.sessionId` names the session and `data.details` names
 * the holder's PID; the message carries the user-facing sentence.
 */
internal fun activeWriterRefusal(sessionId: String, holder: ProcessIdentity): JsonRpcException =
    JsonRpcException(
        JsonRpcErrorCode.INVALID_REQUEST.code,
        "session \"$sessionId\" is already open in another agent process (pid ${holder.pid}); " +
                "close it there or continue the session there",
        buildJsonObject {
            put("reason", THREAD_ACTIVE_WRITER_REASON)
            put("sessionId", sessionId)
            put("details", "session $sessionId already has an active writer (pid ${holder.pid})")
        },
    )

/**
 * The JSON-RPC error for a lease or lock that cannot be written: fail-closed, the message names
 * the path, so the caller never serves the session unguarded.
 */
internal fun sessionWriterFailure(error: SessionWriterException): JsonRpcException =
    JsonRpcException(JsonRpcErrorCode.INTERNAL_ERROR.code, error.message ?: "session writer lease failed")

/**
 * One live writer per session record. The lease lives beside the record
 * (`<sessionsDir>/<id>.lease`), names the holding process ([ProcessIdentity]: PID, `/proc` start
 * time and boot id) and is replaced atomically. Claim and release are short critical sections
 * under one exclusive OS lock on `<sessionsDir>/.writer.lock` plus a JVM-wide monitor: an OS file
 * lock belongs to the whole JVM, and [FileChannel.lock] throws `OverlappingFileLockException`
 * for a second thread - of this guard or of another instance in the same process.
 * A lease whose process is gone, whose PID was reused, that was taken in another boot or that
 * cannot be decoded is stale and claimed by the next open; a live foreign holder is reported,
 * never removed. `SessionStore.list()` ignores the lease and the lock (only `*.json` is listed)
 * and the temp sweep only touches `session-*.tmp`.
 */
internal class SessionWriterGuard(
    val sessionsDir: Path,
    private val probe: ProcessProbe = ProcProcessProbe(),
) {

    /**
     * Takes the session's writer lease for this process. A missing, corrupt, stale or own lease
     * is rewritten ours; a live foreign lease is reported and left in place.
     */
    fun claim(sessionId: String): WriterClaim = withLeaseLock {
        val own = ownIdentity()
        val existing = readLease(sessionId)
        if (existing != null && existing != own && probe.isAlive(existing)) {
            return@withLeaseLock WriterClaim.HeldByOther(existing)
        }
        writeLease(sessionId, own)
        WriterClaim.Acquired(own)
    }

    /** Deletes the session's lease, but only when it names this process. */
    fun release(sessionId: String) {
        withLeaseLock {
            val existing = readLease(sessionId) ?: return@withLeaseLock
            if (existing != ownIdentity()) return@withLeaseLock
            deleteLeaseFile(sessionId)
        }
    }

    /** The live foreign process holding the session's lease, or null when free, stale or own. */
    fun holder(sessionId: String): ProcessIdentity? = withLeaseLock {
        val existing = readLease(sessionId) ?: return@withLeaseLock null
        if (existing == ownIdentity() || !probe.isAlive(existing)) return@withLeaseLock null
        existing
    }

    /**
     * Removes a lease that is not held by another live process (stale, corrupt or own); a live
     * foreign lease stays. Used by `session/delete` of a session not open in this process.
     */
    fun deleteLeaseIfNotHeld(sessionId: String) {
        withLeaseLock {
            val existing = readLease(sessionId) ?: return@withLeaseLock
            if (existing != ownIdentity() && probe.isAlive(existing)) return@withLeaseLock
            deleteLeaseFile(sessionId)
        }
    }

    /** Fail-closed: an unreadable own identity is a writer failure like an unwritable lease. */
    private fun ownIdentity(): ProcessIdentity = try {
        probe.current()
    } catch (e: RuntimeException) {
        throw SessionWriterException("Cannot read the own process identity: ${e.message}", e)
    }

    private fun leasePath(sessionId: String): Path = sessionsDir.resolve("$sessionId$WRITER_LEASE_SUFFIX")

    private fun readLease(sessionId: String): ProcessIdentity? {
        val path = leasePath(sessionId)
        if (!Files.isRegularFile(path)) return null
        return runCatching { llmWireJson.decodeFromString<WriterLease>(Files.readString(path)) }
            .getOrElse {
                logger.warn(it) { "Treating undecodable session writer lease $path as stale" }
                return null
            }
            .toIdentity()
    }

    private fun writeLease(sessionId: String, identity: ProcessIdentity) {
        val path = leasePath(sessionId)
        val temp = try {
            Files.createTempFile(sessionsDir, LEASE_TEMP_PREFIX, TEMP_SUFFIX)
        } catch (e: IOException) {
            throw SessionWriterException("Cannot write session writer lease \"$path\": ${e.message}", e)
        }
        try {
            runCatching { Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------")) }
            Files.writeString(temp, llmWireJson.encodeToString(WriterLease.of(identity)))
            moveAtomically(temp, path)
        } catch (e: IOException) {
            throw SessionWriterException("Cannot write session writer lease \"$path\": ${e.message}", e)
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun deleteLeaseFile(sessionId: String) {
        val path = leasePath(sessionId)
        try {
            Files.deleteIfExists(path)
        } catch (e: IOException) {
            throw SessionWriterException("Cannot delete session writer lease \"$path\": ${e.message}", e)
        }
    }

    private fun <T> withLeaseLock(block: () -> T): T = synchronized(jvmMonitor) {
        val lockPath = sessionsDir.resolve(WRITER_LOCK_FILE_NAME)
        try {
            Files.createDirectories(sessionsDir)
            runCatching { Files.setPosixFilePermissions(sessionsDir, PosixFilePermissions.fromString("rwx------")) }
        } catch (e: IOException) {
            throw SessionWriterException("Cannot create session writer directory \"$sessionsDir\": ${e.message}", e)
        }
        val channel = try {
            FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        } catch (e: IOException) {
            throw SessionWriterException("Cannot open session writer lock \"$lockPath\": ${e.message}", e)
        }
        channel.use {
            runCatching { Files.setPosixFilePermissions(lockPath, PosixFilePermissions.fromString("rw-------")) }
            val lock: FileLock = try {
                channel.lock()
            } catch (e: IOException) {
                throw SessionWriterException("Cannot lock session writer lock \"$lockPath\": ${e.message}", e)
            } catch (e: OverlappingFileLockException) {
                throw SessionWriterException("Session writer lock \"$lockPath\" is already held in this process", e)
            }
            try {
                block()
            } finally {
                runCatching { lock.release() }
            }
        }
    }

    private companion object {
        /** The JVM's monitor: an OS file lock is held per process, not per guard instance. */
        val jvmMonitor = Any()
    }
}
