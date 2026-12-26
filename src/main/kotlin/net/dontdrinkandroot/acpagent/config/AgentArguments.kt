package net.dontdrinkandroot.acpagent.config

/**
 * The agent's command line: `--profile <name>` selects a profile from the config directory
 * (`work` -> `work.json`) and `--no-sandbox` turns the per-command sandbox off.
 *
 * Parsing is strict on purpose: a mistyped `--profil work` must not silently run on the
 * default profile, and a removed launcher flag must fail loudly instead of being ignored.
 * `--no-sandbox` is repeatable; `--profile` stays at most once. [profileFileName] is the single
 * place that defines the profile's file-name convention.
 */
public data class AgentArguments(
    val profile: String? = null,
    val noSandbox: Boolean = false,
) {

    /** The config file name the selected profile resolves to, or null for the default file. */
    public val configFileName: String? get() = profile?.let { profileFileName(it) }

    /** The profile identity the process acts under: the selected name or [DEFAULT_PROFILE_NAME]. */
    public val profileName: String get() = profile?.let { requireProfileName(it) } ?: DEFAULT_PROFILE_NAME
}

public fun parseAgentArguments(args: List<String>): AgentArguments {
    var profile: String? = null
    var noSandbox = false
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        when (argument) {
            "--no-sandbox" -> {
                noSandbox = true
                index++
            }

            "--profile" -> {
                require(profile == null) { "--profile may be given only once" }
                val value = args.getOrNull(index + 1)
                require(value != null) { "--profile requires a profile name" }
                require(!value.startsWith("--")) { "--profile requires a profile name, got '$value'" }
                // Validate eagerly so a bad name fails before the config is read.
                profileFileName(value)
                profile = value
                index += 2
            }

            else -> throw IllegalArgumentException(
                "unknown argument '$argument'; the agent accepts --profile <name> and --no-sandbox"
            )
        }
    }
    return AgentArguments(profile = profile, noSandbox = noSandbox)
}

/**
 * `work` -> `work.json`. A `.json`-suffixed value is rejected instead of being normalized,
 * so a doubled suffix cannot happen silently; the name is a bare file name inside the
 * configuration directory.
 */
internal fun profileFileName(profile: String): String = "${requireProfileName(profile)}.json"

/**
 * Validates and normalizes a profile name: a bare name, never a path and never the reserved
 * `default`. Shared by the config file selection and the session store directory, so both
 * resolve the same profile identity.
 */
internal fun requireProfileName(profile: String): String {
    val name = profile.trim()
    require(name.isNotEmpty()) { "--profile requires a profile name, got a blank value" }
    require(!name.endsWith(".json")) {
        "--profile takes a profile name, not a file name; " +
                "pass '${name.removeSuffix(".json")}' instead of '$name'"
    }
    require(!name.contains('/')) { "--profile must be a profile name, not a path, got '$name'" }
    require(name != "." && name != "..") { "--profile must be a profile name, got '$name'" }
    require(name != DEFAULT_PROFILE_NAME) {
        "--profile must not be '$DEFAULT_PROFILE_NAME': that is the implicit default profile"
    }
    return name
}
