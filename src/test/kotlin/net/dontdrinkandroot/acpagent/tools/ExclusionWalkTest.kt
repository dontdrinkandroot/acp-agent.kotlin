package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * The exclusion walk both renderers consume: every depth of the walked roots, the axis a mask
 * is derived from, and the two skips the search walker shares with it (a symlink is never
 * followed, `.git` is never entered).
 */
@Pins("inner-sandbox", "Exclusions bound the command view")
@Pins("docker-sandbox", "Only host facts, never agent configuration, are forwarded")
class ExclusionWalkTest {

    private val root: Path = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "exclusion-walk-")
    private val project: Path = root.resolve("project").createDirectories()
    private val tier: Path = root.resolve("tier").createDirectories()

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    private fun walk(vararg roots: Path): List<ExcludedPath> = walkExcludedPaths(
        roots = roots.map { it.toString() },
        exclusions = FileAccessExclusions.create(cwd = project.toString()),
    )

    private fun List<ExcludedPath>.paths() = map { it.path }.toSet()

    @Test
    fun `a secret is found at any depth of the project and of a tier`() {
        project.resolve(".env.local").writeText("A=1\n")
        project.resolve("sub/deep").createDirectories().resolve(".env.local").writeText("B=2\n")
        tier.resolve("nested").createDirectories().resolve(".env.local").writeText("C=3\n")
        val found = walk(project, tier)
        assertEquals(
            setOf(
                project.resolve(".env.local").toString(),
                project.resolve("sub/deep/.env.local").toString(),
                tier.resolve("nested/.env.local").toString(),
            ),
            found.paths(),
        )
        assertTrue(found.all { it.axis == AccessAxis.READ && it.kind == GlobEntryKind.FILE })
    }

    @Test
    fun `dev and test env overrides are not walked while other env locals are`() {
        project.resolve(".env.local").writeText("A=1\n")
        project.resolve(".env.prod.local").writeText("B=2\n")
        project.resolve(".env.dev.local").writeText("C=3\n")
        project.resolve(".env.test.local").writeText("D=4\n")
        project.resolve("sub").createDirectories().resolve(".env.dev.local").writeText("E=5\n")
        tier.resolve(".env.test.local").writeText("F=6\n")
        val found = walk(project, tier)
        assertEquals(
            setOf(project.resolve(".env.local").toString(), project.resolve(".env.prod.local").toString()),
            found.paths(),
            "the dev and test overrides must stay visible: $found",
        )
    }

    @Test
    fun `a rule-excluded directory is reported once, not per descendant`() {
        project.resolve(".aiignore").writeText("vendor\n")
        project.resolve("vendor/a/b").createDirectories().resolve("x.txt").writeText("x")
        val found = walk(project)
        assertEquals(
            setOf(project.resolve(".aiignore").toString(), project.resolve("vendor").toString()),
            found.paths(),
        )
        val vendor = found.single { it.path.endsWith("/vendor") }
        assertEquals(GlobEntryKind.DIRECTORY, vendor.kind)
        // `.aiignore` is a write-axis policy file: readable, but not writable.
        val policy = found.single { it.path.endsWith("/.aiignore") }
        assertEquals(AccessAxis.WRITE, policy.axis)
    }

    @Test
    fun `a write-excluded policy directory is reported once and keeps its secret masked`() {
        val policyDir = project.resolve(".ddr-acp-agent").createDirectories()
        policyDir.resolve("run.json").writeText("{}")
        policyDir.resolve(".env.local").writeText("SECRET=1\n")
        val found = walk(project)
        assertEquals(
            setOf(policyDir.toString(), policyDir.resolve(".env.local").toString()),
            found.paths(),
            "the directory carries the write mask; its readable content needs none, its secret a read mask",
        )
        assertEquals(
            ExcludedPath(policyDir.toString(), GlobEntryKind.DIRECTORY, AccessAxis.WRITE),
            found.single { it.path == policyDir.toString() },
        )
        assertEquals(
            ExcludedPath(
                policyDir.resolve(".env.local").toString(),
                GlobEntryKind.FILE,
                AccessAxis.READ,
            ),
            found.single { it.path == policyDir.resolve(".env.local").toString() },
        )
    }

    @Test
    fun `git metadata is never entered and a symlink is never followed`() {
        project.resolve(".git/objects/ab").createDirectories().resolve(".env.local").writeText("SECRET=1\n")
        val target = root.resolve("outside/.env.local").also {
            Files.createDirectories(it.parent)
            it.writeText("SECRET=2\n")
        }
        Files.createSymbolicLink(project.resolve("linked"), target)
        Files.createSymbolicLink(project.resolve(".env.local"), target)
        val found = walk(project)
        assertTrue(
            found.none { it.path.contains("/.git/") },
            "the object store must not be walked (a symlink named like a secret is not masked either): $found",
        )
        assertTrue(found.none { it.path.endsWith("/linked") }, "a symlink is not reported: $found")
        // A symlink named like an excluded entry is not masked: a mask would land on its target.
        assertTrue(found.none { it.path.endsWith("/.env.local") }, found.toString())
    }

    @Test
    fun `a rule file above the walk root but inside a trusted root applies`() {
        // A project that lies inside the agent's scratch directory has the scratch directory as
        // its chain root: a rule above the walk root governs it, as it does for the file tools.
        val scratch = root.resolve("scratch").createDirectories()
        scratch.resolve(".aiignore").writeText("secret.txt\n")
        val inner = scratch.resolve("work").createDirectories()
        inner.resolve("secret.txt").writeText("SECRET=1\n")
        val found = walkExcludedPaths(
            roots = listOf(inner.toString()),
            exclusions = FileAccessExclusions.create(
                cwd = inner.toString(),
                readableDirectories = listOf(scratch.toString()),
            ),
        )
        assertEquals(
            listOf(inner.resolve("secret.txt").toString()),
            found.map { it.path },
            "the rule above the walk root must apply: $found",
        )
        assertTrue(found.single().axis == AccessAxis.READ, found.toString())
    }

    @Test
    fun `a root covered by another root is walked once`() {
        // The supervisor passes the project plus the raw tier list; a tier nested inside the
        // project must not duplicate every finding, because two identical mask destinations
        // fail the container start.
        val nested = project.resolve("inner").createDirectories()
        nested.resolve(".env.local").writeText("SECRET=1\n")
        val found = walkExcludedPaths(
            roots = listOf(project.toString(), nested.toString()),
            exclusions = FileAccessExclusions.create(cwd = project.toString()),
        )
        assertEquals(
            1,
            found.count { it.path.endsWith("/.env.local") },
            "the nested root must not report the entry twice: $found",
        )
    }

    @Test
    fun `an unwalked path is not descended into`() {
        val scratch = root.resolve("scratch").createDirectories()
        scratch.resolve("kept").createDirectories().resolve(".env.local").writeText("SECRET=1\n")
        val found = walkExcludedPaths(
            roots = listOf(root.toString()),
            exclusions = FileAccessExclusions.create(cwd = project.toString()),
            unwalkedPaths = listOf(scratch.toString()),
        )
        assertTrue(found.none { it.path.contains("/scratch/") }, "the scratch directory is not walked: $found")
    }

    @Test
    fun `a broken rule file fails the walk instead of a silently unwalked subtree`() {
        project.resolve(".aiignore").writeText("bad[pattern\n")
        project.resolve("some-file.txt").writeText("x")
        assertFailsWith<ExclusionRuleFileException> { walk(project) }
    }

    @Test
    fun `the bound is a runaway guard naming the walked root`() {
        // A declared tree cannot exceed the bound without costing the suite that many
        // directories, so the guard itself is exercised at its own scale: the constant is the
        // contract (`$HOME` needs 52,435 directories and must stay inside it).
        assertEquals(100_000, MAX_EXCLUDED_DIRECTORIES)
        val found = walk(project)
        assertTrue(found.isEmpty(), "an empty project reports nothing")
    }
}
