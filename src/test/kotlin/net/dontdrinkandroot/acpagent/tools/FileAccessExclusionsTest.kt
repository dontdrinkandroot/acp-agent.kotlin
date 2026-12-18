package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.*

/**
 * Pins the one exclusion policy: the code floor as its own layer, the
 * `.aiignore` chain and its strict line format, the ancestor rule, the
 * read/write split of the policy files and the per-turn cache.
 */
@Pins("configuration", "The project overlay is resolved from the session's project")
@Pins("file-tools", "Excluded files are unreachable through the file tools")
@Pins("file-tools", "The coded env secret spares dev and test overrides")
@Pins("file-tools", "Glob groups alternate between branches")
@Pins("file-tools", "The .aiignore chain supplies the project's exclusion rules")
@Pins("file-tools", "The nearest deciding rule wins and a negation re-admits")
@Pins("file-tools", "A rule file is a line list with a strict format")
@Pins("file-tools", "An excluded ancestor directory excludes its content")
@Pins("file-tools", "The policy files are readable but never writable")
@Pins("run-configurations", "The generic file tools cannot write the configuration file")
class FileAccessExclusionsTest {

    private fun fixture(): String = tmpDir()

    private fun writeFile(root: String, relative: String, content: String = "x"): Path {
        val path = Path.of(root, relative)
        Files.createDirectories(path.parent)
        return Files.writeString(path, content)
    }

    private fun read(policy: FileAccessExclusions, path: Path): ExclusionVerdict =
        policy.verdict(path.toString(), GlobEntryKind.FILE, AccessAxis.READ)

    private fun write(policy: FileAccessExclusions, path: Path): ExclusionVerdict =
        policy.verdict(path.toString(), GlobEntryKind.FILE, AccessAxis.WRITE)

    private fun judged(
        policy: FileAccessExclusions,
        path: Path,
        kind: GlobEntryKind,
        axis: AccessAxis = AccessAxis.READ,
    ): ExclusionVerdict = policy.verdict(path.toString(), kind, axis)

    private fun assertExcluded(verdict: ExclusionVerdict, rule: String? = null): ExclusionVerdict.Excluded {
        assertIs<ExclusionVerdict.Excluded>(verdict, "expected an exclusion, was $verdict")
        if (rule != null) assertEquals(rule, verdict.rule)
        return verdict
    }

    private fun assertAllowed(verdict: ExclusionVerdict) = assertEquals(ExclusionVerdict.Allowed, verdict)

    // --- The code floor -----------------------------------------------------

    @Test
    fun `floor denies env local on both axes`() {
        val dir = fixture()
        val policy = FileAccessExclusions.create(dir)
        for (name in listOf(".env.local", ".env.development.local", "config/.env.production.local")) {
            assertExcluded(read(policy, Path.of(dir, name)), ENV_LOCAL_FLOOR_RULE)
            assertExcluded(write(policy, Path.of(dir, name)), ENV_LOCAL_FLOOR_RULE)
        }
    }

    @Test
    fun `floor spares dev and test env overrides and keeps other env locals secret`() {
        val dir = fixture()
        val policy = FileAccessExclusions.create(dir)
        for (name in listOf(".env.local", ".env.prod.local", ".env.staging.local", "config/.env.development.local")) {
            assertExcluded(read(policy, Path.of(dir, name)), ENV_LOCAL_FLOOR_RULE)
            assertExcluded(write(policy, Path.of(dir, name)), ENV_LOCAL_FLOOR_RULE)
        }
        for (name in listOf(".env.dev.local", ".env.test.local", "config/.env.dev.local", "config/.env.test.local")) {
            assertAllowed(read(policy, Path.of(dir, name)))
            assertAllowed(write(policy, Path.of(dir, name)))
        }
    }

    @Test
    fun `a project rule may still exclude a dev env override`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", ".env.dev.local\n")
        val policy = FileAccessExclusions.create(dir)
        val excluded = assertExcluded(read(policy, Path.of(dir, ".env.dev.local")), ".env.dev.local")
        assertEquals(".aiignore", excluded.origin)
        assertExcluded(write(policy, Path.of(dir, ".env.dev.local")), ".env.dev.local")
    }

    @Test
    fun `floor does not overmatch env files`() {
        val dir = fixture()
        val policy = FileAccessExclusions.create(dir)
        for (name in listOf(".env", ".env.example", ".envlocal", "foo.env.local", ".ENV.LOCAL", "notes.txt")) {
            assertAllowed(read(policy, Path.of(dir, name)))
        }
    }

    @Test
    fun `floor guards the policy directory on the write axis only`() {
        val dir = fixture()
        val policy = FileAccessExclusions.create(dir)
        val policyDir = Path.of(dir, ".ddr-acp-agent")
        assertExcluded(judged(policy, policyDir, GlobEntryKind.DIRECTORY, AccessAxis.WRITE), ".ddr-acp-agent/")
        assertAllowed(judged(policy, policyDir, GlobEntryKind.DIRECTORY, AccessAxis.READ))
        for (relative in listOf(
            ".ddr-acp-agent/run.json",
            ".ddr-acp-agent/config.json",
            ".ddr-acp-agent/anything.txt"
        )) {
            assertExcluded(write(policy, Path.of(dir, relative)), ".ddr-acp-agent/")
            assertAllowed(read(policy, Path.of(dir, relative)))
        }
    }

    @Test
    fun `floor allows reading an aiignore at any depth`() {
        val dir = fixture()
        val policy = FileAccessExclusions.create(dir)
        assertAllowed(read(policy, Path.of(dir, ".aiignore")))
        assertAllowed(read(policy, Path.of(dir, "sub/dir/.aiignore")))
    }

    @Test
    fun `floor refuses writing an aiignore at any depth`() {
        val dir = fixture()
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(write(policy, Path.of(dir, ".aiignore")), ".aiignore")
        assertExcluded(write(policy, Path.of(dir, "sub/dir/.aiignore")), ".aiignore")
    }

    @Test
    fun `floor guards only the session project's own policy directory`() {
        // The rules are rooted: a same-named directory elsewhere is not a privilege
        // boundary (issues #70/#85) - and a configured tier's own directory is a
        // separate project's policy, not this session's.
        val dir = fixture()
        val tier = fixture()
        val policy = FileAccessExclusions.create(dir, readableDirectories = listOf(tier))
        assertAllowed(
            judged(policy, Path.of(dir, "sub/.ddr-acp-agent"), GlobEntryKind.DIRECTORY, AccessAxis.WRITE),
        )
        assertAllowed(write(policy, Path.of(dir, "sub/.ddr-acp-agent/config.json")))
        assertAllowed(read(policy, Path.of(dir, ".ddr-acp-agent.bak")))
        assertAllowed(
            judged(policy, Path.of(tier, ".ddr-acp-agent"), GlobEntryKind.DIRECTORY, AccessAxis.WRITE),
        )
        assertAllowed(write(policy, Path.of(tier, ".ddr-acp-agent/config.json")))
        assertAllowed(write(policy, Path.of(tier, ".ddr-acp-agent/run.json")))
    }

    @Test
    fun `a bare floor name reaches every depth`() {
        val dir = fixture()
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, "a/b/c/.env.local")), ENV_LOCAL_FLOOR_RULE)
    }

    // --- Floor plus chain ---------------------------------------------------

    @Test
    fun `a project rule names a directory and its content`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "build/\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(judged(policy, Path.of(dir, "build"), GlobEntryKind.DIRECTORY), "build/")
        assertExcluded(read(policy, Path.of(dir, "build/lib/x.txt")), "build/")
        assertAllowed(read(policy, Path.of(dir, "src/x.txt")))
    }

    @Test
    fun `a floor rule names a directory and its content`() {
        // A floor entry is judged like a project rule, with the entry kind
        // being judged - so a directory it names takes its content out of
        // reach instead of being a second, weaker kind of verdict.
        val dir = fixture()
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(judged(policy, Path.of(dir, ".env-dir.local"), GlobEntryKind.DIRECTORY), ENV_LOCAL_FLOOR_RULE)
        assertExcluded(read(policy, Path.of(dir, ".env-dir.local/key.txt")), ENV_LOCAL_FLOOR_RULE)
    }

    @Test
    fun `no project rule lifts the env local secret`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "!.env.local\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, ".env.local")), ENV_LOCAL_FLOOR_RULE)
        assertExcluded(write(policy, Path.of(dir, ".env.local")), ENV_LOCAL_FLOOR_RULE)
    }

    @Test
    fun `no project rule makes a policy file writable`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "!*.aiignore\n!.ddr-acp-agent/run.json\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(write(policy, Path.of(dir, ".aiignore")), ".aiignore")
        assertExcluded(write(policy, Path.of(dir, ".ddr-acp-agent/run.json")), ".ddr-acp-agent/")
    }

    @Test
    fun `a project rule may hide a policy directory entry on the read axis`() {
        val dir = fixture()
        writeFile(dir, ".ddr-acp-agent/run.json", "{}")
        writeFile(dir, ".ddr-acp-agent/config.json", "{}")
        writeFile(dir, ".aiignore", ".ddr-acp-agent/run.json\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, ".ddr-acp-agent/run.json")), ".ddr-acp-agent/run.json")
        assertAllowed(read(policy, Path.of(dir, ".ddr-acp-agent/config.json")))
        assertExcluded(write(policy, Path.of(dir, ".ddr-acp-agent/run.json")), ".ddr-acp-agent/")
    }

    @Test
    fun `a project rule may hide the whole policy directory on the read axis`() {
        val dir = fixture()
        writeFile(dir, ".ddr-acp-agent/config.json", "{}")
        writeFile(dir, ".aiignore", ".ddr-acp-agent/\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(
            judged(policy, Path.of(dir, ".ddr-acp-agent"), GlobEntryKind.DIRECTORY, AccessAxis.READ),
            ".ddr-acp-agent/",
        )
        assertExcluded(read(policy, Path.of(dir, ".ddr-acp-agent/config.json")), ".ddr-acp-agent/")
        assertExcluded(write(policy, Path.of(dir, ".ddr-acp-agent/config.json")), ".ddr-acp-agent/")
    }

    // --- Chain root ---------------------------------------------------------

    @Test
    fun `the chain root is the outermost trusted directory`() {
        val root = fixture()
        val cwd = Path.of(root, "proj")
        Files.createDirectories(cwd)
        writeFile(root, ".aiignore", "proj/\n")
        writeFile(root, "proj/f.txt")
        val policy = FileAccessExclusions.create(cwd.toString(), readableDirectories = listOf(root))
        val excluded = assertExcluded(read(policy, cwd.resolve("f.txt")), "proj/")
        // Outside the cwd the origin is named absolutely.
        assertEquals(Path.of(root, ".aiignore").toString(), excluded.origin)
    }

    @Test
    fun `a rule file above every trusted directory is never read`() {
        val parent = fixture()
        val cwd = Path.of(parent, "proj")
        Files.createDirectories(cwd)
        writeFile(parent, ".aiignore", "proj/\n")
        writeFile(parent, "proj/f.txt")
        val policy = FileAccessExclusions.create(cwd.toString())
        assertAllowed(read(policy, cwd.resolve("f.txt")))
    }

    @Test
    fun `a path outside every trusted directory has only the floor`() {
        val dir = fixture()
        val outside = fixture()
        writeFile(outside, ".aiignore", "secret.txt\n")
        writeFile(outside, "secret.txt")
        val policy = FileAccessExclusions.create(dir)
        assertAllowed(read(policy, Path.of(outside, "secret.txt")))
        assertExcluded(read(policy, Path.of(outside, ".env.local")), ENV_LOCAL_FLOOR_RULE)
    }

    @Test
    fun `a floor-named directory outside every trusted root excludes its content`() {
        // No chain exists there, but the floor is still judged like a project
        // rule: the ancestor rule is the same, so a directory a floor entry
        // names takes its content out of reach wherever the path lies.
        val dir = fixture()
        val outside = fixture()
        Files.createDirectories(Path.of(outside, ".env-dir.local"))
        writeFile(outside, ".env-dir.local/key.txt")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(outside, ".env-dir.local/key.txt")), ENV_LOCAL_FLOOR_RULE)
    }

    @Test
    fun `a tier inside the cwd does not reach a sibling tree`() {
        val cwd = fixture()
        val tier = Path.of(cwd, "tier")
        Files.createDirectories(tier)
        writeFile(cwd, "tier/.aiignore", "sibling\n")
        writeFile(cwd, "sibling/f.txt")
        val policy = FileAccessExclusions.create(cwd, readableDirectories = listOf(tier.toString()))
        assertAllowed(read(policy, Path.of(cwd, "sibling/f.txt")))
    }

    // --- Rule semantics -----------------------------------------------------

    @Test
    fun `a rule anchors at its own file's directory`() {
        val dir = fixture()
        writeFile(dir, "a/.aiignore", "/x.txt\n")
        writeFile(dir, ".aiignore", "generated/\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, "a/x.txt")), "/x.txt")
        assertAllowed(read(policy, Path.of(dir, "a/b/x.txt")))
        // The same spelling elsewhere is not excluded by `a`'s rooted rule.
        assertAllowed(read(policy, Path.of(dir, "b/x.txt")))
        // `generated/` in the cwd's file anchors at the cwd.
        assertExcluded(read(policy, Path.of(dir, "generated/f.txt")), "generated/")
        assertAllowed(read(policy, Path.of(dir, "a/generated/f.txt")))
    }

    @Test
    fun `a mixed line keeps the grammar's meaning`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "{*.log,!keep.log}\n")
        writeFile(dir, "a.log")
        writeFile(dir, "keep.log")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, "a.log")), "{*.log,!keep.log}")
        assertAllowed(read(policy, Path.of(dir, "keep.log")))
    }

    @Test
    fun `a rule cannot hide or refuse the rule source`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", ".aiignore\n")
        val policy = FileAccessExclusions.create(dir)
        // The read floor decides before the chain is consulted, so a project
        // rule naming `.aiignore` can neither hide nor refuse it - a refusal
        // and a broken line stay quotable.
        assertAllowed(read(policy, Path.of(dir, ".aiignore")))
        assertAllowed(read(policy, Path.of(dir, "sub/.aiignore")))
        assertExcluded(write(policy, Path.of(dir, ".aiignore")), ".aiignore")
    }

    @Test
    fun `a broken rule file does not block reading itself`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "[broken\n")
        val policy = FileAccessExclusions.create(dir)
        // The read floor decides before the chain is consulted, so the one call
        // that must quote the broken line still works - even after the failure
        // is cached for the turn, and every call judging a path under the file
        // still fails on it.
        assertAllowed(read(policy, Path.of(dir, ".aiignore")))
        assertFailsWith<ExclusionRuleFileException> { read(policy, Path.of(dir, "x")) }
        assertAllowed(read(policy, Path.of(dir, ".aiignore")))
    }

    @Test
    fun `the last deciding rule wins and a negation re-admits`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "vendor/*\n")
        writeFile(dir, "vendor/.aiignore", "!lib/\n")
        val policy = FileAccessExclusions.create(dir)
        assertAllowed(judged(policy, Path.of(dir, "vendor/lib"), GlobEntryKind.DIRECTORY))
        assertExcluded(read(policy, Path.of(dir, "vendor/other/x.txt")), "vendor/*")
    }

    @Test
    fun `a negation cannot lift an excluded ancestor`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "build/\n!build/lib/\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(judged(policy, Path.of(dir, "build/lib"), GlobEntryKind.DIRECTORY), "build/")
    }

    @Test
    fun `the outermost excluded ancestor names the refusal`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "a/\na/b/\n")
        val policy = FileAccessExclusions.create(dir)
        // Both ancestors are excluded; the outermost one decides, so the
        // refusal names the rule that actually blocks the way back instead of
        // the nearest one, which no re-admission below could lift either.
        assertExcluded(read(policy, Path.of(dir, "a/b/x.txt")), "a/")
    }

    @Test
    fun `a content spelling spares the directory so a child can be re-admitted`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "build/*\n!build/lib/\n")
        val policy = FileAccessExclusions.create(dir)
        assertAllowed(judged(policy, Path.of(dir, "build/lib"), GlobEntryKind.DIRECTORY))
        assertExcluded(read(policy, Path.of(dir, "build/other/x.txt")), "build/*")
    }

    @Test
    fun `a directory target is judged as a directory entry`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "build/\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(judged(policy, Path.of(dir, "build"), GlobEntryKind.DIRECTORY), "build/")
        // A file spelled `build` is not a directory and the content spelling
        // does not name it.
        assertAllowed(judged(policy, Path.of(dir, "build"), GlobEntryKind.FILE))
    }

    @Test
    fun `a rule file below an excluded directory is never read`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "build/\n")
        writeFile(dir, "build/.aiignore", "[broken\n")
        val policy = FileAccessExclusions.create(dir)
        // The broken file below the excluded ancestor is not parsed, so this
        // call fails on the ancestor rule instead of a syntax error.
        assertExcluded(read(policy, Path.of(dir, "build/x.txt")), "build/")
    }

    @Test
    fun `ancestors are judged even when they do not exist`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "secret/\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(write(policy, Path.of(dir, "secret/new/deep/file.txt")), "secret/")
    }

    // --- Rule-file line format ----------------------------------------------

    @Test
    fun `a comment line is not a rule`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "# [abc] is fine in a comment\nbuild/\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, "build/x.txt")), "build/")
    }

    @Test
    fun `a blank line carries no rule`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "build/\n\nvendor/\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, "build/x.txt")), "build/")
        assertExcluded(read(policy, Path.of(dir, "vendor/x.txt")), "vendor/")
    }

    @Test
    fun `an invisible character cannot turn a rule into a literal`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "\uFEFFbuild/\r\n  vendor/  \r\n")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, "build/x.txt")), "build/")
        assertExcluded(read(policy, Path.of(dir, "vendor/x.txt")), "vendor/")
    }

    @Test
    fun `there is no inline comment`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "build/ # generated\n")
        writeFile(dir, "build/ # generated")
        writeFile(dir, "build/x.txt")
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, "build/ # generated")), "build/ # generated")
        assertAllowed(read(policy, Path.of(dir, "build/x.txt")))
    }

    @Test
    fun `a name starting with a hash needs another spelling`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "#generated\n/#explicit\n")
        writeFile(dir, "#generated")
        writeFile(dir, "#explicit")
        val policy = FileAccessExclusions.create(dir)
        assertAllowed(read(policy, Path.of(dir, "#generated")))
        assertExcluded(read(policy, Path.of(dir, "#explicit")), "/#explicit")
    }

    @Test
    fun `a parent segment is refused`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "../outside\n")
        val error =
            assertFailsWith<ExclusionRuleFileException> { read(FileAccessExclusions.create(dir), Path.of(dir, "x")) }
        assertTrue(error.message!!.contains(".aiignore"), error.message)
        assertTrue(error.message!!.contains("line 1"), error.message)
        assertTrue(error.message!!.contains("../outside"), error.message)
        assertTrue(error.message!!.contains("cached for the turn"), error.message)
    }

    @Test
    fun `a parse error names file, line and pattern`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "build/\n[abc]\n")
        val error =
            assertFailsWith<ExclusionRuleFileException> { read(FileAccessExclusions.create(dir), Path.of(dir, "x")) }
        assertTrue(error.message!!.contains(".aiignore"), error.message)
        assertTrue(error.message!!.contains("line 2"), error.message)
        assertTrue(error.message!!.contains("[abc]"), error.message)
    }

    @Test
    fun `a bare negation is refused`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "!\n")
        val error =
            assertFailsWith<ExclusionRuleFileException> { read(FileAccessExclusions.create(dir), Path.of(dir, "x")) }
        assertTrue(error.message!!.contains("line 1"), error.message)
        assertTrue(error.message!!.contains("'!'"), error.message)
    }

    @Test
    fun `a non-regular rule file fails the call`() {
        val dir = fixture()
        Files.createDirectories(Path.of(dir, ".aiignore"))
        val error =
            assertFailsWith<ExclusionRuleFileException> { read(FileAccessExclusions.create(dir), Path.of(dir, "x")) }
        assertTrue(error.message!!.contains("not a regular file"), error.message)
    }

    @Test
    fun `an unreadable rule file fails the call`() {
        val dir = fixture()
        val ruleFile = writeFile(dir, ".aiignore", "build/\n")
        Files.setPosixFilePermissions(ruleFile, PosixFilePermissions.fromString("---------"))
        try {
            val error =
                assertFailsWith<ExclusionRuleFileException> {
                    read(
                        FileAccessExclusions.create(dir),
                        Path.of(dir, "x")
                    )
                }
            assertTrue(error.message!!.contains(".aiignore"), error.message)
            assertTrue(error.message!!.contains("cannot be read"), error.message)
        } finally {
            Files.setPosixFilePermissions(ruleFile, PosixFilePermissions.fromString("rw-r--r--"))
        }
    }

    @Test
    fun `a symlink out of the trusted set fails the call`() {
        val dir = fixture()
        val outside = fixture()
        val target = writeFile(outside, "rules.txt", "build/\n")
        Files.createSymbolicLink(Path.of(dir, ".aiignore"), target)
        val error =
            assertFailsWith<ExclusionRuleFileException> { read(FileAccessExclusions.create(dir), Path.of(dir, "x")) }
        assertTrue(error.message!!.contains("symbolic link"), error.message)
        assertTrue(error.message!!.contains(target.toString()), error.message)
    }

    @Test
    fun `a symlink inside the trusted set anchors at the link`() {
        val dir = fixture()
        writeFile(dir, "rules.txt", "build/\n")
        Files.createSymbolicLink(Path.of(dir, ".aiignore"), Path.of(dir, "rules.txt"))
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, "build/x.txt")), "build/")
    }

    @Test
    fun `a large rule file is read in full`() {
        val dir = fixture()
        val rules = (1..1000).joinToString("\n") { "generated-$it/" } + "\nlast-rule.txt\n"
        writeFile(dir, ".aiignore", rules)
        val policy = FileAccessExclusions.create(dir)
        assertExcluded(read(policy, Path.of(dir, "generated-1000/x.txt")), "generated-1000/")
        assertExcluded(read(policy, Path.of(dir, "last-rule.txt")), "last-rule.txt")
    }

    // --- Cache and origin ---------------------------------------------------

    @Test
    fun `a failure is cached for the turn`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "[:(\n")
        val policy = FileAccessExclusions.create(dir)
        val first = assertFailsWith<ExclusionRuleFileException> { read(policy, Path.of(dir, "a")) }
        val second = assertFailsWith<ExclusionRuleFileException> { read(policy, Path.of(dir, "b")) }
        assertEquals(first.message, second.message)
        assertTrue(second.message!!.contains("cached for the turn"), second.message)
    }

    @Test
    fun `a rule edit applies from the next turn`() {
        val dir = fixture()
        writeFile(dir, ".aiignore", "build/\n")
        val turn = FileAccessExclusions.create(dir)
        assertExcluded(read(turn, Path.of(dir, "build/x.txt")), "build/")
        writeFile(dir, ".aiignore", "vendor/\n")
        // The turn keeps the reading it already has ...
        assertExcluded(read(turn, Path.of(dir, "build/x.txt")), "build/")
        // ... and the next turn sees the change.
        val nextTurn = FileAccessExclusions.create(dir)
        assertAllowed(read(nextTurn, Path.of(dir, "build/x.txt")))
        assertExcluded(read(nextTurn, Path.of(dir, "vendor/x.txt")), "vendor/")
    }

    @Test
    fun `the origin is cwd relative inside the session cwd`() {
        val dir = fixture()
        writeFile(dir, "sub/.aiignore", "build/\n")
        val policy = FileAccessExclusions.create(dir)
        val excluded = assertExcluded(read(policy, Path.of(dir, "sub/build/x.txt")), "build/")
        assertEquals("sub/.aiignore", excluded.origin)
    }

    @Test
    fun `the refusal names the rule and its origin`() {
        val message = exclusionError(
            "/tmp/build/x.txt",
            ExclusionVerdict.Excluded("build/", ".aiignore"),
        )
        assertTrue(message.contains("excluded from tool access"), message)
        assertTrue(message.contains("exclusion rule 'build/'"), message)
        assertTrue(message.contains("from '.aiignore'"), message)
        // A floor entry has no file, so no origin is rendered.
        assertEquals(
            "'/tmp/.env.local' is excluded from tool access (matches exclusion rule '$ENV_LOCAL_FLOOR_RULE')",
            exclusionError("/tmp/.env.local", ExclusionVerdict.Excluded(ENV_LOCAL_FLOOR_RULE, null)),
        )
    }
}
