package net.dontdrinkandroot.acpagent.tools

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path as NioPath
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * The session-scoped state of the exclusion walk: a recorded directory tree that each command
 * revalidates instead of enumerating every walked root again.
 *
 * A recorded directory is reused when its stamp (identity and change time, read before the
 * directory was listed), its walk context (write-excluded above, write relevance) and its rule
 * file are unchanged; only a missing, mismatched or invalidated directory is listed again, and
 * its children are then validated the same way. Any entry add, remove or rename changes the
 * directory's `ctime`, and an unprivileged process - a command in the sandbox included - cannot
 * set it back, so the stamp is the change key. A filesystem without `unix:ctime` records no
 * stamp, which makes every directory a miss and degrades the cache to the uncached walk.
 *
 * Rule files are watched by their literal `.aiignore` path with links followed: a node's own rule
 * file governs its subtree, while a rule file in a directory between a chain root and a walk
 * root (the scratch-directory case) governs whole roots. A changed rule invalidates the subtree
 * it governs, so the cached findings judged under the old rule set are never reused; a newly
 * created or deleted rule file is caught by the changed directory itself.
 *
 * The bounds count reused directories and entries like enumerated ones, and the walk commits the
 * new state only on success - a failed walk drops the state, so the next command enumerates the
 * roots afresh. The cache holds one session's state and is guarded by a lock, because
 * compositions run on the composer pool.
 */
internal class ExclusionWalkCache {

    private val lock = Any()

    private var state: WalkState? = null

    /** Directories whose listing was opened by the most recent walk; none when all state was reused. */
    var directoriesEnumerated: Int = 0
        private set

    /**
     * The excluded entries of [roots] under [exclusions], revalidating the state recorded by the
     * previous walk of this cache. Inputs, findings, ordering and failures are the same as the
     * uncached [walkExcludedPaths], which is a fresh cache.
     */
    fun walk(
        roots: List<String>,
        exclusions: FileAccessExclusions,
        unwalkedPaths: List<String> = emptyList(),
        writeRoots: List<String> = roots,
        limits: ExclusionWalkLimits = ExclusionWalkLimits(),
    ): List<ExcludedPath> = synchronized(lock) {
        val inputs = WalkInputs.of(roots, writeRoots, unwalkedPaths, exclusions)
        val previous = state?.takeIf { it.inputs == inputs }
        val run = WalkRun(roots, exclusions, unwalkedPaths, writeRoots, limits, previous)
        try {
            val rootNodes = run.run()
            state = WalkState(
                inputs = inputs,
                roots = rootNodes,
                ruleFiles = run.ruleFilesAfter(rootNodes),
                nodeDirectories = nodeDirectoriesOf(rootNodes.values),
            )
            directoriesEnumerated = run.directoriesEnumerated
            run.findings.sortedBy { it.path }
        } catch (failure: Throwable) {
            // A failed walk commits nothing: the next command enumerates the roots afresh
            // instead of reusing state that describes only part of the tree.
            state = null
            directoriesEnumerated = run.directoriesEnumerated
            throw failure
        }
    }
}

private class WalkState(
    val inputs: WalkInputs,
    val roots: Map<NioPath, Node>,
    /** Rule files by directory; a null value records that no rule file existed there. */
    val ruleFiles: Map<NioPath, RuleFileStamp?>,
    val nodeDirectories: Set<NioPath>,
) {

    /** Directories whose rule file changed since the recorded state: their whole subtree rescans. */
    fun invalidatedRuleDirectories(): Set<NioPath>? {
        val invalidated = mutableSetOf<NioPath>()
        for ((directory, recorded) in ruleFiles) {
            if (ruleFileUnchanged(directory, recorded)) continue
            if (recorded != null && directory in nodeDirectories) {
                invalidated.add(directory)
            } else {
                // A changed rule above the walked nodes governs whole roots, and the recorded
                // subtree cannot be attributed to one node - the walk starts over instead.
                return null
            }
        }
        return invalidated
    }
}

private class Node(
    val path: NioPath,
    /** The directory stamp read before the listing; null when the filesystem has no ctime. */
    val stamp: FileStamp?,
    val context: NodeContext,
    /** Local entries of this directory's listing (files, directories, skipped ones included). */
    val entries: Int,
    val localFindings: List<ExcludedPath>,
    val children: Map<NioPath, Node>,
    /** The directory's own `.aiignore`, when one exists. */
    val rule: RuleFileStamp?,
) {
    fun withChildren(children: Map<NioPath, Node>): Node =
        Node(path, stamp, context, entries, localFindings, children, rule)
}

private data class NodeContext(val writeExcludedAbove: Boolean, val writeAxisRelevant: Boolean)

/** A directory's identity and change time: any entry add, remove or rename changes the ctime. */
private data class FileStamp(val fileKey: Any, val ctime: FileTime)

/** A `.aiignore` at its literal path, stamped at the file a link resolves to. */
private data class RuleFileStamp(val stamp: FileStamp?)

private data class ChildCandidate(val path: NioPath, val writeExcluded: Boolean, val writeAxisRelevant: Boolean)

private data class WalkInputs(
    val roots: Set<NioPath>,
    val writeRoots: Set<NioPath>,
    val unwalked: Set<NioPath>,
    val chainRoots: Set<NioPath>,
) {
    companion object {
        fun of(
            roots: List<String>,
            writeRoots: List<String>,
            unwalkedPaths: List<String>,
            exclusions: FileAccessExclusions,
        ): WalkInputs = WalkInputs(
            roots = normalizeAll(roots),
            writeRoots = normalizeAll(writeRoots),
            unwalked = normalizeAll(unwalkedPaths),
            chainRoots = exclusions.chainRoots().toSet(),
        )
    }
}

/** One walk of an [ExclusionWalkCache]: validates the recorded tree and rescans what changed. */
private class WalkRun(
    rootPaths: List<String>,
    private val exclusions: FileAccessExclusions,
    unwalkedPaths: List<String>,
    writeRoots: List<String>,
    private val limits: ExclusionWalkLimits,
    previous: WalkState?,
) {

    private val roots = outermostRoots(rootPaths)
    private val unwalked = normalizeAll(unwalkedPaths)
    private val normalizedWriteRoots = writeRoots.map { NioPath.of(it).toAbsolutePath().normalize() }
    private val startedAt = limits.nowMillis()
    private var directories = 0
    private var entries = 0
    private val collected = mutableListOf<ExcludedPath>()
    private val previousValid: WalkState?
    private val invalidatedRuleDirectories: Set<NioPath>

    var directoriesEnumerated: Int = 0
        private set

    init {
        val invalidated = previous?.invalidatedRuleDirectories()
        previousValid = if (invalidated == null) null else previous
        invalidatedRuleDirectories = invalidated ?: emptySet()
    }

    val findings: List<ExcludedPath> get() = collected

    fun run(): Map<NioPath, Node> {
        val result = LinkedHashMap<NioPath, Node>()
        for (root in roots) {
            val start = NioPath.of(root).toAbsolutePath().normalize()
            val node = visit(
                directory = start,
                writeExcludedAbove = false,
                writeAxisRelevant = underAny(start, normalizedWriteRoots),
                root = root,
                previous = previousValid?.roots?.get(start),
                followLinks = true,
                isRoot = true,
            )
            if (node != null) result[start] = node
        }
        return result
    }

    /**
     * The rule files of the new state: every ancestor directory between a chain root and a walk
     * root (recorded present or absent, because their change time is not watched by a node) and
     * every node's own rule file (recomputed from the tree, so a created or deleted rule shows).
     */
    fun ruleFilesAfter(rootNodes: Map<NioPath, Node>): Map<NioPath, RuleFileStamp?> {
        val ruleFiles = LinkedHashMap<NioPath, RuleFileStamp?>()
        for (start in rootNodes.keys) {
            for (directory in watchedAncestorDirectories(start)) {
                ruleFiles[directory] = currentRuleState(directory)
            }
        }
        collectNodeRules(rootNodes.values, ruleFiles)
        return ruleFiles
    }

    private fun visit(
        directory: NioPath,
        writeExcludedAbove: Boolean,
        writeAxisRelevant: Boolean,
        root: String,
        previous: Node?,
        followLinks: Boolean,
        isRoot: Boolean,
    ): Node? {
        val context = NodeContext(writeExcludedAbove, writeAxisRelevant)
        val reusable = previous?.takeIf { directory.normalize() !in invalidatedRuleDirectories }
        if (reusable != null && reusable.context == context && reusable.stamp != null &&
            stampMatches(directory, reusable.stamp, followLinks)
        ) {
            return reuse(reusable, root)
        }
        return scan(directory, context, root, reusable, followLinks, isRoot)
    }

    /** Reuses a validated directory without listing it; its children are validated recursively. */
    private fun reuse(previous: Node, root: String): Node {
        directories++
        entries += previous.entries
        checkLimits(root)
        collected += previous.localFindings
        val children = LinkedHashMap<NioPath, Node>()
        for ((childPath, child) in previous.children) {
            val validated = visit(
                directory = childPath,
                writeExcludedAbove = child.context.writeExcludedAbove,
                writeAxisRelevant = child.context.writeAxisRelevant,
                root = root,
                previous = child,
                followLinks = false,
                isRoot = false,
            )
            if (validated != null) children[childPath] = validated
        }
        return previous.withChildren(children)
    }

    /**
     * Lists [directory] and judges every entry, then validates or scans its child directories.
     * Child directories of [previous] are only offered for validation when this directory's own
     * rule file did not change: a rule that appeared, vanished or changed governs every
     * descendant, so findings judged under the old rule set must not be reused.
     */
    private fun scan(
        directory: NioPath,
        context: NodeContext,
        root: String,
        previous: Node?,
        followLinks: Boolean,
        isRoot: Boolean,
    ): Node? {
        val probe = probeDirectory(directory, followLinks)
        // A root that is not a directory is skipped, like the uncached walk; a child of a listed
        // directory is read and its failure surfaces as a read error below.
        if (isRoot && (probe == null || !probe.isDirectory)) return null
        directories++
        directoriesEnumerated++
        checkLimits(root)
        val localFindings = mutableListOf<ExcludedPath>()
        val childCandidates = mutableListOf<ChildCandidate>()
        var localEntries = 0
        try {
            Files.newDirectoryStream(directory).use { stream ->
                for (entry in stream) {
                    entries++
                    localEntries++
                    checkLimits(root)
                    // `.git` is never entered: its object store is VCS metadata, not user
                    // content, and it would flood both the walk and the resulting mask list.
                    if (entry.fileName.toString() != GIT_DIR) {
                        val attributes = attributesOf(entry)
                        // A symlink is never followed: a mask would land on its target.
                        if (!attributes.isSymbolicLink) {
                            val kind = if (attributes.isDirectory) GlobEntryKind.DIRECTORY else GlobEntryKind.FILE
                            if (exclusions.verdict(entry.toString(), kind, AccessAxis.READ)
                                    is ExclusionVerdict.Excluded
                            ) {
                                localFindings += ExcludedPath(entry.toString(), kind, AccessAxis.READ)
                            } else {
                                val childWriteAxisRelevant =
                                    context.writeAxisRelevant || underAny(entry, normalizedWriteRoots)
                                val writeExcluded = childWriteAxisRelevant && (
                                        context.writeExcludedAbove ||
                                                exclusions.verdict(entry.toString(), kind, AccessAxis.WRITE)
                                                is ExclusionVerdict.Excluded
                                        )
                                if (writeExcluded && !context.writeExcludedAbove) {
                                    localFindings += ExcludedPath(entry.toString(), kind, AccessAxis.WRITE)
                                }
                                if (kind == GlobEntryKind.DIRECTORY && entry.normalize() !in unwalked) {
                                    childCandidates += ChildCandidate(entry, writeExcluded, childWriteAxisRelevant)
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: IOException) {
            throw ExclusionWalkException(
                "the exclusion walk cannot read directory '$directory': " +
                        "${e.message ?: e.javaClass.simpleName}; " +
                        "a subtree left unwalked would leave a hole in the masked view"
            )
        }
        val rule = currentRuleState(directory)
        val ruleUnchanged = rule == previous?.rule && (rule == null || rule.stamp != null)
        val previousChildren = if (ruleUnchanged) previous?.children.orEmpty() else emptyMap()
        val children = LinkedHashMap<NioPath, Node>()
        for (candidate in childCandidates) {
            val key = candidate.path.normalize()
            val childNode = visit(
                directory = candidate.path,
                writeExcludedAbove = candidate.writeExcluded,
                writeAxisRelevant = candidate.writeAxisRelevant,
                root = root,
                previous = previousChildren[key],
                followLinks = false,
                isRoot = false,
            )
            if (childNode != null) children[key] = childNode
        }
        collected += localFindings
        return Node(
            path = directory.normalize(),
            stamp = probe?.stamp,
            context = context,
            entries = localEntries,
            localFindings = localFindings,
            children = children,
            rule = rule,
        )
    }

    private fun checkLimits(root: String) {
        if (directories > limits.maxDirectories) {
            throw ExclusionWalkException(
                "the exclusion walk of '$root' exceeded its bound of ${limits.maxDirectories} directories; " +
                        WALK_BOUND_REMEDY
            )
        }
        if (entries > limits.maxEntries) {
            throw ExclusionWalkException(
                "the exclusion walk of '$root' exceeded its bound of ${limits.maxEntries} entries; " +
                        WALK_BOUND_REMEDY
            )
        }
        if (limits.nowMillis() - startedAt > limits.maxDurationMillis) {
            throw ExclusionWalkException(
                "the exclusion walk of '$root' exceeded its time budget of " +
                        "${durationText(limits.maxDurationMillis)} after $directories directories and " +
                        "$entries entries; $WALK_BOUND_REMEDY"
            )
        }
    }

    /**
     * The directories between [start]'s chain root and its parent whose `.aiignore` would govern
     * the walk root. Their creation time is not watched by a node, so the rule file's presence is
     * recorded and validated explicitly. Falls back to the chain roots when the walk root's
     * spelling differs from the resolved paths the chain roots carry.
     */
    private fun watchedAncestorDirectories(start: NioPath): Set<NioPath> {
        val chainRoots = exclusions.chainRoots()
        val resolved = runCatching { start.toRealPath() }.getOrNull()?.takeIf { it != start }
        for (base in listOfNotNull(start, resolved)) {
            val chainRoot = chainRoots.filter { base.startsWith(it) }.minByOrNull { it.nameCount } ?: continue
            if (chainRoot == base) return emptySet()
            val ancestors = linkedSetOf<NioPath>()
            var current: NioPath? = base.parent
            while (current != null && current.startsWith(chainRoot)) {
                ancestors.add(current)
                if (current == chainRoot) break
                current = current.parent
            }
            return ancestors
        }
        return chainRoots.toSet()
    }
}

private fun normalizeAll(paths: List<String>): Set<NioPath> =
    paths.map { NioPath.of(it).toAbsolutePath().normalize() }.toSet()

private fun nodeDirectoriesOf(nodes: Collection<Node>): Set<NioPath> {
    val directories = mutableSetOf<NioPath>()
    fun collect(current: Collection<Node>) {
        for (node in current) {
            directories.add(node.path)
            collect(node.children.values)
        }
    }
    collect(nodes)
    return directories
}

private fun collectNodeRules(nodes: Collection<Node>, target: MutableMap<NioPath, RuleFileStamp?>) {
    for (node in nodes) {
        node.rule?.let { target[node.path] = it }
        collectNodeRules(node.children.values, target)
    }
}

private class DirectoryProbe(val isDirectory: Boolean, val stamp: FileStamp?)

private fun probeDirectory(directory: NioPath, followLinks: Boolean): DirectoryProbe? {
    val options = linkOptions(followLinks)
    val attributes = try {
        Files.readAttributes(directory, BasicFileAttributes::class.java, *options)
    } catch (e: IOException) {
        return null
    }
    if (!attributes.isDirectory) return DirectoryProbe(isDirectory = false, stamp = null)
    return DirectoryProbe(isDirectory = true, stamp = ctimeStamp(directory, attributes.fileKey(), options))
}

private fun stampMatches(directory: NioPath, expected: FileStamp, followLinks: Boolean): Boolean =
    probeDirectory(directory, followLinks)?.stamp == expected

private fun linkOptions(followLinks: Boolean): Array<LinkOption> =
    if (followLinks) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)

private fun ctimeStamp(path: NioPath, fileKey: Any?, options: Array<LinkOption>): FileStamp? {
    if (fileKey == null) return null
    return try {
        val ctime = Files.getAttribute(path, "unix:ctime", *options) as? FileTime ?: return null
        FileStamp(fileKey, ctime)
    } catch (e: IOException) {
        null
    } catch (e: UnsupportedOperationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }
}

/** The stamp of the file at [file], following links so a symlinked rule file stamps its target. */
private fun fileStampOf(file: NioPath): FileStamp? {
    val options = emptyArray<LinkOption>()
    return try {
        val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, *options)
        ctimeStamp(file, attributes.fileKey(), options)
    } catch (e: IOException) {
        null
    }
}

/** The rule file of [directory], or null when none exists there. */
private fun currentRuleState(directory: NioPath): RuleFileStamp? {
    val file = directory.resolve(AI_IGNORE_NAME)
    if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null
    return RuleFileStamp(fileStampOf(file))
}

private fun ruleFileUnchanged(directory: NioPath, recorded: RuleFileStamp?): Boolean {
    val current = currentRuleState(directory)
    return if (recorded == null) {
        current == null
    } else {
        recorded.stamp != null && current?.stamp == recorded.stamp
    }
}
