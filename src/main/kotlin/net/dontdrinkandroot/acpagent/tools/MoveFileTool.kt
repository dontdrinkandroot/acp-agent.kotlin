package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path as NioPath

/**
 * Moves or renames a file. The destination must not exist; missing parent
 * directories of the destination are created. The move never follows symlinks:
 * a symlink source is moved as the link itself. kotlinx-io's `atomicMove` is a
 * JVM stub that always throws, so the move goes through java.nio directly
 * (same as the run-config writes in `RunConfigStore`); cross-device moves fail with
 * the underlying error. The rename is reported as a delete+add diff pair so
 * both sides keep a rollback baseline (issue #56).
 */
public class MoveFileTool : AgentTool {
    override val name = "move_file"
    override val description = "Move or rename a file to a new location (refuses when the destination exists)."
    override val kind = ToolKind.EDIT
    override val mutating = true
    override val parameters: JsonObject = jsonSchema(
        required("source", PropType.STRING, "File to move, absolute or relative to the working directory."),
        required(
            "destination",
            PropType.STRING,
            "New file location, absolute or relative to the working directory; missing parent directories are created."
        ),
    )

    override fun targetPaths(arguments: JsonObject): List<String> =
        listOfNotNull(
            arguments.stringArg("source"),
            arguments.stringArg("destination"),
        )

    override fun title(arguments: JsonObject): String? = formatToolTitle(name, arguments)

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
        executeMove(arguments, context, MoveKind.FILE) { source, destination ->
            moveFileEvidence(source, destination, context)
        }
}

/**
 * The source type a move tool expects: it drives the type gate's refusal text
 * (and the sibling tool that refusal points to) and the result-text verb.
 */
internal enum class MoveKind(
    val expectsDirectory: Boolean,
    val siblingTool: String,
    val successPrefix: String,
) {
    /** `move_file`: a regular file source, pointing at `move_directory` otherwise. */
    FILE(expectsDirectory = false, siblingTool = "move_directory", successPrefix = "Moved"),

    /** `move_directory`: a directory source, pointing at `move_file` otherwise. */
    DIRECTORY(expectsDirectory = true, siblingTool = "move_file", successPrefix = "Moved directory"),
}

/**
 * The change evidence a move reports before the rename runs (issue #56): the
 * diffs (per affected file) plus the fact phrase the result text states in
 * parentheses. "content unchanged" is the rename fact that disambiguates the
 * v1 delete+add diff pair - the bytes did not change, only their location.
 * [refusal] is a tree gate's refusal, which must stop the move before anything
 * is created or renamed.
 */
internal data class MoveEvidence(
    val diffs: List<ToolResultDiff>,
    val facts: String,
    val refusal: String? = null,
)

/**
 * move_file's change evidence: the delete+add pair for the rename (issue #56),
 * or the omitted-diff note with its reason (issue #57). The content is read
 * through the store - the user's view, like the other diff pre-reads - before
 * the move takes the file away.
 */
private suspend fun moveFileEvidence(source: String, destination: String, context: ToolContext): MoveEvidence {
    val content = try {
        context.fileStore.readRaw(source)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return MoveEvidence(emptyList(), "content unchanged; diff omitted: cannot read original: ${e.message ?: e}")
    }
    return when (val removal = toolResultDiff(source, "", content)) {
        is DiffOutcome.Emit -> MoveEvidence(
            diffs = listOf(
                ToolResultDiff(source, "", content),
                ToolResultDiff(destination, content, null),
            ),
            facts = "content unchanged",
        )

        is DiffOutcome.Omit -> MoveEvidence(emptyList(), "content unchanged; diff omitted: ${removal.reason}")
        DiffOutcome.Suppressed -> MoveEvidence(emptyList(), "content unchanged")
    }
}

/**
 * The shared move flow of move_file/move_directory: argument decoding,
 * source type gate, exclusion gate (an excluded path may be neither the
 * source - moving it away removes it just like a delete - nor the destination,
 * which would create or replace it), destination-exists refusal, missing-parent
 * creation, the change evidence ([collectEvidence], before the move takes the
 * file away - issue #56) and the move itself. [kind] selects the expected
 * source type, the refusal text and the sibling tool that refusal names.
 */
internal suspend fun executeMove(
    arguments: JsonObject,
    context: ToolContext,
    kind: MoveKind,
    collectEvidence: suspend (source: String, destination: String) -> MoveEvidence,
): ToolResult = toolCall {
    // Both arguments are decoded before either is resolved (issue #80): a
    // missing destination is reported before an excluded source, exactly the
    // error precedence this flow had before the shared seam. The resolution -
    // and with it the `.aiignore` read - is the policy prologue, so a broken
    // rule file stays the executor's error to report instead of a failed move.
    val rawSource = arguments.requiredString("source")
    val rawDestination = arguments.requiredString("destination")
    // Both named paths are judged on the write axis: an excluded path may be
    // neither the source (moving it away removes it like a delete) nor the
    // destination (which would create or replace it).
    val entryKind = if (kind.expectsDirectory) GlobEntryKind.DIRECTORY else GlobEntryKind.FILE
    val source = when (val target = resolveToolTarget(context, rawSource, AccessAxis.WRITE, entryKind)) {
        is ToolTarget.Rejected -> return@toolCall target.error
        is ToolTarget.Resolved -> target.path
    }
    val destination = when (val target = resolveToolTarget(context, rawDestination, AccessAxis.WRITE, entryKind)) {
        is ToolTarget.Rejected -> return@toolCall target.error
        is ToolTarget.Resolved -> target.path
    }
    executeSafely("Move failed") {
        val fs = SystemFileSystem
        val sourcePath = Path(source)
        val meta = fs.metadataOrNull(sourcePath)
            ?: return@executeSafely ToolResult("Source not found: $source", true)
        if (meta.isDirectory != kind.expectsDirectory) {
            val problem = if (kind.expectsDirectory) "is not a directory" else "is a directory"
            return@executeSafely ToolResult("Source $problem: $source (use ${kind.siblingTool})", true)
        }
        val destinationPath = Path(destination)
        if (fs.exists(destinationPath)) return@executeSafely ToolResult("Destination exists: $destination", true)
        // The evidence (and with it the tree gate) runs before the
        // destination's missing parents are created: creating them is a
        // mutation too, so a refused call must leave the filesystem as it
        // found it.
        val evidence = collectEvidence(source, destination)
        evidence.refusal?.let { return@executeSafely ToolResult(it, true) }
        fs.createDirectories(destinationPath.parent ?: Path("."))
        movePath(sourcePath, destinationPath)
        ToolResult("${kind.successPrefix} $source to $destination (${evidence.facts})", diffs = evidence.diffs)
    }
}

/**
 * Renames [source] to [destination]. kotlinx-io's atomicMove is a JVM stub
 * (always throws); java.nio move without REPLACE_EXISTING keeps the
 * destination-exists refusal and does not follow symlinks.
 */
internal fun movePath(source: Path, destination: Path) {
    Files.move(
        NioPath.of(source.toString()),
        NioPath.of(destination.toString()),
    )
}
