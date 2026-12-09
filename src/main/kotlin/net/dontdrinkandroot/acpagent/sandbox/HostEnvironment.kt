package net.dontdrinkandroot.acpagent.sandbox

import net.dontdrinkandroot.acpagent.config.*
import net.dontdrinkandroot.acpagent.mounts.resolveHostFacts
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * The parsed `sandbox` group with the model's defaults applied. [SandboxSettings] owns the
 * defaults, so a changed default needs no second edit here.
 */
private fun sandboxSettings(sandbox: ConfigFile.Sandbox?): SandboxSettings {
    val defaults = SandboxSettings()
    if (sandbox == null) return defaults
    return SandboxSettings(
        network = sandbox.network ?: defaults.network,
        stateDir = sandbox.stateDir,
        mountCaches = sandbox.mountCaches ?: defaults.mountCaches,
        homeVolume = sandbox.homeVolume,
        extraArgs = sandbox.extraArgs.orEmpty(),
        capAdd = sandbox.capAdd.orEmpty(),
        rwRootfs = sandbox.rwRootfs ?: defaults.rwRootfs,
    )
}

/** The supervisor's resolution: the plan input and the config sources it was read from. */
internal data class SandboxLoad(val spec: SandboxSpec, val sources: ConfigSources)

/**
 * Reads the supervisor's view of the config: the **same sources** the agent reads - the
 * selected base file and the project overlay - but only what the mount composition needs.
 * Deliberately not `Config.load` - the supervisor must not require the API key - but not a
 * second derivation either: the source step and the permission merge are shared, so the
 * mounts and the agent's decisions cannot drift apart (issue #85).
 *
 * Fail loudly: an unreadable or invalid file prevents the sandbox from starting instead of
 * silently falling back to defaults, and a selected profile must exist on both sides.
 */
internal fun loadSandboxSpec(
    env: Map<String, String>,
    home: Path,
    cwd: Path,
    arguments: AgentArguments,
    agentArgs: List<String>,
): SandboxLoad {
    val sources = try {
        readConfigSources(env, home, arguments.configFileName, cwd)
    } catch (e: IllegalArgumentException) {
        throw SandboxException(e.message ?: "config file cannot be read", e)
    }
    val tiers = mergePermissionTiers(sources.base.permissions, sources.project?.config?.permissions)
    return SandboxLoad(
        spec = SandboxSpec(
            hostFacts = resolveHostFacts(env, home),
            cwd = cwd.toAbsolutePath().toString(),
            settings = sandboxSettings(sources.base.sandbox),
            readableDirectories = tiers.readableDirectories,
            writableDirectories = tiers.writableDirectories,
            agentArgs = agentArgs,
        ),
        sources = sources,
    )
}

/** The private config copy's file mode: only the agent's own user may read it. */
private val OWNER_ONLY_FILE = PosixFilePermissions.fromString("rw-------")
private val OWNER_ONLY_DIRECTORY = PosixFilePermissions.fromString("rwx------")

/**
 * Materializes the private config copy the container reads (design decision 19): the file the
 * agent's selected profile resolves to and the key file, at the relative location it has inside
 * the host config directory. Everything else the host config directory holds - other profiles
 * and their keys, backups - never enters the container. Returns null when the host config
 * directory is absent, so the container runs on built-in defaults exactly as before.
 *
 * Only a key file inside the config directory can be carried: a custom `openRouter.apiKeyFile`
 * pointing elsewhere stays unresolvable in the container, the existing startup error.
 */
internal fun materializeConfigCopy(sources: ConfigSources, configFileName: String?): String? {
    val configDir = sources.configDir
    if (!Files.isDirectory(configDir)) return null
    val copyDir = Files.createTempDirectory("acp-agent-config-copy")
    Files.setPosixFilePermissions(copyDir, OWNER_ONLY_DIRECTORY)
    val selectedFile = configDir.resolve(configFileName ?: Config.CONFIG_FILE_NAME)
    if (Files.isRegularFile(selectedFile)) {
        copyInto(selectedFile, copyDir.resolve(configDir.relativize(selectedFile)))
    }
    // The default file travels too when a profile is selected: it is part of what the user
    // configured, and the copy stays a faithful excerpt of the config directory either way.
    val defaultFile = configDir.resolve(Config.CONFIG_FILE_NAME)
    if (defaultFile != selectedFile && Files.isRegularFile(defaultFile)) {
        copyInto(defaultFile, copyDir.resolve(Config.CONFIG_FILE_NAME))
    }
    resolvedKeyFile(sources)?.let { keyFile ->
        copyInto(keyFile, copyDir.resolve(configDir.relativize(keyFile)))
    }
    return copyDir.toString()
}

/**
 * The key file the agent will read: `openRouter.apiKeyFile` when it lies inside the config
 * directory, otherwise the default location when it exists. Null when neither can be carried.
 */
private fun resolvedKeyFile(sources: ConfigSources): Path? {
    val configDir = sources.configDir
    val configured = sources.base.openRouter?.apiKeyFile
    if (configured != null) {
        val path = runCatching { Path.of(configured) }.getOrNull() ?: return null
        if (!path.isAbsolute) return null
        val normalized = path.normalize()
        return normalized.takeIf { it.startsWith(configDir) && Files.isRegularFile(it) }
    }
    val defaultKeyFile = configDir.resolve(Config.DEFAULT_API_KEY_FILE_NAME)
    return defaultKeyFile.takeIf { Files.isRegularFile(it) }
}

private fun copyInto(source: Path, target: Path) {
    Files.createDirectories(target.parent)
    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
    Files.setPosixFilePermissions(target, OWNER_ONLY_FILE)
}
