package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Pins("file-tools", "An unusable search root fails loudly")
@Pins("file-tools", "Listing and searching bound their results and hide excluded files")
@Pins("file-tools", "Walks never follow discovered symlinks or enter .git")
@Pins("file-tools", "grep accepts a single file as its path, glob does not")
@Pins("file-tools", "Glob patterns anchor by path separator")
@Pins("file-tools", "Glob groups alternate between branches")
@Pins("file-tools", "A leading bang negates the pattern")
@Pins("file-tools", "Unsupported glob syntax fails loudly")
@Pins("file-tools", "A search result says what it withholds")
@Pins("file-tools", "A search root inside an excluded tree is refused")
class GrepToolTest {

    @Test
    fun `grep finds the pattern across files`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "alpha") },
            testContext(dir)
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/nested/b.kt"); put("content", "val alpha = 1") },
            testContext(dir)
        )

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "alpha") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals(listOf("a.txt:1:alpha", "nested/b.kt:1:val alpha = 1"), grep.text.split("\n"))
    }

    @Test
    fun `a trailing newline is a terminator not a phantom empty line`() = runBlocking {
        // Issue #49: split('\n') yields a trailing empty element after a
        // terminating newline; a pattern matching empty lines must not match
        // a line past EOF.
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "hit\n") },
            testContext(dir)
        )
        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "^$") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals("No matches\n...(1 file considered; 1 searched)", grep.text)
    }

    @Test
    fun `a trailing newline is a terminator not a phantom empty line in a single file`() = runBlocking {
        // Issue #49: the single-file path numbers lines from the same split;
        // the phantom past-EOF line must not match there either.
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "hit\n") },
            testContext(dir)
        )
        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("pattern", "^$") },
            testContext(dir)
        )
        assertFalse(grep.isError, grep.text)
        assertEquals("No matches\n...(1 file considered; 1 searched)", grep.text)
    }

    @Test
    fun `a real blank line still matches and empty files have no lines`() = runBlocking {
        // Guard pins for the visual-line convention: a blank line between
        // terminators is real (matches at its own number), while an empty
        // file has zero lines - never a phantom line 1.
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/blank.txt"); put("content", "a\n\nb\n") },
            testContext(dir)
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/empty.txt"); put("content", "") },
            testContext(dir)
        )
        val blank = GrepTool().execute(
            buildJsonObject { put("path", "$dir/blank.txt"); put("pattern", "^$") },
            testContext(dir)
        )
        assertFalse(blank.isError, blank.text)
        assertEquals("blank.txt:2:", blank.text.removePrefix("$dir/"))
        val empty = GrepTool().execute(
            buildJsonObject { put("path", "$dir/empty.txt"); put("pattern", "^$") },
            testContext(dir)
        )
        assertFalse(empty.isError, empty.text)
        // An empty file is still a considered, searched file.
        assertEquals("No matches\n...(1 file considered; 1 searched)", empty.text)
    }

    @Test
    fun `grep truncates long matched lines`() = runBlocking {
        val dir = tmpDir()
        val longLine = "y".repeat(1000)
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/long.txt"); put("content", longLine) },
            testContext(dir)
        )
        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "y") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        val match = grep.text.split("\n").single()
        assertTrue(match.startsWith("long.txt:1:"), match)
        assertTrue(match.endsWith("..."), match)
        assertEquals(500, match.removePrefix("long.txt:1:").removeSuffix("...").length)
    }

    @Test
    fun `grep root not found errors`() = runBlocking {
        val result = GrepTool().execute(
            buildJsonObject { put("path", "/nonexistent-root"); put("pattern", "needle") },
            testContext("/tmp")
        )
        assertTrue(result.isError)
        assertEquals("Path not found: /nonexistent-root", result.text)
    }

    @Test
    fun `a missing path wins over an invalid regex`() = runBlocking {
        // Both broken: the path error must win (pre-regression precedence).
        val result = GrepTool().execute(
            buildJsonObject { put("path", "/nonexistent-root"); put("pattern", "[invalid") },
            testContext("/tmp")
        )
        assertTrue(result.isError)
        assertEquals("Path not found: /nonexistent-root", result.text)
    }

    @Test
    fun `an unusable root wins over a syntax error in the filter`() = runBlocking {
        // Validation order: root, then regex, then the file-selection pattern.
        val result = GrepTool().execute(
            buildJsonObject {
                put("path", "/nonexistent-root")
                put("pattern", "[invalid")
                put("glob", "*.js,*.ts")
            },
            testContext("/tmp"),
        )
        assertTrue(result.isError)
        assertEquals("Path not found: /nonexistent-root", result.text)
    }

    @Test
    fun `the regex outranks the filter`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "needle") },
            testContext(dir)
        )
        val result = GrepTool().execute(
            buildJsonObject {
                put("path", dir)
                put("pattern", "[invalid")
                put("glob", "*.js,*.ts")
            },
            testContext(dir),
        )
        assertTrue(result.isError, result.text)
        assertTrue(result.text.contains("Grep failed"), result.text)
        assertFalse(
            result.text.contains("file-selection pattern"),
            "the regex error must win over the filter error: ${result.text}",
        )
    }

    @Test
    fun `grep fails loudly on an unsupported filter`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "needle") },
            testContext(dir)
        )

        val grep = GrepTool().execute(
            buildJsonObject { put("path", dir); put("pattern", "needle"); put("glob", "[ab].txt") },
            testContext(dir),
        )
        assertTrue(grep.isError, "an unsupported filter must fail instead of matching nothing: ${grep.text}")
        assertTrue(grep.text.contains("'[ab].txt'"), grep.text)
        assertTrue(grep.text.contains("character classes"), grep.text)
    }

    @Test
    fun `grep with a file as path searches that file`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "needle") },
            testContext(dir)
        )
        // A sibling carrying the same needle pins that ONLY the named file is searched.
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/b.txt"); put("content", "needle") },
            testContext(dir)
        )

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("pattern", "needle") },
            testContext(dir)
        )
        assertFalse(grep.isError, grep.text)
        // The match line echoes the path argument as given (rg-style).
        assertEquals("$dir/a.txt:1:needle", grep.text)
        assertFalse(grep.text.contains("b.txt"), "sibling must not be searched: ${grep.text}")
    }

    @Test
    fun `grep fails loudly on an unreadable root directory`() = runBlocking {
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

        val grep =
            GrepTool().execute(buildJsonObject { put("path", "$dir/locked"); put("pattern", "x") }, testContext(dir))
        assertTrue(grep.isError, "grep on an unreadable directory must fail loudly, was: ${grep.text}")
        assertEquals("Not readable: $dir/locked", grep.text)
    }

    @Test
    fun `relative grep roots are resolved against the session cwd`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "sub/a.txt"); put("content", "y") }, testContext(dir))
        val grep = GrepTool().execute(buildJsonObject { put("path", "."); put("pattern", "y") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertTrue(grep.text.contains("sub/a.txt:1:y"), grep.text)
    }

    @Test
    fun `grep ignores the glob filter when the path is a single file`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "needle") },
            testContext(dir)
        )

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("pattern", "needle"); put("glob", "*.kt") },
            testContext(dir)
        )
        assertFalse(grep.isError, "a mismatching glob must not error on a file path: ${grep.text}")
        assertEquals("$dir/a.txt:1:needle", grep.text)
    }

    @Test
    fun `a filter on a single-file path is not parsed`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "needle") },
            testContext(dir),
        )

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("pattern", "needle"); put("glob", "[malformed") },
            testContext(dir),
        )
        assertFalse(grep.isError, "the filter cannot select anything on a named file: ${grep.text}")
        assertEquals("$dir/a.txt:1:needle", grep.text)
    }

    @Test
    fun `grep refuses an excluded file as path`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".env.local").writeText("SECRET=needle")

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/.env.local"); put("pattern", "needle") },
            testContext(dir)
        )
        assertTrue(grep.isError, "an excluded file must be refused, was: ${grep.text}")
        assertEquals(
            "'$dir/.env.local' is excluded from tool access (matches exclusion rule '$ENV_LOCAL_FLOOR_RULE')",
            grep.text
        )
    }

    @Test
    fun `an excluded root is refused before its regex is parsed`() = runBlocking {
        // The shared validation order: argument decoding, the root's exclusion,
        // its usability, then grep's regex and the filter.
        val dir = tmpDir()
        java.io.File(dir, "build").mkdirs()
        java.io.File(dir, ".aiignore").writeText("build/\n")

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/build"); put("pattern", "[unclosed") },
            testContext(dir),
        )
        assertTrue(grep.isError, grep.text)
        assertTrue(grep.text.contains("excluded from tool access"), grep.text)
    }

    @Test
    fun `an excluded missing path reports the exclusion instead of a missing path`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("build/\n")

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/build"); put("pattern", "needle") },
            testContext(dir),
        )
        assertTrue(grep.isError, grep.text)
        assertTrue(grep.text.contains("excluded from tool access"), grep.text)
        assertFalse(grep.text.contains("Path not found"), grep.text)
    }

    @Test
    fun `grep's root is judged as both entry kinds, directory first`() = runBlocking {
        // The root's kind is unknown before the probe; the directory verdict
        // comes first, so a path named only by a directory rule is refused
        // although it is in fact a file.
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("target/\n")
        java.io.File(dir, "target").writeText("needle")

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/target"); put("pattern", "needle") },
            testContext(dir),
        )
        assertTrue(grep.isError, grep.text)
        assertTrue(grep.text.contains("exclusion rule 'target/'"), grep.text)
    }

    @Test
    fun `a symlink root is judged at its resolved location too`() = runBlocking {
        // The named spelling is not excluded, but the configured tier's own
        // rule names the child at the link's target - the walk gets a second
        // verdict at the resolved location, so it agrees with read_file about
        // that tree, while reported paths keep the named spelling. The tier
        // sits outside the cwd on purpose: only then does the resolved spelling
        // have a chain root of its own.
        val dir = tmpDir()
        val cwd = "$dir/proj"
        java.nio.file.Files.createDirectories(java.nio.file.Path.of(cwd))
        java.nio.file.Files.createDirectories(java.nio.file.Path.of("$dir/tier/data/build"))
        java.io.File("$dir/tier/data/build/x.txt").writeText("needle")
        java.io.File("$dir/tier/data/keep.txt").writeText("needle")
        java.io.File("$dir/tier/.aiignore").writeText("data/build/\n")
        java.nio.file.Files.createSymbolicLink(
            java.nio.file.Path.of("$cwd/link"),
            java.nio.file.Path.of("$dir/tier/data"),
        )

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$cwd/link"); put("pattern", "needle") },
            testContext(cwd, fileExclusions = testExclusions(cwd, readableDirectories = listOf("$dir/tier"))),
        )
        assertFalse(grep.isError, grep.text)
        assertFalse(grep.text.contains("data/build"), grep.text)
        // The walk judged the child at the resolved location (where the tier's
        // rule names it) while reported paths keep the named root, and the
        // hit's withheld note leads with the excluded directory.
        assertEquals("keep.txt:1:needle\n...(1 directory excluded)", grep.text)
    }

    @Test
    fun `grep refuses a file inside an excluded tree`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("build/\n")
        java.io.File("$dir/build").mkdirs()
        java.io.File("$dir/build/notes.txt").writeText("needle")

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/build/notes.txt"); put("pattern", "needle") },
            testContext(dir),
        )
        assertTrue(grep.isError, grep.text)
        assertTrue(grep.text.contains("exclusion rule 'build/' from '.aiignore'"), grep.text)
    }

    @Test
    fun `an excluded directory is pruned and counted`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("build/\n")
        java.io.File(dir, "build").mkdirs()
        java.io.File("$dir/build/generated.txt").writeText("needle")
        java.io.File(dir, "src.txt").writeText("needle")

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "needle") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals("src.txt:1:needle\n...(1 directory excluded)", grep.text)
        assertTrue(!grep.text.contains("generated"), grep.text)
    }

    @Test
    fun `an excluded directory the pattern also prunes is counted once`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("build/\n")
        java.io.File(dir, "build").mkdirs()
        java.io.File("$dir/build/x.txt").writeText("needle")

        val grep = GrepTool().execute(
            buildJsonObject { put("path", dir); put("pattern", "needle"); put("glob", "!build/**") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        // The exclusion test runs before the pattern test: the directory is
        // counted as excluded only, never as pruned by the pattern too.
        assertEquals(
            "No matches\n...(1 file considered; 1 directory excluded; 1 searched)",
            grep.text,
        )
    }

    @Test
    fun `a symlink as path is refused before its regex is parsed`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/real.txt"); put("content", "needle") },
            testContext(dir)
        )
        java.nio.file.Files.createSymbolicLink(
            java.nio.file.Path.of("$dir/link.txt"),
            java.nio.file.Path.of("$dir/real.txt")
        )

        val grep = GrepTool().execute(
            // The invalid regex is never parsed: the kind check follows the
            // exclusion and precedes the syntax parse.
            buildJsonObject { put("path", "$dir/link.txt"); put("pattern", "[unclosed") },
            testContext(dir),
        )
        assertTrue(grep.isError, "a symlink path must be refused, was: ${grep.text}")
        assertEquals("Refusing to search a symlink: $dir/link.txt", grep.text)
    }

    /**
     * A binary file is skipped even when it contains matching text: the scan
     * stages its matches and discards them on the NUL verdict (issue #24).
     */
    @Test
    fun `grep skips a binary file as path with the skip note`() = runBlocking {
        val dir = tmpDir()
        java.io.FileOutputStream("$dir/blob.bin").use { it.write("needle\n\u0000\u0001\u0002".toByteArray()) }

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/blob.bin"); put("pattern", "needle") },
            testContext(dir)
        )
        assertFalse(grep.isError, "a binary file must be skipped, not an error: ${grep.text}")
        assertEquals("No matches\n...(1 file considered; 1 binary)", grep.text)
    }

    /**
     * The 1 MB skip is gone (issue #24): a large single file is searched like
     * any other (its single giant line clamps visibly), while an unreadable
     * one is still reported through the note.
     */
    @Test
    fun `grep searches a large file as path and skips an unreadable one with the note`() = runBlocking {
        val dir = tmpDir()
        // way over the old 1 MB cap, one giant line
        java.io.FileOutputStream("$dir/big.log").use { it.write(ByteArray(1024 * 1024 + 1) { 'x'.code.toByte() }) }
        java.io.FileOutputStream("$dir/locked.txt").use { it.write("needle".toByteArray()) }
        val nioLocked = java.nio.file.Path.of("$dir/locked.txt")
        nioLocked.toFile().setReadable(false)
        // Read-trusting environments (e.g. tests running as root) cannot exercise
        // the unreadable half; the large-file half still runs everywhere.
        if (java.nio.file.Files.isReadable(nioLocked)) {
            println("Skipping unreadable-file case: process can read chmod-000 files (likely running as root)")
        }

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/big.log"); put("pattern", "x") },
            testContext(dir)
        )
        assertFalse(grep.isError, grep.text)
        assertEquals("$dir/big.log:1:" + "x".repeat(500) + "...", grep.text)
        if (!java.nio.file.Files.isReadable(nioLocked)) {
            val locked = GrepTool().execute(
                buildJsonObject { put("path", "$dir/locked.txt"); put("pattern", "needle") },
                testContext(dir)
            )
            assertFalse(locked.isError, "an unreadable file must be skipped, not an error: ${locked.text}")
            assertEquals("No matches\n...(1 file considered; 1 unreadable)", locked.text)
        }
    }

    /**
     * The matching trade-off of the streaming scan (issue #24): matching runs
     * on the reader's kept prefix ([MAX_LINE_ACCUMULATION_BYTES]), so a
     * needle past the accumulation cap *inside one line* is not found -
     * documented and deliberate (gemini-cli's grep has the same blindness
     * past its display clamp). The prefix itself still matches and renders
     * with its visible truncation marker.
     */
    @Test
    fun `grep matches within the kept line prefix and misses matches past the accumulation cap`() = runBlocking {
        val dir = tmpDir()
        java.io.FileOutputStream("$dir/past.txt").use {
            it.write(("x".repeat(MAX_LINE_ACCUMULATION_BYTES + 100) + "needle\n").toByteArray())
        }
        java.io.FileOutputStream("$dir/within.txt").use {
            it.write(("needle" + "x".repeat(70_000) + "\n").toByteArray())
        }

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "needle") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertTrue(grep.text.startsWith("within.txt:1:needle"), grep.text)
        assertTrue(grep.text.endsWith("..."), "a clamped match line must be truncated visibly: ${grep.text}")
        assertFalse(
            grep.text.contains("past.txt"),
            "a match past the accumulation cap is the documented trade-off: ${grep.text}"
        )
    }

    @Test
    fun `grep caps matches from a single file at 500`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "hit\n".repeat(600)) },
            testContext(dir)
        )

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("pattern", "hit") },
            testContext(dir)
        )
        assertFalse(grep.isError, grep.text)
        val lines = grep.text.split("\n")
        assertEquals(501, lines.size, "500 matches plus the note")
        // 600 matches inside one file are truncated, so the answer must say so.
        assertEquals("...(match cap reached)", lines.last())
    }

    @Test
    fun `a single file's overflow marks a directory search as capped`() = runBlocking {
        val dir = tmpDir()
        // One file only: a second one could be refused at the full cap depending
        // on the filesystem's walk order, which would add the "not read" counter
        // and make the expected note depend on that order.
        java.io.File(dir, "a.txt").writeText("hit\n".repeat(600))

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "hit") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        val lines = grep.text.split("\n")
        assertEquals(501, lines.size, "500 matches plus the note")
        // The per-file staging already dropped matches, so the answer is truncated.
        assertEquals("...(match cap reached)", lines.last())
    }

    @Test
    fun `grep keeps the first 500 matches by path and line`() = runBlocking {
        // The walk-mode cap is applied while collecting, so a broad pattern in a
        // large tree cannot accumulate matches it would drop anyway: the result
        // is the sorted prefix of all matches, whatever order the walk visits.
        val dir = tmpDir()
        java.io.File(dir, "z.txt").writeText("hit\n".repeat(600))
        java.io.File(dir, "a.txt").writeText("hit")

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "hit") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        val lines = grep.text.split("\n")
        assertEquals(501, lines.size, "the match cap bounds the output, plus the note")
        assertEquals("a.txt:1:hit", lines.first(), "the cap keeps the earliest matches by path and line")
        assertTrue(lines.drop(1).dropLast(1).all { it.startsWith("z.txt:") }, grep.text.lines().take(3).toString())
        assertTrue(lines.last().contains("match cap reached"), lines.last())
    }

    @Test
    fun `a full match accumulator admits only paths that can still enter the kept prefix`() {
        // The early exit of the directory walk: once the cap is full, a file
        // whose relative path sorts after the largest kept match cannot
        // contribute anything - every match inside it would be inserted and
        // evicted again immediately.
        val matches = BoundedMatches(2)
        assertTrue(matches.admits("zz.txt"), "an empty accumulator admits every path")
        assertFalse(matches.capReached)

        matches.add(GrepMatch("b.txt", 1, "hit"))
        matches.add(GrepMatch("m.txt", 4, "hit"))
        assertTrue(matches.admits("b.txt"), "a path at or before the largest kept match can still contribute")
        assertFalse(
            matches.admits("z.txt"),
            "a path sorting after the largest kept match is refused, so its read is skipped"
        )
        assertTrue(matches.capReached, "a refused file marks the answer as capped")
    }

    @Test
    fun `a late-sorting subtree cannot displace the kept prefix`() = runBlocking {
        // Whatever the walk order, the kept prefix is the earliest matches by
        // path and line: the files below z/ sort after a.txt's 600 matches and
        // must never show up once the cap is full.
        val dir = tmpDir()
        java.io.File(dir, "a.txt").writeText("hit\n".repeat(600))
        java.io.File(dir, "z").mkdirs()
        java.io.File(dir, "z/late.txt").writeText("hit\n".repeat(50))

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "hit") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        val lines = grep.text.split("\n")
        assertEquals(501, lines.size, "the match cap bounds the output, plus the note")
        assertEquals(
            (1..500).map { "a.txt:$it:hit" },
            lines.dropLast(1),
            "the kept prefix is the sorted prefix, not the walk order"
        )
        assertTrue(lines.last().contains("match cap reached"), lines.last())
    }

    @Test
    fun `grep with a relative file path echoes the relative match lines`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "sub/a.txt"); put("content", "needle") },
            testContext(dir)
        )

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "sub/a.txt"); put("pattern", "needle") },
            testContext(dir)
        )
        assertFalse(grep.isError, grep.text)
        assertEquals("sub/a.txt:1:needle", grep.text)
    }

    @Test
    fun `grep skips dot git directories`() = runBlocking {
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

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "needle") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals(listOf("a.txt:1:needle"), grep.text.split("\n").filter { it.isNotBlank() }, grep.text)
    }

    @Test
    fun `a dot git miss is distinguishable from a real absence`() = runBlocking {
        val dir = tmpDir()
        SystemFileSystem.createDirectories(Path("$dir/.git/objects"))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/.git/objects/ab"); put("content", "needle") },
            testContext(dir),
        )

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "needle") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals("No matches\n...(0 files considered; 1 entry in .git)", grep.text)
    }

    @Test
    fun `grep searches large files and skips binary ones with a note`() = runBlocking {
        val dir = tmpDir()
        // NUL byte -> binary sniff
        java.io.FileOutputStream("$dir/blob.bin").use { it.write(byteArrayOf(0, 1, 2, 3)) }
        // way over the old 1 MB cap, one giant line
        java.io.FileOutputStream("$dir/big.log").use { it.write(ByteArray(1024 * 1024 + 1) { 'x'.code.toByte() }) }
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "findme") },
            testContext(dir)
        )

        val grep =
            GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "findme|x") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertTrue(grep.text.contains("a.txt:1:findme"), grep.text)
        assertFalse(grep.text.contains("blob.bin"), grep.text)
        assertTrue(grep.text.contains("big.log:1:"), "a large file must be searched: ${grep.text}")
        assertTrue(grep.text.endsWith("...(1 binary)"), grep.text)
    }

    @Test
    fun `grep does not follow symlinks out of the search root`() = runBlocking {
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

        val grep = GrepTool().execute(
            buildJsonObject { put("path", project); put("pattern", "secret") },
            testContext(project),
        )
        assertFalse(grep.isError, grep.text)
        assertFalse(grep.text.contains("secret.txt"), "grep must not read through symlinks: ${grep.text}")
    }

    @Test
    fun `grep hides excluded files`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".env.local").writeText("SECRET=1")
        java.io.File(dir, "code.txt").writeText("SECRET=1")

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "SECRET") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertTrue(grep.text.contains("code.txt:1:SECRET=1"), grep.text)
        assertFalse(grep.text.contains(".env.local"), grep.text)
        assertTrue(grep.text.endsWith("...(1 file excluded)"), grep.text)
    }

    @Test
    fun `grep searches the run configuration file`() = runBlocking {
        // A policy file is readable: only writing it is refused, so a refusal
        // or a broken line stays quotable by the model.
        val dir = tmpDir()
        java.nio.file.Files.createDirectories(java.nio.file.Path.of(dir, ".ddr-acp-agent"))
        java.io.File(dir, ".ddr-acp-agent/run.json").writeText("""{"test":{"command":"SECRET=1"}}""")
        java.io.File(dir, "code.txt").writeText("SECRET=1")

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "SECRET") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertTrue(grep.text.contains("code.txt:1:SECRET=1"), grep.text)
        assertTrue(grep.text.contains("run.json:1:"), grep.text)
    }

    @Test
    fun `a project rule may hide the run configuration file from a search`() = runBlocking {
        val dir = tmpDir()
        java.nio.file.Files.createDirectories(java.nio.file.Path.of(dir, ".ddr-acp-agent"))
        java.io.File(dir, ".ddr-acp-agent/run.json").writeText("""{"test":{"command":"SECRET=1"}}""")
        java.io.File(dir, ".aiignore").writeText(".ddr-acp-agent/run.json\n")
        java.io.File(dir, "code.txt").writeText("SECRET=1")

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "SECRET") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertTrue(grep.text.contains("code.txt:1:SECRET=1"), grep.text)
        assertFalse(grep.text.contains("run.json"), grep.text)
        assertTrue(grep.text.endsWith("...(1 file excluded)"), grep.text)
    }

    @Test
    fun `a filtered hit does not report its own rejections`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, "a.kt").writeText("needle")
        java.io.File(dir, "b.txt").writeText("needle")

        val grep = GrepTool().execute(
            buildJsonObject { put("path", dir); put("pattern", "needle"); put("glob", "*.kt") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        // The filter is the shape the caller asked for, not something withheld.
        assertEquals("a.kt:1:needle", grep.text)
    }

    @Test
    fun `a bare filter reaches every depth`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/src/deep/main.cpp"); put("content", "needle") },
            testContext(dir),
        )
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/notes.txt"); put("content", "needle") }, testContext(dir))

        val grep = GrepTool().execute(
            buildJsonObject { put("path", dir); put("pattern", "needle"); put("glob", "*.cpp") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        assertEquals("src/deep/main.cpp:1:needle", grep.text)
    }

    @Test
    fun `a rooted filter matches against the session cwd`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/src/main/App.kt"); put("content", "needle") },
            testContext(dir),
        )

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/src"); put("pattern", "needle"); put("glob", "src/main/*.kt") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        assertEquals("main/App.kt:1:needle", grep.text)
    }

    @Test
    fun `a bare branch of a mixed group keeps its basename rule`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/doc/readme.md"); put("content", "needle") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/src/main.kt"); put("content", "needle") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/other/main.kt"); put("content", "needle") }, testContext(dir))

        val grep = GrepTool().execute(
            buildJsonObject { put("path", dir); put("pattern", "needle"); put("glob", "{src/*,*.md}") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        assertEquals(listOf("doc/readme.md:1:needle", "src/main.kt:1:needle"), grep.text.split("\n"))
    }

    @Test
    fun `a root outside the cwd has no cwd candidate`() = runBlocking {
        val cwd = tmpDir()
        val outsideRoot = "$cwd-outside/sub"
        SystemFileSystem.createDirectories(Path(outsideRoot))
        java.io.File(outsideRoot, "x.txt").writeText("needle")

        val grep = GrepTool().execute(
            buildJsonObject { put("path", outsideRoot); put("pattern", "needle"); put("glob", "sub/**") },
            testContext(cwd),
        )
        assertFalse(grep.isError, grep.text)
        assertEquals("No matches\n...(1 file considered; 1 rejected by the pattern)", grep.text)
    }

    @Test
    fun `a leading slash pins the filter to the search root`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/README.md"); put("content", "needle") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/sub/README.md"); put("content", "needle") }, testContext(dir))

        val grep = GrepTool().execute(
            buildJsonObject { put("path", dir); put("pattern", "needle"); put("glob", "/README.md") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        assertEquals("README.md:1:needle", grep.text)
    }

    @Test
    fun `an empty filter selects every file`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/a.txt"); put("content", "needle") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/b.kt"); put("content", "needle") }, testContext(dir))

        val grep = GrepTool().execute(
            buildJsonObject { put("path", dir); put("pattern", "needle"); put("glob", "") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        assertEquals(listOf("a.txt:1:needle", "b.kt:1:needle"), grep.text.split("\n"))
    }

    @Test
    fun `a bare negation prunes a directory at any depth`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a/vendor/lib/x.txt"); put("content", "needed") },
            testContext(dir),
        )

        val grep = GrepTool().execute(
            buildJsonObject { put("path", dir); put("pattern", "needed"); put("glob", "!vendor") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        // A pruned directory is its own counter: no file was ever considered.
        assertEquals("No matches\n...(0 files considered; 1 directory pruned by the pattern)", grep.text)
    }

    @Test
    fun `a rooted directory negation leaves a nested directory searched`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/vendor/root.txt"); put("content", "needed") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/a/vendor/nested.txt"); put("content", "needed") }, testContext(dir))

        val grep = GrepTool().execute(
            buildJsonObject { put("path", dir); put("pattern", "needed"); put("glob", "!vendor/") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        assertEquals("a/vendor/nested.txt:1:needed", grep.text)
    }

    @Test
    fun `a negated directory is tested like a file`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/src/vendor/x.txt"); put("content", "needed") }, testContext(dir))
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/src/keep.txt"); put("content", "nothing") }, testContext(dir))

        val grep = GrepTool().execute(
            buildJsonObject { put("path", "$dir/src"); put("pattern", "needed"); put("glob", "!src/vendor/**") },
            testContext(dir),
        )
        assertFalse(grep.isError, grep.text)
        assertEquals(
            "No matches\n...(1 file considered; 1 directory pruned by the pattern; 1 searched)",
            grep.text,
        )
    }

    @Test
    fun `grep explains an empty tree`() = runBlocking {
        val dir = tmpDir()
        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "needle") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals("No matches\n...(0 files considered)", grep.text)
    }

    @Test
    fun `an exclusion is distinguished from a filter rejection`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".env.local").writeText("needle")

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "needle") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals("No matches\n...(1 file considered; 1 file excluded)", grep.text)
    }

    @Test
    fun `a symlink is counted and nothing behind it is searched`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, "real.txt").writeText("nothing")
        java.nio.file.Files.createSymbolicLink(
            java.nio.file.Path.of("$dir/link.txt"),
            java.nio.file.Path.of("$dir/real.txt"),
        )

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "needle") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals("No matches\n...(1 file considered; 1 searched; 1 symlink)", grep.text)
    }

    @Test
    fun `every visited file lands in exactly one bucket`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, "searched.txt").writeText("nothing here")
        java.io.FileOutputStream("$dir/blob.bin").use { it.write(byteArrayOf(0, 1, 2, 3)) }
        java.io.File(dir, "locked.txt").writeText("nothing here")
        java.io.File(dir, ".env.local").writeText("SECRET=1")
        SystemFileSystem.createDirectories(Path("$dir/.git/objects"))
        java.io.File("$dir/.git/objects/ab").writeText("x")
        java.nio.file.Files.createSymbolicLink(
            java.nio.file.Path.of("$dir/link.txt"),
            java.nio.file.Path.of("$dir/searched.txt"),
        )
        val nioLocked = java.nio.file.Path.of("$dir/locked.txt")
        nioLocked.toFile().setReadable(false)
        if (java.nio.file.Files.isReadable(nioLocked)) {
            println("Skipping bucket test: process can read chmod-000 files (likely running as root)")
            return@runBlocking
        }

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "needle") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals(
            "No matches\n...(4 files considered; 1 searched; 1 binary; 1 unreadable; 1 file excluded; " +
                "1 entry in .git; 1 symlink)",
            grep.text,
        )
    }

    @Test
    fun `no ignore file hides anything from a search`() = runBlocking {
        // The walk's negative closure: no ignore file acts as a rule, no
        // directory name is suppressed, hidden files are visited.
        val dir = tmpDir()
        java.io.File(dir, ".gitignore").writeText("build/\nignored-needle")
        SystemFileSystem.createDirectories(Path("$dir/build"))
        java.io.File(dir, "build/generated.txt").writeText("needle")
        SystemFileSystem.createDirectories(Path("$dir/vendor/lib"))
        java.io.File(dir, "vendor/lib/x.txt").writeText("needle")
        java.io.File(dir, ".hidden.txt").writeText("needle")

        val grep = GrepTool().execute(buildJsonObject { put("path", dir); put("pattern", "needle") }, testContext(dir))
        assertFalse(grep.isError, grep.text)
        assertEquals(
            listOf(
                ".gitignore:2:ignored-needle",
                ".hidden.txt:1:needle",
                "build/generated.txt:1:needle",
                "vendor/lib/x.txt:1:needle",
            ),
            grep.text.split("\n"),
        )
    }

    @Test
    fun `the empty note inflects and orders its counters`() {
        val counters = SearchCounters().apply {
            filesConsidered = 16
            rejectedByPattern = 12
            directoriesPrunedByPattern = 2
            searched = 3
            binary = 1
        }
        assertEquals(
            "16 files considered; 12 rejected by the pattern; 2 directories pruned by the pattern; 3 searched; 1 binary",
            counters.emptyResultNote(),
        )
        assertEquals("0 files considered", SearchCounters().emptyResultNote())
        assertEquals(
            "2 files considered; 1 rejected by the pattern; 3 directories pruned by the pattern; " +
                    "4 directories excluded; 5 searched; 6 files excluded",
            SearchCounters().apply {
                filesConsidered = 2
                rejectedByPattern = 1
                directoriesPrunedByPattern = 3
                directoriesExcluded = 4
                searched = 5
                excludedFiles = 6
            }.emptyResultNote(),
        )
        assertEquals(
            "1 file considered; 1 entry in .git; 1 symlink; 1 directory not entered",
            SearchCounters().apply {
                filesConsidered = 1
                gitEntries = 1
                symlinks = 1
                directoriesNotEntered = 1
            }.emptyResultNote(),
        )
    }

    @Test
    fun `the withheld note renders only the omission`() {
        assertEquals("", SearchCounters().withheldNote(), "a clean match result stays bare")
        assertEquals("\n...(3 binary)", SearchCounters().apply { binary = 3 }.withheldNote())
        assertEquals(
            "\n...(match cap reached; 1 file not read at the match cap)",
            SearchCounters().apply {
                matchCapReached = true
                filesNotReadAtMatchCap = 1
            }.withheldNote(),
        )
    }

    @Test
    fun `schema pins the shared grammar in the glob filter description`() {
        assertEquals(
            """{"type":"object","properties":{"pattern":{"type":"string","description":"Regular expression matched against each line."},"path":{"type":"string","description":"Directory or single file to search, absolute or relative to the working directory; defaults to the working directory."},"glob":{"type":"string","description":"Optional filter selecting which files are searched; ignored when the search path is a single file. Shared glob grammar (also glob's pattern): '?' matches one character, '*' within a path segment, '**/' crosses directories, a trailing '/**' selects everything below, '{a,b}' alternates, a leading '/' pins to the search root, a leading '!' excludes (it always negates), a trailing '/' means the directory's content. Case-sensitive; '*' also matches a leading dot; character classes and backslash escapes are refused. An empty result always ends with a '...(...)' note naming what the walk did; a result with matches carries it only when the tool withheld something (binary or unreadable files, excluded directories or files, a reached match cap)."}},"required":["pattern"]}""",
            llmWireJson.encodeToString(GrepTool().parameters),
        )
    }
}
