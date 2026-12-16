package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject

private val RUN_CONFIG_NAME_PROPERTY = required("name", PropType.STRING, "Name of the run configuration")
private val RUN_CONFIG_DESCRIPTION_PROPERTY =
    optional("description", PropType.STRING, "Optional human-readable description of the configuration")
private const val RUN_CONFIG_COMMAND_DESCRIPTION = "Shell command to run once the configuration is executed"
private const val RUN_CONFIG_MUTATING_DESCRIPTION =
    "Mark the configuration as mutating when running it changes durable project state (tracked files, git history, specs, installed releases); commands that only write disposable, gitignored outputs (builds, tests, reports) are not mutating. When true, it is available only in build and bash mode, not in plan mode"
private val RUN_CONFIG_MUTATING_PROPERTY = optional("mutating", PropType.BOOLEAN, RUN_CONFIG_MUTATING_DESCRIPTION)

/** The create tool's schema: `command` is required. */
private fun createRunConfigParameters(): JsonObject = jsonSchema(
    RUN_CONFIG_NAME_PROPERTY,
    required("command", PropType.STRING, RUN_CONFIG_COMMAND_DESCRIPTION),
    RUN_CONFIG_DESCRIPTION_PROPERTY,
    RUN_CONFIG_MUTATING_PROPERTY,
)

/** The update tool's schema: the same properties, but `command` is optional (field-level update). */
private fun updateRunConfigParameters(): JsonObject = jsonSchema(
    RUN_CONFIG_NAME_PROPERTY,
    optional("command", PropType.STRING, RUN_CONFIG_COMMAND_DESCRIPTION),
    RUN_CONFIG_DESCRIPTION_PROPERTY,
    RUN_CONFIG_MUTATING_PROPERTY,
)

private val NO_ARGUMENT_PARAMETERS: JsonObject = jsonSchema()

/**
 * The title of a run-config write call: name first (never truncated), then the
 * optional command and description - the one rendering the create and update
 * tools share.
 */
private fun runConfigWriteTitle(toolName: String, arguments: JsonObject): String? =
    formatRunConfigToolTitle(
        toolName,
        arguments.stringArg("name").orEmpty(),
        arguments.stringArg("command"),
        arguments.stringArg("description"),
    )

/**
 * Runs a run-config mutation and converts its failure into an error
 * [ToolResult] (the exception message is the user-facing text), the shared
 * boundary of the three write tools: a decode failure carries its own text, a
 * [RunConfigException] falls back to [defaultMessage].
 */
private inline fun runConfigResult(defaultMessage: String, action: () -> ToolResult): ToolResult =
    try {
        action()
    } catch (e: InvalidToolArguments) {
        ToolResult(e.message, isError = true)
    } catch (e: RunConfigException) {
        ToolResult(e.message ?: defaultMessage, isError = true)
    }

/**
 * Lists the run configurations defined in `.ddr-acp-agent/run.json`. Read-only and
 * available in every mode.
 */
internal class ListRunConfigsTool internal constructor(private val cwd: String) : AgentTool {
    override val name = "list_run_configs"
    override val description =
        "List the run configurations defined in .ddr-acp-agent/run.json in the project working directory."
    override val kind = ToolKind.EXECUTE
    override val mutating = false
    override val parameters: JsonObject = NO_ARGUMENT_PARAMETERS

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        val configs = loadRunConfigs(cwd)
        if (configs.isEmpty()) return ToolResult("No run configurations defined in $RUN_CONFIG_FILE")
        val listing = configs.joinToString("\n") { config ->
            buildString {
                append(config.name)
                if (config.description != null) append(" - ${config.description}")
                if (config.mutating) append(" [").append(RUN_CONFIG_MUTATING_NOTE).append("]")
                append("\n")
                append("  command: ").append(config.command)
            }
        }
        return ToolResult(listing)
    }
}

/**
 * Creates a run configuration in `.ddr-acp-agent/run.json`. Mutating, build/bash only.
 */
internal class CreateRunConfigTool internal constructor(private val cwd: String) : AgentTool {
    override val name = "create_run_config"
    override val description =
        "Create a run configuration in .ddr-acp-agent/run.json in the project working directory. The name must not exist yet."
    override val kind = ToolKind.EXECUTE
    override val mutating = true
    override fun title(arguments: JsonObject): String? = runConfigWriteTitle(name, arguments)

    override val parameters: JsonObject = createRunConfigParameters()

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
        runConfigResult("Could not create run configuration") {
            val name = arguments.requiredString("name")
            val command = arguments.optionalString("command")
            val description = arguments.optionalString("description")?.takeIf { it.isNotBlank() }
            val mutating = arguments.optionalBoolean("mutating") ?: false
            val config = createRunConfig(cwd, name, command, description, mutating)
            ToolResult("Created run configuration \"${config.name}\": ${config.command}")
        }
}

/**
 * Field-level updates a run configuration in `.ddr-acp-agent/run.json`. `command` is
 * never cleared; an omitted field stays unchanged, an empty-string
 * `description` clears it. Build/bash only.
 */
internal class UpdateRunConfigTool internal constructor(private val cwd: String) : AgentTool {
    override val name = "update_run_config"
    override val description =
        "Update a run configuration in .ddr-acp-agent/run.json in the project working directory. Provide only the fields to change; " +
                "the command can never be cleared."
    override val kind = ToolKind.EXECUTE
    override val mutating = true
    override fun title(arguments: JsonObject): String? = runConfigWriteTitle(name, arguments)

    override val parameters: JsonObject = updateRunConfigParameters()

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
        runConfigResult("Could not update run configuration") {
            val name = arguments.requiredString("name")
            val command = arguments.optionalString("command")
            val description = arguments.optionalString("description")
            val mutating = arguments.optionalBoolean("mutating")
            val config = updateRunConfig(cwd, name, command, description, mutating)
            val output = buildString {
                append("Updated run configuration \"").append(config.name).append("\": ")
                append(config.command)
                if (config.description != null) append(" (").append(config.description).append(")")
            }
            ToolResult(output)
        }
}

/**
 * Deletes a run configuration from `.ddr-acp-agent/run.json`. Build/bash only.
 */
internal class DeleteRunConfigTool internal constructor(private val cwd: String) : AgentTool {
    override val name = "delete_run_config"
    override val description =
        "Delete a run configuration from .ddr-acp-agent/run.json in the project working directory."
    override val kind = ToolKind.EXECUTE
    override val mutating = true
    override fun title(arguments: JsonObject): String? =
        formatRunConfigToolTitle(name, arguments.stringArg("name").orEmpty(), null, null)

    override val parameters: JsonObject = jsonSchema(
        required("name", PropType.STRING, "Name of the run configuration to delete"),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
        runConfigResult("Could not delete run configuration") {
            val config = deleteRunConfig(cwd, arguments.requiredString("name"))
            val output = buildString {
                append("Deleted run configuration \"").append(config.name).append("\"")
                if (config.command.isNotBlank()) append(": ").append(config.command)
            }
            ToolResult(output)
        }
}
