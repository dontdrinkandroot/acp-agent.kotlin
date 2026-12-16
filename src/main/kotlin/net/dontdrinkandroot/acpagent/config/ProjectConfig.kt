package net.dontdrinkandroot.acpagent.config

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import net.dontdrinkandroot.acpagent.config.Config.Companion.directoryWarnings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** The project-local config directory, shared with `.ddr-acp-agent/run.json` (issue #85). */
internal const val PROJECT_CONFIG_DIR: String = ".ddr-acp-agent"

/** The project-local configuration overlay. */
internal const val PROJECT_CONFIG_FILE: String = "config.json"

/** The overlay's cwd-relative path. */
internal const val PROJECT_CONFIG_RELATIVE_PATH: String = "$PROJECT_CONFIG_DIR/$PROJECT_CONFIG_FILE"

/**
 * The root key naming the file's JSON Schema for the editor's benefit - the one key that carries
 * no configuration. It has to be *inside* the file because the overlay is strict: without it the
 * user would configure the schema mapping by hand on every machine, and the published schema
 * could not point at itself. See `schemas/project-config.schema.json`.
 */
internal const val SCHEMA_DIRECTIVE: String = "\$schema"

/**
 * The project-local overlay (issue #85): `<cwd>/.ddr-acp-agent/config.json` adds project-specific
 * directories on top of the selected base configuration, so a repository that legitimately
 * needs one extra directory next to its checkout does not have to widen the global lists for
 * every project - and it pins the one project datum the AGENTS.md budget tool needs.
 *
 * The file carries a `permissions` group and the `tools.agentsMdBudget` group, in the identical
 * shape as `config.json`, plus the `$schema` editor directive it ignores, and is therefore parsed
 * strictly at every level: unlike [ConfigFile.parse], an unknown key fails loudly instead of being
 * ignored. The reasoning is the inverse of the global file's leniency - a newer *global* file must
 * not kill an older agent that simply does not use the new setting yet, while this file's job is
 * to widen (or narrow) trust and to set one budget, and an ignored key would silently fail to do
 * exactly that. A key this parser does not know is a mistake, never a stray extra.
 *
 * Values reuse the global parser's rules ([pathListValue], [parseUnlistedPaths], [intValue]),
 * so a permission path or a budget field means the same thing in both files; the filesystem
 * root is refused in both.
 */
internal data class ProjectConfig(
    val permissions: ConfigFile.Permissions = ConfigFile.Permissions(),
    /** Null when the file carries no budget group; fields stay nullable so they inherit. */
    val agentsMdBudget: ConfigFile.Tools.AgentsMdBudget? = null,
)

/** The overlay as read: the file it came from plus its parsed content. */
internal data class ProjectConfigSource(
    /** The file the overlay was read from - the only place that names it. */
    val file: Path,
    val config: ProjectConfig,
)

/**
 * Parses the overlay's text. Errors carry the JSON path only, like [ConfigFile.parse];
 * [readProjectConfig] prefixes the file so the user sees both.
 *
 * The result keeps [ConfigFile.Permissions]' and the budget group's nullability: an absent key
 * means "keep the base value", which is what [mergePermissionTiers] and
 * [AgentsMdBudget.overriddenBy] need.
 */
internal fun parseProjectConfig(text: String): ProjectConfig {
    val root = try {
        Json.parseToJsonElement(text)
    } catch (e: SerializationException) {
        throw IllegalArgumentException("not valid JSON: ${e.message}", e)
    }
    val rootObject = root as? JsonObject
        ?: throw IllegalArgumentException("top level must be a JSON object")
    rootObject.requireEditorDirective()
    rootObject.keys.forEach { key ->
        if (key == "permissions" || key == "tools" || key == SCHEMA_DIRECTIVE) return@forEach
        // A key of the global file this overlay deliberately does not carry: name the place it
        // belongs instead of calling it unknown, so a copied-over config block leads the user to
        // the right file.
        if (key in GLOBAL_ONLY_ROOT_KEYS) {
            throw IllegalArgumentException(
                "'$key' cannot be set in a project file: only permissions.* and tools.agentsMdBudget " +
                        "are project-overridable (configure '$key' in ${Config.CONFIG_FILE_NAME})"
            )
        }
        throw IllegalArgumentException(
            "unknown key '$key': a project file may only carry a permissions group, a " +
                    "tools.agentsMdBudget group and the $SCHEMA_DIRECTIVE directive"
        )
    }
    return ProjectConfig(
        permissions = rootObject.parseProjectPermissions(),
        agentsMdBudget = rootObject.parseProjectAgentsMdBudget(),
    )
}

/**
 * Reads the `$schema` directive for its type only: a non-string is a mistake like any other
 * wrong type, while the value itself is the editor's business and never reaches [ProjectConfig].
 */
internal fun JsonObject.requireEditorDirective() {
    stringValue(path = "", key = SCHEMA_DIRECTIVE)
}

private fun JsonObject.parseProjectPermissions(): ConfigFile.Permissions {
    val permissions = group("permissions") ?: return ConfigFile.Permissions()
    permissions.keys.forEach { key ->
        if (key !in PROJECT_PERMISSION_KEYS) {
            throw IllegalArgumentException(
                "unknown key 'permissions.$key': only ${PROJECT_PERMISSION_KEYS.joinToString(", ")} " +
                        "can be set in a project file"
            )
        }
    }
    return ConfigFile.Permissions(
        readableDirectories = permissions.pathListValue("permissions", "readableDirectories"),
        writableDirectories = permissions.pathListValue("permissions", "writableDirectories"),
        unlistedPaths = permissions.stringValue("permissions", "unlistedPaths")
            ?.let { value -> parseUnlistedPaths("permissions.unlistedPaths", value) },
    )
}

private fun JsonObject.parseProjectAgentsMdBudget(): ConfigFile.Tools.AgentsMdBudget? {
    val tools = group("tools") ?: return null
    tools.keys.forEach { key ->
        if (key != "agentsMdBudget") {
            throw IllegalArgumentException(
                "'tools.$key' cannot be set in a project file: only tools.agentsMdBudget is " +
                        "project-overridable (configure 'tools' in ${Config.CONFIG_FILE_NAME})"
            )
        }
    }
    val budget = tools.group("agentsMdBudget") ?: return null
    budget.keys.forEach { key ->
        if (key !in PROJECT_AGENTS_MD_BUDGET_KEYS) {
            throw IllegalArgumentException(
                "unknown key 'tools.agentsMdBudget.$key': only " +
                        "${PROJECT_AGENTS_MD_BUDGET_KEYS.joinToString(", ")} can be set in a project file"
            )
        }
    }
    return ConfigFile.Tools.AgentsMdBudget(
        lines = budget.intValue("tools.agentsMdBudget", "lines", ConfigFile.AGENTS_MD_BUDGET_RANGE),
        kib = budget.intValue("tools.agentsMdBudget", "kib", ConfigFile.AGENTS_MD_BUDGET_RANGE),
    )
}

/**
 * The keys of the global file's root that a project file may not shadow (`tools` is partial).
 * Internal so the schema gate pins them against `schemas/project-config.schema.json`.
 */
internal val GLOBAL_ONLY_ROOT_KEYS: Set<String> =
    setOf("openRouter", "mcp", "scratchDir", "sandbox")

/** The keys the overlay may carry inside its `permissions` group. */
internal val PROJECT_PERMISSION_KEYS: Set<String> =
    setOf("readableDirectories", "writableDirectories", "unlistedPaths")

/** The keys the overlay may carry inside its `tools.agentsMdBudget` group. */
internal val PROJECT_AGENTS_MD_BUDGET_KEYS: Set<String> = setOf("lines", "kib")

/**
 * Reads the overlay from the project directory. A missing file means "no change"
 * (`null`); everything else fails loudly (unreadable file, wrong type, unknown key, a
 * relative path, a named directory that is not there).
 *
 * The directory check is deliberately stricter than [Config.directoryWarnings]: the
 * overlay is checked in with the repository, so a path it names is a claim about *this*
 * checkout - a missing one is a broken file, not a mount another machine lacks. It runs
 * after the parse (the value rules) and needs the filesystem, which is why it lives here
 * and not in the pure parser.
 */
internal fun readProjectConfig(cwd: Path): ProjectConfigSource? {
    val file = cwd.resolve(PROJECT_CONFIG_DIR).resolve(PROJECT_CONFIG_FILE)
    if (!Files.exists(file)) return null
    require(Files.isRegularFile(file)) { "project file '$file' is not a regular file" }
    val text = runCatching { File(file.toString()).readText() }
        .getOrElse { failure ->
            throw IllegalArgumentException("project file '$file' cannot be read: ${failure.message}", failure)
        }
    val config = try {
        parseProjectConfig(text).also { requireExistingDirectories(it.permissions) }
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("project file '$file': ${e.message}", e)
    }
    return ProjectConfigSource(file = file, config = config)
}

/** A named directory must exist: this file is part of the checkout, not the user's laptop. */
private fun requireExistingDirectories(permissions: ConfigFile.Permissions) {
    fun requireDirectories(label: String, directories: List<String>?) {
        directories.orEmpty().forEach { directory ->
            if (!Files.isDirectory(Path.of(directory))) {
                throw IllegalArgumentException("$label: '$directory' does not exist or is not a directory")
            }
        }
    }
    requireDirectories("permissions.readableDirectories", permissions.readableDirectories)
    requireDirectories("permissions.writableDirectories", permissions.writableDirectories)
}
