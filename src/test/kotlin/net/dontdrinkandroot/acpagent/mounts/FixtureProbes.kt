package net.dontdrinkandroot.acpagent.mounts

/**
 * A [HostProbes] answering from a declared fixture tree instead of the machine running the
 * tests: [directories] and [files] exist. This keeps resolution independent of the host.
 */
class FixtureProbes(
    directories: List<String>,
    files: List<String>,
    private val symbolicLinks: Map<String, String> = emptyMap(),
) : HostProbes {

    private val directories = mutableSetOf<String>()
    private val files = mutableSetOf<String>()

    init {
        directories.forEach { addWithParents(it) }
        files.forEach { path ->
            parentOf(path)?.let { addWithParents(it) }
            this.files += path
        }
    }

    override fun isDirectory(path: String): Boolean = path in directories

    override fun isRegularFile(path: String): Boolean = path in files

    override fun childDirectoryNames(parent: String): List<String> =
        directories
            .filter { parentOf(it) == parent }
            .map { it.substringAfterLast('/') }
            .sorted()

    override fun symbolicLinkTarget(path: String): String? = symbolicLinks[path]

    private fun addWithParents(path: String) {
        var current: String? = path.trimEnd('/')
        while (current != null && current.isNotEmpty()) {
            if (!directories.add(current)) return
            current = parentOf(current)
        }
    }

    private fun parentOf(path: String): String? {
        val normalized = path.trimEnd('/')
        val index = normalized.lastIndexOf('/')
        return when {
            index < 0 -> null
            index == 0 -> null
            else -> normalized.substring(0, index)
        }
    }
}
