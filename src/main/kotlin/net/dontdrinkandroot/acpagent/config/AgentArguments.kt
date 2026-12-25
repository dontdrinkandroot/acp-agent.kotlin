package net.dontdrinkandroot.acpagent.config

/**
 * The agent's command line: `--profile <name>` selects a profile from the config directory
 * (`work` -> `work.json`), `--no-inner-sandbox` turns the per-command sandbox off, and
 * `--consume-api-key` deletes the key file after it was loaded (the container's mode).
 *
 * Parsing is strict on purpose: a mistyped `--profil work` must not silently run on the
 * default profile, and a removed launcher flag must fail loudly instead of being ignored.
 * The sandbox supervisor parses the same flag independently (it needs the same file to
 * compose the mounts) and forwards it to the containerized agent, so both sides must agree
 * on the file-name convention - [profileFileName] is the single place that defines it.
 *
 * The two switches are repeatable (the supervisor adds its own occurrence on top of the
 * forwarded ones, and a user may pass either too), `--profile` stays at most once.
 * `--consume-api-key` is valid only together with `--no-inner-sandbox`: it deletes the file it
 * resolves, so a slip in a direct run would destroy the user's real key - the pairing rule
 * turns that typo into an exit code 2 instead.
 */
public data class AgentArguments(
    val profile: String? = null,
    val noInnerSandbox: Boolean = false,
    val consumeApiKey: Boolean = false,
) {

    /** The config file name the selected profile resolves to, or null for the default file. */
    public val configFileName: String? get() = profile?.let { profileFileName(it) }

    /** The profile identity the process acts under: the selected name or [DEFAULT_PROFILE_NAME]. */
    public val profileName: String get() = profile?.let { requireProfileName(it) } ?: DEFAULT_PROFILE_NAME
}

public fun parseAgentArguments(args: List<String>): AgentArguments {
    var profile: String? = null
    var noInnerSandbox = false
    var consumeApiKey = false
    var index = 0
    while (index < args.size) {
        val argument = args[index]
        when (argument) {
            "--no-inner-sandbox" -> {
                noInnerSandbox = true
                index++
            }

            "--consume-api-key" -> {
                consumeApiKey = true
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
                "unknown argument '$argument'; the agent accepts " +
                        "--profile <name>, --no-inner-sandbox and --consume-api-key"
            )
        }
    }
    return AgentArguments(
        profile = profile,
        noInnerSandbox = noInnerSandbox,
        consumeApiKey = consumeApiKey,
    ).also { it.requireConsumableKey() }
}

/**
 * The pairing rule of the key consumption, checked before any file is read (and before the key
 * could be deleted): consumption is supervisor-internal and only valid inside the container,
 * which always carries `--no-inner-sandbox`.
 */
internal fun AgentArguments.requireConsumableKey() {
    require(!consumeApiKey || noInnerSandbox) {
        "--consume-api-key is valid only together with --no-inner-sandbox; refusing to delete the API key file"
    }
}

/**
 * `work` -> `work.json`. A `.json`-suffixed value is rejected instead of being normalized,
 * so a doubled suffix cannot happen silently; the name is a bare file name, so it resolves
 * identically on the host and inside the container.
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
