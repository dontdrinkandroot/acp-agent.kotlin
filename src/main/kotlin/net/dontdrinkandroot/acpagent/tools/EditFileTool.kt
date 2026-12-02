package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject

public class EditFileTool : AgentTool {
    override val name = "edit_file"
    override val description = "Replace an exact substring in a file (old_string must match exactly once). " +
            "Matching is raw: a CRLF file contains \\r\\n line breaks, so old_string spanning lines must include them. " +
            "Files matching an exclusion rule are refused."
    override val kind = ToolKind.EDIT
    override val mutating = true
    override val modes = BUILD_AND_BASH_MODES
    override val parameters: JsonObject = jsonSchema(
        required("path", PropType.STRING, "File path, absolute or relative to the working directory."),
        required("old_string", PropType.STRING, "Exact substring to replace; must match exactly once in the file."),
        required("new_string", PropType.STRING, "Replacement text; empty removes the old_string."),
    )

    override fun targetPath(arguments: JsonObject): String? =
        arguments.stringArg("path")

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        // Arguments are decoded and validated before the path is judged: a
        // malformed call is fixed first, whatever the path's policy says.
        val rawPath = arguments.stringArg("path") ?: return ToolResult(arguments.argError("path"), true)
        val oldString =
            arguments.stringArg("old_string") ?: return ToolResult(arguments.argError("old_string"), true)
        if (oldString.isEmpty()) return ToolResult("old_string must not be empty", true)
        val newString =
            arguments.stringArg("new_string") ?: return ToolResult(arguments.argError("new_string"), true)
        val path = when (val target = resolveToolTarget(context, rawPath, AccessAxis.WRITE)) {
            is ToolTarget.Rejected -> return target.error
            is ToolTarget.Resolved -> target.path
        }

        return executeSafely("Edit failed") {
            val content = context.fileStore.readRaw(path)
            // Count non-overlapping occurrences so the number matches exactly
            // what String.replace replaces: overlapping occurrences (e.g.
            // old_string "aa" in "aaaa") count as replace counts them.
            val count = Regex.fromLiteral(oldString).findAll(content).count()
            if (count == 0) return@executeSafely ToolResult("old_string not found in $path", true)
            if (count > 1) return@executeSafely ToolResult(
                "old_string matches $count times in $path; make it unique",
                true
            )
            val updated = content.replace(oldString, newString)
            context.fileStore.writeFile(path, updated)
            mutationResult("Edited $path", path, editDiffOutcome(path, content, updated, context))
        }
    }
}

/**
 * The edit change evidence: a whole-file `Diff` content block (old/new full
 * content), consistent with write_file and delete_file, so clients can render
 * the change as a file diff. A change the client fs proxy renders itself
 * carries no diff (issue #58, the shared rule in `DiffPolicy.kt`), and either
 * side over [MAX_DIFF_CONTENT_LENGTH] is dropped with a visible note to keep
 * the wire payload sane (issue #57).
 */
private fun editDiffOutcome(
    path: String,
    oldContent: String,
    newContent: String,
    context: ToolContext,
): DiffOutcome {
    if (!emitsToolDiff(context.fileStore.rendersChange)) return DiffOutcome.Suppressed
    return toolResultDiff(path, newContent, oldContent)
}
