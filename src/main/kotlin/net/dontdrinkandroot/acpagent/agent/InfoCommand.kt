package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.AvailableCommand
import com.agentclientprotocol.model.ContentBlock
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.DEFAULT_PROFILE_NAME
import net.dontdrinkandroot.acpagent.config.label
import net.dontdrinkandroot.acpagent.tools.formatBytes

/** The advertised command name; the spec carries names without the leading slash. */
internal const val INFO_COMMAND_NAME = "info"

/**
 * The command's advertised surface. Lives next to [infoCommandRemainder] so the
 * name the client shows and the name the turn recognizes cannot drift apart.
 */
internal fun infoAvailableCommand(): AvailableCommand = AvailableCommand(
    name = INFO_COMMAND_NAME,
    description = "Print the resolved agent configuration and the session's current model",
)

private val WHITESPACE = Regex("\\s+")

/**
 * The extra text of a `/info` invocation, or null when [content] is no
 * invocation at all; the strict grammar is shared by the local slash commands
 * (see [slashCommandRemainder]).
 */
internal fun infoCommandRemainder(content: List<ContentBlock>): String? =
    slashCommandRemainder(content, INFO_COMMAND_NAME)

/**
 * Everything [renderInfo] shows, captured at invocation time. Deliberately
 * holds the [Config] (safe to render - the key is a `Secret`) but no API key
 * value: only the key *file* is named (issue #78).
 *
 * The session-scoped values are the live ones (mode, model, reasoning and
 * provider as currently selected), not the startup defaults.
 */
internal data class InfoSnapshot(
    val config: Config,
    val agentVersion: String,
    val buildCommit: String,
    val sessionId: String,
    val cwd: String,
    val mode: String,
    /** The mode's advertised description; blank when the mode has none. */
    val modeDescription: String,
    val sessionModel: String,
    /** The reasoning picker's value, or null when the model exposes no reasoning option. */
    val reasoning: String?,
    val provider: String,
    /**
     * The scratch directory the agent actually trusts: the prepared (verified,
     * symlink-resolved) path of this session, falling back to the configured one
     * when the session has none. The two differ only when a path component is a
     * symlink, in which case the dump must show the path the trust checks use.
     */
    val scratchDir: String,
    /**
     * The inner sandbox's state as `/info` reports it: `active (bubblewrap 0.11.1)`,
     * `disabled (--no-inner-sandbox)` or `unavailable (<cause>)`. Resolved when the reply is
     * assembled, so the answer is never unknown.
     */
    val innerSandbox: String,
    /** The profile identity the process acts under (`default` when no `--profile` was given). */
    val profile: String = DEFAULT_PROFILE_NAME,
    /** The directory the session records are stored in; null when this session persists none. */
    val sessionStoreDir: String? = null,
    /** Text the invocation discarded (everything after the command), empty when none. */
    val discardedText: String = "",
)

/**
 * Renders the `/info` reply as one Markdown block: the effective values only,
 * no provenance and no staleness note - the config is resolved once at startup
 * (documented in the README instead).
 */
internal fun renderInfo(snapshot: InfoSnapshot): String = buildString {
    val config = snapshot.config
    if (snapshot.discardedText.isNotEmpty()) {
        appendLine(discardedTextNote(INFO_COMMAND_NAME, snapshot.discardedText))
        appendLine()
    }
    appendLine("## Agent")
    appendLine("- Version: ${snapshot.agentVersion}")
    appendLine("- Build: ${snapshot.buildCommit}")
    appendLine()
    appendLine("## Session")
    appendLine("- Id: ${snapshot.sessionId}")
    appendLine("- Cwd: ${code(snapshot.cwd)}")
    appendLine("- Mode: ${oneLine(snapshot.mode)}${modeSuffix(snapshot.modeDescription)}")
    appendLine("- Profile: ${oneLine(snapshot.profile)}")
    appendLine()
    appendLine("## Model")
    appendLine("- Base URL: ${oneLine(config.openRouterBaseUrl)}")
    appendLine("- Default model: ${oneLine(config.openRouterModel)}")
    appendLine("- Session model: ${oneLine(snapshot.sessionModel)}")
    appendLine("- Reasoning: ${snapshot.reasoning?.let(::oneLine) ?: "not supported by this model"}")
    appendLine("- Provider: ${oneLine(snapshot.provider)}")
    appendLine()
    appendLine("## Behavior")
    appendLine("- Auto throughput sorting: ${onOff(config.autoThroughputSortingEnabled)}")
    appendLine("- FS proxy: ${onOff(config.fsProxyEnabled)}")
    appendLine("- MCP trust annotations: ${onOff(config.mcpTrustAnnotations)}")
    appendLine("- Bash timeout: ${config.bashTimeoutSeconds}s")
    appendLine("- Inner sandbox: ${oneLine(snapshot.innerSandbox)}")
    appendLine("- Max turn requests: ${config.maxTurnRequests}")
    appendLine("- Web fetch private: ${onOff(config.webFetchAllowPrivate)}")
    appendLine(
        "- AGENTS.md budget: ${config.agentsMdBudget.lines} lines / " +
                formatBytes(config.agentsMdBudget.bytes, exact = true)
    )
    appendLine()
    appendLine("## Paths")
    appendLine("- API key: ${keyFile(config.openRouterApiKeyFile)}")
    appendLine("- Project file: ${projectFile(config.projectConfigFile)}")
    appendLine("- Session store: ${sessionStore(snapshot.sessionStoreDir)}")
    appendLine("- Readable: ${paths(config.readableDirectories)}")
    appendLine("- Writable: ${paths(config.writableDirectories)}")
    appendLine("- Unlisted paths: ${config.unlistedPaths.name.lowercase()}")
    appendLine("- Scratch: ${code(snapshot.scratchDir)}")
    if (config.ignoredDirectories.isNotEmpty()) {
        appendLine()
        appendLine("## Ignored directories")
        appendLine()
        config.ignoredDirectories.forEach { entry ->
            appendLine("- ${code(entry.path)} (${entry.reason.label}) - ${code(entry.source)}")
        }
    }
}.trimEnd()

private fun onOff(enabled: Boolean): String = if (enabled) "on" else "off"

/**
 * Every value is rendered inside a list item, so a line break in a config value
 * or a path would break the block apart. Flattening keeps the dump's structure
 * independent of what a config file contains.
 */
private fun oneLine(value: String): String = value.replace(WHITESPACE, " ")

/** A value rendered as inline code (paths the user may copy). */
private fun code(value: String): String = "`${oneLine(value)}`"

private fun paths(directories: List<String>): String =
    if (directories.isEmpty()) "(none)" else directories.joinToString(", ") { code(it) }

private fun keyFile(path: String?): String = if (path == null) "(unknown)" else "${code(path)} (owner-only)"

/**
 * The project overlay that was applied, or `(none)`. The merged tiers above cannot
 * show provenance by design (the model needs the path, not its origin), so the dump
 * names the file once - "why can this session read `/srv/data`?" stays answerable.
 */
private fun projectFile(path: String?): String = if (path == null) "(none)" else code(path)

/** The session store directory, or `(none)` for a session that persists no records. */
private fun sessionStore(path: String?): String = if (path == null) "(none)" else code(path)

private fun modeSuffix(description: String): String = if (description.isBlank()) "" else " (${oneLine(description)})"
