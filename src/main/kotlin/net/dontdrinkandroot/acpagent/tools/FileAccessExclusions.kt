package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.config.PROJECT_CONFIG_RELATIVE_PATH
import java.nio.file.Path

/**
 * The file-access exclusion policy applied by the file tools: glob rules
 * (relative to the session cwd) whose matching files are refused to
 * direct-target tools (read_file/edit_file/write_file/delete_file) and hidden
 * from listings and searches (list_dir/glob/grep). Direct-target refusals are
 * hard tool errors; listings simply omit matching entries.
 *
 * A rule is a positive pattern of the shared file-selection grammar
 * ([GlobPattern]): its cwd-relative path is the anchor, a branch without `/`
 * matches the basename at any depth. The policy is a deny list, so a rule that
 * negates is refused at load - a negated deny rule would deny everything but
 * its pattern. The default rule set holds the `.env*.local` secret-file
 * exclusion and the two rooted privilege boundaries of the `.ai` directory
 * (`.ai/run.json`, `.ai/ddr-acp-agent.json`). The designed future source is a
 * gitignore-style `.aiignore` in the project root: its parsed patterns would
 * feed [Companion.of], and no tool code changes.
 */
internal class FileAccessExclusions private constructor(private val rules: List<Rule>) {

    internal data class Rule(val glob: String, private val pattern: GlobPattern) {

        fun matches(relativePath: String): Boolean =
            pattern.selects(listOf(relativePath), relativePath.substringAfterLast('/'))
    }

    /**
     * The first rule matching the given cwd-relative path (its glob, for error
     * messages and the system-prompt section), or null when the path is not
     * excluded.
     */
    fun matchingRule(relativePath: String): String? =
        rules.firstOrNull { it.matches(relativePath) }?.glob

    /**
     * The first rule matching an absolute [path]: checked as a cwd-relative
     * path, or as its basename when it lies outside the cwd (e.g. a trusted
     * read path). The variant the walk-based tools (glob/grep/list_dir) call
     * for each visited entry.
     */
    fun matchingRuleForPath(cwd: String, path: String): String? = matchingRule(relativeTo(cwd, path))

    /**
     * The first rule matching an absolute direct-target [path]: [matchingRuleForPath]
     * plus the symlink-resolved name, so an alias link to an excluded file
     * cannot smuggle the read past the guard. Unresolvable paths only skip
     * that extra check: this is a block, not a gate, so failing open here
     * keeps dangling links harmless.
     */
    fun matchingRuleForTarget(cwd: String, path: String): String? {
        matchingRuleForPath(cwd, path)?.let { return it }
        val resolved = resolveAgainstSessionCwd(cwd, path) ?: return null
        return matchingRule(resolved.fileName.toString())
    }

    /** The globs of all rules, for the system-prompt "excluded files" line. */
    fun globs(): List<String> = rules.map { it.glob }

    companion object {

        val EMPTY: FileAccessExclusions = of(emptyList())

        /**
         * The fixed default rule set - two kinds of files:
         *
         * - `.env*.local` is a secret: its content must never enter the context.
         * - The `.ai` entries are privilege boundaries. `.ai/run.json`'s command
         *   strings are executed by the prompt-free `run` tool, so letting the
         *   generic file tools write it would bypass the permission prompt of the
         *   dedicated run-config write tools (a rejected `create_run_config` could
         *   simply be re-applied by an in-project `edit_file`, issue #70).
         *   `.ai/ddr-acp-agent.json` is the project permission overlay itself: a
         *   grant file the model could rewrite is not a boundary (issue #85), and
         *   the generic tools would otherwise let it re-apply a refused grant.
         *
         * The dedicated tools (run configurations) keep full access: they read and
         * write their file directly, never through this policy, and the system
         * prompt lists the configurations anyway.
         */
        val DEFAULT: FileAccessExclusions = of(listOf(".env*.local", ".ai/run.json", PROJECT_CONFIG_RELATIVE_PATH))

        fun of(globs: List<String>): FileAccessExclusions =
            FileAccessExclusions(
                globs.map { glob ->
                    val pattern = GlobPattern.parse(glob)
                    require(!pattern.negates) {
                        "Exclusion rule '$glob' must not negate: the policy is a deny list, so a negated " +
                            "rule would deny everything but its pattern"
                    }
                    Rule(glob, pattern)
                }
            )
    }
}

/**
 * Renders [path] relative to [cwd] when it lies inside it, else returns its
 * basename (the form bare-name rules match against).
 */
private fun relativeTo(cwd: String, path: String): String {
    val cwdPath = Path.of(cwd).toAbsolutePath().normalize()
    val abs = Path.of(path).toAbsolutePath().normalize()
    return if (abs.startsWith(cwdPath)) {
        cwdPath.relativize(abs).toString()
    } else {
        abs.fileName.toString()
    }
}

/**
 * The user-facing refusal for a direct-target tool call on an excluded file;
 * names the matched rule so the model can correlate the refusal with the
 * stated exclusion.
 */
internal fun exclusionError(path: String, rule: String): String =
    "'$path' is excluded from tool access (matches exclusion rule '$rule')"
