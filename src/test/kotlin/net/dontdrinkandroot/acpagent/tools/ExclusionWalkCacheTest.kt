package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * The session-scoped exclusion-walk cache (`ExclusionWalkCache`): an unchanged tree reuses its
 * recorded findings without enumerating a directory again, a change rescans only its subtree, a
 * rule edit re-evaluates what it governs, a failed walk commits nothing and reused state still
 * counts against the bounds.
 *
 * Every mutation pauses past the kernel's coarse timestamp tick first, so the directory or rule
 * file really changes its `ctime` (the cache's change key) between two walks.
 */
@Pins("inner-sandbox", "The exclusion walk revalidates cached directory state across commands")
class ExclusionWalkCacheTest {

    private val root: Path = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "exclusion-walk-cache-")
    private val project: Path = root.resolve("project").createDirectories()
    private val tier: Path = root.resolve("tier").createDirectories()

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    private fun tick() = Thread.sleep(20)

    private fun cacheWalk(
        cache: ExclusionWalkCache,
        roots: List<Path> = listOf(project, tier),
        writeRoots: List<Path> = roots,
        unwalkedPaths: List<Path> = emptyList(),
        limits: ExclusionWalkLimits = ExclusionWalkLimits(),
    ): List<ExcludedPath> = cache.walk(
        roots = roots.map { it.toString() },
        exclusions = FileAccessExclusions.create(cwd = project.toString()),
        unwalkedPaths = unwalkedPaths.map { it.toString() },
        writeRoots = writeRoots.map { it.toString() },
        limits = limits,
    )

    private fun List<ExcludedPath>.paths(): Set<String> = map { it.path }.toSet()

    @Test
    fun `an unchanged tree reuses its recorded masks without enumerating a directory again`() {
        project.resolve(".env.local").writeText("A=1\n")
        project.resolve("sub").createDirectories().resolve(".env.local").writeText("B=2\n")
        project.resolve(".aiignore").writeText("secret.txt\n")
        project.resolve("secret.txt").writeText("SECRET=1\n")
        tier.resolve(".env.local").writeText("C=3\n")
        val cache = ExclusionWalkCache()
        val first = cacheWalk(cache)
        assertTrue(cache.directoriesEnumerated > 0, "the first walk enumerates the roots")
        assertTrue(first.paths().contains(project.resolve("sub/.env.local").toString()))
        val second = cacheWalk(cache)
        assertEquals(first, second, "the reused walk reports identical findings")
        assertEquals(0, cache.directoriesEnumerated, "no directory is enumerated again")
    }

    @Test
    fun `a change inside a directory rescans only its subtree`() {
        val changed = project.resolve("changed").createDirectories()
        val untouched = project.resolve("untouched").createDirectories()
        changed.resolve("keep.txt").writeText("x")
        untouched.resolve("keep.txt").writeText("y")
        val cache = ExclusionWalkCache()
        assertTrue(cacheWalk(cache).isEmpty(), "an empty-of-findings tree reports nothing")
        tick()
        changed.resolve(".env.local").writeText("SECRET=1\n")
        val second = cacheWalk(cache)
        assertEquals(listOf(changed.resolve(".env.local").toString()), second.map { it.path })
        assertEquals(1, cache.directoriesEnumerated, "only the changed directory is enumerated again")
        tick()
        Files.delete(changed.resolve(".env.local"))
        assertTrue(cacheWalk(cache).isEmpty(), "the removed secret is no longer reported")
        assertEquals(1, cache.directoriesEnumerated, "only the changed directory is enumerated again")
    }

    @Test
    fun `a vanished root drops its recorded subtree`() {
        tier.resolve(".env.local").writeText("SECRET=1\n")
        project.resolve(".env.local").writeText("SECRET=2\n")
        val cache = ExclusionWalkCache()
        assertEquals(2, cacheWalk(cache).count { it.path.endsWith(".env.local") })
        tick()
        tier.toFile().deleteRecursively()
        val second = cacheWalk(cache)
        assertEquals(listOf(project.resolve(".env.local").toString()), second.map { it.path })
        assertEquals(0, cache.directoriesEnumerated, "the remaining unchanged root is reused")
    }

    @Test
    fun `a changed walk input walks afresh`() {
        val tierRule = tier.resolve(".aiignore")
        tierRule.writeText("")
        val cache = ExclusionWalkCache()
        val withWriteRoot = cacheWalk(cache, writeRoots = listOf(project, tier))
        assertEquals(
            listOf(ExcludedPath(tierRule.toString(), GlobEntryKind.FILE, AccessAxis.WRITE)),
            withWriteRoot,
        )
        assertTrue(cache.directoriesEnumerated > 0)
        val withoutWriteRoot = cacheWalk(cache, writeRoots = listOf(project))
        assertTrue(withoutWriteRoot.isEmpty(), "a read-only root emits no write-axis mask")
        assertTrue(cache.directoriesEnumerated > 0, "a changed input signature enumerates afresh")
    }

    @Test
    fun `reused state still counts against the bounds`() {
        project.resolve("nested/deep").createDirectories()
        project.resolve("one.txt").writeText("1")
        project.resolve("two.txt").writeText("2")
        val cache = ExclusionWalkCache()
        cacheWalk(cache)
        assertTrue(cache.directoriesEnumerated > 0)
        val directoryFailure = assertFailsWith<ExclusionWalkException> {
            cacheWalk(cache, limits = ExclusionWalkLimits(maxDirectories = 1))
        }
        assertTrue(directoryFailure.message!!.contains(project.toString()), directoryFailure.message)
        assertTrue(directoryFailure.message!!.contains("1 directories"), directoryFailure.message)
        val entryFailure = assertFailsWith<ExclusionWalkException> {
            cacheWalk(cache, limits = ExclusionWalkLimits(maxEntries = 2))
        }
        assertTrue(entryFailure.message!!.contains("2 entries"), entryFailure.message)
        var tick = 0L
        val timeFailure = assertFailsWith<ExclusionWalkException> {
            cacheWalk(cache, limits = ExclusionWalkLimits(maxDurationMillis = 100, nowMillis = { tick += 200; tick }))
        }
        assertTrue(timeFailure.message!!.contains("time budget"), timeFailure.message)
        // A failed walk committed nothing: the next walk scans the roots afresh and succeeds.
        cacheWalk(cache)
        assertTrue(cache.directoriesEnumerated > 0, "a failed walk leaves no partial state behind")
    }

    @Test
    fun `a failed walk is retried from scratch`() {
        project.resolve(".aiignore").writeText("bad[pattern\n")
        project.resolve("some.txt").writeText("x")
        val cache = ExclusionWalkCache()
        assertFailsWith<ExclusionRuleFileException> { cacheWalk(cache) }
        project.resolve(".aiignore").writeText("some.txt\n")
        tick()
        val recovered = cacheWalk(cache)
        assertTrue(recovered.paths().contains(project.resolve("some.txt").toString()), "the fixed rule applies: $recovered")
        assertTrue(cache.directoriesEnumerated > 0, "the recovered walk enumerates the roots afresh")
    }

    @Test
    fun `a rule edit re-evaluates the governed subtree while a sibling stays reused`() {
        val governed = project.resolve("sub").createDirectories()
        governed.resolve(".aiignore").writeText("")
        governed.resolve("a.txt").writeText("a")
        governed.resolve("inner").createDirectories().resolve("b.txt").writeText("b")
        val sibling = project.resolve("other").createDirectories()
        sibling.resolve("x.txt").writeText("x")
        val cache = ExclusionWalkCache()
        val first = cacheWalk(cache)
        assertEquals(
            listOf(ExcludedPath(governed.resolve(".aiignore").toString(), GlobEntryKind.FILE, AccessAxis.WRITE)),
            first,
            "only the rule file's write mask is present before the edit",
        )
        tick()
        governed.resolve(".aiignore").writeText("a.txt\n")
        val second = cacheWalk(cache)
        assertTrue(second.paths().contains(governed.resolve("a.txt").toString()), "the edited rule applies: $second")
        assertEquals(
            2,
            cache.directoriesEnumerated,
            "the governed directory and its child are enumerated, the sibling and the parent are reused",
        )
    }

    @Test
    fun `a created rule file masks its targets and deleting it unmasks them`() {
        val guarded = project.resolve("guarded").createDirectories()
        guarded.resolve("secret.txt").writeText("SECRET=1\n")
        guarded.resolve("keep.txt").writeText("ok")
        val cache = ExclusionWalkCache()
        assertTrue(cacheWalk(cache).isEmpty())
        tick()
        guarded.resolve(".aiignore").writeText("secret.txt\n")
        val created = cacheWalk(cache)
        assertTrue(created.paths().contains(guarded.resolve("secret.txt").toString()), "the new rule applies: $created")
        assertEquals(1, cache.directoriesEnumerated, "only the directory carrying the new rule is enumerated")
        tick()
        Files.delete(guarded.resolve(".aiignore"))
        val deleted = cacheWalk(cache)
        assertTrue(deleted.paths().none { it.endsWith("secret.txt") }, "the deleted rule unmasks: $deleted")
        assertEquals(1, cache.directoriesEnumerated)
    }

    @Test
    fun `a broken edited rule file fails the walk`() {
        val governed = project.resolve("sub").createDirectories()
        governed.resolve(".aiignore").writeText("a.txt\n")
        governed.resolve("a.txt").writeText("a")
        val cache = ExclusionWalkCache()
        assertTrue(cacheWalk(cache).paths().contains(governed.resolve("a.txt").toString()))
        tick()
        governed.resolve(".aiignore").writeText("bad[pattern\n")
        assertFailsWith<ExclusionRuleFileException> { cacheWalk(cache) }
    }

    @Test
    fun `a symlinked rule file is stamped at the target an edit changes`() {
        val rules = project.resolve("rules.txt")
        rules.writeText("")
        val governed = project.resolve("sub").createDirectories()
        governed.resolve("a.txt").writeText("a")
        Files.createSymbolicLink(governed.resolve(".aiignore"), rules)
        val cache = ExclusionWalkCache()
        assertTrue(cacheWalk(cache).paths().none { it.endsWith("a.txt") }, "the empty rule set excludes nothing")
        tick()
        rules.writeText("a.txt\n")
        val second = cacheWalk(cache)
        assertTrue(
            second.paths().contains(governed.resolve("a.txt").toString()),
            "the edit at the link's target revalidates the subtree: $second",
        )
    }

    @Test
    fun `a write-excluded ancestor appearing between walks masks its subtree`() {
        project.resolve("work").createDirectories().resolve("file.txt").writeText("x")
        val cache = ExclusionWalkCache()
        assertTrue(cacheWalk(cache).isEmpty())
        tick()
        val policy = project.resolve(".ddr-acp-agent").createDirectories()
        policy.resolve("run.json").writeText("{}")
        policy.resolve(".env.local").writeText("SECRET=1\n")
        val second = cacheWalk(cache)
        assertTrue(
            second.contains(ExcludedPath(policy.toString(), GlobEntryKind.DIRECTORY, AccessAxis.WRITE)),
            "the policy directory carries the write mask: $second",
        )
        assertTrue(
            second.contains(ExcludedPath(policy.resolve(".env.local").toString(), GlobEntryKind.FILE, AccessAxis.READ)),
            "the secret under the write-excluded directory stays read-masked: $second",
        )
    }

    @Test
    fun `a new cache walks the roots itself`() {
        project.resolve(".env.local").writeText("SECRET=1\n")
        cacheWalk(ExclusionWalkCache())
        val second = ExclusionWalkCache()
        cacheWalk(second)
        assertTrue(second.directoriesEnumerated > 0, "recorded state is not shared between caches")
    }

    @Test
    fun `a rule file in a directory above the walk root is watched`() {
        val outer = root.resolve("outer").createDirectories()
        val inner = outer.resolve("work").createDirectories()
        inner.resolve("secret.txt").writeText("SECRET=1\n")
        val cache = ExclusionWalkCache()
        fun walkInner() = cache.walk(
            roots = listOf(inner.toString()),
            exclusions = FileAccessExclusions.create(
                cwd = inner.toString(),
                readableDirectories = listOf(outer.toString()),
            ),
        )
        assertTrue(walkInner().isEmpty())
        tick()
        outer.resolve(".aiignore").writeText("secret.txt\n")
        assertEquals(listOf(inner.resolve("secret.txt").toString()), walkInner().map { it.path })
        assertTrue(cache.directoriesEnumerated > 0, "a changed rule above the root enumerates the root afresh")
    }
}
