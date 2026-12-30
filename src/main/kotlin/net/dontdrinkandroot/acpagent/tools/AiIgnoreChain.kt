package net.dontdrinkandroot.acpagent.tools

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** The rule source of a chain: a `.aiignore` in the project, at any depth. */
internal const val AI_IGNORE_NAME = ".aiignore"

/** One parsed rule line, kept as written for the refusal text. */
internal class AiIgnoreRule(val text: String, val pattern: GlobPattern)

/**
 * The `.aiignore` chain of one turn: the rule files between a judged path's
 * chain root and its parent directory, read lazily on first need and cached
 * per directory - a failure included, so the second tool call of a turn repeats
 * the identical message instead of un-ignoring the file.
 *
 * The saved file on local disk is what governs (never the client's filesystem
 * proxy, which may see unsaved edits), and the policy's own read of a rule file
 * never surfaces in a tool result - a rule file is a policy input, not a tool
 * target.
 */
internal class AiIgnoreChain(
    private val cwd: Path,
    roots: List<Path>,
) {

    /** A judged path together with the chain it is judged by. */
    internal class Position(val root: Path, val path: Path)

    // Outer first, so the chain root is the outermost trusted directory.
    private val roots = roots.distinct().sortedBy { it.nameCount }
    private val parsed = mutableMapOf<Path, List<AiIgnoreRule>>()
    private val failures = mutableMapOf<Path, String>()

    /** The trusted directories that can root a chain, outermost first. */
    fun trustedRoots(): List<Path> = roots

    /**
     * Where the chain of [normalized] begins, or null when the path lies
     * outside every trusted directory - a tree reached through a one-off
     * permission prompt belongs to no project, so only the code floor governs
     * it. Containment is decided over resolved paths, exactly as the permission
     * check resolves them, so a tier reached through a link still roots the
     * chain. A spelling that already lies below a root keeps that root's chain
     * (a walk would otherwise pay a resolution per entry); the resolved spelling
     * forms a second position of its own, which the caller judges separately
     * when it follows links.
     */
    fun position(normalized: Path): Position? {
        // The spelling's own chain wins when it names a trusted root: a walk
        // judges thousands of entries, and only a path outside every root has
        // to be resolved to find the root it really belongs to.
        roots.firstOrNull { normalized.startsWith(it) }?.let { return Position(it, normalized) }
        val real = resolveAgainstSessionCwd(cwd.toString(), normalized.toString()) ?: return null
        val root = roots.firstOrNull { real.startsWith(it) } ?: return null
        return Position(root, real)
    }

    /**
     * The chain's own verdict for [judged], a path at or below [position]'s
     * chain root: the rule files from the root down to [judged]'s parent
     * directory are applied in chain order, so the nearest deciding rule wins
     * and within one file the last matching line does. Each rule is tested
     * against [judged] relative to the file's own directory (plus the basename
     * for a branch without `/`). A rule file governs its own directory's
     * contents, never the directory itself.
     */
    fun verdict(position: Position, judged: Path, kind: GlobEntryKind): ExclusionVerdict.Excluded? {
        var decided: ExclusionVerdict.Excluded? = null
        for (directory in directoriesDownTo(position.root, judged.parent)) {
            val relative = directory.relativize(judged).toString()
            for (rule in rulesFor(directory)) {
                when (rule.pattern.verdict(relative, kind)) {
                    RuleVerdict.NAMED -> decided = ExclusionVerdict.Excluded(rule.text, origin(directory))
                    RuleVerdict.RE_ADMITTED -> decided = null
                    RuleVerdict.NONE -> Unit
                }
            }
        }
        return decided
    }

    private fun directoriesDownTo(root: Path, last: Path?): List<Path> {
        if (last == null) return emptyList()
        val chain = ArrayDeque<Path>()
        var current: Path? = last
        while (current != null && current.startsWith(root)) {
            chain.addFirst(current)
            if (current == root) break
            current = current.parent
        }
        return chain
    }

    /** The rules of [directory]'s `.aiignore`; a failure is cached for the turn. */
    fun rulesFor(directory: Path): List<AiIgnoreRule> {
        parsed[directory]?.let { return it }
        failures[directory]?.let { throw ExclusionRuleFileException(it) }
        val rules = try {
            readRules(directory)
        } catch (e: ExclusionRuleFileException) {
            failures[directory] = e.message ?: ""
            throw e
        }
        parsed[directory] = rules
        return rules
    }

    /** The origin rendering of a rule file: cwd-relative inside the cwd, absolute otherwise. */
    fun origin(directory: Path): String {
        val file = directory.resolve(AI_IGNORE_NAME).normalize()
        return if (file.startsWith(cwd)) cwd.relativize(file).toString() else file.toString()
    }

    private fun readRules(directory: Path): List<AiIgnoreRule> {
        val file = directory.resolve(AI_IGNORE_NAME)
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val contentFile = when {
            Files.isSymbolicLink(file) -> trustedTargetOf(file, directory)
            else -> file
        }
        if (!Files.isRegularFile(contentFile)) {
            throw broken(directory, "is not a regular file")
        }
        val content = try {
            Files.readString(contentFile)
        } catch (e: Exception) {
            throw broken(directory, "cannot be read: ${e.message ?: e.javaClass.simpleName}")
        }
        return parse(directory, content)
    }

    /**
     * A symlinked rule file is followed only when its resolved target lies
     * inside one of the trusted directories - the same set the permission layer
     * would approve. Its content is then treated as if it lay at the link's own
     * location (the caller anchors at [directory], never at the target's).
     */
    private fun trustedTargetOf(link: Path, directory: Path): Path {
        val target = resolveAgainstSessionCwd(cwd.toString(), link.toString())
            ?: throw broken(directory, "is a symbolic link whose target cannot be resolved")
        if (roots.none { target.startsWith(it) }) {
            throw broken(directory, "is a symbolic link to '$target', which lies outside every trusted directory")
        }
        return target
    }

    /**
     * The strict line format: a leading BOM, surrounding whitespace and a
     * trailing `\r` are stripped before a line is classified, so a
     * CRLF-authored, indented or copy-pasted file cannot turn a rule into a
     * literal. `#` at the stripped start is a comment (never parsed), a blank
     * line carries no rule, there are no inline comments and no escapes, and a
     * `..` segment is refused in the rule reader - the shared grammar stays
     * untouched, so `glob`'s pattern and `grep`'s filter cannot drift.
     */
    private fun parse(directory: Path, content: String): List<AiIgnoreRule> {
        val rules = mutableListOf<AiIgnoreRule>()
        content.lines().forEachIndexed { index, rawLine ->
            val line = rawLine.trim().removePrefix("\uFEFF").trim()
            if (line.isEmpty() || line.startsWith('#')) return@forEachIndexed
            val lineNumber = index + 1
            if (line.split('/').any { it == ".." }) {
                throw broken(
                    directory,
                    "line $lineNumber holds the pattern '$line' with a '..' segment; a rule anchors at its own " +
                            "file's directory, so add it to the .aiignore of the directory that should govern that path",
                )
            }
            val pattern = try {
                GlobPattern.parse(line)
            } catch (e: GlobSyntaxException) {
                throw broken(directory, "line $lineNumber: ${e.message}")
            }
            rules += AiIgnoreRule(line, pattern)
        }
        return rules
    }

    private fun broken(directory: Path, problem: String): ExclusionRuleFileException =
        ExclusionRuleFileException(
            "Exclusion rule file '${origin(directory)}' $problem (the failure is cached for the turn)"
        )
}
