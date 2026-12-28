package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject

internal const val ARGS_PLACEHOLDER = "[args]"

/**
 * Runs a run configuration defined in `.ddr-acp-agent/run.json` in the session working
 * directory. The configuration command is executed via the shell; the model's
 * `args` array is delivered to the command as positional parameters (one
 * element = one argument, never shell-interpreted) at the command's `[args]`
 * slot - issue #4's injection channel is closed structurally. A configuration
 * marked `mutating` is refused in plan mode as disabled there, like a
 * mutating tool; it runs prompt-free in build and bash mode. The run-config
 * storage layer lives in `RunConfigStore.kt`.
 */
public class RunTool internal constructor(private val cwd: String) : AgentTool {
    override val name = "run"
    override val description = "Run a named run configuration in the project working directory. " +
            "Pass optional arguments via 'args' (an array of strings); they are passed to the " +
            "configuration command as positional parameters at its $ARGS_PLACEHOLDER slot."

    override val kind = ToolKind.EXECUTE
    override val mutating = false
    override val isCommandTool = true
    override fun title(arguments: JsonObject): String? =
        formatRunToolTitle(arguments.stringArg("config"), arguments.stringListArg("args"))

    override val parameters: JsonObject = jsonSchema(
        required("config", PropType.STRING, "Name of the run configuration to execute"),
        optional(
            "args",
            PropType.ARRAY,
            "Optional arguments passed to the configuration command as positional parameters " +
                    "(one element = one argument, never shell-interpreted); the command's $ARGS_PLACEHOLDER slot receives them.",
            items = jsonSchemaProperty(PropType.STRING),
        ),
    )

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = toolCall {
        val configName = arguments.requiredString("config")
        arguments.rejectNull("args", "an array of strings")
        val args = if (arguments["args"] == null) {
            emptyList()
        } else {
            arguments.stringListArg("args")
                ?: throw InvalidToolArguments(arguments.argError("args", "an array of strings"))
        }
        val configs = loadRunConfigs(cwd)
        val config = configs.firstOrNull { it.name == configName }
            ?: return@toolCall ToolResult(
                "Unknown run configuration \"$configName\". Available configurations: " +
                        configs.joinToString(", ") { it.name },
                true,
            )
        if (config.mutating && context.mode == MODE_PLAN) {
            return@toolCall ToolResult(mutatingConfigDisabledMessage(config), true)
        }
        if (args.isNotEmpty() && !config.command.contains(ARGS_PLACEHOLDER)) {
            return@toolCall ToolResult("Run configuration \"$configName\" does not accept arguments", true)
        }
        // Every occurrence is substituted so multi-slot commands do not leak a
        // literal "[args]" into the shell; the slot becomes a quoted "$@" so the
        // shell expands it to the positional parameters without word-splitting
        // them (unquoted "$@" would split elements containing whitespace).
        val resolvedCommand = config.command.replace(ARGS_PLACEHOLDER, "\"\$@\"")
        runShellCommand(resolvedCommand, context, "Run configuration failed", args)
    }
}

private fun mutatingConfigDisabledMessage(config: RunConfig): String {
    val modes = BUILD_AND_BASH_MODES.joinToString(", ") { it.value }
    return "Error: run configuration \"${config.name}\" is mutating and disabled in plan mode " +
            "(it is only available in: $modes) and was not executed. Do not attempt it again in plan mode; " +
            "ask the user to switch to build or bash mode to run it."
}
