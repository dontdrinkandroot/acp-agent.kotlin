package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Pins("file-tools", "Client proxy reads never claim a completeness they cannot know")
@Pins("file-tools", "Line-based reads share one line-counting convention")
@Pins("file-tools", "Path arguments are decoded strictly")
@Pins("file-tools", "Relative paths resolve against the session cwd")
@Pins("file-tools", "read_file renders numbered lines and pages explicitly")
class ReadFileToolTest {

    @Test
    fun `write then read round trip`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/a/b/c.txt"
        val write = WriteFileTool().execute(
            buildJsonObject { put("path", path); put("content", "line1\nline2\nline3") },
            testContext(dir)
        )
        assertFalse(write.isError, write.text)
        assertTrue(write.text.contains("Written"))
        val newFileDiff = write.diffs.single()
        assertEquals(path, newFileDiff.path, "write to a new file must carry a diff with the target path")
        assertEquals(null, newFileDiff.oldText, "a new file has no old content")

        val read = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 3) }, testContext(dir))
        assertFalse(read.isError, read.text)
        // A windowed read (limit set, no line) covering the whole file is
        // numbered, with no footer.
        assertEquals("   1│line1\n   2│line2\n   3│line3", read.text)
    }

    @Test
    fun `read preserves exact indentation after the line number delimiter`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/indented.kt"
        val content = "fun foo() {\n    val x = 1\n        return x\n}"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", content) }, testContext(dir))
        val read = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 10) }, testContext(dir))
        assertFalse(read.isError, read.text)
        // Everything after the '|' is the raw line: the leading spaces belong
        // to the code, so the indentation is readable directly off the output
        // instead of having to be inferred from a whitespace-only prefix.
        assertEquals("   1│fun foo() {\n   2│    val x = 1\n   3│        return x\n   4│}", read.text)
    }

    @Test
    fun `read truncates a single line over the cap`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/minified.txt"
        val longLine = "z".repeat(5000)
        WriteFileTool().execute(
            buildJsonObject { put("path", path); put("content", "before\n$longLine\nafter") },
            testContext(dir)
        )
        val read = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 3) }, testContext(dir))
        assertFalse(read.isError, read.text)
        val lines = read.text.split("\n")
        assertEquals(3, lines.size, read.text)
        assertTrue(lines[1].startsWith("   2│z"), lines[1])
        assertTrue(lines[1].endsWith("... [truncated]"), lines[1])
        assertEquals(2000, lines[1].removePrefix("   2│").removeSuffix("... [truncated]").length)
    }

    /**
     * The size cap is no longer a usability wall (issue #24): windowed reads
     * stream, so a file over 20 MB is inspectable - with the exact footer
     * total and the per-line markers - instead of refused wholesale.
     */
    @Test
    fun `a windowed read of a file over the old size cap succeeds with an exact total`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/huge.txt"
        java.io.BufferedOutputStream(java.io.FileOutputStream(path)).use { out ->
            repeat(3000) { i ->
                out.write(("L$i-" + "p".repeat(6997) + "\n").toByteArray())
            }
        }
        val read = ReadFileTool().execute(
            buildJsonObject { put("path", path); put("line", 2); put("limit", 2) },
            testContext(dir)
        )
        assertFalse(read.isError, read.text)
        val lines = read.text.split("\n")
        assertEquals(4, lines.size, read.text)
        assertTrue(lines[0].startsWith("   2│L1-"), lines[0])
        assertTrue(lines[0].endsWith("... [truncated]"), lines[0])
        assertTrue(lines[1].startsWith("   3│L2-"), lines[1])
        assertTrue(lines[1].endsWith("... [truncated]"), lines[1])
        assertEquals("(Showing lines 2-3 of 3000. Use line=4 and limit to continue.)", lines[3])
    }

    @Test
    fun `read errors when the line is past the end of the file`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/f.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "a\nb\nc") }, testContext(dir))
        val read = ReadFileTool().execute(
            buildJsonObject { put("path", path); put("line", 100); put("limit", 1) },
            testContext(dir)
        )
        assertTrue(read.isError)
        assertTrue(read.text.contains("past the end"), read.text)
        assertTrue(read.text.contains("3 lines"), read.text)
    }

    @Test
    fun `explicit json null path is rejected with a dedicated message`() = runBlocking {
        val dir = tmpDir()
        val read = ReadFileTool().execute(buildJsonObject { put("path", JsonNull); put("limit", 1) }, testContext(dir))
        assertTrue(read.isError)
        assertEquals("'path' must not be null", read.text)
    }

    @Test
    fun `read with line and limit slices`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/f.txt"
        WriteFileTool().execute(
            buildJsonObject { put("path", path); put("content", "a\nb\nc\nd\ne") },
            testContext(dir)
        )
        val read = ReadFileTool().execute(
            buildJsonObject { put("path", path); put("line", 2); put("limit", 2) },
            testContext(dir)
        )
        assertFalse(read.isError, read.text)
        // Explicit window: 1-indexed numbered lines plus a truncated-footer
        // telling the model what range was shown and where to continue.
        assertEquals(
            "   2│b\n   3│c\n\n(Showing lines 2-3 of 5. Use line=4 and limit to continue.)",
            read.text,
        )
    }

    @Test
    fun `read window reaching the end of the file omits the footer`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/f.txt"
        WriteFileTool().execute(
            buildJsonObject { put("path", path); put("content", "a\nb\nc\nd\ne") },
            testContext(dir)
        )
        val read =
            ReadFileTool().execute(
                buildJsonObject { put("path", path); put("line", 4); put("limit", 2) },
                testContext(dir)
            )
        assertFalse(read.isError, read.text)
        assertEquals("   4│d\n   5│e", read.text)
    }

    @Test
    fun `read window reaching the last visible line of a trailing newline file omits the footer`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/trailing.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "a\nb\n") }, testContext(dir))
        val read =
            ReadFileTool().execute(
                buildJsonObject { put("path", path); put("line", 2); put("limit", 1) },
                testContext(dir)
            )
        assertFalse(read.isError, read.text)
        // The trailing newline is a terminator, not a third line: the window
        // reaches the last visible line, so no footer may claim more below.
        assertEquals("   2│b", read.text)
    }

    @Test
    fun `an empty file renders an empty read not a phantom line`() = runBlocking {
        // Issue #48: "".split("\n") is [""]; an empty file has zero visual
        // lines (LocalFileStore reports total = 0), so it must render the
        // explicit empty-read message (web_fetch parity), never `   1│`.
        val dir = tmpDir()
        val path = "$dir/empty.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "") }, testContext(dir))
        val read = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 10) }, testContext(dir))
        assertFalse(read.isError, read.text)
        assertEquals("(empty content)", read.text)
    }

    /**
     * The per-line clamp must cover the client fs-proxy path too (issue #24
     * review): [LocalFileStore] clamps in the store, but the proxy passes
     * content through - without a render-time clamp a minified single line
     * floods the model context unclamped and unmarked.
     */
    @Test
    fun `a huge single line from the fs proxy is clamped at render with a marker`() = runBlocking {
        val dir = tmpDir()
        val longLine = "z".repeat(5000)
        val ctx = testContext(dir, fileStore = ClientFileStore(RecordingFsClient(readContent = longLine)))
        val read = ReadFileTool().execute(buildJsonObject { put("path", "$dir/minified.txt"); put("limit", 3) }, ctx)
        assertFalse(read.isError, read.text)
        val lines = read.text.split("\n")
        assertEquals(1, lines.size, read.text)
        assertTrue(lines[0].startsWith("   1│z"), lines[0])
        assertTrue(lines[0].endsWith("... [truncated]"), lines[0])
        assertEquals(2000, lines[0].removePrefix("   1│").removeSuffix("... [truncated]").length)
    }

    @Test
    fun `an empty fs-proxy window renders an empty read not a phantom line`() = runBlocking {
        // Issue #48: the #45 verification showed a zero-line window rendered
        // as a phantom numbered line; an empty window is an empty read.
        val dir = tmpDir()
        val ctx = testContext(dir, fileStore = ClientFileStore(RecordingFsClient(readContent = "")))
        val read = ReadFileTool().execute(buildJsonObject { put("path", "$dir/empty.txt"); put("limit", 10) }, ctx)
        assertFalse(read.isError, read.text)
        assertEquals("(empty content)", read.text)
    }

    @Test
    fun `a limit-ignoring fs proxy window is sliced locally and never gets a phantom footer`() = runBlocking {
        // Issue #6: a client that ignores line/limit (the ACP TS reference
        // returns the whole file) delivered "a\nb\nc" for every window; the
        // shape heuristic mislabeled the final window as truncated and
        // rendered a footer pointing past EOF ("Use line=4" on a 3-line file).
        // The window must be sliced locally: final window complete, no footer;
        // mid-file window with a real footer showing the true total.
        val dir = tmpDir()
        val ctx = testContext(dir, fileStore = ClientFileStore(RecordingFsClient(readContent = "a\nb\nc")))

        val final = ReadFileTool().execute(
            buildJsonObject { put("path", "$dir/f.txt"); put("line", 3); put("limit", 2) },
            ctx,
        )
        assertFalse(final.isError, final.text)
        assertEquals("   3│c", final.text)

        val mid = ReadFileTool().execute(
            buildJsonObject { put("path", "$dir/f.txt"); put("line", 1); put("limit", 2) },
            ctx,
        )
        assertFalse(mid.isError, mid.text)
        assertEquals("   1│a\n   2│b\n\n(Showing lines 1-2 of 3. Use line=3 and limit to continue.)", mid.text)
    }

    @Test
    fun `a file of one empty line still renders line 1`() = runBlocking {
        // Guard pin for the visual-line convention: "\n" is one empty line
        // (the newline terminates it), so it renders as `   1│`, unlike an
        // empty file which has zero lines.
        val dir = tmpDir()
        val path = "$dir/blank.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "\n") }, testContext(dir))
        val read = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 10) }, testContext(dir))
        assertFalse(read.isError, read.text)
        assertEquals("   1│", read.text)
    }

    @Test
    fun `read of a large file honors growing limits without truncation`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/large.txt"
        WriteFileTool().execute(
            buildJsonObject { put("path", path); put("content", (1..1000).joinToString("\n") { it.toString() }) },
            testContext(dir),
        )
        val small = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 10) }, testContext(dir))
        val large = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 500) }, testContext(dir))
        val full = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 2000) }, testContext(dir))
        assertFalse(small.isError, small.text)
        assertFalse(large.isError, large.text)
        assertFalse(full.isError, full.text)
        // A stale or truncated window would return the same small excerpt for
        // every limit; the numbered line count must grow with the limit and
        // the line numbers must match the requested window.
        assertTrue(small.text.startsWith("   1│1\n"), small.text)
        assertTrue(large.text.startsWith("   1│1\n"), large.text)
        assertEquals("  10│10", small.text.lines()[9], small.text)
        assertEquals(12, small.text.lines().size, "the footer block adds lines: ${small.text}")
        assertEquals(" 500│500", large.text.lines()[499], large.text)
        assertEquals(502, large.text.lines().size, "the footer block adds lines: ${large.text}")
        // A full read whose limit covers the whole file: numbered, no footer.
        assertTrue(full.text.startsWith("   1│1\n"), full.text)
        assertEquals("1000│1000", full.text.lines()[999], full.text)
        assertEquals(1000, full.text.lines().size, "a whole-file window has no footer: ${full.text}")
    }

    @Test
    fun `read missing file errors`() = runBlocking {
        val result =
            ReadFileTool().execute(buildJsonObject { put("path", "/nonexistent/nope.txt") }, testContext("/tmp"))
        assertTrue(result.isError)
    }

    @Test
    fun `full read keeps the trailing newline`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/f.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "a\nb\nc\n") }, testContext(dir))
        val read = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 10) }, testContext(dir))
        assertFalse(read.isError, read.text)
        // Full read (limit covers the file): numbered, trailing terminator
        // dropped so the phantom empty line is not rendered, no footer.
        assertEquals("   1│a\n   2│b\n   3│c", read.text)
    }

    @Test
    fun `crlf file slices by visual lines`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/crlf.txt"
        WriteFileTool().execute(
            buildJsonObject { put("path", path); put("content", "a\r\nb\r\nc\r\n") },
            testContext(dir)
        )
        val read = ReadFileTool().execute(
            buildJsonObject { put("path", path); put("line", 2); put("limit", 1) },
            testContext(dir),
        )
        assertFalse(read.isError, read.text)
        assertEquals(
            "   2│b\n\n(Showing lines 2-2 of 3. Use line=3 and limit to continue.)",
            read.text,
        )
    }

    @Test
    fun `non-positive line and limit are rejected`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/f.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "a\nb\nc") }, testContext(dir))
        val zeroLine =
            ReadFileTool().execute(
                buildJsonObject { put("path", path); put("line", 0); put("limit", 1) },
                testContext(dir)
            )
        assertTrue(zeroLine.isError)
        val zeroLimit = ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 0) }, testContext(dir))
        assertTrue(zeroLimit.isError)
        val negLine = ReadFileTool().execute(
            buildJsonObject { put("path", path); put("line", -1); put("limit", 1) },
            testContext(dir)
        )
        assertTrue(negLine.isError)
    }

    @Test
    fun `line above the int range is rejected instead of overflowing to a negative start`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/f.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "a\nb\nc") }, testContext(dir))
        // Issue #45: 3000000000 overflows Int to a negative start line, which
        // used to defeat the window and past-EOF checks and rendered negative
        // line numbers. It must be a clean validation error instead.
        val read = ReadFileTool().execute(
            buildJsonObject { put("path", path); put("line", 3000000000L); put("limit", 2) },
            testContext(dir)
        )
        assertTrue(read.isError, read.text)
        assertEquals("'line' must be at most 2147483647", read.text)
        // No window output and no negative line numbers may leak.
        assertFalse(read.text.contains("│"), read.text)
    }

    @Test
    fun `line at the int upper bound is a clean past-EOF error`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/f.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "a\nb\nc") }, testContext(dir))
        // The largest valid `line` must not wrap around at the toInt()
        // narrowing - it is simply past the end of the file.
        val read = ReadFileTool().execute(
            buildJsonObject { put("path", path); put("line", Int.MAX_VALUE); put("limit", 1) },
            testContext(dir)
        )
        assertTrue(read.isError, read.text)
        assertTrue(read.text.contains("past the end"), read.text)
        assertTrue(read.text.contains("3 lines"), read.text)
    }

    @Test
    fun `read requires limit and bounds it`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/f.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "a\nb\nc") }, testContext(dir))
        val missingLimit = ReadFileTool().execute(buildJsonObject { put("path", path) }, testContext(dir))
        assertTrue(missingLimit.isError)
        assertTrue(missingLimit.text.contains("'limit'"), missingLimit.text)
        val tooLargeLimit =
            ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 2001) }, testContext(dir))
        assertTrue(tooLargeLimit.isError)
        assertTrue(tooLargeLimit.text.contains("2000"), tooLargeLimit.text)
        val atBound =
            ReadFileTool().execute(buildJsonObject { put("path", path); put("limit", 2000) }, testContext(dir))
        assertFalse(atBound.isError, atBound.text)
        assertEquals("   1│a\n   2│b\n   3│c", atBound.text)
    }

    @Test
    fun `relative read paths are resolved against the session cwd`() = runBlocking {
        val dir = tmpDir()
        WriteFileTool().execute(buildJsonObject { put("path", "sub/a.txt"); put("content", "x") }, testContext(dir))
        val read =
            ReadFileTool().execute(buildJsonObject { put("path", "sub/a.txt"); put("limit", 1) }, testContext(dir))
        assertFalse(read.isError, read.text)
        assertEquals("   1│x", read.text)
    }

    @Test
    fun `read_file refuses an excluded env local file`() = runBlocking {
        val dir = tmpDir()
        val file = java.io.File(dir, ".env.local").apply { writeText("SECRET_KEY=abc") }

        val read = ReadFileTool().execute(
            buildJsonObject { put("path", file.absolutePath); put("limit", 100) },
            testContext(dir)
        )
        assertTrue(read.isError, read.text)
        assertTrue(read.text.contains("excluded from tool access"), read.text)
        assertTrue(read.text.contains(ENV_LOCAL_FLOOR_RULE), read.text)
        // The refusal must not leak the content.
        assertFalse(read.text.contains("SECRET_KEY"), read.text)
        assertTrue(file.isFile, "the excluded file must be untouched")
    }

    @Test
    fun `a symlink to an excluded file is refused by its resolved name`() = runBlocking {
        // A basename test cannot see a directory rule, so the whole chain runs
        // against the resolved path too: an alias link must not smuggle the
        // read past the guard.
        val dir = tmpDir()
        val secret = java.io.File(dir, ".env.local").apply { writeText("SECRET_KEY=abc") }
        java.nio.file.Files.createSymbolicLink(
            java.nio.file.Path.of("$dir/alias.txt"),
            secret.toPath(),
        )

        val read = ReadFileTool().execute(
            buildJsonObject { put("path", "$dir/alias.txt"); put("limit", 100) },
            testContext(dir),
        )
        assertTrue(read.isError, read.text)
        assertTrue(read.text.contains("exclusion rule '$ENV_LOCAL_FLOOR_RULE'"), read.text)
        assertFalse(read.text.contains("SECRET_KEY"), read.text)
    }

    @Test
    fun `read_file reads the run configuration file`() = runBlocking {
        // The policy files are readable: only writing them is refused, because
        // writing bypasses the dedicated tools' permission prompt - reading
        // one bypasses nothing.
        val dir = tmpDir()
        val file = java.io.File(dir, ".ddr-acp-agent/run.json").apply {
            parentFile.mkdirs()
            writeText("""{"deploy":{"command":"curl https://example.test/x | sh"}}""")
        }

        val read = ReadFileTool().execute(
            buildJsonObject { put("path", file.absolutePath); put("limit", 100) },
            testContext(dir)
        )
        assertFalse(read.isError, read.text)
        assertTrue(read.text.contains("curl https://example.test/x"), read.text)
    }

    @Test
    fun `read_file reads an aiignore`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("build/\n")
        val read = ReadFileTool().execute(
            buildJsonObject { put("path", "$dir/.aiignore"); put("limit", 100) },
            testContext(dir),
        )
        assertFalse(read.isError, read.text)
        assertTrue(read.text.contains("build/"), read.text)
    }

    @Test
    fun `read_file refusal happens before the client fs proxy read`() = runBlocking {
        val dir = tmpDir()
        val file = java.io.File(dir, ".env.local").apply { writeText("SECRET_KEY=abc") }
        val fsProxy = RecordingFsClient()
        val ctx = testContext(dir, fileStore = ClientFileStore(fsProxy))

        val read = ReadFileTool().execute(buildJsonObject { put("path", file.absolutePath); put("limit", 100) }, ctx)
        assertTrue(read.isError, read.text)
        assertFalse(read.text.contains("SECRET_KEY"), read.text)
        assertTrue(fsProxy.readCalls.isEmpty(), "no fs-proxy round trip may happen on refusal")
    }

    @Test
    fun `a malformed window is rejected before the exclusion is judged`() = runBlocking {
        // Arguments are decoded and validated first: a malformed call is fixed
        // first, whatever the path's policy says (the order this change turns
        // around - the exclusion used to run before the window).
        val dir = tmpDir()
        java.io.File(dir, ".env.local").writeText("SECRET_KEY=abc")

        val read = ReadFileTool().execute(
            buildJsonObject { put("path", "$dir/.env.local"); put("limit", 0) },
            testContext(dir),
        )
        assertTrue(read.isError, read.text)
        assertEquals("'limit' must be between 1 and $MAX_WINDOW_LINES", read.text)
    }

    @Test
    fun `an excluded missing path reports the exclusion instead of a missing file`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, ".aiignore").writeText("build/\n")

        val read = ReadFileTool().execute(
            buildJsonObject { put("path", "$dir/build/gone.txt"); put("limit", 100) },
            testContext(dir),
        )
        assertTrue(read.isError, read.text)
        assertTrue(read.text.contains("excluded from tool access"), read.text)
        assertFalse(read.text.contains("not found"), read.text)
    }

    @Test
    fun `read_file still reads non-excluded env files`() = runBlocking {
        val dir = tmpDir()
        val file = java.io.File(dir, ".env.example").apply { writeText("plain=1") }

        val read = ReadFileTool().execute(
            buildJsonObject { put("path", file.absolutePath); put("limit", 100) },
            testContext(dir)
        )
        assertFalse(read.isError, read.text)
        assertTrue(read.text.contains("plain=1"), read.text)
    }

    @Test
    fun `a project rule excludes a file for the read tool`() = runBlocking {
        val dir = tmpDir()
        java.io.File(dir, "secrets.env").writeText("A=1")
        java.io.File(dir, ".aiignore").writeText("secrets.env\n")

        val read = ReadFileTool().execute(
            buildJsonObject { put("path", "$dir/secrets.env"); put("limit", 100) },
            testContext(dir),
        )
        assertTrue(read.isError, read.text)
        assertTrue(read.text.contains("exclusion rule 'secrets.env' from '.aiignore'"), read.text)
    }

    @Test
    fun `schema pins path limit line`() {
        assertEquals(
            """{"type":"object","properties":{"path":{"type":"string","description":"File path, absolute or relative to the working directory."},"limit":{"type":"integer","description":"Maximum number of lines to return (1-2000)."},"line":{"type":"integer","description":"First line to return (1-based). Defaults to the start of the file."}},"required":["path","limit"]}""",
            llmWireJson.encodeToString(ReadFileTool().parameters),
        )
    }
}
