package net.dontdrinkandroot.acpagent.mounts

import java.nio.file.Files
import java.nio.file.Path

/**
 * The host queries a mount resolution needs. Production uses the real filesystem
 * ([RealHostProbes]); tests answer from a fixture tree, so a pinned composition never depends on
 * the machine running the tests.
 *
 * Shared by both renderers: the container plan and the per-command view resolve the same cache
 * table and validate it the same way, so a cache cannot work in one mode and fail in the other.
 */
interface HostProbes {
    fun isDirectory(path: String): Boolean

    fun exists(path: String): Boolean

    fun isRegularFile(path: String): Boolean

    /** `mkdir -p`; false when the directory cannot be created. */
    fun createDirectories(path: String): Boolean

    /** Child directory names of [parent], lexically sorted (the shell's glob order). */
    fun childDirectoryNames(parent: String): List<String>

    /**
     * The target of a symbolic link at [path] (as stored, possibly relative), or null when
     * [path] is not a link. The command view mirrors the host's merged-usr layout and resolves
     * an `/etc/resolv.conf` symlink with it, so the composition stays a pure function of facts.
     */
    fun symbolicLinkTarget(path: String): String?
}

class RealHostProbes : HostProbes {
    override fun isDirectory(path: String): Boolean = Files.isDirectory(Path.of(path))

    override fun exists(path: String): Boolean = Files.exists(Path.of(path))

    override fun isRegularFile(path: String): Boolean = Files.isRegularFile(Path.of(path))

    override fun createDirectories(path: String): Boolean =
        runCatching { Files.createDirectories(Path.of(path)) }.isSuccess

    override fun childDirectoryNames(parent: String): List<String> =
        runCatching {
            Files.list(Path.of(parent)).use { stream ->
                stream.filter { Files.isDirectory(it) }
                    .map { it.fileName.toString() }
                    .sorted()
                    .toList()
            }
        }.getOrDefault(emptyList())

    override fun symbolicLinkTarget(path: String): String? {
        val resolved = Path.of(path)
        if (!Files.isSymbolicLink(resolved)) return null
        return runCatching { Files.readSymbolicLink(resolved).toString() }.getOrNull()
    }
}
