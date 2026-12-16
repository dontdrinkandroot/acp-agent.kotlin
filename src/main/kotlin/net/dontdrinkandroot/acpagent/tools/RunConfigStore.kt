package net.dontdrinkandroot.acpagent.tools

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.config.PROJECT_CONFIG_DIR
import java.nio.file.Path as NioPath

private val logger = KotlinLogging.logger {}

private val runConfigJson = Json {
    ignoreUnknownKeys = true
    prettyPrint = true
}

/** The project config directory, shared with the project permission overlay (issue #85). */
internal const val RUN_CONFIG_DIR: String = PROJECT_CONFIG_DIR
internal const val RUN_CONFIG_FILE: String = "run.json"

/** The model-visible note marking a `mutating` configuration as plan-unavailable. */
internal const val RUN_CONFIG_MUTATING_NOTE: String = "mutating: available only in build and bash mode"

/**
 * A single run configuration from `.ddr-acp-agent/run.json` in the session working
 * directory.
 */
internal data class RunConfig(
    val name: String,
    val command: String,
    val description: String?,
    val mutating: Boolean = false,
)

/**
 * Raised by the run-config mutation helpers when an operation cannot be
 * performed; the message is the user-facing tool result text.
 */
internal class RunConfigException(message: String) : Exception(message)

internal fun runConfigTarget(cwd: String): String = "$cwd/$RUN_CONFIG_DIR/$RUN_CONFIG_FILE"

/**
 * Loads the run configurations from `.ddr-acp-agent/run.json` directly from the session
 * working directory (never via the client fs proxy). Returns an empty list
 * when the file does not exist or does not parse; read errors are logged and
 * never fail the turn. Concurrent writers (several sessions on one cwd) are
 * last-writer-wins; writes are atomic per file.
 */
internal fun loadRunConfigs(cwd: String): List<RunConfig> {
    val root = try {
        loadRunConfigRoot(cwd)
    } catch (e: RunConfigException) {
        logger.warn(e) { "Failed to load run configurations: ${runConfigTarget(cwd)}" }
        return emptyList()
    }
    return parseRunConfigsFromRoot(root)
}

/**
 * Reads the raw `.ddr-acp-agent/run.json` root object. Returns null when the file does
 * not exist; throws [RunConfigException] when it does exist but does not
 * parse.
 */
internal fun loadRunConfigRoot(cwd: String): JsonObject? {
    val target = runConfigTarget(cwd)
    val fs = SystemFileSystem
    if (!fs.exists(Path(target))) return null
    return try {
        val text = fs.source(Path(target)).buffered().use { it.readString() }
        parseRunConfigRoot(text)
    } catch (e: Exception) {
        throw RunConfigException("Could not parse $target; refusing to modify an unparseable file")
    }
}

internal fun parseRunConfigRoot(text: String): JsonObject = runConfigJson.parseToJsonElement(text).jsonObject

internal fun parseRunConfigsFromRoot(root: JsonObject?): List<RunConfig> =
    root?.mapNotNull { (name, value) ->
        if (value !is JsonObject) return@mapNotNull null
        val command = value.stringArg("command")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val description = value.stringArg("description")?.takeIf { it.isNotBlank() }
        RunConfig(name, command, description, parseMutatingFlag(value["mutating"]))
    } ?: emptyList()

/**
 * Fail-closed reading of the optional `mutating` flag: only an absent value or
 * a literal JSON `false` means non-mutating; `true` and any other present
 * value count as mutating so a malformed flag cannot re-open plan mode.
 */
private fun parseMutatingFlag(value: JsonElement?): Boolean = when {
    value == null -> false
    value is JsonPrimitive && !value.isString && value.content == "false" -> false
    else -> true
}

internal fun createRunConfig(
    cwd: String,
    name: String,
    command: String?,
    description: String?,
    mutating: Boolean = false,
): RunConfig {
    val trimmedName = requireRunConfigName(name)
    val trimmedCommand = command?.trim().orEmpty()
    if (trimmedCommand.isBlank()) throw RunConfigException("Run configuration \"$trimmedName\" requires a command")
    val root = loadRunConfigRoot(cwd)
    if (root?.containsKey(trimmedName) == true) {
        throw RunConfigException("Run configuration \"$trimmedName\" already exists")
    }
    val newRoot = buildJsonObject {
        root?.forEach { (key, value) -> put(key, value) }
        put(trimmedName, runConfigEntryJson(trimmedCommand, description, mutating))
    }
    writeRunConfigRoot(cwd, newRoot)
    val normalizedDescription = description?.takeIf { it.isNotBlank() }
    return RunConfig(trimmedName, trimmedCommand, normalizedDescription, mutating)
}

internal fun updateRunConfig(
    cwd: String,
    name: String,
    command: String?,
    description: String?,
    mutating: Boolean? = null,
): RunConfig {
    val trimmedName = requireRunConfigName(name)
    if (command == null && description == null && mutating == null) {
        throw RunConfigException("Nothing to update for run configuration \"$trimmedName\"")
    }
    val root = loadRunConfigRoot(cwd)
        ?: throw RunConfigException("Could not update \"$trimmedName\": no run configurations are defined")
    val existing = root[trimmedName] as? JsonObject
        ?: throw RunConfigException("Unknown run configuration \"$trimmedName\"")
    val existingCommand = existing.stringArg("command").orEmpty()
    if (command != null && command.isBlank()) {
        throw RunConfigException("Run configuration \"$trimmedName\" cannot have a blank command")
    }
    if (command == null && existingCommand.isBlank()) {
        throw RunConfigException("Run configuration \"$trimmedName\" has no command to keep")
    }
    val effectiveCommand = command?.trim() ?: existingCommand
    val entry = buildJsonObject {
        existing.forEach { (key, value) ->
            if (key != "command" && key != "description" && key != "mutating") put(key, value)
        }
        put("command", JsonPrimitive(effectiveCommand))
        when {
            description == null -> existing["description"]?.let { put("description", it) }
            description.isBlank() -> Unit
            else -> put("description", JsonPrimitive(description.trim()))
        }
        when (mutating) {
            null -> existing["mutating"]?.let { put("mutating", it) }
            true -> put("mutating", JsonPrimitive(true))
            false -> Unit
        }
    }
    val newRoot = buildJsonObject {
        root.forEach { (key, value) -> if (key == trimmedName) put(key, entry) else put(key, value) }
    }
    writeRunConfigRoot(cwd, newRoot)
    return RunConfig(
        name = trimmedName,
        command = effectiveCommand,
        description = entry.stringArg("description")?.takeIf { it.isNotBlank() },
        mutating = mutating ?: parseMutatingFlag(existing["mutating"]),
    )
}

internal fun deleteRunConfig(cwd: String, name: String): RunConfig {
    val trimmedName = requireRunConfigName(name)
    val root = loadRunConfigRoot(cwd)
        ?: throw RunConfigException("Could not delete \"$trimmedName\": no run configs are defined")
    val removed = root[trimmedName] as? JsonObject
        ?: throw RunConfigException("Unknown run configuration \"$trimmedName\"")
    val command = removed.stringArg("command").orEmpty()
    val description = removed.stringArg("description")?.takeIf { it.isNotBlank() }
    val newRoot = buildJsonObject {
        root.forEach { (key, value) -> if (key != trimmedName) put(key, value) }
    }
    writeRunConfigRoot(cwd, newRoot)
    return RunConfig(trimmedName, command, description, parseMutatingFlag(removed["mutating"]))
}

private fun runConfigEntryJson(command: String, description: String?, mutating: Boolean): JsonObject = buildJsonObject {
    put("command", JsonPrimitive(command))
    if (!description.isNullOrBlank()) put("description", JsonPrimitive(description.trim()))
    if (mutating) put("mutating", JsonPrimitive(true))
}

/**
 * The trimmed configuration name, refusing a blank one - the shared guard of
 * all three mutations, so an unnamed entry never reaches the file.
 */
private fun requireRunConfigName(name: String): String {
    val trimmed = name.trim()
    if (trimmed.isBlank()) throw RunConfigException("Run configuration name must not be blank")
    return trimmed
}

private fun writeRunConfigRoot(cwd: String, root: JsonObject) =
    writeAtomically(
        NioPath.of(runConfigTarget(cwd)),
        runConfigJson.encodeToString(JsonObject.serializer(), root)
    )
