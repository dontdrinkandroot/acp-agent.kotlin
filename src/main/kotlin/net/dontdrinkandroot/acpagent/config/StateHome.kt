package net.dontdrinkandroot.acpagent.config

import java.nio.file.Path

/** The per-application directory below the state root (`…/ddr-acp-agent`). */
public const val APP_STATE_DIR: String = "ddr-acp-agent"

/** The profile the agent acts under when no `--profile` was selected. */
public const val DEFAULT_PROFILE_NAME: String = "default"

/** The directory below the app state dir that holds one session store per profile. */
public const val PROFILES_DIR_NAME: String = "profiles"

/** The directory below a profile's state dir that holds its session records. */
public const val SESSIONS_DIR_NAME: String = "sessions"

/**
 * The XDG state root: `$XDG_STATE_HOME`, else `$HOME/.local/state`.
 *
 * Shared by the session store (where records live) and the sandbox plan (which mounts that
 * same directory into the container), so the two can never resolve different roots - a
 * divergence would mount one directory while the agent wrote to another.
 */
public fun stateHome(env: Map<String, String>, home: Path): Path {
    val xdgStateHome = env["XDG_STATE_HOME"]
    return if (xdgStateHome.isNullOrBlank()) home.resolve(".local").resolve("state") else Path.of(xdgStateHome)
}

/**
 * The session store directory of [profile] (`null` = the implicit default profile):
 * `$XDG_STATE_HOME/ddr-acp-agent/profiles/<profile>/sessions/`.
 *
 * Every profile - the default included - owns its own directory, so two profiles can never
 * list, load or delete each other's records. The profile name is validated here as well, so a
 * direct construction cannot leave the profiles directory.
 */
public fun sessionStoreDir(profile: String?, env: Map<String, String>, home: Path): Path {
    val name = profile?.let { requireProfileName(it) } ?: DEFAULT_PROFILE_NAME
    return stateHome(env, home)
        .resolve(APP_STATE_DIR)
        .resolve(PROFILES_DIR_NAME)
        .resolve(name)
        .resolve(SESSIONS_DIR_NAME)
}
