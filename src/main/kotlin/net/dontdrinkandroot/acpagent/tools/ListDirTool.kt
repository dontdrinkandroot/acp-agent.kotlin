package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.JsonObject

public class ListDirTool : AgentTool {
    override val name = "list_dir"
    override val description =
        "List the contents of a directory. Entries matching an exclusion rule are omitted; the listing " +
                "states how many it withheld."
    override val kind = ToolKind.READ
    override val mutating = false
    override val parameters: JsonObject = jsonSchema(
        required("path", PropType.STRING, "Directory path, absolute or relative to the working directory."),
    )

    override fun targetPath(arguments: JsonObject): String? =
        arguments.stringArg("path")

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        val rawPath = arguments.stringArg("path") ?: return ToolResult(arguments.argError("path"), true)
        val path = absoluteToolPath(context.cwd, rawPath)
        return executeSafely("List failed") {
            val exclusions = RootedExclusions(context.fileExclusions, context.cwd, path)
            exclusions.refusal(path, GlobEntryKind.DIRECTORY)?.let { return@executeSafely ToolResult(it, true) }
            searchRootError(path)?.let { return@executeSafely ToolResult(it, true) }
            val entries = SystemFileSystem.list(Path(path))
            val visible = entries.filterNot { exclusions.refuses(it.toString(), kindOf(it)) }
            val withheld = entries.size - visible.size
            // The withheld count is taken before the cap, so it names every
            // entry the policy hid, while the cap's omission suffix counts only
            // its own overflow.
            ToolResult(
                formatCappedListing(visible.map { it.name }) +
                        if (withheld == 0) "" else "\n...(${counted(withheld, "entry", "entries")} excluded)"
            )
        }
    }

    private fun kindOf(entry: Path): GlobEntryKind =
        if (SystemFileSystem.metadataOrNull(entry)?.isDirectory == true) {
            GlobEntryKind.DIRECTORY
        } else {
            GlobEntryKind.FILE
        }
}
