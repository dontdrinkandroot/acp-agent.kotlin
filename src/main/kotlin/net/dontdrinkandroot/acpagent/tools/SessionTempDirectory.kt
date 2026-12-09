package net.dontdrinkandroot.acpagent.tools

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** A session temp directory that cannot be prepared: the session is refused, like a bad scratch dir. */
internal class SessionTempDirectoryException(message: String) : Exception(message)

private val OWNER_ONLY = PosixFilePermissions.fromString("rwx------")

/**
 * Prepares the session's own `/tmp` directory - `<scratch>/tmp/<sessionId>` - for the command
 * view (design decision 17): session assembly owns the creation (a composition must not write to
 * the host), `0700`, verified like the scratch directory, created if missing and reused when it
 * exists, so a restored session keeps its `/tmp` content. The scratch directory is the agent's
 * own read-trust root already, so the subdirectory needs no second trust decision - but a
 * symlink here would redirect the mount, so it is refused.
 */
internal fun prepareSessionTempDirectory(scratchDir: String, sessionId: String): String {
    if (sessionId.isEmpty() || sessionId.contains('/') || sessionId == "." || sessionId == "..") {
        throw SessionTempDirectoryException("the session id '$sessionId' is not usable as a directory name")
    }
    val parent = Path.of(scratchDir, "tmp")
    val directory = parent.resolve(sessionId)
    try {
        Files.createDirectories(parent)
        Files.setPosixFilePermissions(parent, OWNER_ONLY)
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(OWNER_ONLY))
        }
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw SessionTempDirectoryException("the session temp directory '$directory' is not a directory")
        }
        Files.setPosixFilePermissions(directory, OWNER_ONLY)
    } catch (e: SessionTempDirectoryException) {
        throw e
    } catch (e: Exception) {
        throw SessionTempDirectoryException(
            "cannot prepare the session temp directory '$directory': ${e.message ?: e.javaClass.simpleName}"
        )
    }
    return directory.toRealPath().toString()
}

/**
 * Removes a session temp directory best-effort. Cleanup is hygiene, not part of the boundary
 * (the view is composed per command, so a leftover directory changes nothing about what a
 * command sees): the caller removes it only when that session runs no turn, and a failure is
 * ignored - no sweeper, no retry.
 */
internal fun removeSessionTempDirectory(directory: String?) {
    if (directory == null) return
    runCatching {
        Files.walk(Path.of(directory)).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}
