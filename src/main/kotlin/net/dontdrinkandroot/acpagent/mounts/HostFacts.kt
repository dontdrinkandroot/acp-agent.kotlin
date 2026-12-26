package net.dontdrinkandroot.acpagent.mounts

import net.dontdrinkandroot.acpagent.config.Config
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
 * Host-side facts read while composing a command view. Every value is a plain input so a
 * composition can be pinned with fixture facts instead of the ambient host.
 *
 * Deliberately holds no working directory: the command view takes the session cwd as an argument.
 */
data class HostFacts(
    val home: String,
    val xdgCacheHome: String = "$home/.cache",
    val xdgDataHome: String = "$home/.local/share",
    /** The agent's config directory, masked wherever a command view would otherwise expose it. */
    val configDir: String = "$home/.config/${Config.APP_CONFIG_DIR}",
    /** `TERM` forwarded verbatim (may be empty). */
    val term: String = "",
    /** `TZ` forwarded verbatim when set, so the command follows the host wall clock. */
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
 * Collects the host facts used by the command view. `$HOME` is the JVM's `user.home` (on Linux
 * that *is* `$HOME`); the XDG roots and config directory come from the shared resolvers.
 */
fun resolveHostFacts(env: Map<String, String>, home: Path): HostFacts {
    val xdgCacheHome = env["XDG_CACHE_HOME"]?.takeIf { it.isNotBlank() } ?: home.resolve(".cache").toString()
    val xdgDataHome = env["XDG_DATA_HOME"]?.takeIf { it.isNotBlank() } ?: home.resolve(".local/share").toString()
    return HostFacts(
        home = home.toString(),
        xdgCacheHome = xdgCacheHome,
        xdgDataHome = xdgDataHome,
        configDir = Config.configDir(env, home).toString(),
        term = env["TERM"].orEmpty(),
        timeZone = env["TZ"]?.takeIf { it.isNotBlank() },
        gitIdentity = gitIdentity(),
        toolEnv = TOOL_ENV_NAMES.mapNotNull { name -> env[name]?.let { name to it } }.toMap(),
        localeEnv = localeEnvironment(env),
        path = env["PATH"].orEmpty(),
    )
}
