package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.mounts.GitIdentity
import net.dontdrinkandroot.acpagent.mounts.HostFacts
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * The argv pin of the command view, in the shape the `docker run` pin table uses: rows per
 * mount kind, one per namespace flag, one for the mount order and one negative closure for "no
 * environment variable selects a mode". The composer is pure, so every row resolves from
 * declared fixture facts - no process is started.
 */
@Pins("inner-sandbox", "Commands run inside an inner sandbox unless it is disabled")
@Pins("inner-sandbox", "The view holds the system roots, the project and the tiers")
@Pins("inner-sandbox", "A command receives a rebuilt environment")
@Pins("inner-sandbox", "The Android user home persists between commands")
@Pins("inner-sandbox", "A command keeps the host network")
class InnerSandboxArgvPinTest {

    private fun facts(
        home: String = "/fixtures/home",
        configDir: String = "/fixtures/config/ddr-acp-agent",
        stateHome: String = "/fixtures/state",
        toolEnv: Map<String, String> = emptyMap(),
    ) = HostFacts(
        uid = 1001,
        gid = 1001,
        home = home,
        xdgCacheHome = "$home/.cache",
        xdgDataHome = "$home/.local/share",
        xdgStateHome = stateHome,
        configDir = configDir,
        term = "xterm-256color",
        timeZone = "Europe/Berlin",
        gitIdentity = GitIdentity("Test User", "test@example.com"),
        toolEnv = toolEnv,
        localeEnv = mapOf("LANG" to "en_US.UTF-8"),
        path = "/usr/bin:/bin",
    )

    private fun view(
        readable: List<String> = emptyList(),
        writable: List<String> = emptyList(),
        probes: net.dontdrinkandroot.acpagent.mounts.HostProbes = HostProbesDouble.fixture(),
        base: InnerSandboxBase = base(),
        session: InnerSandboxSession = session(readable = readable, writable = writable),
    ): InnerSandboxView = composeInnerSandboxView(base, session, probes)

    private fun base(
        hostFacts: HostFacts = facts(),
        apiKeyFile: String? = null,
        mountCaches: Boolean = true,
        stateDir: String = "/fixtures/state/ddr-acp-agent",
    ) = InnerSandboxBase(
        hostFacts = hostFacts,
        stateDir = stateDir,
        apiKeyFile = apiKeyFile,
        mountCaches = mountCaches,
    )

    private fun session(
        cwd: String = "/fixtures/project",
        readable: List<String> = emptyList(),
        writable: List<String> = emptyList(),
        scratchDir: String = "/fixtures/scratch",
        tempDir: String = "/fixtures/scratch/tmp/sess",
        emptyMaskFile: String = "/fixtures/state/ddr-acp-agent/empty-mask",
    ) = InnerSandboxSession(cwd, readable, writable, scratchDir, tempDir, emptyMaskFile)

    private fun argv(view: InnerSandboxView): List<String> =
        renderInnerSandboxArgv("/fixtures/bin/bwrap", view, "echo hi", emptyList())

    /** Every mount operation as `(flag, source, destination)` in argv order. */
    private fun mounts(argv: List<String>): List<Triple<String, String, String>> =
        argv.windowed(3).filter { it[0] == "--bind" || it[0] == "--ro-bind" }
            .map { Triple(it[0], it[1], it[2]) }

    private fun assertOrder(mounts: List<Triple<String, String, String>>, earlier: String, later: String) {
        val earlierAt = mounts.indexOfLast { it.third == earlier }
        val laterAt = mounts.indexOfLast { it.third == later }
        assertTrue(
            earlierAt >= 0 && laterAt >= 0 && earlierAt < laterAt,
            "expected $earlier before $later, was $mounts"
        )
    }

    @Test
    fun `the system roots are read-only and the merged-usr links are mirrored`() {
        val argv = argv(view())
        assertTrue(argv.containsAll(listOf("--ro-bind", "/usr", "/usr")))
        assertTrue(argv.containsAll(listOf("--ro-bind", "/etc", "/etc")), "the certificate store lives under /etc")
        assertTrue(argv.containsAll(listOf("--ro-bind", "/sys", "/sys")))
        assertTrue(argv.containsAll(listOf("--symlink", "usr/bin", "/bin")))
        assertTrue(argv.containsAll(listOf("--symlink", "usr/sbin", "/sbin")))
        assertFalse(
            mounts(argv).any { it.second == "/bin" || it.third == "/bin" },
            "a merged-usr host must not get a bind there",
        )
    }

    @Test
    fun `proc dev and shared memory are private and sized`() {
        val argv = argv(view())
        assertTrue(argv.containsAll(listOf("--proc", "/proc")))
        assertTrue(argv.containsAll(listOf("--dev", "/dev")))
        assertTrue(argv.containsAll(listOf("--perms", "1777", "--size", "67108864", "--tmpfs", "/dev/shm")))
        assertTrue(
            argv.indexOf("/dev/shm") > argv.indexOf("--dev"),
            "the /dev/shm flags follow --dev: --perms/--size modify the next --tmpfs",
        )
    }

    @Test
    fun `the namespaces are private except the network`() {
        val argv = argv(view())
        assertTrue(argv.contains("--unshare-pid"))
        assertTrue(argv.contains("--unshare-ipc"))
        assertTrue(argv.contains("--new-session"))
        assertTrue(argv.contains("--die-with-parent"))
        assertFalse(
            argv.contains("--unshare-net"),
            "the network namespace stays shared (loopback lock handover, egress)"
        )
        assertFalse(argv.contains("--unshare-user"), "bubblewrap creates the user namespace by itself")
        assertFalse(
            argv.contains("--disable-userns"),
            "kernel hardening is a non-goal; nested user namespaces stay allowed"
        )
    }

    @Test
    fun `the home is a private sized tmpfs and the session temp directory is tmp`() {
        val argv = argv(view())
        assertTrue(argv.containsAll(listOf("--perms", "0700", "--size", "1073741824", "--tmpfs", "/fixtures/home")))
        assertTrue(argv.containsAll(listOf("--bind", "/fixtures/scratch/tmp/sess", "/tmp")))
    }

    @Test
    fun `the cwd and the scratch directory are read-write, tiers keep their mode`() {
        val mounts =
            mounts(argv(view(readable = listOf("/fixtures/readable"), writable = listOf("/fixtures/writable"))))
        assertTrue(Triple("--bind", "/fixtures/project", "/fixtures/project") in mounts)
        assertTrue(Triple("--bind", "/fixtures/scratch", "/fixtures/scratch") in mounts)
        assertTrue(Triple("--ro-bind", "/fixtures/readable", "/fixtures/readable") in mounts)
        assertTrue(Triple("--bind", "/fixtures/writable", "/fixtures/writable") in mounts)
    }

    @Test
    fun `the image is resolved at its own path and the gradle home stays private`() {
        val probes = HostProbesDouble.fixture(
            directories = HostProbesDouble.fixtureDirectories + listOf(
                "/fixtures/home/.gradle",
                "/fixtures/home/.gradle/caches/modules-2",
                "/fixtures/home/.gradle/daemon",
            ),
        )
        val mounts = mounts(argv(view(probes = probes)))
        assertTrue(
            Triple(
                "--bind",
                "/fixtures/home/.gradle/caches/modules-2",
                "/fixtures/home/.gradle/caches/modules-2"
            ) in mounts
        )
        assertTrue(mounts.none { it.third.contains("/daemon") }, "the registry stays private, was $mounts")
    }

    @Test
    fun `the environment is cleared before its allowlist and the command tail is shared`() {
        val argv = renderInnerSandboxArgv("/fixtures/bin/bwrap", view(), "printf '[%s]' \"\$@\"", listOf("a b", "c"))
        assertTrue(argv.indexOf("--setenv") > argv.indexOf("--clearenv"), "the allowlist must be the final environment")
        assertTrue(argv.containsAll(listOf("--setenv", "PWD", "/fixtures/project")))
        assertTrue(argv.containsAll(listOf("--setenv", "HOME", "/fixtures/home")))
        assertTrue(argv.containsAll(listOf("--setenv", "TERM", "xterm-256color")))
        assertTrue(argv.containsAll(listOf("--setenv", "TZ", "Europe/Berlin")))
        assertTrue(argv.containsAll(listOf("--setenv", "LANG", "en_US.UTF-8")))
        assertTrue(argv.containsAll(listOf("--setenv", "GIT_AUTHOR_EMAIL", "test@example.com")))
        assertTrue(argv.containsAll(listOf("--setenv", "PATH", "/usr/bin:/bin")))
        assertTrue(argv.containsAll(listOf("--chdir", "/fixtures/project")))
        // The shared builder: the model's elements stay positional parameters.
        assertEquals(listOf("/bin/sh", "-c", "printf '[%s]' \"\$@\"", "sh", "a b", "c"), argv.takeLast(6))
    }

    @Test
    fun `no environment variable selects a mode`() {
        // The negative closure of design decision 1: the layer is a startup argument.
        val environment = view().environment
        assertFalse(environment.keys.any { it.startsWith("ACP_") || it.contains("SANDBOX") }, environment.toString())
        assertFalse(environment.keys.any { it.startsWith("DDR_ACP_AGENT_") }, environment.toString())
    }

    @Test
    fun `the android user home is bound where it lies and pinned`() {
        val probes = HostProbesDouble.fixture(
            directories = HostProbesDouble.fixtureDirectories + listOf("/fixtures/home/.android"),
        )
        val view = view(probes = probes)
        assertTrue(
            Triple("--bind", "/fixtures/home/.android", "/fixtures/home/.android") in mounts(argv(view)),
            "the default Android user home must be bound where it lies, was ${mounts(argv(view))}",
        )
        assertEquals("/fixtures/home/.android", view.environment["ANDROID_USER_HOME"])
    }

    @Test
    fun `a relocated android user home keeps adb's own home`() {
        val probes = HostProbesDouble.fixture(
            directories = HostProbesDouble.fixtureDirectories + listOf(
                "/fixtures/android-prefs",
                "/fixtures/home/.android"
            ),
        )
        val view = view(
            probes = probes,
            base = base(hostFacts = facts(toolEnv = mapOf("ANDROID_USER_HOME" to "/fixtures/android-prefs/"))),
        )
        val mounts = mounts(argv(view))
        assertTrue(
            Triple("--bind", "/fixtures/android-prefs", "/fixtures/android-prefs") in mounts,
            "the configured preference directory must be bound at its path, was $mounts",
        )
        assertTrue(
            Triple("--bind", "/fixtures/home/.android", "/fixtures/home/.android") in mounts,
            "adb reads only \$HOME/.android, was $mounts",
        )
        assertEquals("/fixtures/android-prefs/", view.environment["ANDROID_USER_HOME"])
    }

    @Test
    fun `the cache switch disables the android user home too`() {
        val probes = HostProbesDouble.fixture(
            directories = HostProbesDouble.fixtureDirectories + listOf("/fixtures/home/.android"),
        )
        val view = view(probes = probes, base = base(mountCaches = false))
        assertTrue(mounts(argv(view)).none { it.third.endsWith("/.android") }, "no Android mount expected")
        assertFalse("ANDROID_USER_HOME" in view.environment)
    }

    @Test
    fun `an unusable android user home fails the command`() {
        val failure = assertFailsWith<InnerSandboxException> {
            view(
                base = base(hostFacts = facts(toolEnv = mapOf("ANDROID_USER_HOME" to "relative/home"))),
            )
        }
        assertEquals("ANDROID_USER_HOME: relative/home is not an absolute host path", failure.message)
    }

    @Test
    fun `the masks of the walked tree are composed last`() {
        // The walk reads the real filesystem, so the mask row uses one minimal real tree.
        val root = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "inner-sandbox-pin-")
        try {
            val project = root.resolve("project").createDirectories()
            val tier = root.resolve("tier").createDirectories()
            val state = root.resolve("state/ddr-acp-agent").createDirectories()
            val scratch = root.resolve("scratch").also {
                Files.createDirectory(
                    it,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
                )
            }
            val temp = Path.of(prepareSessionTempDirectory(scratch.toString(), "sess_pin0000000001"))
            val emptyMask = state.resolve(EMPTY_MASK_FILE_NAME).also { Files.createFile(it) }
            val configDir = tier.resolve("config/ddr-acp-agent").createDirectories()
            val key = tier.resolve("keys/openrouter.key").also {
                Files.createDirectories(it.parent)
                it.writeText("sk-test\n")
            }
            project.resolve("sub").createDirectories().resolve(".env.local").writeText("SECRET=1\n")
            project.resolve(".ddr-acp-agent/run.json").also { Files.createDirectories(it.parent) }.writeText("{}")
            tier.resolve(".env.local").writeText("SECRET=2\n")

            val anchors = facts(
                home = root.resolve("home").toString(),
                configDir = configDir.toString(),
                stateHome = root.resolve("state").toString(),
            )
            val anchorsView = view(
                probes = net.dontdrinkandroot.acpagent.mounts.RealHostProbes(),
                base = InnerSandboxBase(
                    hostFacts = anchors,
                    stateDir = state.toString(),
                    apiKeyFile = key.toString(),
                    mountCaches = false,
                ),
                session = InnerSandboxSession(
                    cwd = project.toString(),
                    readableDirectories = listOf(tier.toString()),
                    writableDirectories = emptyList(),
                    scratchDir = scratch.toString(),
                    tempDir = temp.toString(),
                    emptyMaskFile = emptyMask.toString(),
                ),
            )
            val argv = renderInnerSandboxArgv("/fixtures/bin/bwrap", anchorsView, "true", emptyList())
            val mounts = mounts(argv)
            val cwdAt = mounts.indexOfLast { it.third == project.toString() }
            val deepMaskAt = mounts.indexOfLast { it.third == project.resolve("sub/.env.local").toString() }
            assertTrue(deepMaskAt > cwdAt, "a mask lands after the cwd bind, was $mounts")
            assertTrue(
                mounts.contains(
                    Triple(
                        "--ro-bind",
                        emptyMask.toString(),
                        project.resolve("sub/.env.local").toString()
                    )
                ),
                "a read-axis file is masked with the empty mask file, was $mounts",
            )
            assertTrue(
                mounts.contains(Triple("--ro-bind", emptyMask.toString(), tier.resolve(".env.local").toString())),
                "a secret in a tier is masked with the empty mask file, was $mounts",
            )
            assertTrue(
                mounts.contains(Triple("--ro-bind", emptyMask.toString(), key.toString())),
                "a custom key file inside a tier is masked with the empty mask file, was $mounts",
            )
            assertTrue(
                mounts.none { it.second == configDir.toString() || it.third == configDir.toString() },
                "the config directory inside the tier is masked, never bound, was $mounts",
            )
            assertTrue(
                argv.containsAll(listOf("--tmpfs", configDir.toString())),
                "the config directory is covered by an empty read-only tmpfs, was $argv",
            )
            assertTrue(
                mounts.contains(
                    Triple(
                        "--ro-bind",
                        project.resolve(".ddr-acp-agent").toString(),
                        project.resolve(".ddr-acp-agent").toString()
                    )
                ),
                "a write-axis policy directory stays readable and read-only, was $mounts",
            )
            val tierAt = mounts.indexOfLast { it.third == tier.toString() }
            assertOrder(mounts, tier.toString(), project.toString())
            assertTrue(tierAt < mounts.indexOfLast { it.third == tier.resolve(".env.local").toString() })
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}

/**
 * A probe double for the pure argv pin: the system roots and the fixture tree are declared, so
 * the composition never depends on the machine running the tests.
 */
private class HostProbesDouble(
    directories: List<String>,
    files: List<String> = emptyList(),
    private val links: Map<String, String> = mapOf(
        "/bin" to "usr/bin", "/sbin" to "usr/sbin", "/lib" to "usr/lib", "/lib64" to "usr/lib64",
    ),
) : net.dontdrinkandroot.acpagent.mounts.HostProbes {

    private val directories = directories.toMutableSet()
    private val files = files.toMutableSet()

    override fun isDirectory(path: String): Boolean = path in directories

    override fun exists(path: String): Boolean = path in directories || path in files

    override fun isRegularFile(path: String): Boolean = path in files

    override fun createDirectories(path: String): Boolean = directories.add(path)

    override fun childDirectoryNames(parent: String): List<String> =
        directories.filter { it.substringBeforeLast('/') == parent }
            .map { it.substringAfterLast('/') }
            .sorted()

    override fun symbolicLinkTarget(path: String): String? = links[path]

    companion object {
        val fixtureDirectories: List<String> = listOf(
            "/usr", "/etc", "/sys", "/proc", "/dev",
            "/fixtures/project", "/fixtures/project/.ddr-acp-agent", "/fixtures/scratch", "/fixtures/scratch/tmp",
            "/fixtures/scratch/tmp/sess", "/fixtures/state", "/fixtures/state/ddr-acp-agent",
            "/fixtures/config", "/fixtures/config/ddr-acp-agent", "/fixtures/home",
            "/fixtures/readable", "/fixtures/writable", "/fixtures",
        )

        fun fixture(
            directories: List<String> = fixtureDirectories,
            files: List<String> = emptyList(),
        ) = HostProbesDouble(directories, files)
    }
}
