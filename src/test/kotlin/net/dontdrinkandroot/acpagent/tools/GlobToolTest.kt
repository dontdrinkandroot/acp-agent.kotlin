package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.*

@Pins("file-tools", "An unusable search root fails loudly")
@Pins("file-tools", "grep accepts a single file as its path, glob does not")
@Pins("file-tools", "Glob patterns anchor by path separator")
@Pins("file-tools", "Glob groups alternate between branches")
@Pins("file-tools", "A leading bang negates the pattern")
@Pins("file-tools", "Unsupported glob syntax fails loudly")
@Pins("file-tools", "A search result says what it withholds")
class GlobToolTest {

    @Test
    fun `glob finds files matching the pattern`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/nested/b.kt"); put("content", "val alpha = 1") },
            testContext(dir)
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/nested/c.txt"); put("content", "beta") },
            testContext(dir)
        )

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "**/*.kt") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertEquals(listOf("nested/b.kt"), glob.text.split("\n"))
    }

    @Test
    fun `glob caps entries`() = runBlocking {
        val dir = tmpDir()
        repeat(600) { i ->
            WriteFileTool().execute(
                buildJsonObject { put("path", "$dir/f$i.txt"); put("content", "x") },
                testContext(dir)
            )
        }
        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "*.txt") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertEquals(501, glob.text.split("\n").size, "500 entries plus the omission marker")
        assertTrue(glob.text.endsWith("...(100 more entries omitted)"), glob.text)
    }

    @Test
    fun `a bare glob pattern reaches every depth`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/nested/a.txt"); put("content", "x") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/b.txt"); put("content", "x") }, testContext(dir))

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "*.txt") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertEquals(listOf("b.txt", "nested/a.txt"), glob.text.split("\n"))
    }

    @Test
    fun `glob alternates several extensions`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/playbook.yml"); put("content", "x") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/playbook.j2"); put("content", "x") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/notes.md"); put("content", "x") }, testContext(dir))

        val glob =
            GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "*.{yml,j2}") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertEquals(listOf("playbook.j2", "playbook.yml"), glob.text.split("\n"))
    }

    @Test
    fun `glob accepts a negation`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/app.js"); put("content", "x") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/app.min.js"); put("content", "x") }, testContext(dir))

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "!*.min.js") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertEquals(listOf("app.js"), glob.text.split("\n"))
    }

    @Test
    fun `a glob pattern may repeat the search root's own name`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/tests/unit/Test.php"); put("content", "x") }, testContext(dir))

        val glob = GlobTool().execute(
            buildJsonObject { put("path", "$dir/tests"); put("pattern", "tests/**/*.php") },
            testContext(dir),
        )
        assertFalse(glob.isError, glob.text)
        assertEquals(listOf("unit/Test.php"), glob.text.split("\n"))
    }

    @Test
    fun `a leading slash pins the pattern to the search root`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/README.md"); put("content", "x") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/sub/README.md"); put("content", "x") }, testContext(dir))

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "/README.md") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertEquals(listOf("README.md"), glob.text.split("\n"))
    }

    @Test
    fun `a non-empty glob listing carries no note`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/a.txt"); put("content", "x") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/b.php"); put("content", "x") }, testContext(dir))

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "*.txt") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertEquals("a.txt", glob.text, "a rejected file is the shape of the answer, not something withheld")
    }

    @Test
    fun `glob explains an empty result`() = runBlocking {
        val dir = tmpDir()
        SystemFileSystem.createDirectories(Path("$dir/.git/objects"))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/.git/objects/ab"); put("content", "needle") },
            testContext(dir),
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/.git/objects/cd"); put("content", "needle") },
            testContext(dir),
        )

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "*.php") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        // A glob note has no content buckets and counts the .git entry itself, not its files.
        assertEquals("No matches\n...(0 files considered; 1 entry in .git)", glob.text)
    }

    @Test
    fun `glob explains a completely empty tree`() = runBlocking {
        val dir = tmpDir()
        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "*") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertEquals("No matches\n...(0 files considered)", glob.text)
    }

    @Test
    fun `glob root not found errors`() = runBlocking {
        val result = GlobTool().execute(
            buildJsonObject { put("path", "/nonexistent-root"); put("pattern", "*") },
            testContext("/tmp")
        )
        assertTrue(result.isError)
        assertEquals("Path not found: /nonexistent-root", result.text)
    }

    @Test
    fun `glob with a file as root fails loudly instead of silently matching nothing`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "needle") },
            testContext(dir)
        )

        val glob =
            GlobTool().execute(buildJsonObject { put("path", "$dir/a.txt"); put("pattern", "**/*") }, testContext(dir))
        assertTrue(glob.isError, "glob with a file as root must fail loudly, was: ${glob.text}")
        assertEquals("Not a directory: $dir/a.txt", glob.text)
    }

    @Test
    fun `glob fails loudly on an unreadable root directory`() = runBlocking {
        val dir = tmpDir()
        SystemFileSystem.createDirectories(Path("$dir/locked"))
        val nioLocked = java.nio.file.Path.of("$dir/locked")
        nioLocked.toFile().setReadable(false)
        // Read-trusting environments (e.g. tests running as root) cannot exercise
        // this; skip honestly instead of failing there.
        if (java.nio.file.Files.isReadable(nioLocked)) {
            println("Skipping unreadable-root test: process can read chmod-000 dirs (likely running as root)")
            return@runBlocking
        }

        val glob =
            GlobTool().execute(buildJsonObject { put("path", "$dir/locked"); put("pattern", "**/*") }, testContext(dir))
        assertTrue(glob.isError, "glob on an unreadable directory must fail loudly, was: ${glob.text}")
        assertEquals("Not readable: $dir/locked", glob.text)
    }

    @Test
    fun `an unusable glob root wins over a syntax error`() = runBlocking {
        val result = GlobTool().execute(
            buildJsonObject { put("path", "/nonexistent-root"); put("pattern", "[ab].cpp") },
            testContext("/tmp"),
        )
        assertTrue(result.isError)
        assertEquals("Path not found: /nonexistent-root", result.text)
    }

    @Test
    fun `glob fails loudly on a blank pattern`() = runBlocking {
        val dir = tmpDir()
        for (blank in listOf("", "   ")) {
            val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", blank) }, testContext(dir))
            assertTrue(glob.isError, "a blank pattern must fail, was: ${glob.text}")
            assertTrue(glob.text.contains("the pattern is blank"), glob.text)
        }
    }

    @Test
    fun `relative glob roots are resolved against the session cwd`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "sub/a.txt"); put("content", "x") }, testContext(dir))
        val glob =
            GlobTool().execute(buildJsonObject { put("path", "."); put("pattern", "**/*.txt") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertTrue(glob.text.contains("sub/a.txt"), glob.text)
    }

    @Test
    fun `glob skips dot git directories`() = runBlocking {
        val dir = tmpDir()
        SystemFileSystem.createDirectories(Path("$dir/.git/objects"))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/.git/objects/ab"); put("content", "needle") },
            testContext(dir),
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "needle") },
            testContext(dir)
        )

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "**/*") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertFalse(glob.text.contains(".git"), "glob must skip .git: ${glob.text}")
        assertTrue(glob.text.contains("a.txt"), glob.text)
    }

    @Test
    fun `glob does not follow symlinks out of the search root`() = runBlocking {
        val base = tmpDir()
        val project = "$base/project"
        val outside = "$base/outside"
        SystemFileSystem.createDirectories(Path(project))
        SystemFileSystem.createDirectories(Path(outside))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$project/real.txt"); put("content", "real") },
            testContext(project),
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$outside/secret.txt"); put("content", "secret") },
            testContext(project),
        )
        java.nio.file.Files.createSymbolicLink(
            java.nio.file.Path.of("$project/linkdir"),
            java.nio.file.Path.of(outside),
        )
        java.nio.file.Files.createSymbolicLink(
            java.nio.file.Path.of("$project/leak.txt"),
            java.nio.file.Path.of("$outside/secret.txt"),
        )

        val glob = GlobTool().execute(
            buildJsonObject { put("path", project); put("pattern", "**/*") },
            testContext(project),
        )
        assertFalse(glob.isError, glob.text)
        assertFalse(glob.text.contains("secret"), "glob must not escape via symlinks: ${glob.text}")
        assertTrue(glob.text.contains("real.txt"), glob.text)
    }

    @Test
    fun `glob hides excluded files`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".env.local").writeText("SECRET=1")
        java.io.File(dir, "code.txt").writeText("SECRET=1")

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "**/*") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        assertTrue(glob.text.contains("code.txt"), glob.text)
        assertFalse(glob.text.contains(".env.local"), glob.text)
    }

    @Test
    fun `an excluded directory named as root is refused before the pattern is parsed`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("build/\n")
        java.io.File(dir, "build").mkdirs()

        val glob = GlobTool().execute(
            buildJsonObject { put("path", "$dir/build"); put("pattern", "[unclosed") },
            testContext(dir),
        )
        assertTrue(glob.isError, glob.text)
        assertTrue(glob.text.contains("excluded from tool access"), glob.text)
        assertTrue(glob.text.contains("exclusion rule 'build/'"), glob.text)
    }

    @Test
    fun `an excluded directory is pruned and counted apart from rejected files`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("build/\n")
        java.io.File(dir, "build").mkdirs()
        java.io.File("$dir/build/generated.txt").writeText("x")
        java.io.File(dir, "kept.txt").writeText("x")

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "*.txt") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        // A non-empty glob listing carries no note: the pruned directory is
        // not part of the answer, like a rejected file.
        assertEquals("kept.txt", glob.text)
    }

    @Test
    fun `an empty glob result counts the excluded directory`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("build/\n")
        java.io.File(dir, "build").mkdirs()
        java.io.File("$dir/build/generated.txt").writeText("x")

        val glob = GlobTool().execute(buildJsonObject { put("path", dir); put("pattern", "*.txt") }, testContext(dir))
        assertFalse(glob.isError, glob.text)
        // The `.aiignore` is itself a considered file and the pattern rejects
        // it; the pruned directory gets its own counter.
        assertEquals("No matches\n...(1 file considered; 1 rejected by the pattern; 1 directory excluded)", glob.text)
    }

    @Test
    fun `schema pins the shared grammar in the pattern description`() {
        assertEquals(
            """{"type":"object","properties":{"pattern":{"type":"string","description":"Glob pattern for file selection. Shared glob grammar (also glob's pattern): '?' matches one character, '*' within a path segment, '**/' crosses directories, a trailing '/**' selects everything below, '{a,b}' alternates, a leading '/' pins to the search root, a leading '!' excludes (it always negates), a trailing '/' means the directory's content. Case-sensitive; '*' also matches a leading dot; character classes and backslash escapes are refused. An empty result always ends with a '...(...)' note naming what the walk did; a result with matches carries it only when the tool withheld something (binary or unreadable files, excluded directories or files, a reached match cap)."},"path":{"type":"string","description":"Directory to search, absolute or relative to the working directory; defaults to the working directory."}},"required":["pattern"]}""",
            llmWireJson.encodeToString(GlobTool().parameters),
        )
    }
}

@Pins("file-tools", "Glob patterns anchor by path separator")
@Pins("file-tools", "Glob groups alternate between branches")
@Pins("file-tools", "A leading bang negates the pattern")
@Pins("file-tools", "A trailing slash, a question mark and a double star have defined meaning")
@Pins("file-tools", "Unsupported glob syntax fails loudly")
class GlobRegexTest {

    @Test
    fun `simple star does not cross directories`() {
        assertTrue(selects("src/*.kt", "src/Main.kt"))
        assertFalse(selects("src/*.kt", "src/sub/Main.kt"))
    }

    @Test
    fun `double star crosses directories`() {
        assertTrue(selects("src/**/*.kt", "src/Main.kt"))
        assertTrue(selects("src/**/*.kt", "src/a/b/Main.kt"))
    }

    @Test
    fun `question mark matches single char`() {
        assertTrue(selects("?.txt", "a.txt"))
        assertFalse(selects("?.txt", "ab.txt"))
    }

    @Test
    fun `regex metacharacters are escaped`() {
        assertTrue(selects("a+b.kt", "a+b.kt"))
        assertFalse(selects("a+b.kt", "ab.kt"))
        assertFalse(selects("a+b.kt", "aaa.kt"))
    }

    @Test
    fun `a trailing slash selects the directory content, never the entry`() {
        assertTrue(selects("src/", "src/a.kt"))
        assertFalse(selects("src/", "src"), "a directory reference names the content, not an entry named src")
        assertTrue(prunes("!src/", "src"), "the directory itself is matchable for pruning")
    }

    @Test
    fun `a trailing slash after a longer star run still names the content`() {
        // Only a whole "**" segment is already normalized; "a/***/" must name the
        // content of what "a/*" matches instead of narrowing to that segment.
        assertTrue(selects("a/***/", "a/x/y.txt"))
        assertFalse(selects("a/***/", "a/x"), "a directory reference names the content, not the entry")
    }

    @Test
    fun `alternation selects several extensions`() {
        assertTrue(selects("*.{yml,j2}", "playbook.yml"))
        assertTrue(selects("*.{yml,j2}", "playbook.j2"))
        assertFalse(selects("*.{yml,j2}", "playbook.yaml"))
    }

    @Test
    fun `alternation nests`() {
        assertTrue(selects("src/{a,{b,c}}/*.kt", "src/a/x.kt"))
        assertTrue(selects("src/{a,{b,c}}/*.kt", "src/b/x.kt"))
        assertTrue(selects("src/{a,{b,c}}/*.kt", "src/c/x.kt"))
        assertFalse(selects("src/{a,{b,c}}/*.kt", "src/d/x.kt"))
    }

    @Test
    fun `an empty alternative is refused`() {
        val error = assertFailsWith<GlobSyntaxException> { GlobPattern.parse("a{,b}") }
        assertTrue(error.message!!.contains("a{,b}"), error.message)
        assertTrue(error.message!!.contains("empty alternative"), error.message)
    }

    @Test
    fun `a bare branch of a mixed group keeps its basename rule`() {
        assertTrue(selects("{src/*,*.md}", "doc/readme.md"), "the bare branch matches the basename at any depth")
        assertTrue(selects("{src/*,*.md}", "src/main.kt"))
        assertFalse(selects("{src/*,*.md}", "other/main.kt"), "the rooted branch stays anchored")
    }

    @Test
    fun `a double star inside a segment is not an operator`() {
        assertTrue(selects("a**b", "axb"))
        assertFalse(selects("a**b", "a/x/b"))
        assertTrue(selects("a***b", "axb"))
        assertFalse(selects("a***b", "a/x/b"))
        assertFalse(selects("sub/**cpp", "sub/x/y.cpp"), "a non-segment double star never crosses a slash")
        assertTrue(selects("sub/**cpp", "sub/xcpp"))
    }

    @Test
    fun `a double star segment crosses zero levels`() {
        assertTrue(selects("src/**/*.kt", "src/Main.kt"))
        assertTrue(selects("src/**", "src/a/b.kt"))
        assertTrue(selects("**", "a/b/c.txt"), "a lone double star selects every file")
    }

    @Test
    fun `matching is case sensitive`() {
        assertFalse(selects("*.TXT", "a.txt"))
        assertTrue(selects("*.txt", "a.txt"))
    }

    @Test
    fun `wildcards match a leading dot`() {
        assertTrue(selects("*.txt", ".a.txt"))
        assertTrue(selects("*", ".a.txt"))
    }

    @Test
    fun `a bare negation reaches every depth`() {
        assertTrue(prunes("!vendor", "a/vendor"), "the bare branch tests the basename")
        assertTrue(prunes("!vendor", "vendor"))
        assertFalse(selects("!vendor", "a/vendor"), "a file named vendor is excluded")
        assertTrue(selects("!vendor", "src/a.kt"))
    }

    @Test
    fun `a directory negation with a slash stays rooted`() {
        assertTrue(prunes("!vendor/", "vendor"))
        assertFalse(prunes("!vendor/", "a/vendor"))
        assertTrue(prunes("!vendor/**", "vendor"))
        assertFalse(selects("!vendor/**", "vendor/lib/x.txt"))
    }

    @Test
    fun `a mixed group selects positives minus negatives`() {
        assertTrue(selects("{*.kt,!*.min.kt}", "a.kt"))
        assertFalse(selects("{*.kt,!*.min.kt}", "a.min.kt"))
        assertFalse(selects("{*.kt,!*.min.kt}", "a.txt"))
    }

    @Test
    fun `a bang outside a branch start is a literal`() {
        assertTrue(selects("a!b", "a!b"))
        assertFalse(selects("a!b", "ab"))
        assertFalse(GlobPattern.parse("a!b").negates)
    }

    @Test
    fun `a leading bang always negates`() {
        val pattern = GlobPattern.parse("!foo.txt")
        assertTrue(pattern.negates, "the leading bang is the negation operator")
        assertFalse(pattern.selects(listOf("foo.txt"), "foo.txt"), "the bang excludes foo.txt instead of naming it")
        assertTrue(pattern.selects(listOf("bar.txt"), "bar.txt"), "only negations select everything else")
        // A name beginning with '!' is never *named*: the bang is read as the
        // operator, so the file is only reached as the "everything else" of a
        // lone negation (a rooted spelling like "sub/!foo.txt" still names a
        // nested one, where the '!' is no longer at the branch start).
        assertTrue(
            pattern.selects(listOf("!foo.txt"), "!foo.txt"),
            "a lone negation reaches the !-named file as everything else, not by name",
        )
    }

    @Test
    fun `a leading slash pins the branch to the anchor`() {
        val pattern = GlobPattern.parse("/README.md")
        assertTrue(pattern.selects(listOf("README.md", "sub/README.md"), "README.md"))
        assertFalse(
            pattern.selects(listOf("sub/README.md", "README.md"), "README.md"),
            "an anchored branch tests only the first candidate",
        )
    }

    @Test
    fun `a rooted branch matches nothing without an anchor`() {
        assertFalse(GlobPattern.parse("secrets/**").selects(emptyList(), "secrets/key.txt"))
        assertTrue(GlobPattern.parse("secrets.env").selects(emptyList(), "secrets.env"))
    }

    @Test
    fun `a character class is refused`() {
        assertSyntaxError("[ab].cpp", "character classes")
    }

    @Test
    fun `a backslash escape is refused`() {
        assertSyntaxError("a\\*b", "escapes")
    }

    @Test
    fun `a comma outside braces is refused`() {
        assertSyntaxError("*.js,*.ts", "comma outside braces")
    }

    @Test
    fun `an unclosed group is refused`() {
        assertSyntaxError("src/{a,b", "unclosed { group")
    }

    @Test
    fun `a stray closing brace is refused`() {
        assertSyntaxError("src/a}", "stray }")
    }

    @Test
    fun `a blank pattern is refused`() {
        assertSyntaxError("   ", "the pattern is blank")
        assertSyntaxError("", "the pattern is blank")
    }

    private fun assertSyntaxError(pattern: String, problem: String) {
        val error = assertFailsWith<GlobSyntaxException>("pattern '$pattern' must be refused") {
            GlobPattern.parse(pattern)
        }
        assertTrue(error.message!!.contains("'$pattern'"), error.message)
        assertTrue(error.message!!.contains(problem), error.message)
    }

    private fun selects(pattern: String, path: String): Boolean =
        GlobPattern.parse(pattern).selects(listOf(path), path.substringAfterLast('/'))

    private fun prunes(pattern: String, path: String): Boolean =
        GlobPattern.parse(pattern).prunesDirectory(listOf(path), path.substringAfterLast('/'))
}
