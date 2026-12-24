package net.dontdrinkandroot.acpagent.config

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/**
 * The agent's resolved configuration (issue #50): built-in defaults overridden
 * by the selected `config.json`. The configuration is **file-only** - no
 * environment variable selects a value or the file (issue #84); `--profile
 * <name>` is the only startup input. The value is immutable and resolved once at
 * startup ([load]); there is no live reload.
 *
 * A session layers its project's overlay on top ([withProjectOverlay], issue #97):
 * the process instance stays the process-wide configuration, and the session runs
 * on the derived copy. The project overlay is deliberately *not* read at startup -
 * the launch directory belongs to the client, not to the project.
 *
 * The instance is safe to log: [openRouterApiKey] is a [Secret], so the
 * generated `toString()` (and every other implicit rendering) prints `***`
 * instead of the key (issue #78).
 */
public data class Config(
    val openRouterApiKey: Secret,
    val openRouterModel: String,
    val openRouterBaseUrl: String,
    val autoThroughputSortingEnabled: Boolean = true,
    val fsProxyEnabled: Boolean = true,
    val mcpTrustAnnotations: Boolean = true,
    val bashTimeoutSeconds: Int = 600,
    val maxTurnRequests: Int = 100,
    val webFetchAllowPrivate: Boolean = false,
    /**
     * Absolute paths the read-only path tools (`read_file`, `list_dir`, `glob`,
     * `grep`) may access without a permission prompt even though they lie
     * outside the session cwd (`permissions.readableDirectories`, unioned with
     * the project overlay's entries - see [mergePermissionTiers]).
     */
    val readableDirectories: List<String> = emptyList(),
    /**
     * Absolute paths the mutating path tools (`write_file`, `edit_file`,
     * `move_*`, `delete_*`) may access without a permission prompt
     * (`permissions.writableDirectories`, unioned with the project overlay's
     * entries). Writable implies readable.
     */
    val writableDirectories: List<String> = emptyList(),
    /**
     * Treatment of paths in neither list nor the cwd (`permissions.unlistedPaths`):
     * the project overlay replaces the base value outright, in either direction.
     */
    val unlistedPaths: UnlistedPaths = UnlistedPaths.PROMPT,
    /**
     * The agent's own scratch directory (default `/tmp/ddr-acp-agent`):
     * read-trusted like [readableDirectories], so the non-mutating path tools
     * run there without a permission prompt in every mode. Deliberately *not*
     * part of [readableDirectories] - that list is the user-configured one; the
     * two are merged only where the trust roots are consumed (see the
     * `PermissionPolicy` assembly in `AgentSessionImpl`).
     *
     * This is the *configured* value. Session assembly prepares it (creates +
     * verifies it) and passes the resulting real path separately, so this field
     * never becomes a trust root unverified.
     */
    val scratchDir: String = DEFAULT_SCRATCH_DIR,
    /**
     * The file the API key was resolved from - the *path*, never the key
     * (issue #78). `/info` names it so "which key file is this agent using?"
     * is answerable without inspecting the process environment.
     *
     * Declared last so the existing positional construction order stays put;
     * [load] always sets it, the default serves direct construction in tests.
     */
    val openRouterApiKeyFile: String? = null,
    /**
     * The session's project-local overlay that was applied - the *path*, or null
     * when the session's directory has none (issue #85). Set by
     * [withProjectOverlay], so it names the file the *session* was granted, never
     * a file the launch directory happened to carry. `/info` names it so a project
     * grant can be told apart from a global one without annotating the tiers the
     * model sees.
     */
    val projectConfigFile: String? = null,
    /**
     * The effective AGENTS.md budget (`tools.agentsMdBudget`), layered defaults -> base file
     * -> project overlay. It gates nothing: `check_agents_md_budget` reports against it.
     * Appended after [projectConfigFile] for the same positional-order reason as
     * [openRouterApiKeyFile]; [load] always sets it.
     */
    val agentsMdBudget: AgentsMdBudget = AgentsMdBudget(),
    /**
     * The effective `sandbox.mountCaches` switch. It governs whether host caches appear
     * *inside a sandbox* - the container's mounts and the command view's cache mounts alike -
     * not which sandbox is composed. `false` therefore means no cross-command cache reuse in
     * host mode either. `Config.load` always sets it.
     */
    val mountCaches: Boolean = true,
    /**
     * Configured readable/writable directory entries that were warned about and ignored
     * because they do not exist or are not a directory. Kept apart from the effective
     * tiers so `/info` can report why a grant is not active; policy and prompt only ever
     * see the effective lists. Base entries carry the global config file as source,
     * overlay entries the project config file.
     */
    val ignoredDirectories: List<IgnoredDirectory> = emptyList(),
) {

    /**
     * The effective configuration of one session: this process configuration with the
     * project overlay of [cwd] layered on top ([PROJECT_CONFIG_RELATIVE_PATH]).
     *
     * A missing overlay means "no change" and returns this instance; a broken or
     * unusable one throws [IllegalArgumentException] naming the file, which fails the
     * session that asked for it - a checkout's grant file must never be half applied,
     * and must never take the whole agent down either (other projects share it).
     *
     * A directory entry in the overlay that does not exist or is not a directory is
     * warned about via [warnings] and dropped from the effective tiers: it never
     * becomes a trust root and never reaches the prompt. The warning fires on every
     * session that resolves the overlay, because the overlay is resolved per session.
     *
     * The result is resolved once per session and immutable: its tiers are part of
     * the cached prompt prefix, so an overlay edit applies to the **next** session,
     * the same cadence `AGENTS.md` has.
     */
    public fun withProjectOverlay(cwd: Path, warnings: (String) -> Unit = {}): Config {
        val overlay = readProjectConfig(cwd) ?: return this
        val source = overlay.file.toString()
        val permissions = overlay.config.permissions
        val (overlayReadable, ignoredReadable) =
            filterUsableDirectories(permissions.readableDirectories, source)
        val (overlayWritable, ignoredWritable) =
            filterUsableDirectories(permissions.writableDirectories, source)
        val filteredPermissions = permissions.copy(
            readableDirectories = overlayReadable,
            writableDirectories = overlayWritable,
        )
        val tiers = mergePermissionTiers(
            PermissionTiers(readableDirectories, writableDirectories, unlistedPaths),
            filteredPermissions,
        )
        val ignored = ignoredReadable + ignoredWritable
        ignored.forEach { warnings(ignoredDirectoryMessage(it)) }
        return copy(
            readableDirectories = tiers.readableDirectories,
            writableDirectories = tiers.writableDirectories,
            unlistedPaths = tiers.unlistedPaths,
            agentsMdBudget = agentsMdBudget.overriddenBy(overlay.config.agentsMdBudget),
            projectConfigFile = source,
            ignoredDirectories = ignoredDirectories + ignored,
        )
    }

    public companion object {
        private const val DEFAULT_MODEL = "openrouter/auto"
        private const val DEFAULT_BASE_URL = "https://openrouter.ai/api/v1"
        private const val DEFAULT_BASH_TIMEOUT_SECONDS = 600
        private const val DEFAULT_MAX_TURN_REQUESTS = 100

        /** Default scratch directory: a literal, so the documented path is stable. */
        internal const val DEFAULT_SCRATCH_DIR = "/tmp/ddr-acp-agent"

        /** Directory name below `$XDG_CONFIG_HOME` holding `config.json` and the default key file. */
        public const val APP_CONFIG_DIR: String = "ddr-acp-agent"

        public const val CONFIG_FILE_NAME: String = "config.json"

        public const val DEFAULT_API_KEY_FILE_NAME: String = "openrouter.key"

        /**
         * Resolves the **process-wide** configuration from the built-in defaults and
         * the selected `config.json`.
         *
         * The config file is `$XDG_CONFIG_HOME/ddr-acp-agent/config.json`
         * (fallback `~/.config`). [profile] selects `<profile>.json` *inside that
         * directory* (see [profileFileName]), so the name resolves the same way on
         * the host and inside the docker container. An absent default file means
         * "all defaults"; a selected profile must exist.
         *
         * The project overlay is deliberately **not** read here: it belongs to a
         * project, and the process directory is not one - a client may launch the
         * agent anywhere (JetBrains does, inside its cache directory). Each session
         * layers its own overlay on top ([withProjectOverlay]), so today's grants
         * come from the project the client named, whatever the launch directory
         * holds.
         *
         * Only `XDG_CONFIG_HOME` is read from [env] - the agent's settings are
         * file-only, and a `DDR_ACP_AGENT_*` variable is deliberately inert
         * (issue #84).
         *
         * [warnings] receives non-fatal findings (a configured directory that does
         * not exist or is not a directory, which is ignored and reported in `/info`);
         * they never fail the startup.
         */
        public fun load(
            env: Map<String, String> = platformEnv(),
            home: Path = Path.of(System.getProperty("user.home")),
            profile: String? = null,
            warnings: (String) -> Unit = {},
        ): Config {
            val sources = readBaseConfigSources(env, home, profile?.let { profileFileName(it) })
            val configFile = sources.configFile?.toString() ?: CONFIG_FILE_NAME
            val basePermissions = sources.base.permissions
            val (readable, ignoredReadable) =
                filterUsableDirectories(basePermissions?.readableDirectories, configFile)
            val (writable, ignoredWritable) =
                filterUsableDirectories(basePermissions?.writableDirectories, configFile)
            // No overlay here: the process configuration is what every session starts from.
            val tiers = PermissionTiers(
                readable,
                writable,
                basePermissions?.unlistedPaths ?: UnlistedPaths.PROMPT,
            )
            val ignored = ignoredReadable + ignoredWritable
            ignored.forEach { warnings(ignoredDirectoryMessage(it)) }
            val apiKey = resolveApiKey(sources.base.openRouter?.apiKeyFile, sources.configDir)

            return Config(
                openRouterApiKey = apiKey.secret,
                openRouterModel = sources.base.openRouter?.defaultModel ?: DEFAULT_MODEL,
                openRouterBaseUrl = sources.base.openRouter?.baseUrl ?: DEFAULT_BASE_URL,
                autoThroughputSortingEnabled = sources.base.openRouter?.autoThroughputSorting ?: true,
                fsProxyEnabled = sources.base.tools?.fsProxy ?: true,
                mcpTrustAnnotations = sources.base.mcp?.trustAnnotations ?: true,
                bashTimeoutSeconds = sources.base.tools?.bash?.timeoutSeconds ?: DEFAULT_BASH_TIMEOUT_SECONDS,
                maxTurnRequests = sources.base.tools?.maxTurnRequests ?: DEFAULT_MAX_TURN_REQUESTS,
                webFetchAllowPrivate = sources.base.tools?.webFetch?.allowPrivate ?: false,
                readableDirectories = tiers.readableDirectories,
                writableDirectories = tiers.writableDirectories,
                unlistedPaths = tiers.unlistedPaths,
                scratchDir = sources.base.scratchDir ?: DEFAULT_SCRATCH_DIR,
                agentsMdBudget = AgentsMdBudget().overriddenBy(sources.base.tools?.agentsMdBudget),
                openRouterApiKeyFile = apiKey.path.toString(),
                mountCaches = sources.base.sandbox?.mountCaches ?: true,
                ignoredDirectories = ignored,
            )
        }

        /**
         * The config directory: `$XDG_CONFIG_HOME/ddr-acp-agent`, or
         * `~/.config/ddr-acp-agent` when `XDG_CONFIG_HOME` is unset or blank.
         */
        internal fun configDir(env: Map<String, String>, home: Path): Path {
            val xdgConfigHome = env["XDG_CONFIG_HOME"]
            val root = if (xdgConfigHome.isNullOrBlank()) home.resolve(".config") else Path.of(xdgConfigHome)
            return root.resolve(APP_CONFIG_DIR)
        }

        /**
         * Reads and parses the config file. [configuredName] is a *file name inside
         * the config directory* (already resolved from a profile), so the same name
         * resolves to the same file wherever that directory lives (a host path would
         * be meaningless inside the docker container). A selected file must exist;
         * the default one may be absent. Parse and validation errors name the file
         * and the JSON path.
         */
        internal fun readConfigFile(configuredName: String?, configDir: Path): ConfigFile {
            val name = configuredName?.trim()?.takeUnless { it.isEmpty() }
            val path = if (name != null) {
                requireConfigFileName(name)
                configDir.resolve(name)
            } else {
                configDir.resolve(CONFIG_FILE_NAME)
            }
            if (name == null && !Files.exists(path)) return ConfigFile()
            require(Files.isRegularFile(path)) { "config file '$path' is not a regular file" }
            val text = runCatching { File(path.toString()).readText() }
                .getOrElse { failure ->
                    throw IllegalArgumentException("config file '$path' cannot be read: ${failure.message}", failure)
                }
            return try {
                ConfigFile.parse(text)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("config file '$path': ${e.message}", e)
            }
        }

        /**
         * A config file name must be a bare file name: no directory part, no
         * traversal. The file always lives in the config directory, so the name
         * means the same thing on the host and inside the docker container.
         */
        private fun requireConfigFileName(name: String) {
            require(!name.contains('/')) {
                "a config file name must be a bare name inside the config directory, not a path, got '$name'"
            }
            require(name != "." && name != "..") {
                "a config file name must be a bare name inside the config directory, got '$name'"
            }
        }

        /**
         * Resolves the OpenRouter API key. A key is only ever read from a file -
         * never from an environment variable holding the key itself, which every
         * child process and `ps` output would inherit. Order:
         *
         * 1. `openRouter.apiKeyFile` from the config file,
         * 2. `<config dir>/openrouter.key`, when it exists.
         *
         * Every file is validated (regular file, owner-only `0600`/`0400`,
         * non-empty); a failure names the path. When nothing resolves, the error
         * lists the tried sources.
         */
        internal fun resolveApiKey(fileKeyFile: String?, configDir: Path): ResolvedApiKey {
            val defaultKeyFile = configDir.resolve(DEFAULT_API_KEY_FILE_NAME)
            val candidates: List<Pair<String, Path>> = buildList {
                fileKeyFile?.let {
                    val path = Path.of(it)
                    require(path.isAbsolute) {
                        "config file openRouter.apiKeyFile must be an absolute path, got '$it'"
                    }
                    add("config file openRouter.apiKeyFile '$it'" to path)
                }
                if (Files.exists(defaultKeyFile)) add("default location '$defaultKeyFile'" to defaultKeyFile)
            }
            if (candidates.isEmpty()) {
                throw IllegalArgumentException(
                    "No OpenRouter API key configured. Set openRouter.apiKeyFile in " +
                            "$CONFIG_FILE_NAME, or create '$defaultKeyFile'."
                )
            }
            val (source, path) = candidates.first()
            require(Files.isRegularFile(path)) { "OpenRouter API key file from $source is not a regular file" }
            requireOwnerOnly(path, source)
            val content = runCatching { Files.readString(path) }
                .getOrElse { failure ->
                    throw IllegalArgumentException("API key file '$path' cannot be read: ${failure.message}", failure)
                }
                .trim()
            require(content.isNotEmpty()) { "OpenRouter API key file from $source is empty" }
            return ResolvedApiKey(secret = Secret(content), path = path)
        }

        /**
         * A key file must not be accessible by group or others: a leaked mode is
         * indistinguishable from a leaked key. Fails loudly with the path and the
         * offending mode instead of quietly using the file.
         */
        private fun requireOwnerOnly(path: Path, source: String) {
            val permissions = runCatching { Files.getPosixFilePermissions(path) }
                .getOrElse { failure ->
                    throw IllegalArgumentException(
                        "cannot verify the permissions of API key file '$path' ($source): ${failure.message}",
                        failure,
                    )
                }
            require(permissions.none { it in GROUP_OR_OTHER_PERMISSIONS }) {
                "API key file '$path' ($source) must be owner-only (0600 or 0400), " +
                        "but is group/other accessible: $permissions"
            }
        }

        private val GROUP_OR_OTHER_PERMISSIONS = setOf(
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.GROUP_WRITE,
            PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ,
            PosixFilePermission.OTHERS_WRITE,
            PosixFilePermission.OTHERS_EXECUTE,
        )

    }
}

/**
 * The resolved API key together with the file it came from. The key is typed as
 * a [Secret] from the moment it is read, so the carrier stays loggable by
 * construction (issue #78); the path is recorded in
 * [Config.openRouterApiKeyFile] so `/info` can name the source without
 * re-running the resolution order.
 */
internal data class ResolvedApiKey(val secret: Secret, val path: Path)

/**
 * The configuration sources of one entry point: the selected base file plus, for the
 * docker supervisor, the project overlay of the launch directory. [readBaseConfigSources]
 * is what the agent's process configuration is built from; [readConfigSources] adds the
 * overlay the supervisor composes its mounts from. Both project from the same base read,
 * so the two sides cannot disagree about which file is selected.
 *
 * The agent layers its overlay per session ([Config.withProjectOverlay]) instead, because
 * the launch directory is the client's choice, not the project.
 *
 * Deliberately key-free: the supervisor must be able to read the same sources without
 * an API key, which is why this step does not resolve one.
 */
internal data class ConfigSources(
    val configDir: Path,
    val base: ConfigFile,
    /** The project overlay of the launch directory, or null when it has none (supervisor only). */
    val project: ProjectConfigSource?,
    /** The selected base config file (`config.json` or a profile file) inside [configDir]. */
    val configFile: Path? = null,
)

/**
 * Reads the base config file (which may be absent). The agent's process configuration
 * ends here - the project overlay needs a project, which only a session names
 * ([Config.withProjectOverlay]).
 */
internal fun readBaseConfigSources(
    env: Map<String, String>,
    home: Path,
    configFileName: String?,
): ConfigSources {
    val directory = Config.configDir(env, home)
    return ConfigSources(
        configDir = directory,
        base = Config.readConfigFile(configFileName, directory),
        project = null,
        configFile = directory.resolve(configFileName ?: Config.CONFIG_FILE_NAME),
    )
}

/**
 * Reads the base config file (which may be absent) and then the project overlay of
 * [cwd]. The order is load-bearing: a broken base file is reported before a broken
 * overlay, and a profile selected with `--profile` must exist on both sides anyway.
 *
 * Used by the docker supervisor, which composes the container's mounts from the
 * **launch** directory; the agent resolves the overlay per session instead.
 */
internal fun readConfigSources(
    env: Map<String, String>,
    home: Path,
    configFileName: String?,
    cwd: Path,
): ConfigSources = readBaseConfigSources(env, home, configFileName).copy(project = readProjectConfig(cwd))

/** The resolved `permissions` tiers after the layering: defaults < base file < project overlay. */
internal data class PermissionTiers(
    val readableDirectories: List<String> = emptyList(),
    val writableDirectories: List<String> = emptyList(),
    val unlistedPaths: UnlistedPaths = UnlistedPaths.PROMPT,
)

/**
 * Layers the project overlay over the base `permissions` group:
 *
 * - the directory lists are **unioned** (base order first), so a project can add entries
 *   but never remove a base entry - a checkout must not be able to narrow the user's own
 *   global configuration;
 * - [PermissionTiers.unlistedPaths] is replaced outright in either direction, because it
 *   is a single mode and not an accumulation.
 *
 * Pure, so the layering rule is unit-pinned once and both readers share it.
 */
internal fun mergePermissionTiers(
    base: ConfigFile.Permissions?,
    project: ConfigFile.Permissions?,
): PermissionTiers = mergePermissionTiers(
    PermissionTiers(
        readableDirectories = base?.readableDirectories.orEmpty(),
        writableDirectories = base?.writableDirectories.orEmpty(),
        unlistedPaths = base?.unlistedPaths ?: UnlistedPaths.PROMPT,
    ),
    project,
)

/** The same layering with the base side already resolved into its tiers. */
internal fun mergePermissionTiers(
    base: PermissionTiers,
    project: ConfigFile.Permissions?,
): PermissionTiers = PermissionTiers(
    readableDirectories = unionDirectories(base.readableDirectories, project?.readableDirectories),
    writableDirectories = unionDirectories(base.writableDirectories, project?.writableDirectories),
    unlistedPaths = project?.unlistedPaths ?: base.unlistedPaths,
)

/** Base entries first, project additions appended; `distinct()` keeps the first occurrence. */
private fun unionDirectories(base: List<String>?, project: List<String>?): List<String> =
    (base.orEmpty() + project.orEmpty()).distinct()

/** Why a configured permission directory was ignored. */
public enum class IgnoredDirectoryReason {
    MISSING,
    NOT_A_DIRECTORY,
}

/** A configured readable/writable entry that was warned about and dropped from the tiers. */
public data class IgnoredDirectory(
    val path: String,
    val reason: IgnoredDirectoryReason,
    /** The configuration file the entry came from, so the user knows which file to edit. */
    val source: String,
)

/** Human-readable reason, shared by the startup warning and `/info`. */
internal val IgnoredDirectoryReason.label: String
    get() = when (this) {
        IgnoredDirectoryReason.MISSING -> "does not exist"
        IgnoredDirectoryReason.NOT_A_DIRECTORY -> "is not a directory"
    }

internal fun ignoredDirectoryMessage(ignored: IgnoredDirectory): String =
    "configured directory '${ignored.path}' ${ignored.reason.label} (in ${ignored.source}), ignoring it"

/**
 * Splits a configured directory list into entries usable as trust roots and entries that
 * cannot be used. Only the filesystem state is checked (exists, is a directory) - no
 * permission-bit probe: that depends on the process and the sandbox view, not the config.
 * Pure enough to unit-test; the caller emits the warnings and keeps the ignored entries
 * for `/info`.
 */
internal fun filterUsableDirectories(
    directories: List<String>?,
    source: String,
): Pair<List<String>, List<IgnoredDirectory>> {
    val usable = mutableListOf<String>()
    val ignored = mutableListOf<IgnoredDirectory>()
    directories.orEmpty().forEach { path ->
        val entry = Path.of(path)
        when {
            Files.isDirectory(entry) -> usable += path
            Files.exists(entry) -> ignored += IgnoredDirectory(path, IgnoredDirectoryReason.NOT_A_DIRECTORY, source)
            else -> ignored += IgnoredDirectory(path, IgnoredDirectoryReason.MISSING, source)
        }
    }
    return usable to ignored
}
