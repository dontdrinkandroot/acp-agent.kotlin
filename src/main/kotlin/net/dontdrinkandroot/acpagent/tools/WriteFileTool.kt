package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

public class WriteFileTool : AgentTool {
    override val name = "write_file"
    override val description = "Write text content to a file (creates or overwrites). " +
            "Files matching an exclusion rule are refused."
    override val kind = ToolKind.EDIT
    override val mutating = true
    override val parameters: JsonObject = jsonSchema(
        required("path", PropType.STRING, "File path, absolute or relative to the working directory."),
        required("content", PropType.STRING, "Full file content; replaces existing content."),
    )

    /**
     * A human-readable title so the model (and the permission prompt) shows what
     * is being replaced: a whole-file write with the content size, not a bare
     * "write_file". The size signals the overwrite scope (e.g. a rewrite of a
     * large file) without needing to I/O in the title.
     */
    override fun title(arguments: JsonObject): String? {
        val path = arguments.stringArg("path") ?: return null
        val content = arguments.stringArg("content") ?: return null
        return formatToolTitle(name, buildJsonObject {
            put("path", JsonPrimitive(path))
            put("size", JsonPrimitive("${content.length} chars"))
        })
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = toolCall {
        // Arguments are decoded and validated before the path is judged: a
        // malformed call is fixed first, whatever the path's policy says.
        val rawPath = arguments.requiredString("path")
        val content = arguments.requiredString("content")
        val path = resolveToolTarget(context, rawPath, AccessAxis.WRITE).pathOrReject { return@toolCall it }
        executeSafely("Write failed") {
            val outcome = writeDiffOutcome(path, content, context)
            context.fileStore.writeFile(path, content)
            mutationResult("Written $path", path, outcome)
        }
    }
}

/**
 * Best-effort pre-read of the target so the result can carry a `Diff` content
 * block for clients that render tool-call diffs without the client fs proxy.
 * Only a genuinely absent file yields a diff with `oldText = null` (ACP's "this
 * file is new"); a file that exists but cannot be read omits the diff instead
 * of claiming newness (issue #55) and reports the omission (issue #57). A
 * change the client fs proxy renders itself carries no diff and costs no
 * pre-read round-trip (issue #58, the shared rule in `DiffPolicy.kt`);
 * oversized content is dropped with a visible note to keep the wire payload
 * sane.
 */
private suspend fun writeDiffOutcome(path: String, newText: String, context: ToolContext): DiffOutcome {
    if (!emitsToolDiff(context.fileStore.rendersChange)) return DiffOutcome.Suppressed
    return when (val original = originalContent(context.fileStore, path)) {
        is OriginalContent.Content -> toolResultDiff(path, newText, original.text)
        // A missing file is a new-file write: the diff shows oldText = null. An
        // existing but unreadable file is not that - it drops the diff instead
        // (issue #57).
        is OriginalContent.Unavailable ->
            if (original.absent) toolResultDiff(path, newText, null) else DiffOutcome.Omit(original.reason)
    }
}
