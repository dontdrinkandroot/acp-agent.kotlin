package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.JsonObject

/**
 * Deletes a directory and everything below it. The tree is scanned for
 * symlinks first and the deletion is refused when any is found: kotlinx-io
 * follows links, so a link inside the tree could otherwise smuggle the
 * recursive delete outside the project the permission flow approved. Every
 * deleted file's removed content is reported as a removal diff, bounded and
 * in sorted path order (`DiffPolicy.kt`, issue #56), so the client has a
 * rollback baseline for the tree - except VCS metadata (`.git`, issue #79),
 * which is not rollback material but is still deleted with the tree.
 *
 * A tree holding an entry the exclusion policy refuses on the *write* axis (a
 * policy file, an excluded subtree - empty or not) is refused whole before
 * anything is removed, so the write axis has no hole where the damage is
 * largest.
 */
public class DeleteDirectoryTool : AgentTool {
    override val name = "delete_directory"
    override val description = "Delete a directory and all its contents (refuses trees containing symlinks)."
    override val kind = ToolKind.EDIT
    override val mutating = true
    override val parameters: JsonObject = jsonSchema(
        required("path", PropType.STRING, "Directory to delete, absolute or relative to the working directory."),
    )

    override fun title(arguments: JsonObject): String? = formatToolTitle(name, arguments)

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = toolCall {
        // The policy prologue (decode plus the exclusion verdict, which reads
        // the `.aiignore` chain) stays outside the failure conversion: a broken
        // rule file is the executor's error to report, not a failed deletion.
        val target = when (
            val resolved = resolveToolTarget(context, arguments, axis = AccessAxis.WRITE, kind = GlobEntryKind.DIRECTORY)
        ) {
            is ToolTarget.Rejected -> return@toolCall resolved.error
            is ToolTarget.Resolved -> resolved.path
        }
        executeSafely("Delete failed") {
            val fs = SystemFileSystem
            val root = Path(target)
            val meta = fs.metadataOrNull(root)
                ?: return@executeSafely ToolResult("Path not found: $target", true)
            if (!meta.isDirectory) return@executeSafely ToolResult("Not a directory: $target (use delete_file)", true)
            if (isSymbolicLink(target)) {
                return@executeSafely ToolResult("Refusing to delete a symlink: $target", true)
            }
            containsSymlink(fs, root, 0)?.let { link ->
                return@executeSafely ToolResult("Refusing to delete directory containing symlinks: $link", true)
            }
            // The tree gate runs before anything is removed: a tree holding a
            // write-excluded entry (a policy file, an excluded subtree - empty
            // or not) is refused whole, naming the first entry in sorted order.
            val collector = TreeDiffCollector(context.fileStore, context.fileExclusions)
            for (entry in treeEntriesSorted(fs, root)) {
                collector.collect(entry)
                collector.writeExcluded?.let { refusal ->
                    return@executeSafely ToolResult(treeGateRefusal("delete", target, refusal), true)
                }
            }
            deleteRecursively(fs, root, 0)
            val note = collector.partialNote()
            val text = if (note == null) "Deleted directory $target" else "Deleted directory $target $note"
            ToolResult(text, diffs = collector.diffs)
        }
    }
}

/**
 * Reports the first symlink found in the tree below [dir], or null. Symlinks
 * are detected before any metadata-based descent so links to directories
 * cannot smuggle the scan outside the tree. Depth-capped like the search
 * walker so a pathological tree cannot overflow the stack.
 */
private fun containsSymlink(fs: FileSystem, dir: Path, depth: Int): String? {
    if (depth > MAX_WALK_DEPTH) return null
    for (entry in fs.list(dir)) {
        if (isSymbolicLink(entry.toString())) return entry.toString()
        val meta = fs.metadataOrNull(entry)
        if (meta?.isDirectory == true) {
            containsSymlink(fs, entry, depth + 1)?.let { return it }
        }
    }
    return null
}

private fun deleteRecursively(fs: FileSystem, dir: Path, depth: Int) {
    if (depth > MAX_WALK_DEPTH) return
    for (entry in fs.list(dir)) {
        val meta = fs.metadataOrNull(entry)
        if (meta?.isDirectory == true) {
            deleteRecursively(fs, entry, depth + 1)
        } else {
            fs.delete(entry, mustExist = true)
        }
    }
    fs.delete(dir, mustExist = true)
}
