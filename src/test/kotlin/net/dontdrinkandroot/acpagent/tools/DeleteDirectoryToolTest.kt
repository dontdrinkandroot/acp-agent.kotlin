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

@Pins("file-tools", "Deleting a directory is refused when it contains a symlink")
@Pins("file-tools", "Excluded files are unreachable through the file tools")
@Pins("tool-call-presentation", "A dropped diff is never silent")
@Pins("tool-call-presentation", "Diff payloads are bounded per call")
class DeleteDirectoryToolTest {

    @Test
    fun `delete_directory deletes recursively`() = runBlocking {
        val dir = tmpDir()
        SystemFileSystem.createDirectories(Path("$dir/tree/deep"))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/tree/deep/f.txt"); put("content", "x") },
            testContext(dir),
        )
        val result = DeleteDirectoryTool().execute(buildJsonObject { put("path", "$dir/tree") }, testContext(dir))
        assertFalse(result.isError, result.text)
        assertFalse(SystemFileSystem.exists(Path("$dir/tree")))
    }

    @Test
    fun `delete_directory keeps VCS metadata out of the diff evidence`() = runBlocking {
        // Issue #79: `.git` content is noise the search walker already skips;
        // as diff evidence it is worse than noise - `.git/*` sorts before the
        // source files, so it eats the bounded tree budget and the real files
        // lose their rollback baseline.
        val dir = tmpDir()
        val target = "$dir/repo"
        SystemFileSystem.createDirectories(Path("$target/src"))
        SystemFileSystem.createDirectories(Path("$target/.git/objects"))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/src/a.txt"); put("content", "ay") },
            testContext(dir)
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/.git/config"); put("content", "[core]") },
            testContext(dir)
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/.git/objects/ab"); put("content", "packed") },
            testContext(dir)
        )

        val result = DeleteDirectoryTool().execute(buildJsonObject { put("path", target) }, testContext(dir))

        assertFalse(result.isError, result.text)
        assertEquals(listOf(ToolResultDiff("$target/src/a.txt", "", "ay")), result.diffs)
        assertTrue(result.diffs.none { it.path.contains("/.git/") }, "VCS metadata must never be diff evidence")
        assertEquals(
            "Deleted directory $target",
            result.text,
            "skipped .git files must not count in the M of N note either",
        )
        assertFalse(SystemFileSystem.exists(Path("$target/.git")), "the deletion itself still removes .git")
    }

    @Test
    fun `delete_directory reports the removed content of every file as diffs`() = runBlocking {
        // Issue #56: the tree deletion is local-disk-only - the client renders
        // nothing for it - so every deleted file needs its removal diff as the
        // rollback baseline, in deterministic sorted path order.
        val dir = tmpDir()
        val target = "$dir/gone"
        SystemFileSystem.createDirectories(Path("$target/sub"))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/b.txt"); put("content", "bee") },
            testContext(dir)
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/a.txt"); put("content", "ay") },
            testContext(dir)
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/sub/c.txt"); put("content", "sea") },
            testContext(dir)
        )
        val result = DeleteDirectoryTool().execute(buildJsonObject { put("path", target) }, testContext(dir))
        assertFalse(result.isError, result.text)
        assertEquals("Deleted directory $target", result.text)
        assertEquals(
            listOf(
                ToolResultDiff("$target/a.txt", "", "ay"),
                ToolResultDiff("$target/b.txt", "", "bee"),
                ToolResultDiff("$target/sub/c.txt", "", "sea"),
            ),
            result.diffs,
        )
    }

    @Test
    fun `delete_directory refuses a tree holding an excluded file`() = runBlocking {
        // The tree gate asks the write axis: a tree holding an entry the model
        // may not write - here a coded env secret - is refused whole, so
        // the write hole does not open exactly where the damage is largest.
        // The refusal names the offending entry and the deciding rule, and
        // leaves the tree untouched.
        val dir = tmpDir()
        val target = "$dir/gone"
        SystemFileSystem.createDirectories(Path(target))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/a.txt"); put("content", "ay") },
            testContext(dir)
        )
        java.io.File("$target/.env.local").writeText("SECRET_TOKEN=hunter2\n")
        val result = DeleteDirectoryTool().execute(buildJsonObject { put("path", target) }, testContext(dir))
        assertTrue(result.isError, result.text)
        assertTrue(result.text.contains("$target/.env.local"), result.text)
        assertTrue(result.text.contains("exclusion rule '$ENV_LOCAL_FLOOR_RULE'"), result.text)
        assertFalse(result.text.contains("hunter2"), "the secret must not appear in the result text")
        assertTrue(java.io.File("$target/.env.local").isFile, "the refused tree must stay untouched")
        assertTrue(java.io.File("$target/a.txt").isFile, "the refused tree must stay untouched")
    }

    @Test
    fun `delete_directory refuses the session project holding its own policy directory`() = runBlocking {
        // The floor guards the session project's own `.ddr-acp-agent/` (not every
        // same-named directory), so deleting the project root itself is refused -
        // the policy directory is never writable, also not as part of a tree.
        val dir = tmpDir()
        SystemFileSystem.createDirectories(Path("$dir/.ddr-acp-agent"))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$dir/a.txt"); put("content", "ay") },
            testContext(dir),
        )
        java.io.File("$dir/.ddr-acp-agent/run.json").writeText("""{"test":{"command":"echo hi"}}""")

        val result = DeleteDirectoryTool().execute(buildJsonObject { put("path", dir) }, testContext(dir))
        assertTrue(result.isError, result.text)
        assertTrue(result.text.contains("$dir/.ddr-acp-agent"), result.text)
        assertTrue(result.text.contains("exclusion rule '.ddr-acp-agent/'"), result.text)
        assertTrue(java.io.File("$dir/.ddr-acp-agent/run.json").isFile, "the refused tree must stay untouched")
    }

    @Test
    fun `delete_directory refuses the policy directory itself`() = runBlocking {
        val dir = tmpDir()
        java.io.File("$dir/.ddr-acp-agent").mkdirs()
        java.io.File("$dir/.ddr-acp-agent/config.json").writeText("{}")

        val result = DeleteDirectoryTool().execute(
            buildJsonObject { put("path", "$dir/.ddr-acp-agent") },
            testContext(dir),
        )
        assertTrue(result.isError, result.text)
        assertTrue(result.text.contains("exclusion rule '.ddr-acp-agent/'"), result.text)
        assertTrue(
            java.io.File("$dir/.ddr-acp-agent/config.json").isFile,
            "the policy directory must stay untouched",
        )
    }

    @Test
    fun `delete_directory refuses a tree holding an aiignore`() = runBlocking {
        // `.aiignore` is never writable at any depth, so it cannot be removed
        // with the tree around it either - whoever can write it can lift an
        // exclusion and read the file afterwards.
        val dir = tmpDir()
        val target = "$dir/gone"
        SystemFileSystem.createDirectories(Path(target))
        java.io.File("$target/.aiignore").writeText("build/\n")

        val result = DeleteDirectoryTool().execute(buildJsonObject { put("path", target) }, testContext(dir))
        assertTrue(result.isError, result.text)
        assertTrue(result.text.contains("$target/.aiignore"), result.text)
        assertTrue(result.text.contains("exclusion rule '.aiignore'"), result.text)
        assertTrue(java.io.File("$target/.aiignore").isFile, "the refused tree must stay untouched")
    }

    @Test
    fun `delete_directory refuses a tree holding an excluded empty directory`() = runBlocking {
        // The gate scans entries, not only files: an empty excluded directory
        // must block its parent's deletion just as an excluded file does, or
        // the same state were reachable through the parent.
        val dir = tmpDir()
        val target = "$dir/gone"
        SystemFileSystem.createDirectories(Path("$target/cache"))
        // The rule anchors at its own file's directory, so it spells the
        // `cache/` inside the deleted tree from the project root.
        java.io.File(dir, ".aiignore").writeText("gone/cache/\n")
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/a.txt"); put("content", "ay") },
            testContext(dir),
        )

        val result = DeleteDirectoryTool().execute(buildJsonObject { put("path", target) }, testContext(dir))
        assertTrue(result.isError, result.text)
        assertTrue(result.text.contains("$target/cache"), result.text)
        assertTrue(result.text.contains("exclusion rule 'gone/cache/'"), result.text)
        assertTrue(java.io.File("$target/cache").isDirectory, "the refused tree must stay untouched")
        assertTrue(java.io.File("$target/a.txt").isFile, "the refused tree must stay untouched")
    }

    @Test
    fun `delete_directory notes the files whose content could not be reported`() = runBlocking {
        // Issues #56/#57: a skipped file (binary here) gets no diff and the
        // result states the fact - "original content reported for M of N" -
        // so the partial baseline is visible instead of silent.
        val dir = tmpDir()
        val target = "$dir/gone"
        SystemFileSystem.createDirectories(Path(target))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/a.txt"); put("content", "ay") },
            testContext(dir)
        )
        WriteFileTool().execute(
            buildJsonObject { put("path", "$target/b.txt"); put("content", "bee") },
            testContext(dir)
        )
        java.io.File("$target/bin.dat").writeBytes(byteArrayOf(1, 0, 2))
        val result = DeleteDirectoryTool().execute(buildJsonObject { put("path", target) }, testContext(dir))
        assertFalse(result.isError, result.text)
        assertTrue(result.text.startsWith("Deleted directory $target "), result.text)
        assertTrue(result.text.contains("(original content reported for 2 of 3 files)"), result.text)
        assertEquals(
            listOf(
                ToolResultDiff("$target/a.txt", "", "ay"),
                ToolResultDiff("$target/b.txt", "", "bee"),
            ),
            result.diffs,
        )
    }

    @Test
    fun `delete_directory refuses symlinks inside the tree`() = runBlocking {
        val base = tmpDir()
        val project = "$base/project"
        val outside = "$base/outside"
        SystemFileSystem.createDirectories(Path("$project/sub"))
        SystemFileSystem.createDirectories(Path(outside))
        WriteFileTool().execute(
            buildJsonObject { put("path", "$outside/secret.txt"); put("content", "secret") },
            testContext(project),
        )
        java.nio.file.Files.createSymbolicLink(
            java.nio.file.Path.of("$project/sub/link.txt"),
            java.nio.file.Path.of("$outside/secret.txt"),
        )
        val result =
            DeleteDirectoryTool().execute(buildJsonObject { put("path", "$project/sub") }, testContext(project))
        assertTrue(result.isError)
        assertTrue(result.text.contains("symlink"), result.text)
        assertTrue(SystemFileSystem.exists(Path("$project/sub")), "nothing must be deleted on refusal")
        assertTrue(SystemFileSystem.exists(Path("$outside/secret.txt")), "the symlink target must survive")
    }

    @Test
    fun `delete_directory refuses a symlink root`() = runBlocking {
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
            java.nio.file.Path.of("$project/linkdir"),
            java.nio.file.Path.of(outside),
        )
        val result =
            DeleteDirectoryTool().execute(buildJsonObject { put("path", "$project/linkdir") }, testContext(project))
        assertTrue(result.isError)
        assertTrue(result.text.contains("symlink"), result.text)
        assertTrue(SystemFileSystem.exists(Path("$outside/secret.txt")), "the symlink target must survive")
    }

    @Test
    fun `schema pins path`() {
        assertEquals(
            """{"type":"object","properties":{"path":{"type":"string","description":"Directory to delete, absolute or relative to the working directory."}},"required":["path"]}""",
            llmWireJson.encodeToString(DeleteDirectoryTool().parameters),
        )
    }
}
