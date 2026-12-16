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

@Pins("file-tools", "Deleting a file refuses directories and symlinks")
@Pins("tool-call-presentation", "A call's title names what it acts on")
@Pins("tool-call-presentation", "A file change is shown as a whole-file diff")
@Pins("tool-call-presentation", "Only proxy-rendered changes suppress the diff")
class DeleteFileToolTest {

    @Test
    fun `delete_file deletes and carries the removed content as a diff`() = runBlocking {
        val dir = tmpDir()
        val path = "$dir/gone.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "bye") }, testContext(dir))
        val result = DeleteFileTool().execute(buildJsonObject { put("path", path) }, testContext(dir))
        assertFalse(result.isError, result.text)
        assertFalse(SystemFileSystem.exists(Path(path)))
        assertEquals(listOf(ToolResultDiff(path, "", "bye")), result.diffs)
    }

    @Test
    fun `delete_file carries the diff even when the client fs proxy is active`() = runBlocking {
        // Issues #56/#58: delete is local-disk-only (ACP has no fs delete), so
        // the client renders nothing for it - the diff must not be suppressed by
        // the proxy's rendersChange flag. The baseline comes from the store
        // (the content the user's view had), like every diff pre-read.
        val dir = tmpDir()
        val path = "$dir/gone.txt"
        WriteFileTool().execute(buildJsonObject { put("path", path); put("content", "bye") }, testContext(dir))
        val proxyCtx = testContext(dir, fileStore = ClientFileStore(RecordingFsClient(readContent = "editor buffer")))
        val result = DeleteFileTool().execute(buildJsonObject { put("path", path) }, proxyCtx)
        assertFalse(result.isError, result.text)
        assertEquals(listOf(ToolResultDiff(path, "", "editor buffer")), result.diffs)
    }

    @Test
    fun `delete over the diff cap reports the omitted diff in the result text`() = runBlocking {
        // Issue #57: a dropped diff must be visible - the result text names the
        // drop and its reason, so neither the model nor a transcript reader
        // mistakes a cap hit for a tool that never reports diffs.
        val dir = tmpDir()
        val path = "$dir/big.txt"
        WriteFileTool().execute(
            buildJsonObject { put("path", path); put("content", "x".repeat(100_001)) },
            testContext(dir)
        )
        val result = DeleteFileTool().execute(buildJsonObject { put("path", path) }, testContext(dir))
        assertFalse(result.isError, result.text)
        assertTrue(result.diffs.isEmpty(), "oversized content must not be pushed onto the wire")
        assertTrue(result.text.startsWith("Deleted $path "), result.text)
        assertTrue(result.text.contains("(diff omitted: original content is"), result.text)
    }

    @Test
    fun `delete_file refuses directories and skips oversized diffs`() = runBlocking {
        val dir = tmpDir()
        SystemFileSystem.createDirectories(Path("$dir/sub"))
        val dirResult = DeleteFileTool().execute(buildJsonObject { put("path", "$dir/sub") }, testContext(dir))
        assertTrue(dirResult.isError)
        assertTrue(dirResult.text.contains("delete_directory"), dirResult.text)

        val big = "x".repeat(100_001)
        val bigPath = "$dir/big.txt"
        WriteFileTool().execute(buildJsonObject { put("path", bigPath); put("content", big) }, testContext(dir))
        val bigResult = DeleteFileTool().execute(buildJsonObject { put("path", bigPath) }, testContext(dir))
        assertFalse(bigResult.isError, bigResult.text)
        assertTrue(bigResult.diffs.isEmpty(), "oversized content must not be pushed onto the wire")
    }

    @Test
    fun `delete_file refuses symlinks`() = runBlocking {
        val base = tmpDir()
        val project = "$base/project"
        val outside = "$base/outside"
        SystemFileSystem.createDirectories(Path(project))
        SystemFileSystem.createDirectories(Path(outside))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$outside/secret.txt"); put("content", "secret") },
            testContext(project),
        )
        java.nio.file.Files.createSymbolicLink(
            java.nio.file.Path.of("$project/link.txt"),
            java.nio.file.Path.of("$outside/secret.txt"),
        )
        val result =
            DeleteFileTool().execute(buildJsonObject { put("path", "$project/link.txt") }, testContext(project))
        assertTrue(result.isError)
        assertTrue(result.text.contains("symlink"), result.text)
        assertTrue(SystemFileSystem.exists(Path("$project/link.txt")), "the link must survive the refusal")
        assertTrue(SystemFileSystem.exists(Path("$outside/secret.txt")), "the target must survive")
    }

    @Test
    fun `delete_file is local disk only and never touches the file store`() = runBlocking {
        val dir = tmpDir()
        val recordingStore = object : FileStore {
            val reads = mutableListOf<String>()
            val writes = mutableListOf<String>()
            override suspend fun readFile(path: String, line: Int?, limit: Int?): ReadResult {
                reads += path
                throw RuntimeException("must not be used")
            }

            override suspend fun writeFile(path: String, content: String) {
                writes += path
                throw RuntimeException("must not be used")
            }

            // An unreadable target fails with a plain I/O error, not a
            // FileStoreException - the case the broad catch exists for.
            override suspend fun readRaw(path: String): String =
                throw java.io.IOException("permission denied: $path")
        }
        val ctx = testContext(dir, fileStore = recordingStore)
        WriteFileTool().execute(buildJsonObject { put("path", "$dir/a.txt"); put("content", "x") }, testContext(dir))
        val delete = DeleteFileTool().execute(buildJsonObject { put("path", "$dir/a.txt") }, ctx)
        assertFalse(delete.isError, delete.text)
        assertTrue(recordingStore.writes.isEmpty(), "delete must operate on the local disk")
        // The diff pre-read is best-effort: a failing store read drops only the
        // diff - with its reason named (issue #57) - and the delete still
        // succeeds (do not narrow the catch to FileStoreException - that would
        // block deletes over a broken pre-read).
        assertTrue(delete.diffs.isEmpty(), "a failed diff pre-read must not fail the delete")
        assertTrue(delete.text.contains("(diff omitted: cannot read original: permission denied"), delete.text)
    }

    @Test
    fun `schema pins path`() {
        assertEquals(
            """{"type":"object","properties":{"path":{"type":"string","description":"File to delete, absolute or relative to the working directory."}},"required":["path"]}""",
            llmWireJson.encodeToString(DeleteFileTool().parameters),
        )
    }

    @Test
    fun `delete_file refuses an excluded target`() = runBlocking {
        val dir = tmpDir()
        val file = java.io.File(dir, ".env.local").apply { writeText("A=1\n") }

        val delete = DeleteFileTool().execute(buildJsonObject { put("path", file.absolutePath) }, testContext(dir))
        assertTrue(delete.isError, delete.text)
        assertTrue(delete.text.contains("excluded from tool access"), delete.text)
        assertTrue(file.isFile, "the excluded file must survive the refused delete")
    }

    @Test
    fun `delete_file refuses the run configuration file`() = runBlocking {
        val dir = tmpDir()
        val file = java.io.File(dir, ".ddr-acp-agent/run.json").apply {
            parentFile.mkdirs()
            writeText("""{"test":{"command":"echo hello"}}""")
        }

        val delete = DeleteFileTool().execute(buildJsonObject { put("path", file.absolutePath) }, testContext(dir))
        assertTrue(delete.isError, delete.text)
        assertTrue(delete.text.contains("exclusion rule '.ddr-acp-agent/'"), delete.text)
        assertTrue(file.isFile, "the run config file must survive the refused delete")
    }
}
