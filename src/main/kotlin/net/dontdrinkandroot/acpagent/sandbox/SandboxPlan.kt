package net.dontdrinkandroot.acpagent.sandbox

import net.dontdrinkandroot.acpagent.config.APP_STATE_DIR
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.mounts.HostFacts

/**
 * The fixed image tag. Deliberately a Kotlin constant rather than a `sandbox.image` config
 * key: the wrapper must know the tag without parsing JSON. The tag also appears in
 * `build-docker` and `bin/acp-agent-sandbox`.
 */
const val SANDBOX_IMAGE = "ghcr.io/dontdrinkandroot/acp-agent:latest"

/** The container's home directory (the image's user), the anchor of every in-container path. */
const val CONTAINER_HOME = "/home/dev"
const val CONTAINER_STATE_DIR = "$CONTAINER_HOME/.local/state/$APP_STATE_DIR"
const val CONTAINER_CONFIG_DIR = "$CONTAINER_HOME/.config/${Config.APP_CONFIG_DIR}"
const val CONTAINER_GRADLE_HOME = "$CONTAINER_HOME/.gradle"

/**
 * The `sandbox` group of `config.json` (parsed as [net.dontdrinkandroot.acpagent.config.ConfigFile.Sandbox],
 * validated for shape only: types, absolute-path form, list values) with the defaults applied.
 * Every check that needs a host fact (directory creation, existence probes) belongs to the
 * sandbox plan resolution - the containerized agent parses the same file and must never fault
 * on a host path.
 */
data class SandboxSettings(
    val network: String = "host",
    /** Host session-state dir mounted at `/home/dev/.local/state/ddr-acp-agent`; null = `$XDG_STATE_HOME/ddr-acp-agent`. */
    val stateDir: String? = null,
    val mountCaches: Boolean = true,
    /** Named volume for the container home; null = the uid-mapped home tmpfs. */
    val homeVolume: String? = null,
    val extraArgs: List<String> = emptyList(),
    val capAdd: List<String> = emptyList(),
    val rwRootfs: Boolean = false,
)

/** One entry the exclusion policy hides from the container and how it is masked. */
data class ExcludedEntry(
    val path: String,
    val kind: ExcludedEntryKind,
    val axis: ExcludedEntryAxis,
)

/** The entry kind a mask renders for: a file gets the empty mask file, a directory the empty mask directory. */
enum class ExcludedEntryKind { FILE, DIRECTORY }

/** `READ` is masked (empty), `WRITE` only is a read-only bind of the entry itself. */
enum class ExcludedEntryAxis { READ, WRITE }

/**
 * Everything the sandbox composition reads: the config values the supervisor parses (the
 * `sandbox` group plus the permission tiers it must mount) and the host facts. `agentArgs`
 * are the arguments forwarded verbatim into the container (e.g. the shared `--profile <name>`
 * flag). The agent's `scratchDir` is deliberately absent: it is a container path the agent
 * reads from the mounted `config.json` itself, so the supervisor never mounts it.
 */
data class SandboxSpec(
    val hostFacts: HostFacts,
    /** The launch directory - also the session cwd by assumption. */
    val cwd: String,
    val settings: SandboxSettings = SandboxSettings(),
    val readableDirectories: List<String> = emptyList(),
    val writableDirectories: List<String> = emptyList(),
    val agentArgs: List<String> = emptyList(),
    /**
     * The exclusion walk's finding: the project and tier entries the container must not show.
     * Computed by the supervisor (it needs the real tree), rendered here; only entries that
     * existed at container start can be listed.
     */
    val excludedEntries: List<ExcludedEntry> = emptyList(),
    /**
     * The empty regular file mounted over a read-axis *file* entry. A per-run artifact (the
     * supervisor creates it and deletes it on exit), deliberately *not* a host fact: resolution
     * only reads the path, so the plan stays free of file creation.
     */
    val maskFile: String? = null,
    /** The empty directory mounted over a read-axis *directory* entry, a per-run artifact like [maskFile]. */
    val maskDirectory: String? = null,
    /**
     * The supervisor-made private config copy mounted read-write at the container's config path
     * (design decision 19). Null when the host config directory does not exist.
     */
    val configCopyDir: String? = null,
)

/** A mount in the `docker run` vocabulary - typed parts, rendered once by the composer. */
sealed interface SandboxMount {
    fun render(): String
}

/** `type=bind,src=...,dst=...[,ro]` - the only mount kind the permission tiers use. */
data class BindMount(val source: String, val destination: String, val readOnly: Boolean = false) : SandboxMount {
    override fun render(): String =
        "type=bind,src=$source,dst=$destination" + if (readOnly) ",ro" else ""
}

/** `<path>:<options>`, used via `--tmpfs`. */
data class TmpfsMount(val path: String, val options: String) : SandboxMount {
    override fun render(): String = "$path:$options"
}

/** `type=volume,src=<name>,dst=<path>` - the optional named home volume. */
data class VolumeMount(val name: String, val destination: String) : SandboxMount {
    override fun render(): String = "type=volume,src=$name,dst=$destination"
}

/** One `--env K=V` pair. */
data class EnvEntry(val key: String, val value: String)

/** A non-fatal finding: something composed out of the plan that the user should know about. */
data class SandboxWarning(val message: String)

/**
 * The resolved `docker run` input: typed, side-effect-free data in exactly the order the
 * composition emits it. [composeDockerInvocation] is the single renderer, so no `<flag>
 * <value>` pair is ever assembled twice.
 */
data class SandboxPlan(
    val uid: Int,
    val gid: Int,
    val network: String,
    /** `127.0.0.1` on the host network, `host-gateway` on an explicit one. */
    val hostDockerInternalTarget: String,
    val permissionMounts: List<BindMount>,
    val cwd: String,
    val projectMount: BindMount,
    /** The exclusion masks, composed last so a mask always wins over the bind below it. */
    val masks: List<BindMount>,
    val homeMount: SandboxMount,
    val gradleTmpfs: List<TmpfsMount>,
    val gradleVersionTmpfs: List<TmpfsMount>,
    val cacheTmpfs: TmpfsMount,
    val localTmpfs: List<TmpfsMount>,
    val cacheMounts: List<BindMount>,
    val stateMount: BindMount?,
    val configTmpfs: TmpfsMount?,
    val configMount: BindMount?,
    val readOnlyRootfs: Boolean,
    val capAdd: List<String>,
    val gitIdentityEnv: List<EnvEntry>,
    val forwardedEnv: List<EnvEntry>,
    val cacheEnv: List<EnvEntry>,
    val baseEnv: List<EnvEntry>,
    val extraArgs: List<String>,
    val image: String,
    val agentArgs: List<String>,
    val warnings: List<SandboxWarning> = emptyList(),
)

/** A sandbox input the host cannot honor: fail before any `docker run` instead of degrading. */
class SandboxException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
