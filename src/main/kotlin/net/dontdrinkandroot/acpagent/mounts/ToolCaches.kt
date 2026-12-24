package net.dontdrinkandroot.acpagent.mounts

/**
 * One tool cache of the shared table: the environment variable the tool reads its cache location
 * from (null when the tool has no such variable), and the default candidates on the host.
 * Deliberately holds no destination - the container relocates a default candidate to the tool's
 * in-container default while the command view binds it where it lies, but both read this list.
 */
data class ToolCacheEntry(val name: String, val envName: String?, val candidates: List<String>)

/** Every shared tool cache, in the order both renderers compose their mounts. */
val TOOL_CACHE_ENTRIES: List<ToolCacheEntry> = listOf(
    ToolCacheEntry("uv", "UV_CACHE_DIR", listOf("%cache%/uv")),
    ToolCacheEntry("pip", "PIP_CACHE_DIR", listOf("%cache%/pip")),
    ToolCacheEntry("composer", "COMPOSER_CACHE_DIR", listOf("%cache%/composer")),
    ToolCacheEntry("yarn", "YARN_CACHE_FOLDER", listOf("%cache%/yarn")),
    ToolCacheEntry("huggingface", "HF_HOME", listOf("%cache%/huggingface")),
    ToolCacheEntry("npm", "NPM_CONFIG_CACHE", listOf("%home%/.npm")),
    ToolCacheEntry("m2", null, listOf("%home%/.m2")),
    ToolCacheEntry("cargo", "CARGO_HOME", listOf("%home%/.cargo")),
    // go/pkg/mod is the module cache only; GOPATH itself is not shared (cache mounts carry no secret).
    ToolCacheEntry("gomodcache", "GOMODCACHE", listOf("%home%/go/pkg/mod")),
    ToolCacheEntry("nuget", "NUGET_PACKAGES", listOf("%home%/.nuget/packages")),
    ToolCacheEntry("pub", "PUB_CACHE", listOf("%home%/.pub-cache")),
    // pnpm reads its config from pnpm_config_*/PNPM_CONFIG_* env vars (pnpm.io/configuring),
    // so its store/cache go through the same explicit/fallback policy.
    ToolCacheEntry("pnpm-store", "PNPM_CONFIG_STORE_DIR", listOf("%data%/pnpm/store")),
    ToolCacheEntry("pnpm-cache", "PNPM_CONFIG_CACHE_DIR", listOf("%cache%/pnpm")),
    ToolCacheEntry("konan", "KONAN_DATA_DIR", listOf("%home%/.konan")),
    ToolCacheEntry("rustup", "RUSTUP_HOME", listOf("%home%/.rustup")),
)

/** Expands the `%home%`/`%cache%`/`%data%` placeholders of the table against [facts]. */
private fun ToolCacheEntry.expandedCandidates(facts: HostFacts): List<String> =
    candidates.map {
        it.replace("%home%", facts.home).replace("%cache%", facts.xdgCacheHome).replace("%data%", facts.xdgDataHome)
    }

/** A configured or default cache value the sandbox cannot honor: the composition fails loudly. */
class CacheConfigurationException(message: String) : Exception(message)

/**
 * The resolution of one cache entry:
 *
 * - [hostDir] is the host directory to bind (null when a missing *default* candidate composes no
 *   mount); its value equals the configured spelling's normalized form, so an explicit cache is
 *   identity-bound.
 * - [envValue] is what the tool's variable must carry (`null` = do not forward it). An explicit
 *   value travels verbatim (trailing slash included); a default candidate is forwarded at the
 *   destination the renderer mounts it on.
 * - [missingDefault] is the finding of a default candidate that does not exist, so only a caller
 *   that reports it (the command view) says so; the container keeps its silent skip.
 */
data class CacheResolution(
    val hostDir: String? = null,
    val envValue: String? = null,
    val missingDefault: String? = null,
)

/**
 * Resolves one cache entry against the host. An *explicit* cache variable is validated the same
 * way in both modes - absolute, not the root, an existing directory ([createMissing] lets the
 * container's supervisor create it; the command view must not write to the host) - while a
 * missing *default* candidate is not an error.
 */
fun resolveCacheEntry(
    entry: ToolCacheEntry,
    facts: HostFacts,
    probes: HostProbes,
    createMissing: Boolean,
): CacheResolution {
    val configured = entry.envName?.let { facts.toolEnv[it]?.takeIf(String::isNotEmpty) }
    if (configured != null) {
        if (!configured.startsWith("/")) {
            throw CacheConfigurationException("${entry.envName}: $configured is not an absolute host path")
        }
        val normalized = configured.trimEnd('/')
        if (normalized.isEmpty()) {
            throw CacheConfigurationException("${entry.envName}: / cannot be used as a cache directory")
        }
        if (!probes.isDirectory(normalized)) {
            if (!createMissing) {
                throw CacheConfigurationException("${entry.envName}: $configured does not exist on the host")
            }
            if (!probes.createDirectories(normalized)) {
                throw CacheConfigurationException("${entry.envName}: $configured could not be created on the host")
            }
        }
        return CacheResolution(hostDir = normalized, envValue = configured)
    }
    val hostDir = entry.expandedCandidates(facts).firstOrNull { probes.isDirectory(it) }
        ?: return CacheResolution(
            missingDefault = entry.envName?.let {
                "${entry.name} cache not found at " +
                        "${entry.expandedCandidates(facts).joinToString(", ")}; no mount composed for it"
            },
        )
    // The renderer supplies the destination-dependent env value.
    return CacheResolution(hostDir = hostDir)
}

/** The non-path cache setting the tools need forwarded when set (`UV_LINK_MODE`, ...). */
val PASS_THROUGH_TOOL_ENV_NAMES: List<String> = listOf(
    "UV_LINK_MODE",
    "PNPM_CONFIG_ENABLE_GLOBAL_VIRTUAL_STORE",
)

/**
 * The Gradle user home as both renderers consume it. The whole home is never shared: only the
 * content-addressed cache leaves are, over a private home the renderer composes itself
 * (a tmpfs in the container, a tmpfs over the host path in the command view).
 */
class GradleCacheLayout(
    /** Existing or (container-only) created leaf directories, at their `home`-relative paths. */
    val leaves: List<GradleCacheLeaf>,
    /** Gradle versions whose cache directory gets the shared, version-bound leaves. */
    val versions: List<String>,
    /** The existing or (container-only) created leaves inside `caches/<version>`. */
    val versionLeaves: List<GradleCacheLeaf>,
)

/** One shared Gradle cache leaf: the host source and its path relative to the Gradle home. */
data class GradleCacheLeaf(val source: String, val relative: String)

/**
 * The resolved Gradle home, or null when the host has none (and none is configured).
 *
 * A configured `GRADLE_USER_HOME` is validated fatally in both modes: a relative value or the
 * root would make one mode ignore a setting the other resolves.
 */
fun resolveGradleHome(facts: HostFacts, probes: HostProbes): String? {
    val configured = facts.toolEnv["GRADLE_USER_HOME"]?.takeIf(String::isNotEmpty)
    if (configured != null) {
        if (!configured.startsWith("/")) {
            throw CacheConfigurationException("GRADLE_USER_HOME: $configured is not an absolute host path")
        }
        val normalized = configured.trimEnd('/')
        if (normalized.isEmpty()) {
            throw CacheConfigurationException("GRADLE_USER_HOME: / cannot be used as the Gradle home")
        }
        return normalized
    }
    return "${facts.home}/.gradle".takeIf { probes.isDirectory(it) }
}

/**
 * Resolves the shared Gradle cache leaves. [createMissing] is the container-only write seam
 * (its supervisor creates the current-format leaves so a first build can write through them);
 * the command view passes false and shares only what exists.
 */
fun resolveGradleCacheLayout(
    gradleHome: String,
    probes: HostProbes,
    createMissing: Boolean,
): GradleCacheLayout {
    val cachesDir = "$gradleHome/caches"
    listOf(
        "$cachesDir/modules-2",
        "$cachesDir/jars-9",
        "$cachesDir/build-cache-1",
        "$gradleHome/wrapper/dists",
        "$gradleHome/jdks",
    ).forEach { if (createMissing) probes.createDirectories(it) }

    val leaves = mutableListOf<GradleCacheLeaf>()
    fun shareLeaf(relative: String) {
        val source = "$gradleHome/$relative"
        if (probes.isDirectory(source)) leaves += GradleCacheLeaf(source, relative)
    }

    shareLeaf("caches/modules-2")
    val children = probes.childDirectoryNames(cachesDir)
    // One group per cache family, like the shell's three loops (jars-*, build-cache-*,
    // transforms-*), so the argv keeps the old ordering.
    listOf("jars-", "build-cache-", "transforms-").forEach { prefix ->
        children.filter { it.startsWith(prefix) }.forEach { name -> shareLeaf("caches/$name") }
    }
    shareLeaf("wrapper/dists")
    shareLeaf("jdks")

    // Versions come from the digit-named cache dirs plus the shared wrapper dists, so a wrapper
    // upgrade is shared from the first session instead of re-deriving the generated-gradle-jars.
    val versions = mutableListOf<String>()
    children.forEach { name ->
        if (name.firstOrNull()?.isDigit() == true) versions += name
    }
    probes.childDirectoryNames("$gradleHome/wrapper/dists").forEach { name ->
        if (!name.startsWith("gradle-")) return@forEach
        val version = name.removePrefix("gradle-").removeSuffix("-bin").removeSuffix("-all")
        if (version.isNotEmpty() && version.first().isDigit() && version !in versions) versions += version
    }

    val versionLeaves = mutableListOf<GradleCacheLeaf>()
    versions.forEach { version ->
        val versionDir = "$cachesDir/$version"
        listOf("transforms", "generated-gradle-jars").forEach { leaf ->
            if (createMissing) probes.createDirectories("$versionDir/$leaf")
            val source = "$versionDir/$leaf"
            if (probes.isDirectory(source)) versionLeaves += GradleCacheLeaf(source, "caches/$version/$leaf")
        }
    }
    return GradleCacheLayout(leaves = leaves, versions = versions, versionLeaves = versionLeaves)
}

/** The Android SDK directory, when the host has (or is configured with) one. */
data class AndroidSdkResolution(
    /** The value both `ANDROID_HOME` and `ANDROID_SDK_ROOT` carry (the configured spelling). */
    val envValue: String,
    /** The host directory to bind. */
    val hostDir: String,
    /** True for the `$HOME/Android/Sdk` candidate, which the container relocates. */
    val defaultCandidate: Boolean,
)

/**
 * Resolves the host Android SDK: an explicit `ANDROID_HOME`/`ANDROID_SDK_ROOT` (first one set
 * wins, so it must be an existing directory) or an existing default candidate. The container
 * relocates a default candidate to its in-container default; the command view binds it where it
 * lies. Null when there is no SDK to share.
 */
fun resolveAndroidSdk(facts: HostFacts, probes: HostProbes): AndroidSdkResolution? {
    val explicitName = when {
        facts.toolEnv["ANDROID_HOME"]?.isNotEmpty() == true -> "ANDROID_HOME"
        facts.toolEnv["ANDROID_SDK_ROOT"]?.isNotEmpty() == true -> "ANDROID_SDK_ROOT"
        else -> null
    }
    if (explicitName != null) {
        val configured = facts.toolEnv.getValue(explicitName)
        if (!configured.startsWith("/")) {
            throw CacheConfigurationException("$explicitName: $configured is not an absolute host path")
        }
        if (configured == "/") {
            throw CacheConfigurationException("$explicitName: / cannot be the Android SDK directory")
        }
        if (!probes.isDirectory(configured)) {
            throw CacheConfigurationException("$explicitName: $configured is not a directory on the host")
        }
        val normalized = configured.trimEnd('/')
        return AndroidSdkResolution(envValue = configured, hostDir = normalized, defaultCandidate = false)
    }
    val candidate = "${facts.home}/Android/Sdk"
    if (!probes.isDirectory(candidate)) return null
    return AndroidSdkResolution(envValue = candidate, hostDir = candidate, defaultCandidate = true)
}

/** The Android user home: the directory the SDK tools read, plus adb's own key directory. */
data class AndroidUserHomeResolution(
    /** The host directory `ANDROID_USER_HOME` names (the default candidate when unset). */
    val preferencesDir: String,
    /** The configured spelling forwarded verbatim; null for a default candidate, whose renderer pins it. */
    val configuredValue: String?,
    /**
     * adb's `$HOME/.android` when it exists and differs from [preferencesDir]: adb reads only
     * that path and ignores `ANDROID_USER_HOME` (AOSP issue 264750809).
     */
    val adbDir: String?,
)

/**
 * Resolves the Android user home that holds the debug keystore and adb's key: an explicit
 * `ANDROID_USER_HOME` (validated fatally, like `ANDROID_HOME`) or the existing `$HOME/.android`.
 * Null when there is nothing to share - a missing default is never created. adb ignores the
 * variable, so its own `$HOME/.android` is reported as [AndroidUserHomeResolution.adbDir] when an
 * explicit value names another directory.
 */
fun resolveAndroidUserHome(facts: HostFacts, probes: HostProbes): AndroidUserHomeResolution? {
    val defaultDir = "${facts.home}/.android".takeIf { probes.isDirectory(it) }
    val configured = facts.toolEnv["ANDROID_USER_HOME"]?.takeIf(String::isNotEmpty)
    if (configured != null) {
        if (!configured.startsWith("/")) {
            throw CacheConfigurationException("ANDROID_USER_HOME: $configured is not an absolute host path")
        }
        val normalized = configured.trimEnd('/')
        if (normalized.isEmpty()) {
            throw CacheConfigurationException("ANDROID_USER_HOME: / cannot be the Android user home")
        }
        if (!probes.isDirectory(normalized)) {
            throw CacheConfigurationException("ANDROID_USER_HOME: $configured is not a directory on the host")
        }
        return AndroidUserHomeResolution(
            preferencesDir = normalized,
            configuredValue = configured,
            adbDir = defaultDir?.takeIf { it != normalized },
        )
    }
    val preferences = defaultDir ?: return null
    return AndroidUserHomeResolution(preferencesDir = preferences, configuredValue = null, adbDir = null)
}
