package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.config.PROJECT_CONFIG_DIR
import java.nio.file.Path

/** The access axis a verdict is taken for. */
internal enum class AccessAxis { READ, WRITE }

/** What the policy decided for one path, entry kind and axis. */
internal sealed interface ExclusionVerdict {

    /** The path may be used. */
    data object Allowed : ExclusionVerdict

    /**
     * The path is refused. [rule] is the deciding rule line or code-floor entry,
     * [origin] the `.aiignore` carrying a project rule (null for a code-floor
     * entry, which has no file the user could edit).
     */
    data class Excluded(val rule: String, val origin: String?) : ExclusionVerdict
}

/**
 * A `.aiignore` on a judged path's chain could not be read or parsed. The
 * message names the file (plus line and pattern for a parse error) and states
 * that the failure is cached for the turn, because a retry cannot help. It is
 * an exception - not a verdict - because the walk and the tree gate have no
 * other abort channel, and a silently un-ignored rule file is the exact
 * under-exclusion this format refuses everywhere else.
 */
internal class ExclusionRuleFileException(message: String) : Exception(message)

/**
 * The file-access exclusion policy: the code floor plus the `.aiignore` chain,
 * behind one `verdict(path, entry kind, axis)` entry point - a path is judged
 * by one chain, whoever asks.
 *
 * The chain root of a judged path is the outermost trusted directory that
 * contains it (the session cwd or one of the configured directory tiers,
 * including the agent's scratch directory). Rules come from every `.aiignore`
 * between that root and the judged path's parent directory, so a rule file
 * governs its own directory's contents and never the directory itself. The
 * code floor is a complete layer above the chain: a floor entry that denies an
 * axis is the decision, an excluded ancestor directory outranks the floor's
 * read allowance, and only an axis the floor leaves open reaches the chain.
 *
 * One instance is created per turn, so its rule-file cache and its
 * ancestor-directory memo are the turn's snapshot: tool calls of one turn
 * cannot disagree about a directory, while an edit applies from the next turn -
 * the same cadence as `AGENTS.md`.
 */
internal class FileAccessExclusions private constructor(
    private val floor: ExclusionFloor,
    private val chain: AiIgnoreChain,
) {

    /**
     * The turn's memo of ancestor-directory verdicts, keyed by chain root,
     * directory and axis: a walk asks about every entry, and the ancestor chain
     * of one directory is the ancestor chain of the next. Keying on the root
     * too because one real directory can be judged under two roots (a spelling
     * below a root and the same bytes at a resolved location).
     */
    private val ancestorVerdicts = mutableMapOf<AncestorKey, ExclusionVerdict.Excluded?>()

    private data class AncestorKey(val root: Path, val directory: Path, val axis: AccessAxis)

    /**
     * The verdict for [path] as the entry kind [kind] on the access [axis].
     *
     * Precedence: a floor entry denying the axis, then an ancestor directory
     * excluded by either layer (it outranks the floor's read allowance), then a
     * floor entry allowing the axis, then the chain's own verdict.
     *
     * A path is excluded as soon as any ancestor directory is - by a project
     * rule or by a code default - and only a rule re-admitting that directory
     * itself can lift it, as in git. Ancestors are tested as directories,
     * existing or not, so a destination tree about to be created is judged too.
     *
     * @throws ExclusionRuleFileException when a `.aiignore` of the chain cannot
     * be read or parsed.
     */
    fun verdict(path: String, kind: GlobEntryKind, axis: AccessAxis): ExclusionVerdict {
        val normalized = Path.of(path).toAbsolutePath().normalize()
        floorRefusal(normalized, kind, axis)?.let { return it }
        val position = chain.position(normalized)
        // A path inside no trusted directory has no chain, but the floor is
        // still judged like a project rule - its ancestor rule included.
        val ancestorRefusal = if (position == null) {
            ancestorsOutermostFirst(normalized).firstNotNullOfOrNull { floorAncestorRefusal(it, axis) }
        } else {
            position.path.parent?.let { excludedDirectory(position, it, axis) }
        }
        ancestorRefusal?.let { return it }
        // The floor's read allowance (`.aiignore`) outranks the chain, so its
        // own possibly broken rule file - the last one the chain would read -
        // is never consulted: the call that quotes a broken line still works.
        floor.allowingRule(normalized, kind, axis)?.let { return ExclusionVerdict.Allowed }
        return position?.let { directVerdict(it, it.path, kind, axis) } ?: ExclusionVerdict.Allowed
    }

    /**
     * The floor's own refusal for [path], or null when it does not name it: a
     * floor entry has no `.aiignore` to point at, so [ExclusionVerdict.Excluded.origin]
     * stays null. The floor's verdicts are built only here.
     */
    private fun floorRefusal(path: Path, kind: GlobEntryKind, axis: AccessAxis): ExclusionVerdict.Excluded? =
        floor.denyingRule(path, kind, axis)?.let { ExclusionVerdict.Excluded(it, null) }

    /** The outermost trusted directories that root every chain, outermost first. */
    internal fun chainRoots(): List<Path> = chain.trustedRoots()

    /** The floor's verdict for one ancestor directory, without any chain. */
    private fun floorAncestorRefusal(ancestor: Path, axis: AccessAxis): ExclusionVerdict.Excluded? =
        floorRefusal(ancestor, GlobEntryKind.DIRECTORY, axis)

    /**
     * The outermost excluded directory among the chain root's descendants down
     * to [directory], or null when none is excluded - the ancestor rule as a
     * recursion: the answer for a directory is its parent's answer or the
     * directory's own verdict, so the outermost excluded ancestor wins and
     * everything below it needs no second run. Memoized per turn, because a
     * walk asks this for every entry while only the directories are new.
     */
    private fun excludedDirectory(
        position: AiIgnoreChain.Position,
        directory: Path,
        axis: AccessAxis,
    ): ExclusionVerdict.Excluded? {
        if (!directory.startsWith(position.root)) return null
        val key = AncestorKey(position.root, directory, axis)
        if (key in ancestorVerdicts) return ancestorVerdicts[key]
        val verdict = if (directory == position.root) {
            directVerdict(position, directory, GlobEntryKind.DIRECTORY, axis)
        } else {
            excludedDirectory(position, directory.parent, axis)
                ?: directVerdict(position, directory, GlobEntryKind.DIRECTORY, axis)
        }
        ancestorVerdicts[key] = verdict
        return verdict
    }

    /**
     * The verdict for one path of the chain, without the ancestor rule: a floor
     * entry naming it decides first, otherwise its chain's last deciding rule.
     */
    private fun directVerdict(
        position: AiIgnoreChain.Position,
        judged: Path,
        kind: GlobEntryKind,
        axis: AccessAxis,
    ): ExclusionVerdict.Excluded? {
        floorRefusal(judged, kind, axis)?.let { return it }
        return chain.verdict(position, judged, kind)
    }

    companion object {

        /**
         * Builds the one policy of a turn from the session cwd and both
         * directory tiers. The scratch directory is part of the read tier the
         * caller passes, so the chain reaches exactly the paths the permission
         * flow trusts - a rule file reached through a link therefore still
         * roots its chain.
         */
        fun create(
            cwd: String,
            readableDirectories: List<String> = emptyList(),
            writableDirectories: List<String> = emptyList(),
        ): FileAccessExclusions {
            val normalizedCwd = Path.of(cwd).toAbsolutePath().normalize()
            val roots = (listOf(cwd) + readableDirectories + writableDirectories)
                .map { resolvedOrSelf(normalizedCwd, it) }
                .distinct()
            return FileAccessExclusions(
                floor = ExclusionFloor.create(normalizedCwd),
                chain = AiIgnoreChain(normalizedCwd, roots),
            )
        }

        private fun resolvedOrSelf(cwd: Path, path: String): Path =
            resolveAgainstSessionCwd(cwd.toString(), path) ?: Path.of(path).toAbsolutePath().normalize()
    }
}

/** Every directory above [path], outermost first - the ancestor rule's order. */
private fun ancestorsOutermostFirst(path: Path): List<Path> {
    val ancestors = ArrayDeque<Path>()
    var current = path.parent
    while (current != null) {
        ancestors.addFirst(current)
        current = current.parent
    }
    return ancestors
}

/**
 * The code defaults: the non-negotiable floor above the chain. Each entry names
 * the axes it denies and the axes it allows; an entry that names the judged
 * path is the decision for its axis, so no project rule can lift the secret
 * rule and none can make a policy file writable.
 *
 * The entries keep exactly the reach the policy had before the chain existed:
 * judged against the cwd-relative path, or the basename for a path outside the
 * cwd for bare rules only - a bare name reaches any depth, while `.ddr-acp-agent/`
 * guards only the session project's own directory.
 */
internal class ExclusionFloor private constructor(private val cwd: Path, private val entries: List<Entry>) {

    private class Entry(
        val rule: String,
        val pattern: GlobPattern,
        val deniedAxes: Set<AccessAxis>,
        val allowedAxes: Set<AccessAxis>,
    )

    /** The rule of the first entry denying [axis] for [path], or null. */
    fun denyingRule(path: Path, kind: GlobEntryKind, axis: AccessAxis): String? =
        entries.firstOrNull { axis in it.deniedAxes && it.names(path, kind) }?.rule

    /** The rule of the first entry allowing [axis] for [path], or null. */
    fun allowingRule(path: Path, kind: GlobEntryKind, axis: AccessAxis): String? =
        entries.firstOrNull { axis in it.allowedAxes && it.names(path, kind) }?.rule

    private fun Entry.names(path: Path, kind: GlobEntryKind): Boolean {
        val basename = path.fileName?.toString() ?: return false
        val verdict = if (path.startsWith(cwd)) {
            pattern.verdict(cwd.relativize(path).toString(), kind)
        } else {
            // Outside the cwd only a bare rule reaches: a rooted entry names the
            // session project's own paths, never a same-named one in a tier.
            pattern.verdict(emptyList(), basename, kind)
        }
        return verdict == RuleVerdict.NAMED
    }

    internal companion object {

        /**
         * `.env*.local` is a secret except the Symfony dev and test overrides
         * `.env.dev.local` and `.env.test.local`, and `.aiignore` is the rule
         * source: both are code decisions no project rule may lift, which is
         * why `.aiignore` is readable (a refusal and a broken line stay
         * quotable) and never writable. The session project's `.ddr-acp-agent/`
         * directory is the policy namespace: the generic file tools may not
         * write it, the run-configuration tools manage `run.json`, and the
         * user edits `config.json` by hand; a project rule may still narrow
         * its entries on the read axis.
         */
        fun create(cwd: Path): ExclusionFloor = ExclusionFloor(
            cwd,
            listOf(
                entry(ENV_LOCAL_SECRET_RULE, denied = setOf(AccessAxis.READ, AccessAxis.WRITE)),
                entry(AI_IGNORE_NAME, denied = setOf(AccessAxis.WRITE), allowed = setOf(AccessAxis.READ)),
                entry("$PROJECT_CONFIG_DIR/", denied = setOf(AccessAxis.WRITE)),
            ),
        )

        /** Every `.env*.local` name except the Symfony dev/test overrides stays a coded secret. */
        private const val ENV_LOCAL_SECRET_RULE = "{.env*.local,!.env.dev.local,!.env.test.local}"

        private fun entry(
            rule: String,
            denied: Set<AccessAxis>,
            allowed: Set<AccessAxis> = emptySet(),
        ): Entry = Entry(rule, GlobPattern.parse(rule), denied, allowed)
    }
}

/**
 * The user-facing refusal for a direct-target tool call on an excluded path:
 * keeps the `'<path>' is excluded from tool access` prefix and names the
 * deciding rule plus, for a project rule, the file carrying it - the one place
 * the model learns which rule applied, since the prompt names none.
 */
internal fun exclusionError(path: String, excluded: ExclusionVerdict.Excluded): String =
    "'$path' is excluded from tool access (matches exclusion rule '${excluded.rule}'" +
            (excluded.origin?.let { " from '$it'" } ?: "") + ")"
