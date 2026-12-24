package net.dontdrinkandroot.acpagent.sandbox

import net.dontdrinkandroot.acpagent.config.APP_STATE_DIR
import net.dontdrinkandroot.acpagent.mounts.*

/** The in-container destination of each shared tool cache, keyed by the table's entry name. */
private val CONTAINER_CACHE_DESTINATIONS: Map<String, String> = mapOf(
    "uv" to "$CONTAINER_HOME/.cache/uv",
    "pip" to "$CONTAINER_HOME/.cache/pip",
    "composer" to "$CONTAINER_HOME/.cache/composer",
    "yarn" to "$CONTAINER_HOME/.cache/yarn",
    "huggingface" to "$CONTAINER_HOME/.cache/huggingface",
    "npm" to "$CONTAINER_HOME/.npm",
    "m2" to "$CONTAINER_HOME/.m2",
    "cargo" to "$CONTAINER_HOME/.cargo",
    "gomodcache" to "$CONTAINER_HOME/go/pkg/mod",
    "nuget" to "$CONTAINER_HOME/.nuget/packages",
    "pub" to "$CONTAINER_HOME/.pub-cache",
    "pnpm-store" to "$CONTAINER_HOME/.local/share/pnpm/store",
    "pnpm-cache" to "$CONTAINER_HOME/.cache/pnpm",
    "konan" to "$CONTAINER_HOME/.konan",
    "rustup" to "$CONTAINER_HOME/.rustup",
)

/**
 * Resolves the sandbox plan from the spec: the one place where host facts are *checked*
 * (directories created, existence probed, covered paths skipped). Everything that cannot be
 * honored fails with a [SandboxException] **before any `docker run`**, so a misconfiguration
 * can never silently degrade into a container with a different trust domain.
 */
fun resolveSandboxPlan(
    spec: SandboxSpec,
    probes: HostProbes = net.dontdrinkandroot.acpagent.mounts.RealHostProbes()
): SandboxPlan {
    val facts = spec.hostFacts
    val settings = spec.settings
    val cwd = trimTrailingSlashes(spec.cwd)
    // A root launch directory would compose an empty project mount and workdir (and turn every
    // permission path into "inside the project"), so fail loudly instead of handing docker an
    // empty bind source.
    if (cwd.isEmpty()) {
        throw SandboxException("the launch directory must not be the filesystem root, got '${spec.cwd}'")
    }
    val warnings = mutableListOf<SandboxWarning>()
    val mountedDestinations = mutableSetOf<String>()

    fun isInsideProject(path: String) = path == cwd || path.startsWith("$cwd/")

    val permissionMounts = resolvePermissionMounts(spec, cwd, probes, warnings)
    val masks = resolveMasks(spec, probes)
    val homeMount: SandboxMount = settings.homeVolume?.let { VolumeMount(it, CONTAINER_HOME) }
        ?: TmpfsMount(CONTAINER_HOME, uidOptions(facts, size = "1g", exec = true))

    val caches = if (settings.mountCaches) {
        resolveSharedCaches(spec, probes, warnings, mountedDestinations, ::isInsideProject)
    } else {
        SharedCaches()
    }
    val stateMount = resolveStateMount(spec, probes, warnings, mountedDestinations, ::isInsideProject)
    val (configTmpfs, configMount) = resolveConfigMount(spec, probes, mountedDestinations)

    return SandboxPlan(
        uid = facts.uid,
        gid = facts.gid,
        network = settings.network,
        hostDockerInternalTarget = if (settings.network == "host") "127.0.0.1" else "host-gateway",
        permissionMounts = permissionMounts,
        cwd = cwd,
        projectMount = BindMount(cwd, cwd),
        masks = masks,
        homeMount = homeMount,
        gradleTmpfs = listOf(
            TmpfsMount(CONTAINER_GRADLE_HOME, uidOptions(facts, size = "1g", exec = true)),
            TmpfsMount("$CONTAINER_GRADLE_HOME/caches", uidOptions(facts, size = "1g", exec = true)),
            TmpfsMount("$CONTAINER_GRADLE_HOME/wrapper", uidOptions(facts, size = "1g", exec = true)),
        ),
        gradleVersionTmpfs = caches.gradleVersionTmpfs,
        cacheTmpfs = TmpfsMount("$CONTAINER_HOME/.cache", uidOptions(facts, size = "1g")),
        localTmpfs = listOf(
            TmpfsMount("$CONTAINER_HOME/.local", uidOptions(facts, size = "1g")),
            TmpfsMount("$CONTAINER_HOME/.local/share", uidOptions(facts, size = "1g")),
            TmpfsMount("$CONTAINER_HOME/.local/state", uidOptions(facts, size = "1g")),
        ),
        cacheMounts = caches.mounts,
        stateMount = stateMount,
        configTmpfs = configTmpfs,
        configMount = configMount,
        readOnlyRootfs = !settings.rwRootfs,
        capAdd = settings.capAdd,
        gitIdentityEnv = facts.gitIdentity?.let {
            listOf(
                EnvEntry("GIT_AUTHOR_NAME", it.name),
                EnvEntry("GIT_AUTHOR_EMAIL", it.email),
                EnvEntry("GIT_COMMITTER_NAME", it.name),
                EnvEntry("GIT_COMMITTER_EMAIL", it.email),
            )
        }.orEmpty(),
        forwardedEnv = buildList {
            facts.timeZone?.let { add(EnvEntry("TZ", it)) }
            // The host Gradle home must never leak in: the container resolves its daemon and
            // process state to the private tmpfs, independent of the image's default and of
            // mountCaches (which only gates the shared leaf binds).
            add(EnvEntry("GRADLE_USER_HOME", CONTAINER_GRADLE_HOME))
        },
        cacheEnv = caches.env,
        baseEnv = listOf(
            EnvEntry("HOME", CONTAINER_HOME),
            EnvEntry("TERM", facts.term),
            EnvEntry("XDG_CONFIG_HOME", "$CONTAINER_HOME/.config"),
            EnvEntry("XDG_DATA_HOME", "$CONTAINER_HOME/.local/share"),
            EnvEntry("XDG_STATE_HOME", "$CONTAINER_HOME/.local/state"),
            EnvEntry("XDG_CACHE_HOME", "$CONTAINER_HOME/.cache"),
        ),
        extraArgs = settings.extraArgs,
        image = SANDBOX_IMAGE,
        agentArgs = spec.agentArgs,
        warnings = warnings,
    )
}

/**
 * The exclusion masks, derived from the walk's verdicts: a read-axis entry is covered by the
 * empty mask file (a file) or the empty mask directory (a directory), a write-axis entry by a
 * read-only bind of itself, so it stays readable and refuses a write. Only entries that exist
 * when the container starts are masked - and the masks are applied after every bind, so a later
 * bind cannot put the excluded content back.
 */
private fun resolveMasks(spec: SandboxSpec, probes: HostProbes): List<BindMount> =
    spec.excludedEntries.mapNotNull { entry ->
        val path = trimTrailingSlashes(entry.path)
        if (path.isEmpty() || !probes.exists(path)) return@mapNotNull null
        when (entry.axis) {
            ExcludedEntryAxis.WRITE -> BindMount(path, path, readOnly = true)
            ExcludedEntryAxis.READ -> when (entry.kind) {
                ExcludedEntryKind.FILE -> BindMount(
                    spec.maskFile ?: throw SandboxException("no mask file was prepared for '$path'"),
                    path,
                    readOnly = true,
                )

                ExcludedEntryKind.DIRECTORY -> BindMount(
                    spec.maskDirectory ?: throw SandboxException("no mask directory was prepared for '$path'"),
                    path,
                    readOnly = true,
                )
            }
        }
    }

/**
 * The permission lists **are** the mount list: readable mounts `:ro`, writable rw, both at
 * the identical in-container path. A path listed in both tiers is mounted rw once; mounts are
 * sorted shallowest-first so a deeper mount lands on top of a shallower one, like the built-in
 * mounts that follow.
 */
private fun resolvePermissionMounts(
    spec: SandboxSpec,
    cwd: String,
    probes: HostProbes,
    warnings: MutableList<SandboxWarning>,
): List<BindMount> {
    val entries = mutableListOf<Pair<String, Boolean>>() // path to readOnly

    fun collect(list: List<String>, label: String, readOnly: Boolean) {
        list.forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return@forEach
            // Normalized here too: the config parser already collapses trailing slashes, but a
            // hand-built spec (tests, a future config source) must not produce a duplicate
            // mount. The root stays "/" so the explicit refusal below still names it.
            val path = trimmed.trimEnd('/').ifEmpty { "/" }
            if (!path.startsWith("/")) {
                throw SandboxException("$label: '$path' is not an absolute host path")
            }
            if (path == "/") throw SandboxException("$label: / cannot be mounted")
            if (path == cwd || path.startsWith("$cwd/")) {
                warnings += SandboxWarning(
                    "skipping permission path '$path' - inside the project directory, which is always mounted rw",
                )
                return@forEach
            }
            if (path == CONTAINER_HOME || path.startsWith("$CONTAINER_HOME/")) {
                warnings += SandboxWarning("skipping permission path '$path' - covered by the container home")
                return@forEach
            }
            if (path == "/tmp" || path.startsWith("/tmp/")) {
                warnings += SandboxWarning("skipping permission path '$path' - covered by the container tmpfs")
                return@forEach
            }
            if (!probes.exists(path)) throw SandboxException("$label: '$path' does not exist on the host")
            if (readOnly) {
                if (entries.none { it.first == path }) entries += path to true
            } else {
                entries.removeAll { it.first == path }
                entries += path to false
            }
        }
    }

    collect(spec.readableDirectories, "permissions.readableDirectories", readOnly = true)
    collect(spec.writableDirectories, "permissions.writableDirectories", readOnly = false)

    return entries
        .sortedBy { (path, _) -> path.count { it == '/' } } // stable, like `sort -k1,1n -s`
        .map { (path, readOnly) -> BindMount(path, path, readOnly) }
}

private class SharedCaches(
    val mounts: List<BindMount> = emptyList(),
    val env: List<EnvEntry> = emptyList(),
    val gradleVersionTmpfs: List<TmpfsMount> = emptyList(),
)

/**
 * Every host tool cache and the Gradle leaves ([SandboxSettings.mountCaches] enabled). Two cases
 * per tool: an explicitly configured dir (the tool's env var is set) is identity-bound and its
 * value forwarded verbatim; without config the first existing default candidate is mounted at
 * the tool's in-container default and the env var pinned to that destination. The table and the
 * validation are shared with the command view ([TOOL_CACHE_ENTRIES], [resolveCacheEntry]).
 */
private fun resolveSharedCaches(
    spec: SandboxSpec,
    probes: HostProbes,
    warnings: MutableList<SandboxWarning>,
    mountedDestinations: MutableSet<String>,
    isInsideProject: (String) -> Boolean,
): SharedCaches {
    val facts = spec.hostFacts
    val mounts = mutableListOf<BindMount>()
    val env = mutableListOf<EnvEntry>()

    fun addToolCache(entry: ToolCacheEntry) {
        val destination =
            CONTAINER_CACHE_DESTINATIONS[entry.name] ?: error("no container destination for '${entry.name}'")
        val resolution = try {
            resolveCacheEntry(entry, facts, probes, createMissing = true)
        } catch (e: CacheConfigurationException) {
            throw SandboxException(e.message ?: "unusable cache configuration", e)
        }
        val hostDir = resolution.hostDir ?: return
        val configured = entry.envName?.let { facts.toolEnv[it]?.takeIf(String::isNotEmpty) }
        // An explicit dir is identity-bound; a default candidate is relocated to the tool's
        // in-container default (the container home differs from the host home).
        val mountDestination = if (configured != null) hostDir else destination
        val doMount = !isInsideProject(hostDir) && mountDestination !in mountedDestinations
        if (doMount) {
            mounts += BindMount(hostDir, mountDestination)
            mountedDestinations += mountDestination
        }
        if (entry.envName == null) return
        when {
            // The configured value travels verbatim even when the mount is skipped: an
            // in-project dir is covered by the project mount at the identical path, a deduped
            // destination is already mounted - the tool must still honor its own config.
            configured != null -> env += EnvEntry(entry.envName, configured)
            doMount -> env += EnvEntry(entry.envName, mountDestination)
        }
    }

    TOOL_CACHE_ENTRIES.forEach(::addToolCache)

    val gradle = resolveGradleCaches(spec, probes, mounts, mountedDestinations, isInsideProject)
    resolveAndroidSdkMount(spec, probes, warnings, mounts, env, mountedDestinations, isInsideProject)
    resolveAndroidUserHomeMount(spec, probes, warnings, mounts, env, mountedDestinations, isInsideProject)

    PASS_THROUGH_TOOL_ENV_NAMES.forEach { name ->
        facts.toolEnv[name]?.takeIf { it.isNotEmpty() }?.let { env += EnvEntry(name, it) }
    }

    return SharedCaches(mounts = mounts, env = env, gradleVersionTmpfs = gradle)
}

/**
 * The Gradle user home is never shared as a whole (one daemon registry + logs across the host
 * and container PID namespaces would let probing clients prune each other's daemons). Only what
 * Gradle documents as a cache is shared rw, from the layout both renderers resolve. Returns the
 * per-version tmpfs entries.
 */
private fun resolveGradleCaches(
    spec: SandboxSpec,
    probes: HostProbes,
    mounts: MutableList<BindMount>,
    mountedDestinations: MutableSet<String>,
    isInsideProject: (String) -> Boolean,
): List<TmpfsMount> {
    val facts = spec.hostFacts
    val gradleHome = try {
        resolveGradleHome(facts, probes)
    } catch (e: CacheConfigurationException) {
        throw SandboxException(e.message ?: "unusable GRADLE_USER_HOME", e)
    } ?: return emptyList()
    if (isInsideProject(gradleHome)) return emptyList()

    // The container creates the current-format leaves: the leaf binds need a source, and
    // jars-9/build-cache-1 only exist after a first build.
    val layout = resolveGradleCacheLayout(gradleHome, probes, createMissing = true)

    fun shareLeaf(leaf: GradleCacheLeaf) {
        val destination = "$CONTAINER_GRADLE_HOME/${leaf.relative}"
        if (destination in mountedDestinations) return
        mounts += BindMount(leaf.source, destination)
        mountedDestinations += destination
    }

    layout.leaves.forEach(::shareLeaf)
    layout.versionLeaves.forEach(::shareLeaf)
    return layout.versions.map { version ->
        TmpfsMount("$CONTAINER_GRADLE_HOME/caches/$version", uidOptions(facts, size = "1g", exec = true))
    }
}

/**
 * The host Android SDK: an explicit `ANDROID_HOME`/`ANDROID_SDK_ROOT` (first one set wins) is
 * identity-bound and both variables carry the configured value; the default candidate is
 * relocated to the in-container default.
 */
private fun resolveAndroidSdkMount(
    spec: SandboxSpec,
    probes: HostProbes,
    warnings: MutableList<SandboxWarning>,
    mounts: MutableList<BindMount>,
    env: MutableList<EnvEntry>,
    mountedDestinations: MutableSet<String>,
    isInsideProject: (String) -> Boolean,
) {
    val sdk = try {
        resolveAndroidSdk(spec.hostFacts, probes)
    } catch (e: CacheConfigurationException) {
        throw SandboxException(e.message ?: "unusable Android SDK configuration", e)
    } ?: return
    if (!sdk.defaultCandidate) {
        if (!isInsideProject(sdk.hostDir) && sdk.hostDir !in mountedDestinations) {
            mounts += BindMount(sdk.hostDir, sdk.hostDir)
            mountedDestinations += sdk.hostDir
        }
        // The configured path is pinned even when the mount is skipped: an in-project SDK is
        // covered by the project mount, and pointing at the skipped container default would
        // reference a nonexistent directory.
        env += EnvEntry("ANDROID_HOME", sdk.envValue)
        env += EnvEntry("ANDROID_SDK_ROOT", sdk.envValue)
        return
    }

    val destination = "$CONTAINER_HOME/Android/Sdk"
    if (isInsideProject(sdk.hostDir)) {
        warnings += SandboxWarning(
            "skipping the default Android SDK at ${sdk.hostDir} - inside the project directory, " +
                    "which is always mounted rw",
        )
        return
    }
    if (destination in mountedDestinations) {
        warnings += SandboxWarning("skipping the default Android SDK at ${sdk.hostDir} - $destination is already mounted")
        return
    }
    mounts += BindMount(sdk.hostDir, destination)
    mountedDestinations += destination
    env += EnvEntry("ANDROID_HOME", destination)
    env += EnvEntry("ANDROID_SDK_ROOT", destination)
}

/**
 * The host Android user home (debug keystore, adb keys). An explicit `ANDROID_USER_HOME` is
 * identity-bound and forwarded verbatim; a default candidate is relocated to the container home
 * and pinned there. adb ignores the variable and reads only `$HOME/.android`, so a relocated
 * preference directory keeps the host's `$HOME/.android` mounted at the container home.
 */
private fun resolveAndroidUserHomeMount(
    spec: SandboxSpec,
    probes: HostProbes,
    warnings: MutableList<SandboxWarning>,
    mounts: MutableList<BindMount>,
    env: MutableList<EnvEntry>,
    mountedDestinations: MutableSet<String>,
    isInsideProject: (String) -> Boolean,
) {
    val home = try {
        resolveAndroidUserHome(spec.hostFacts, probes)
    } catch (e: CacheConfigurationException) {
        throw SandboxException(e.message ?: "unusable Android user home configuration", e)
    } ?: return
    val destination = "$CONTAINER_HOME/.android"

    if (home.configuredValue != null) {
        if (!isInsideProject(home.preferencesDir) && home.preferencesDir !in mountedDestinations) {
            mounts += BindMount(home.preferencesDir, home.preferencesDir)
            mountedDestinations += home.preferencesDir
        }
        // The configured path is pinned even when the mount is skipped: pointing at the empty
        // container default would recreate the very key the sharing exists to preserve.
        env += EnvEntry("ANDROID_USER_HOME", home.configuredValue)
    } else if (isInsideProject(home.preferencesDir)) {
        warnings += SandboxWarning(
            "skipping the default Android user home at ${home.preferencesDir} - inside the project directory, " +
                    "which is always mounted rw",
        )
    } else if (destination in mountedDestinations) {
        warnings += SandboxWarning("skipping the default Android user home at ${home.preferencesDir} - $destination is already mounted")
    } else {
        mounts += BindMount(home.preferencesDir, destination)
        mountedDestinations += destination
        env += EnvEntry("ANDROID_USER_HOME", destination)
    }

    home.adbDir?.let { adbDir ->
        when {
            // The project bind covers it at the host path, but the container home's .android
            // would stay empty, so adb would generate a new host key there.
            isInsideProject(adbDir) -> warnings += SandboxWarning(
                "skipping adb's Android home at $adbDir - inside the project directory; " +
                        "$destination stays empty and adb generates a new host key",
            )

            !mountedDestinations.add(destination) -> warnings += SandboxWarning(
                "skipping adb's Android home at $adbDir - $destination is already mounted",
            )

            else -> mounts += BindMount(adbDir, destination)
        }
    }
}

/**
 * Session state is always persisted on the host so conversations survive the ephemeral
 * container home: the host directory mirrors the container's `XDG_STATE_HOME`, so agent-side
 * writes land in `~/.local/state/ddr-acp-agent`.
 *
 * A state dir that cannot be created fails here instead of degrading: docker cannot bind-mount
 * a missing source.
 */
private fun resolveStateMount(
    spec: SandboxSpec,
    probes: HostProbes,
    warnings: MutableList<SandboxWarning>,
    mountedDestinations: MutableSet<String>,
    isInsideProject: (String) -> Boolean,
): BindMount? {
    val configured = spec.settings.stateDir
    val stateDir = configured ?: "${spec.hostFacts.xdgStateHome}/$APP_STATE_DIR"
    if (!stateDir.startsWith("/")) throw SandboxException("sandbox.stateDir must be an absolute path, got '$stateDir'")
    val normalized = trimTrailingSlashes(stateDir)
    if (normalized.isEmpty()) return null
    if (isInsideProject(normalized)) {
        // The project mount covers it at the *host* path only; the agent writes to the
        // container's state dir, which would stay on the container tmpfs and lose the records.
        warnings += SandboxWarning(
            "skipping session state '$normalized' - inside the project directory; " +
                    "sessions written in the container are lost with it",
        )
        return null
    }
    if (CONTAINER_STATE_DIR in mountedDestinations) return null
    if (!probes.isDirectory(normalized) && !probes.createDirectories(normalized)) {
        throw SandboxException("sandbox.stateDir: '$normalized' could not be created on the host")
    }
    return BindMount(normalized, CONTAINER_STATE_DIR)
}

/**
 * The supervisor's private config copy is mounted read-write at the container's own config
 * directory: it carries exactly the file the agent reads and the key file it consumes, so no
 * other file of the host config directory (other profiles and their keys, backups) enters the
 * container, and the agent can unlink the key (a bind target could not be unlinked). `~/.config`
 * gets a uid tmpfs underneath, or runc would create the missing mountpoint parent root-owned.
 */
private fun resolveConfigMount(
    spec: SandboxSpec,
    probes: HostProbes,
    mountedDestinations: MutableSet<String>,
): Pair<TmpfsMount?, BindMount?> {
    val copyDir = spec.configCopyDir ?: return null to null
    if (!probes.isDirectory(copyDir)) {
        throw SandboxException("the config copy '$copyDir' does not exist")
    }
    if (CONTAINER_CONFIG_DIR in mountedDestinations) return null to null
    return TmpfsMount("$CONTAINER_HOME/.config", uidOptions(spec.hostFacts, mode = "700", size = "64m")) to
            BindMount(copyDir, CONTAINER_CONFIG_DIR)
}

private fun uidOptions(
    facts: net.dontdrinkandroot.acpagent.mounts.HostFacts,
    mode: String = "700",
    size: String = "1g",
    exec: Boolean = false,
): String =
    "uid=${facts.uid},gid=${facts.gid},mode=$mode,size=$size" + if (exec) ",exec" else ""

/** Strips trailing slashes; `/` itself becomes `""` (the caller decides what that means). */
private fun trimTrailingSlashes(path: String): String = path.trimEnd('/')
