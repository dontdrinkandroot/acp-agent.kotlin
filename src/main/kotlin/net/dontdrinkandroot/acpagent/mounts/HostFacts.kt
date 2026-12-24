package net.dontdrinkandroot.acpagent.mounts

import com.sun.security.auth.module.UnixSystem
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.stateHome
import java.nio.file.Path

/**
 * The environment variables that are a *tool's* own configuration (or a host fact), not agent
 * config (`DDR_ACP_AGENT_*` is dead, issue #84). Caches, the Android SDK and the Android user
 * home are shared from these; nothing else is read.
 */
internal val TOOL_ENV_NAMES: List<String> = listOf(
    "UV_CACHE_DIR", "PIP_CACHE_DIR", "COMPOSER_CACHE_DIR", "YARN_CACHE_FOLDER", "HF_HOME",
    "NPM_CONFIG_CACHE", "CARGO_HOME", "GOMODCACHE", "NUGET_PACKAGES", "PUB_CACHE",
    "PNPM_CONFIG_STORE_DIR", "PNPM_CONFIG_CACHE_DIR", "PNPM_CONFIG_ENABLE_GLOBAL_VIRTUAL_STORE",
    "KONAN_DATA_DIR", "RUSTUP_HOME", "GRADLE_USER_HOME", "UV_LINK_MODE", "ANDROID_HOME",
    "ANDROID_SDK_ROOT", "ANDROID_USER_HOME",
)

/**
 * The locale variables a command receives: the whole `LANG`/`LC_*` set of the agent's
 * environment, so a command formats text like the user's shell does.
 */
internal fun localeEnvironment(env: Map<String, String>): Map<String, String> =
    env.filterKeys { it == "LANG" || it.startsWith("LC_") }

/** The host git identity, forwarded so commits made by a command belong to the host user. */
data class GitIdentity(val name: String, val email: String)

/** The git identity from the host's git config, or null when it is not configured. */
private fun gitIdentity(): GitIdentity? {
    fun configValue(key: String): String? = runCatching {
        val process = ProcessBuilder("git", "config", key).redirectErrorStream(true).start()
        val value = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor() == 0) value.takeIf { it.isNotEmpty() } else null
    }.getOrNull()

    val name = configValue("user.name") ?: return null
    val email = configValue("user.email") ?: return null
    return GitIdentity(name, email)
}

/**
 * Host-side facts both sandbox renderers read. Every value is a plain input so a composition can
 * be pinned with fixture facts (`uid=1001`, fixture paths) instead of the ambient host.
 *
 * Deliberately holds no working directory: the command view takes the session cwd as an
 * argument, the container view keeps its launch directory - the one value the two modes must be
 * able to resolve differently.
 */
data class HostFacts(
    /**
     * The host user's *real* ids: the container runs as `--user uid:gid` and its files belong
     * to them (`UnixSystem`). A normally launched JVM coincides with the effective ones.
     */
    val uid: Int,
    val gid: Int,
    val home: String,
    val xdgCacheHome: String = "$home/.cache",
    val xdgDataHome: String = "$home/.local/share",
    val xdgStateHome: String = "$home/.local/state",
    /**
     * The agent's config directory. Filled from the agent's own `Config.configDir` resolver,
     * so the directory the supervisor mounts and the one the containerized agent reads can
     * never diverge.
     */
    val configDir: String = "$home/.config/${Config.APP_CONFIG_DIR}",
    /** `TERM` forwarded verbatim (may be empty). */
    val term: String = "",
    /** `TZ` forwarded verbatim when set - the container wall clock must follow the host zone. */
    val timeZone: String? = null,
    val gitIdentity: GitIdentity? = null,
    /**
     * Tool-owned environment (`UV_CACHE_DIR`, `GRADLE_USER_HOME`, `ANDROID_HOME`, ...) - the
     * tools' own configuration and host facts, never agent config. `PATH` is carried separately
     * because the command view forwards it as the documented search-path exception.
     */
    val toolEnv: Map<String, String> = emptyMap(),
    /** `LANG`/`LC_*`, forwarded to a sandboxed command so it formats text like the host shell. */
    val localeEnv: Map<String, String> = emptyMap(),
    /** The host `PATH` (the one variable a command view forwards although it is a path list). */
    val path: String = "",
)

/**
 * Collects the host facts both renderers read. `uid`/`gid` are the *real* ids (`UnixSystem`); a
 * normally launched JVM coincides with the effective ones (`id -u`/`id -g`).
 *
 * `$HOME` is the JVM's `user.home` (on Linux that *is* `$HOME`); the XDG roots and the config
 * directory come from the shared resolvers, so they agree with what the agent resolves.
 */
fun resolveHostFacts(env: Map<String, String>, home: Path): HostFacts {
    val unix = UnixSystem()
    val xdgCacheHome = env["XDG_CACHE_HOME"]?.takeIf { it.isNotBlank() } ?: home.resolve(".cache").toString()
    val xdgDataHome = env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() } ?: home.resolve(".local/share").toString()
    return HostFacts(
        uid = unix.uid.toInt(),
        gid = unix.gid.toInt(),
        home = home.toString(),
        xdgCacheHome = xdgCacheHome,
        xdgDataHome = xdgDataHome,
        xdgStateHome = stateHome(env, home).toString(),
        // The agent's own resolver, not a mirrored precedence rule: the mount and the read
        // agree by construction.
        configDir = Config.configDir(env, home).toString(),
        term = env["TERM"].orEmpty(),
        timeZone = env["TZ"]?.takeIf { it.isNotBlank() },
        gitIdentity = gitIdentity(),
        toolEnv = TOOL_ENV_NAMES.mapNotNull { name -> env[name]?.let { name to it } }.toMap(),
        localeEnv = localeEnvironment(env),
        path = env["PATH"].orEmpty(),
    )
}
