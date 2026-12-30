package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.mounts.*
import java.nio.file.Path

/** The private home's size (1 GiB): a runaway build fails instead of filling host memory. */
private const val PRIVATE_HOME_BYTES = 1073741824L

/** `/dev/shm` is limited to 64 MiB, mode `1777`. */
private const val SHARED_MEMORY_BYTES = 67108864L

/** The `--perms` mode of the private home and the session scratch directory. */
private const val OWNER_ONLY_MODE = "0700"

/**
 * The command view's own failure: the cwd that would expose the host home, a missing mount
 * source, an unusable cache configuration. It is a `ToolResult` error (never a failed turn):
 * the command does not run, and the message says why.
 */
internal class InnerSandboxException(message: String) : Exception(message)

/**
 * The startup facts of a command view - resolved once per process from the agent's config and
 * the host. The working directory and the permission tiers are deliberately absent: both belong
 * to the session ([InnerSandboxSession]), because each session layers its own project overlay
 * over the process configuration.
 */
internal class InnerSandboxBase(
    val hostFacts: HostFacts,
    /** The agent's state directory (`<XDG_STATE_HOME>/ddr-acp-agent`), masked wherever a bind contains it. */
    val stateDir: String,
    /** The resolved API key file, masked by its own path wherever a bind contains it. */
    val apiKeyFile: String?,
    /** `sandbox.mountCaches`: whether host caches and SDK directories are shared with commands. */
    val mountCaches: Boolean,
)

/** The per-session facts: the session cwd, its tiers, the verified scratch directory, its `/tmp` directory. */
internal class InnerSandboxSession(
    val cwd: String,
    /** The session's effective readable tier (`permissions.readableDirectories` plus its project overlay). */
    val readableDirectories: List<String>,
    /** The session's effective writable tier, which the overlay may extend as well. */
    val writableDirectories: List<String>,
    val scratchDir: String,
    /** The session's temp directory (`<scratch>/tmp/<sessionId>`), bound at `/tmp`. */
    val tempDir: String,
    /** `<state dir>/empty-mask`, bound over a read-axis file entry. */
    val emptyMaskFile: String,
    /** The session's exclusion-walk state, revalidated by every command of the session. */
    val exclusionWalkCache: ExclusionWalkCache = ExclusionWalkCache(),
)

/** One operation of the view, ordered exactly as rendered - the typed form of the bwrap argv. */
internal sealed interface InnerSandboxOperation {
    fun render(): List<String>
}

/** `--bind SRC DEST` - read-write. */
internal data class RwBind(val source: String, val destination: String) : InnerSandboxOperation {
    override fun render(): List<String> = listOf("--bind", source, destination)
}

/** `--ro-bind SRC DEST` - read-only. */
internal data class RoBind(val source: String, val destination: String) : InnerSandboxOperation {
    override fun render(): List<String> = listOf("--ro-bind", source, destination)
}

/** `--symlink TARGET LINK` - mirrors the host's merged-usr layout instead of breaking it. */
internal data class Symlink(val target: String, val link: String) : InnerSandboxOperation {
    override fun render(): List<String> = listOf("--symlink", target, link)
}

/**
 * `[--perms M] [--size N] --tmpfs DEST` - both modifiers affect only the following `--tmpfs`,
 * so each is rendered immediately before its own destination.
 */
internal data class Tmpfs(
    val destination: String,
    val perms: String? = null,
    val sizeBytes: Long? = null,
) : InnerSandboxOperation {
    override fun render(): List<String> = buildList {
        perms?.let { addAll(listOf("--perms", it)) }
        sizeBytes?.let { addAll(listOf("--size", it.toString())) }
        addAll(listOf("--tmpfs", destination))
    }
}

/** `--remount-ro DEST` - turns the mask tmpfs over an excluded directory read-only. */
internal data class RemountRo(val destination: String) : InnerSandboxOperation {
    override fun render(): List<String> = listOf("--remount-ro", destination)
}

/** `--proc /proc` - a fresh procfs, only meaningful in the private PID namespace. */
internal object ProcMount : InnerSandboxOperation {
    override fun render(): List<String> = listOf("--proc", "/proc")
}

/** `--dev /dev` - the minimal device set. */
internal object DevMount : InnerSandboxOperation {
    override fun render(): List<String> = listOf("--dev", "/dev")
}

/** A plain flag (`--unshare-pid`, `--unshare-ipc`, `--new-session`, `--die-with-parent`). */
internal data class Flag(val token: String) : InnerSandboxOperation {
    override fun render(): List<String> = listOf(token)
}

/**
 * The composed command view: the ordered operations, the environment the command runs with and
 * the non-fatal findings. Pure data, so the composition can be pinned without starting anything.
 */
internal class InnerSandboxView(
    val cwd: String,
    val operations: List<InnerSandboxOperation>,
    val environment: Map<String, String>,
    val findings: List<String>,
)

/** The ranks deciding which of two mounts with the same destination wins (the higher lands last). */
private const val RANK_TIER = 1
private const val RANK_CWD = 2
private const val RANK_SCRATCH = 3
private const val RANK_CACHE = 4
private const val RANK_GRADLE = 5

/** A host bind before the depth sort: the operation, its destination and its rank for ties. */
private class HostBind(val operation: InnerSandboxOperation, val destination: String, val rank: Int)

/**
 * Composes the view of one command: an empty root rebuilt from the system roots, a private home,
 * the session's `/tmp`, the cwd, the tiers, the scratch directory, the tool caches and the
 * private Gradle home, with the exclusion masks last and a rebuilt environment. Pure, with no
 * host write: the caller owns the per-command cadence and the once-per-process reporting.
 *
 * The composer never falls back to a wider view - a cwd that would expose the host home, a
 * missing mount source or an unusable cache configuration fails the command instead.
 */
internal fun composeInnerSandboxView(
    base: InnerSandboxBase,
    session: InnerSandboxSession,
    probes: HostProbes,
): InnerSandboxView {
    val facts = base.hostFacts
    val cwd = normalize(Path.of(session.cwd).toAbsolutePath().normalize().toString())
    val home = normalize(facts.home)
    // A cwd that is (or contains) the host home would bind the home over the private one and
    // put ~/.ssh, ~/.aws, ~/.gnupg and the browser profiles back into the view. Fail closed -
    // judged on Path ancestry, because the filesystem root is an ancestor of every home and a
    // string-prefix test would silently miss it.
    if (isAncestorOrSelf(Path.of(cwd), Path.of(home))) {
        throw InnerSandboxException(
            "the session working directory '$cwd' is the agent user's home directory or one of its ancestors; "
                    + "its bind would expose the host home. Open the project directory itself, "
                    + "or start the agent with --no-sandbox."
        )
    }
    val findings = mutableListOf<String>()
    val operations = mutableListOf<InnerSandboxOperation>()

    // Namespaces and process view. No --unshare-user: bubblewrap creates its user namespace by
    // itself when it is not setuid-installed. The network namespace stays shared (Gradle's
    // loopback lock handover and every fetch), while the IPC namespace is private.
    operations += Flag("--unshare-pid")
    operations += Flag("--unshare-ipc")
    operations += Flag("--new-session")
    operations += Flag("--die-with-parent")

    appendSystemRoots(operations, probes)
    operations += ProcMount
    operations += DevMount
    operations += Tmpfs("/dev/shm", perms = "1777", sizeBytes = SHARED_MEMORY_BYTES)
    // systemd-resolved's /etc/resolv.conf symlink points into /run, which is deliberately
    // absent; without the resolved target's own bind every name lookup fails misleadingly.
    probes.symbolicLinkTarget("/etc/resolv.conf")?.let { target ->
        val resolved = probePath("/etc", target)
        if (probes.isRegularFile(resolved)) operations += RoBind(resolved, resolved)
    }

    // The private home sits at the host $HOME path, so a tool's default cache candidate
    // ($HOME/.cache/uv, $HOME/.m2) resolves where the tool expects it.
    operations += Tmpfs(home, perms = OWNER_ONLY_MODE, sizeBytes = PRIVATE_HOME_BYTES)

    val tempDir = normalize(Path.of(session.tempDir).toAbsolutePath().normalize().toString())
    if (!probes.isDirectory(tempDir)) {
        throw InnerSandboxException("the session temp directory '$tempDir' does not exist")
    }
    operations += RwBind(tempDir, "/tmp")

    val tiers = resolveTiers(session, cwd, probes, findings)
    val hostBinds = mutableListOf<HostBind>()

    tiers.forEach { tier ->
        val operation = if (tier.readOnly) RoBind(tier.path, tier.path) else RwBind(tier.path, tier.path)
        hostBinds += HostBind(operation, tier.path, RANK_TIER)
    }

    hostBinds += HostBind(RwBind(cwd, cwd), cwd, RANK_CWD)

    val scratchDir = normalize(Path.of(session.scratchDir).toAbsolutePath().normalize().toString())
    if (!probes.isDirectory(scratchDir)) {
        throw InnerSandboxException("the agent's scratch directory '$scratchDir' does not exist")
    }
    hostBinds += HostBind(RwBind(scratchDir, scratchDir), scratchDir, RANK_SCRATCH)

    val boundHostPaths = mutableListOf<String>()
    val cacheEnvironment = mutableListOf<Pair<String, String>>()
    if (base.mountCaches) {
        appendToolCaches(base, cwd, probes, findings, hostBinds, boundHostPaths, cacheEnvironment)
        appendGradleHome(base, cwd, probes, hostBinds, boundHostPaths, cacheEnvironment)
    }

    // Shallowest destination first; the rank decides equal destinations, the higher landing last.
    // So a tier that contains the cwd loses to the cwd's read-write mount, while a cache under
    // the private home lands on top of it.
    hostBinds.sortedWith(compareBy<HostBind> { depth(it.destination) }.thenBy { it.rank })
        .forEach { operations += it.operation }

    appendMasks(base, session, cwd, tiers, boundHostPaths, probes, operations)

    val boundDestinations = mutableListOf<String>()
    operations.forEach { operation -> operationDestinations(operation).forEach { boundDestinations += it } }
    boundDestinations += listOf("/usr", "/etc", "/sys", "/proc", "/dev", "/bin", "/sbin", "/lib", "/lib64")

    val environment = composeEnvironment(base, cwd, cacheEnvironment, boundDestinations, findings)
    return InnerSandboxView(cwd = cwd, operations = operations, environment = environment, findings = findings)
}

/**
 * The environment a command runs with: cleared, then the closed allowlist. A path-valued
 * variable is forwarded only when it points into the view (`PATH` excepted - a search path
 * grants no access, an entry outside simply does not resolve).
 */
private fun composeEnvironment(
    base: InnerSandboxBase,
    cwd: String,
    cacheEnvironment: List<Pair<String, String>>,
    boundDestinations: List<String>,
    findings: MutableList<String>,
): Map<String, String> {
    val facts = base.hostFacts
    val environment = linkedMapOf<String, String>()
    fun forward(name: String, value: String, pathValued: Boolean = true) {
        if (pathValued && !isInsideView(value, boundDestinations)) {
            findings += "'$name' names '$value', which lies outside the command view; not forwarded"
            return
        }
        environment[name] = value
    }

    forward("HOME", facts.home)
    environment["PATH"] = facts.path
    environment["TERM"] = facts.term
    facts.timeZone?.let { environment["TZ"] = it }
    facts.localeEnv.forEach { (name, value) -> environment[name] = value }
    facts.gitIdentity?.let { identity ->
        environment["GIT_AUTHOR_NAME"] = identity.name
        environment["GIT_AUTHOR_EMAIL"] = identity.email
        environment["GIT_COMMITTER_NAME"] = identity.name
        environment["GIT_COMMITTER_EMAIL"] = identity.email
    }
    cacheEnvironment.forEach { (name, value) -> forward(name, value) }
    // Non-path cache settings follow the same switch: they configure caches that are not mounted
    // when sharing is off.
    if (base.mountCaches) {
        PASS_THROUGH_TOOL_ENV_NAMES.forEach { name ->
            facts.toolEnv[name]?.takeIf { it.isNotEmpty() }?.let { environment[name] = it }
        }
    }
    environment["PWD"] = cwd
    return environment
}

private class Tier(val path: String, val readOnly: Boolean)

/**
 * The permission tiers as mounts: a readable tier read-only, a writable tier read-write, a path
 * in both read-write once. A tier inside the cwd is skipped with a finding (the cwd's own mount
 * covers it - a subdirectory that must stay unwritable is an `.aiignore` rule,
 * not a readable tier), while a tier that *contains* the cwd is mounted like any other and the
 * deeper cwd mount keeps it writable.
 */
private fun resolveTiers(
    session: InnerSandboxSession,
    cwd: String,
    probes: HostProbes,
    findings: MutableList<String>,
): List<Tier> {
    val entries = mutableListOf<Tier>()

    fun collect(directories: List<String>, label: String, readOnly: Boolean) {
        directories.forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return@forEach
            val path = normalize(trimmed)
            if (!path.startsWith("/")) throw InnerSandboxException("$label: '$path' is not an absolute host path")
            if (path == "/") throw InnerSandboxException("$label: / cannot be mounted")
            if (path == cwd || path.startsWith("$cwd/")) {
                findings += "skipping permission path '$path' - inside the project directory, " +
                        "which is always mounted read-write"
                return@forEach
            }
            // A missing tier keeps the direct-run behavior: Config.load already warned about it.
            if (!probes.isDirectory(path)) return@forEach
            if (readOnly) {
                if (entries.none { it.path == path }) entries += Tier(path, readOnly = true)
            } else {
                entries.removeAll { it.path == path }
                entries += Tier(path, readOnly = false)
            }
        }
    }

    collect(session.readableDirectories, "permissions.readableDirectories", readOnly = true)
    collect(session.writableDirectories, "permissions.writableDirectories", readOnly = false)
    return entries
}

/**
 * The shared tool caches, mounted where they lie and their variables forwarded at that path.
 * A missing *default* candidate is a finding reported once per process, not an error; an
 * unusable explicit value fails the command naming its variable. Every host directory the view
 * binds is collected into [boundHostPaths], so the protected-path masks know which paths a
 * command can reach.
 */
private fun appendToolCaches(
    base: InnerSandboxBase,
    cwd: String,
    probes: HostProbes,
    findings: MutableList<String>,
    hostBinds: MutableList<HostBind>,
    boundHostPaths: MutableList<String>,
    cacheEnvironment: MutableList<Pair<String, String>>,
) {
    val facts = base.hostFacts
    val destinations = mutableSetOf(cwd)
    TOOL_CACHE_ENTRIES.forEach { entry ->
        val resolution = try {
            resolveCacheEntry(entry, facts, probes)
        } catch (e: CacheConfigurationException) {
            throw InnerSandboxException(e.message ?: "unusable cache configuration")
        }
        resolution.missingDefault?.let { findings += it }
        val hostDir = resolution.hostDir ?: return@forEach
        boundHostPaths += hostDir
        if (hostDir != cwd && !hostDir.startsWith("$cwd/") && destinations.add(hostDir)) {
            hostBinds += HostBind(RwBind(hostDir, hostDir), hostDir, RANK_CACHE)
        }
        // The variable names the mount, explicitly configured or default alike: the view's
        // $HOME is a private tmpfs, so a tool resolving its own default would write there and
        // lose the cache between commands.
        entry.envName?.let { name -> cacheEnvironment += name to (resolution.envValue ?: hostDir) }
    }

    try {
        resolveAndroidSdk(facts, probes)?.let { sdk ->
            boundHostPaths += sdk.hostDir
            if (sdk.hostDir != cwd && !sdk.hostDir.startsWith("$cwd/") && destinations.add(sdk.hostDir)) {
                hostBinds += HostBind(RwBind(sdk.hostDir, sdk.hostDir), sdk.hostDir, RANK_CACHE)
            }
            cacheEnvironment += "ANDROID_HOME" to sdk.envValue
            cacheEnvironment += "ANDROID_SDK_ROOT" to sdk.envValue
        }
    } catch (e: CacheConfigurationException) {
        throw InnerSandboxException(e.message ?: "unusable Android SDK configuration")
    }

    try {
        // adb ignores ANDROID_USER_HOME and reads only $HOME/.android, so a relocated
        // preference directory keeps adb's own home bound beside it.
        val userHome = resolveAndroidUserHome(facts, probes)
        if (userHome == null) {
            findings += "Android user home not found at ${facts.home}/.android; no mount composed for it"
        } else {
            listOfNotNull(userHome.preferencesDir, userHome.adbDir).forEach { dir ->
                boundHostPaths += dir
                if (dir != cwd && !dir.startsWith("$cwd/") && destinations.add(dir)) {
                    hostBinds += HostBind(RwBind(dir, dir), dir, RANK_CACHE)
                }
            }
            // Pinned even when the mount is skipped (a directory inside the cwd is covered by
            // the cwd's own mount): the variable must name the host path, never the private home.
            cacheEnvironment += "ANDROID_USER_HOME" to (userHome.configuredValue ?: userHome.preferencesDir)
        }
    } catch (e: CacheConfigurationException) {
        throw InnerSandboxException(e.message ?: "unusable Android user home configuration")
    }
}

/**
 * The command view's Gradle pattern at the host paths: a private tmpfs at the resolved Gradle home
 * (no daemon registry, no `gradle.properties` visible) with the host's cache leaves bound on
 * top. A Gradle home inside the cwd composes no mount - the cwd's mount already shows it, and a
 * tmpfs there would hide the user's project data - but its variable is still pinned so Gradle
 * uses the configured home instead of the private `$HOME`. The variable is pinned to the
 * composed home, so a relocated `GRADLE_USER_HOME` cannot send Gradle into the private `$HOME`
 * instead.
 */
private fun appendGradleHome(
    base: InnerSandboxBase,
    cwd: String,
    probes: HostProbes,
    hostBinds: MutableList<HostBind>,
    boundHostPaths: MutableList<String>,
    cacheEnvironment: MutableList<Pair<String, String>>,
) {
    val gradleHome = try {
        resolveGradleHome(base.hostFacts, probes)
    } catch (e: CacheConfigurationException) {
        throw InnerSandboxException(e.message ?: "unusable GRADLE_USER_HOME")
    } ?: return
    boundHostPaths += gradleHome
    cacheEnvironment += "GRADLE_USER_HOME" to gradleHome
    if (gradleHome == cwd || gradleHome.startsWith("$cwd/")) return
    hostBinds += HostBind(Tmpfs(gradleHome, perms = OWNER_ONLY_MODE), gradleHome, RANK_GRADLE)
    val layout = resolveGradleCacheLayout(gradleHome, probes)
    (layout.leaves + layout.versionLeaves).forEach { leaf ->
        hostBinds += HostBind(
            RwBind(leaf.source, "$gradleHome/${leaf.relative}"),
            "$gradleHome/${leaf.relative}",
            RANK_GRADLE
        )
    }
}

/**
 * The masks, composed last so they win over every bind: a read-axis file is covered by the
 * empty mask file, a read-axis directory by an empty read-only tmpfs, a write-axis policy file
 * by a read-only bind of itself. The walk covers the cwd and the tiers at every depth (caches,
 * the scratch directory and the session temp directory are not walked), and the agent's
 * credentials - the config and state directories and the resolved key file - are masked
 * wherever a bound path contains them: the cwd, a tier, the scratch directory, a tool cache or
 * the Gradle home. A read-only tier is not judged on the write axis: its mount already refuses
 * writes, so only the cwd and the writable tiers are write roots.
 */
private fun appendMasks(
    base: InnerSandboxBase,
    session: InnerSandboxSession,
    cwd: String,
    tiers: List<Tier>,
    boundHostPaths: List<String>,
    probes: HostProbes,
    operations: MutableList<InnerSandboxOperation>,
) {
    val tierPaths = tiers.map { it.path }
    val masked = mutableListOf<String>()
    fun maskDirectory(path: String) {
        if (path in masked) return
        operations += Tmpfs(path, perms = OWNER_ONLY_MODE)
        operations += RemountRo(path)
        masked += path
    }

    fun maskFile(path: String) {
        if (masked.any { path == it || path.startsWith("$it/") }) return
        if (!probes.isRegularFile(session.emptyMaskFile)) {
            throw InnerSandboxException(
                "the empty mask file '${session.emptyMaskFile}' does not exist; the command cannot be composed",
            )
        }
        operations += RoBind(session.emptyMaskFile, path)
        masked += path
    }

    // The scratch directory is bound read-write too, so a protected directory inside it is
    // masked as well - but it is not a walk root: everything in it was written by the agent or
    // by a command, not by the user whose secrets this protects.
    val boundSources = (listOf(cwd) + tierPaths + boundHostPaths + session.scratchDir).map { normalize(it) }
    listOf(base.hostFacts.configDir, base.stateDir).map { normalize(it) }.forEach { protected ->
        if (boundSources.any { protected == it || protected.startsWith("$it/") } && probes.isDirectory(protected)) {
            maskDirectory(protected)
        }
    }
    base.apiKeyFile?.let { normalize(it) }?.let { keyFile ->
        if (boundSources.any { keyFile == it || keyFile.startsWith("$it/") } && probes.isRegularFile(keyFile)) {
            maskFile(keyFile)
        }
    }

    val excluded = session.exclusionWalkCache.walk(
        roots = listOf(cwd) + tierPaths,
        exclusions = FileAccessExclusions.create(
            cwd = cwd,
            // The scratch directory is a read-trust root as well (the file tools receive it in
            // their read tier), so a rule file above a project rooted inside it applies here too.
            readableDirectories = session.readableDirectories + session.scratchDir,
            writableDirectories = session.writableDirectories,
        ),
        unwalkedPaths = listOf(session.scratchDir, session.tempDir),
        writeRoots = listOf(cwd) + tiers.filter { !it.readOnly }.map { it.path },
    )
    excluded.forEach { entry ->
        when (entry.axis) {
            AccessAxis.WRITE -> operations += RoBind(entry.path, entry.path)
            AccessAxis.READ -> when (entry.kind) {
                GlobEntryKind.FILE -> maskFile(entry.path)
                GlobEntryKind.DIRECTORY -> maskDirectory(entry.path)
            }
        }
    }
}

/** The system roots, derived from the host: a merged-usr symlink stays a symlink in the view. */
private fun appendSystemRoots(operations: MutableList<InnerSandboxOperation>, probes: HostProbes) {
    if (probes.isDirectory("/usr")) operations += RoBind("/usr", "/usr")
    listOf("/bin", "/sbin", "/lib", "/lib64", "/lib32", "/libx32").forEach { root ->
        when {
            probes.symbolicLinkTarget(root) != null -> operations += Symlink(probes.symbolicLinkTarget(root)!!, root)
            probes.isDirectory(root) -> operations += RoBind(root, root)
        }
    }
    if (probes.isDirectory("/etc")) operations += RoBind("/etc", "/etc")
    if (probes.isDirectory("/sys")) operations += RoBind("/sys", "/sys")
}

/**
 * Renders the full argv of one command: the helper, the view's operations, the cleared
 * environment with its allowlist, the `--chdir` (which also sets `PWD`) and the shared
 * `<shell> -c <command> sh <args...>` tail - the model's elements stay positional parameters.
 */
internal fun renderInnerSandboxArgv(
    helper: String,
    view: InnerSandboxView,
    command: String,
    args: List<String>,
): List<String> = buildList {
    add(helper)
    view.operations.forEach { addAll(it.render()) }
    add("--clearenv")
    view.environment.forEach { (name, value) -> addAll(listOf("--setenv", name, value)) }
    addAll(listOf("--chdir", view.cwd))
    addAll(shellArgv(command, args))
}

/** True when [path] lies at or below one of the view's mount destinations. */
private fun isInsideView(path: String, boundDestinations: List<String>): Boolean {
    val normalized = normalize(path)
    return boundDestinations.any { destination ->
        val root = normalize(destination)
        normalized == root || normalized.startsWith("$root/")
    }
}

/** The destinations an operation establishes, for the environment's path-valued check. */
private fun operationDestinations(operation: InnerSandboxOperation): List<String> = when (operation) {
    is RwBind -> listOf(operation.destination)
    is RoBind -> listOf(operation.destination)
    is Symlink -> listOf(operation.link)
    is Tmpfs -> listOf(operation.destination)
    is RemountRo -> listOf(operation.destination)
    ProcMount -> listOf("/proc")
    DevMount -> listOf("/dev")
    is Flag -> emptyList()
}

private fun probePath(base: String, target: String): String =
    normalize(Path.of(base).resolve(target).toAbsolutePath().normalize().toString())

/**
 * Whether [candidate] is [path] itself or an ancestor of it - the containment test as `Path`
 * sees it, so `/` is an ancestor of every home.
 */
private fun isAncestorOrSelf(candidate: Path, path: Path): Boolean = path.startsWith(candidate)

private fun normalize(path: String): String = path.trimEnd('/').ifEmpty { "/" }

private fun depth(path: String): Int = path.count { it == '/' }
