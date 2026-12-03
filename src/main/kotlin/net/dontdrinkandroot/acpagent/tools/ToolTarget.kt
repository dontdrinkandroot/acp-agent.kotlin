package net.dontdrinkandroot.acpagent.tools

import kotlinx.serialization.json.JsonObject

/**
 * The outcome of resolving one tool-supplied path against the session cwd:
 * either the absolute, exclusion-checked path the tool may use for I/O, or
 * the error result to return instead (issue #80 - the single choke point for
 * the path-tool prologue).
 */
internal sealed interface ToolTarget {

    /** The absolute path (relative arguments resolved against the session cwd). */
    data class Resolved(val path: String) : ToolTarget

    /**
     * The exclusion policy refused the path: the error result the tool must
     * return instead of touching it. A decode failure is not a rejection - it
     * raises [InvalidToolArguments], like every other required argument.
     */
    data class Rejected(val error: ToolResult) : ToolTarget
}

/**
 * The resolved path, or the refusal the caller must return instead: the concise
 * form of
 * `when (val target = resolveToolTarget(...)) { Rejected -> return@toolCall target.error; Resolved -> target.path }`
 * for a tool body that reports through [toolCall]. [onRejected] returns
 * `Nothing` (a non-local return), so the refusal leaves the tool body exactly
 * where the explicit `when` did.
 */
internal inline fun ToolTarget.pathOrReject(onRejected: (ToolResult) -> Nothing): String = when (this) {
    is ToolTarget.Rejected -> onRejected(error)
    is ToolTarget.Resolved -> path
}

/**
 * Resolves a raw tool-supplied path: absolutized against the session working
 * directory ([absoluteToolPath]) and checked against the file-access exclusion
 * policy on [axis] for the entry [kind] the tool addresses, in exactly the
 * order every path tool used before this seam existed. This is the one place
 * where a direct tool target may be refused as excluded.
 *
 * The path is judged in its own spelling and - when it resolves elsewhere,
 * e.g. through an alias link - in the resolved one too, because the tool's I/O
 * follows the link and the directory rule above its target is invisible to a
 * basename test. A spelling that resolves nowhere (a symlink loop) contributes
 * no resolved verdict; its I/O fails anyway, and this is a block, not a gate.
 */
internal fun resolveToolTarget(
    context: ToolContext,
    rawPath: String,
    axis: AccessAxis = AccessAxis.READ,
    kind: GlobEntryKind = GlobEntryKind.FILE,
): ToolTarget {
    val path = absoluteToolPath(context.cwd, rawPath)
    exclusionRefusal(context, path, kind, axis)?.let { return ToolTarget.Rejected(it) }
    val resolved = resolveAgainstSessionCwd(context.cwd, path)
    if (resolved != null && resolved.normalize().toString() != path) {
        exclusionRefusal(context, resolved.toString(), kind, axis)?.let { return ToolTarget.Rejected(it) }
    }
    return ToolTarget.Resolved(path)
}

/**
 * The required-argument form: decodes [argName] (with the shared [argError]
 * texts for missing, explicit-null and non-string values) and then resolves it
 * via [resolveToolTarget]. A decode failure raises [InvalidToolArguments] like
 * every other required argument, so [ToolTarget.Rejected] means exactly one
 * thing - the exclusion policy refused the path. Tools with optional path
 * arguments or interleaved argument validation decode themselves and call the
 * raw form.
 */
internal fun resolveToolTarget(
    context: ToolContext,
    arguments: JsonObject,
    argName: String = "path",
    axis: AccessAxis = AccessAxis.READ,
    kind: GlobEntryKind = GlobEntryKind.FILE,
): ToolTarget = resolveToolTarget(context, arguments.requiredString(argName), axis, kind)

/**
 * The exclusion error for one spelling of [path], or null when the policy
 * allows it. Shared by the direct-target seam and the search-root validation,
 * so both refuse with the same text.
 */
internal fun exclusionRefusal(
    context: ToolContext,
    path: String,
    kind: GlobEntryKind,
    axis: AccessAxis = AccessAxis.READ,
): ToolResult? = when (val verdict = context.fileExclusions.verdict(path, kind, axis)) {
    is ExclusionVerdict.Excluded -> ToolResult(exclusionError(path, verdict), true)
    ExclusionVerdict.Allowed -> null
}
