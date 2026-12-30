package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.mounts.GitIdentity
import net.dontdrinkandroot.acpagent.mounts.HostFacts
import net.dontdrinkandroot.acpagent.mounts.RealHostProbes
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * The command view's composition, exercised on a real fixture tree under `build/` (the walk
 * reads the filesystem, so a probe double cannot serve here). No process is started.
 */
@Pins("inner-sandbox", "Commands run inside an inner sandbox unless it is disabled")
@Pins("inner-sandbox", "The Android SDK is shared only when it is real")
@Pins("inner-sandbox", "The view holds the system roots, the project and the tiers")
@Pins("inner-sandbox", "The credentials stay out of the view")
@Pins("inner-sandbox", "The view holds the caches, with a private Gradle home")
@Pins("inner-sandbox", "The Android user home persists between commands")
@Pins("inner-sandbox", "Exclusions bound the command view")
@Pins("inner-sandbox", "A command receives a rebuilt environment")
@Pins("inner-sandbox", "The view is composed per command without writing to the host")
@Pins("inner-sandbox", "The exclusion walk revalidates cached directory state across commands")
class InnerSandboxViewTest {

    private val root: Path = Files.createTempDirectory(fixturesBase(), "inner-sandbox-")

    private val project: Path = root.resolve("project").createDirectories()
    private val tier: Path = root.resolve("tier").createDirectories()
    private val home: Path = root.resolve("home").createDirectories()
    private val stateDir: Path = root.resolve("state/ddr-acp-agent").createDirectories()
    private val configDir: Path = root.resolve("config/ddr-acp-agent").createDirectories()
    private val scratch: Path = root.resolve("scratch").also {
        Files.createDirectory(it, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    }

    private val sessionTemp: Path = prepareSessionTempDirectory(scratch.toString(), "sess_view0000000001").let(Path::of)
    private val emptyMask: Path = stateDir.resolve(EMPTY_MASK_FILE_NAME).also {
        Files.createFile(it, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    private fun facts(
        home: String = this.home.toString(),
        configDir: String = this.configDir.toString(),
        toolEnv: Map<String, String> = emptyMap(),
        gitIdentity: GitIdentity? = GitIdentity("Test User", "test@example.com"),
    ) = HostFacts(
        home = home,
        xdgCacheHome = "$home/.cache",
        xdgDataHome = "$home/.local/share",
        configDir = configDir,
        term = "xterm-256color",
        timeZone = "Europe/Berlin",
        gitIdentity = gitIdentity,
        toolEnv = toolEnv,
        localeEnv = mapOf("LANG" to "en_US.UTF-8"),
        path = "/usr/bin:/bin",
    )

    private fun base(
        cwdHomeAware: HostFacts = facts(),
        apiKeyFile: String? = configDir.resolve("openrouter.key").toString(),
        mountCaches: Boolean = true,
    ) = InnerSandboxBase(
        hostFacts = cwdHomeAware,
        stateDir = stateDir.toString(),
        apiKeyFile = apiKeyFile,
        mountCaches = mountCaches,
    )

    private fun session(
        cwd: String = project.toString(),
        readable: List<String> = emptyList(),
        writable: List<String> = emptyList(),
        scratchDir: String = scratch.toString(),
        tempDir: String = sessionTemp.toString(),
        emptyMaskFile: String = emptyMask.toString(),
    ) = InnerSandboxSession(
        cwd = cwd,
        readableDirectories = readable,
        writableDirectories = writable,
        scratchDir = scratchDir,
        tempDir = tempDir,
        emptyMaskFile = emptyMaskFile,
    )

    private fun compose(
        base: InnerSandboxBase = base(),
        session: InnerSandboxSession = session(),
    ) = composeInnerSandboxView(base, session, RealHostProbes())

    private fun compose(session: InnerSandboxSession) = compose(base(), session)

    private fun InnerSandboxView.tokens(): List<String> = operations.flatMap { it.render() }

    private fun InnerSandboxView.bind(destination: String): List<String>? =
        operations.filterIsInstance<RwBind>().firstOrNull { it.destination == destination }?.render()
            ?: operations.filterIsInstance<RoBind>().firstOrNull { it.destination == destination }?.render()

    private fun InnerSandboxView.masksAt(path: String): List<InnerSandboxOperation> =
        operations.filter { operation ->
            val rendered = operation.render()
            rendered.contains(path) &&
                    (operation is Tmpfs || operation is RemountRo ||
                            (operation is RoBind && operation.source == emptyMask.toString()))
        }

    @Test
    fun `the project is writable and the home holds no host files`() {
        home.resolve(".ssh").createDirectories()
        val view = compose()
        assertEquals(listOf("--bind", project.toString(), project.toString()), view.bind(project.toString()))
        val homeMount = view.operations.filterIsInstance<Tmpfs>().single { it.destination == home.toString() }
        assertTrue(homeMount.sizeBytes == 1073741824L, "the home is a sized tmpfs, was $homeMount")
        assertTrue(view.bind(home.toString()) == null, "the host home must never be bound into the view")
    }

    @Test
    fun `tiers keep their mode and a tier containing the cwd leaves it writable`() {
        val view = compose(session = session(readable = listOf(tier.toString()), writable = listOf(tier.toString())))
        assertEquals(listOf("--bind", tier.toString(), tier.toString()), view.bind(tier.toString()))
        assertEquals(
            1,
            view.operations.filterIsInstance<RwBind>().count { it.destination == tier.toString() },
            "a path in both tiers must produce exactly one read-write mount",
        )
        assertTrue(view.operations.filterIsInstance<RoBind>().none { it.destination == tier.toString() })
        val writableOnly = compose(session = session(writable = listOf(tier.toString())))
        assertEquals(listOf("--bind", tier.toString(), tier.toString()), writableOnly.bind(tier.toString()))
        // A read-only tier containing the narrower cwd: the cwd's own mount lands after it.
        val containing = root.toString()
        val view2 = compose(session = session(readable = listOf(containing)))
        val rendered = view2.tokens()
        assertTrue(
            rendered.indexOf(project.toString()) > rendered.indexOf("--ro-bind"),
            "the cwd mount must land after the wider read-only tier, argv: $rendered",
        )
        assertEquals(listOf("--bind", project.toString(), project.toString()), view2.bind(project.toString()))
    }

    @Test
    fun `a missing tier composes no mount`() {
        val view = compose(session = session(readable = listOf(root.resolve("gone").toString())))
        assertTrue(view.bind(root.resolve("gone").toString()) == null)
    }

    @Test
    fun `a tier inside the cwd emits no narrower mount and states the skip`() {
        val inner = project.resolve("inner").createDirectories()
        val view = compose(session = session(readable = listOf(inner.toString())))
        assertTrue(view.bind(inner.toString()) == null, "the cwd's mount already covers it")
        assertTrue(view.findings.any { it.contains("inside the project directory") }, view.findings.toString())
    }

    @Test
    fun `a session rooted at the home is refused while one inside it composes`() {
        val failure = assertFailsWith<InnerSandboxException> { compose(session(cwd = home.toString())) }
        assertTrue(failure.message!!.contains("home directory"), failure.message)
        assertTrue(
            failure.message!!.contains("--no-sandbox"),
            "the refusal must name the escape: ${failure.message}"
        )
        val nested = home.resolve("dotfiles").createDirectories()
        val view = compose(session(cwd = nested.toString()))
        assertTrue(view.bind(nested.toString()) != null)
    }

    @Test
    fun `a session rooted above the home is refused too`() {
        // Every ancestor of the home would bind the home back into the view - the filesystem
        // root included, where a string-prefix test would silently miss it.
        listOf("/", root.parent.parent.toString(), root.toString()).forEach { ancestor ->
            val failure = assertFailsWith<InnerSandboxException>("'$ancestor' must be refused") {
                compose(session(cwd = ancestor))
            }
            assertTrue(failure.message!!.contains(ancestor.trimEnd('/').ifEmpty { "/" }), failure.message)
            assertTrue(failure.message!!.contains("--no-sandbox"), failure.message)
        }
    }

    @Test
    fun `a tier naming the home is mounted like any other tier`() {
        val wideTier = root.toString()
        val view = compose(session = session(readable = listOf(wideTier)))
        assertEquals(listOf("--ro-bind", wideTier, wideTier), view.bind(wideTier))
    }

    @Test
    fun `an existing env local is masked, a created one is masked for the next command`() {
        project.resolve(".env.local").writeText("SECRET=1\n")
        val first = compose()
        assertTrue(
            first.tokens()
                .containsAll(listOf("--ro-bind", emptyMask.toString(), project.resolve(".env.local").toString())),
            "the existing secret must be masked with the empty mask file, argv: ${first.tokens()}",
        )

        val fresh = root.resolve("fresh-project").createDirectories()
        val before = compose(session(cwd = fresh.toString()))
        assertTrue(before.tokens().none { it.contains(".env.local") })
        // A file the user writes while the first command ran is masked for the next composition.
        fresh.resolve(".env.local").writeText("SECRET=2\n")
        val after = compose(session(cwd = fresh.toString()))
        assertTrue(
            after.tokens()
                .containsAll(listOf("--ro-bind", emptyMask.toString(), fresh.resolve(".env.local").toString())),
            "a secret that appeared must be masked by the next composition",
        )
    }

    @Test
    fun `a shared session reuses the recorded walk for an unchanged tree`() {
        project.resolve(".env.local").writeText("SECRET=1\n")
        project.resolve("sub").createDirectories().resolve("file.txt").writeText("x")
        val shared = session()
        val first = compose(session = shared)
        assertTrue(shared.exclusionWalkCache.directoriesEnumerated > 0, "the first composition enumerates the roots")
        val second = compose(session = shared)
        assertEquals(first.tokens(), second.tokens(), "an unchanged tree composes identical operations")
        assertEquals(0, shared.exclusionWalkCache.directoriesEnumerated, "no directory is enumerated again")
    }

    @Test
    fun `a secret or rule edit between two commands of one session is masked by the second`() {
        val shared = session()
        project.resolve(".aiignore").writeText("")
        val first = compose(session = shared)
        assertTrue(first.tokens().none { it.contains(".env.local") || it.contains("secret.txt") })
        Thread.sleep(20)
        project.resolve(".env.local").writeText("SECRET=1\n")
        project.resolve(".aiignore").writeText("secret.txt\n")
        project.resolve("secret.txt").writeText("SECRET=2\n")
        val second = compose(session = shared)
        val tokens = second.tokens()
        assertTrue(
            tokens.containsAll(listOf("--ro-bind", emptyMask.toString(), project.resolve(".env.local").toString())),
            "the new secret is masked: $tokens",
        )
        assertTrue(
            tokens.containsAll(listOf("--ro-bind", emptyMask.toString(), project.resolve("secret.txt").toString())),
            "the edited rule applies: $tokens",
        )
    }

    @Test
    fun `dev and test env overrides stay unmasked while other env locals are masked`() {
        project.resolve(".env.local").writeText("SECRET=1\n")
        project.resolve(".env.prod.local").writeText("SECRET=2\n")
        project.resolve(".env.dev.local").writeText("LOCAL=3\n")
        project.resolve(".env.test.local").writeText("TEST=4\n")
        val view = compose()
        val tokens = view.tokens()
        for (excluded in listOf(".env.local", ".env.prod.local")) {
            assertTrue(
                tokens.containsAll(listOf("--ro-bind", emptyMask.toString(), project.resolve(excluded).toString())),
                "$excluded must be masked, argv: $tokens",
            )
        }
        for (plain in listOf(".env.dev.local", ".env.test.local")) {
            assertTrue(
                tokens.none { it.contains(project.resolve(plain).toString()) },
                "$plain must stay visible, argv: $tokens",
            )
        }
    }

    @Test
    fun `a secret in a tier and in a subdirectory is masked at any depth`() {
        tier.resolve(".env.local").writeText("SECRET=1\n")
        project.resolve("sub/deep").createDirectories().resolve(".env.local").writeText("SECRET=2\n")
        val view = compose(session = session(readable = listOf(tier.toString())))
        val tokens = view.tokens()
        assertTrue(tokens.containsAll(listOf("--ro-bind", emptyMask.toString(), tier.resolve(".env.local").toString())))
        assertTrue(
            tokens.containsAll(
                listOf("--ro-bind", emptyMask.toString(), project.resolve("sub/deep/.env.local").toString()),
            ),
        )
    }

    @Test
    fun `an excluded directory is masked once with an empty read-only tmpfs`() {
        project.resolve(".aiignore").writeText("vendor\n")
        project.resolve("vendor/a").createDirectories().resolve("x.txt").writeText("x")
        val view = compose()
        val vendor = project.resolve("vendor").toString()
        val tmpfs = view.operations.filterIsInstance<Tmpfs>().single { it.destination == vendor }
        assertEquals("0700", tmpfs.perms)
        assertTrue(view.operations.filterIsInstance<RemountRo>().any { it.destination == vendor })
        assertTrue(view.masksAt(vendor).size == 2, "one tmpfs plus one remount, was ${view.masksAt(vendor)}")
        assertTrue(view.tokens().none { it.contains("$vendor/a") }, "the subtree is masked by its root, not per entry")
    }

    @Test
    fun `a write-excluded policy directory stays readable and read-only`() {
        project.resolve(".aiignore").writeText("")
        Files.createDirectories(project.resolve(".ddr-acp-agent"))
        project.resolve(".ddr-acp-agent/run.json").writeText("{}")
        val view = compose()
        assertTrue(
            view.tokens().containsAll(
                listOf(
                    "--ro-bind",
                    project.resolve(".aiignore").toString(),
                    project.resolve(".aiignore").toString()
                )
            ),
            "the rule file is bound read-only onto itself, argv: ${view.tokens()}",
        )
        assertTrue(
            view.tokens().containsAll(
                listOf(
                    "--ro-bind",
                    project.resolve(".ddr-acp-agent").toString(),
                    project.resolve(".ddr-acp-agent").toString()
                )
            ),
            "the policy directory is bound read-only onto itself, argv: ${view.tokens()}",
        )
        assertTrue(
            view.operations.filterIsInstance<RoBind>().none {
                it.source == project.resolve(".ddr-acp-agent/run.json").toString()
            },
            "the directory bind covers its entries without a second write mask, argv: ${view.tokens()}",
        )
    }

    @Test
    fun `a read-only tier emits no write-axis masks while a project inside it keeps them`() {
        val enclosing = root.resolve("enclosing").createDirectories()
        val innerProject = enclosing.resolve("project").createDirectories()
        enclosing.resolve(".aiignore").writeText("")
        enclosing.resolve(".ddr-acp-agent").createDirectories().resolve("run.json").writeText("{}")
        innerProject.resolve(".aiignore").writeText("")
        val view = compose(session(cwd = innerProject.toString(), readable = listOf(enclosing.toString())))
        val tokens = view.tokens()
        val outerRule = enclosing.resolve(".aiignore").toString()
        val outerPolicy = enclosing.resolve(".ddr-acp-agent").toString()
        assertTrue(
            view.operations.filterIsInstance<RoBind>()
                .none { it.destination == outerRule || it.destination == outerPolicy },
            "a read-only tier's mount already refuses writes; no write-axis mask may be emitted: $tokens",
        )
        val innerRule = innerProject.resolve(".aiignore").toString()
        assertTrue(
            tokens.containsAll(listOf("--ro-bind", innerRule, innerRule)),
            "the project inside the read-only tier is writable and keeps its write-axis mask: $tokens",
        )
    }

    @Test
    fun `cache and scratch directories are not walked`() {
        project.resolve(".aiignore").writeText("")
        scratch.resolve(".env.local").writeText("SECRET=1\n")
        val view = compose()
        assertTrue(
            view.operations.none { it.render().contains(scratch.resolve(".env.local").toString()) },
            "the scratch directory is not walked: its content was written by the agent or a command",
        )
        assertTrue(
            view.tokens().none { it == emptyMask.toString() },
            "no file mask is composed when the walk found nothing to mask: ${view.tokens()}",
        )
    }

    @Test
    fun `the config and state directories and the key file are masked wherever a bind contains them`() {
        val wideTier = root.resolve("wide").createDirectories()
        val wideState = wideTier.resolve("state/ddr-acp-agent").createDirectories()
        val wideConfig = wideTier.resolve("config/ddr-acp-agent").createDirectories()
        val customKey = wideTier.resolve("keys/openrouter.key").also {
            Files.createDirectories(it.parent)
            it.writeText("sk-test\n")
        }
        val wideView = compose(
            base = InnerSandboxBase(
                hostFacts = facts(configDir = wideConfig.toString()),
                stateDir = wideState.toString(),
                apiKeyFile = customKey.toString(),
                mountCaches = true,
            ),
            session = session(readable = listOf(wideTier.toString())),
        )
        assertTrue(wideView.masksAt(wideConfig.toString()).isNotEmpty(), "the config directory must be masked")
        assertTrue(wideView.masksAt(wideState.toString()).isNotEmpty(), "the state directory must be masked")
        assertTrue(
            wideView.tokens().containsAll(listOf("--ro-bind", emptyMask.toString(), customKey.toString())),
            "a custom key file inside a tier is masked by its own path, argv: ${wideView.tokens()}",
        )
        // Absent when no bound path contains it: the default facts' config dir lies outside every
        // bind, so the view names nothing of it.
        assertTrue(compose().masksAt(configDir.toString()).isEmpty())
    }

    @Test
    fun `the scratch directory wins at a path under tmp and outside it`() {
        val under = scratch.toString()
        val view = compose()
        assertEquals(listOf("--bind", under, under), view.bind(under))
        val rendered = view.tokens()
        assertTrue(
            rendered.indexOf(under) > rendered.indexOf(sessionTemp.toString()),
            "the scratch bind lands after the /tmp bind, argv: $rendered",
        )
        // A scratch directory outside /tmp is bound at its own path like any other.
        val outsideRoot = root.resolve("outside").createDirectories()
        val outside = prepareSessionTempDirectory(outsideRoot.toString(), "sess_out0000000002").let(Path::of)
        val outsideScratch = outside.parent.parent
        val outsideView = compose(
            base(),
            session = session(
                cwd = project.toString(),
                scratchDir = outsideScratch.toString(),
                tempDir = outside.toString(),
            ),
        )
        assertEquals(
            listOf("--bind", outsideScratch.toString(), outsideScratch.toString()),
            outsideView.bind(outsideScratch.toString())
        )
    }

    @Test
    fun `two sessions mount different temp directories at tmp`() {
        val secondTemp = prepareSessionTempDirectory(scratch.toString(), "sess_view0000000002")
        val first = compose()
        val second = compose(
            base = base(),
            session = session(cwd = project.toString(), tempDir = secondTemp),
        )
        assertTrue(first.tokens().containsAll(listOf("--bind", sessionTemp.toString(), "/tmp")))
        assertTrue(second.tokens().containsAll(listOf("--bind", secondTemp, "/tmp")))
        assertTrue(first.tokens() != second.tokens(), "each session binds its own directory at /tmp")
    }

    @Test
    fun `a missing session temp directory fails naming it`() {
        val gone = scratch.resolve("tmp/gone")
        val failure = assertFailsWith<InnerSandboxException> {
            compose(
                base = base(),
                session = session(cwd = project.toString(), tempDir = gone.toString()),
            )
        }
        assertTrue(failure.message!!.contains(gone.toString()), failure.message)
    }

    @Test
    fun `a broken rule file fails the composition`() {
        project.resolve(".aiignore").writeText("bad[pattern\n")
        project.resolve("inside.txt").writeText("x")
        assertFailsWith<ExclusionRuleFileException> { compose() }
    }

    @Test
    fun `a config directory and key file inside a tool cache are masked by their own path`() {
        // Caches are not walked (design decision 4), so the walk could never reach them: the
        // protected paths are masked wherever a bound path contains them - the bound cache
        // included, not just the cwd and the tiers.
        val m2 = home.resolve(".m2").createDirectories()
        val cacheConfig = m2.resolve("ddr-acp-agent").createDirectories()
        val customKey = m2.resolve("keys/openrouter.key").also {
            it.parent.createDirectories()
            it.writeText("sk-test\n")
        }
        val view = compose(
            base = InnerSandboxBase(
                hostFacts = facts(configDir = cacheConfig.toString()),
                stateDir = stateDir.toString(),
                apiKeyFile = customKey.toString(),
                mountCaches = true,
            ),
        )
        assertTrue(
            view.tokens().containsAll(listOf("--bind", m2.toString(), m2.toString())),
            "the cache itself stays bound, argv: ${view.tokens()}",
        )
        assertTrue(view.masksAt(cacheConfig.toString()).isNotEmpty(), "the config dir inside the cache is masked")
        assertTrue(
            view.tokens().containsAll(listOf("--ro-bind", emptyMask.toString(), customKey.toString())),
            "a key file outside the config dir is masked by its own path, argv: ${view.tokens()}",
        )
    }

    @Test
    fun `a key file inside a masked config directory needs no mask of its own`() {
        val m2 = home.resolve(".m2").createDirectories()
        val cacheConfig = m2.resolve("ddr-acp-agent").createDirectories()
        val defaultKey = cacheConfig.resolve("openrouter.key").also { it.writeText("sk-test\n") }
        val view = compose(
            base = InnerSandboxBase(
                hostFacts = facts(configDir = cacheConfig.toString()),
                stateDir = stateDir.toString(),
                apiKeyFile = defaultKey.toString(),
                mountCaches = true,
            ),
        )
        // The directory mask already empties the parent, so the key needs no second mount - and
        // must not get one (two masks over one destination would fail the start).
        assertTrue(
            view.tokens().none { it == defaultKey.toString() },
            "the key is covered by its parent's mask, argv: ${view.tokens()}",
        )
    }

    @Test
    fun `a config directory inside the private gradle home is masked`() {
        val gradle = home.resolve(".gradle").createDirectories()
        val gradleConfig = gradle.resolve("ddr-acp-agent").createDirectories()
        val view = compose(
            base = InnerSandboxBase(
                hostFacts = facts(configDir = gradleConfig.toString()),
                stateDir = stateDir.toString(),
                apiKeyFile = null,
                mountCaches = true,
            ),
        )
        assertTrue(
            view.operations.filterIsInstance<Tmpfs>().any { it.destination == gradle.toString() },
            "the Gradle home is private, argv: ${view.tokens()}",
        )
        assertTrue(
            view.masksAt(gradleConfig.toString()).isNotEmpty(),
            "the config dir inside the Gradle home is masked, argv: ${view.tokens()}",
        )
    }

    @Test
    fun `a rule file above a project inside the scratch directory applies`() {
        // The scratch directory is part of the file tools' read tier, so it is a chain root for
        // the command view too - a project rooted inside it sees the rules above it.
        scratch.resolve(".aiignore").writeText("secret.txt\n")
        val innerProject = scratch.resolve("work").createDirectories()
        innerProject.resolve("secret.txt").writeText("SECRET=1\n")
        val view = compose(session(cwd = innerProject.toString()))
        assertTrue(
            view.tokens().containsAll(listOf("--ro-bind", emptyMask.toString(), innerProject.resolve("secret.txt").toString())),
            "the rule above the scratch project must be honored, argv: ${view.tokens()}",
        )
    }

    @Test
    fun `the environment is rebuilt from the allowlist`() {
        val view = compose(base())
        assertEquals(
            setOf(
                "HOME", "PATH", "TERM", "TZ", "LANG", "GIT_AUTHOR_NAME", "GIT_AUTHOR_EMAIL",
                "GIT_COMMITTER_NAME", "GIT_COMMITTER_EMAIL", "PWD"
            ), view.environment.keys
        )
        assertEquals(project.toString(), view.environment["PWD"])
        assertEquals(home.toString(), view.environment["HOME"])
        assertEquals("Test User", view.environment["GIT_AUTHOR_NAME"])
        assertFalse(
            view.environment.containsKey("SSH_AUTH_SOCK"),
            "a session-bus path outside the view is not forwarded"
        )
        assertFalse(
            view.environment.keys.any { it.contains("KEY") || it.contains("TOKEN") },
            view.environment.toString()
        )
    }

    @Test
    fun `a path-valued variable outside the view is not forwarded`() {
        val foreign = root.resolve("foreign-cache").createDirectories()
        val view = compose(base(cwdHomeAware = facts(toolEnv = mapOf("UV_CACHE_DIR" to foreign.toString()))))
        // The cache is inside no bound path but is itself bound (a cache is part of the view),
        // so it is forwarded; a variable pointing outside every bind is dropped instead.
        assertEquals(foreign.toString(), view.environment["UV_CACHE_DIR"])
        val outside =
            compose(base(apiKeyFile = null, cwdHomeAware = facts(toolEnv = mapOf("UV_LINK_MODE" to "symlink"))))
        assertEquals("symlink", outside.environment["UV_LINK_MODE"], "a non-path value passes through unchanged")
    }

    @Test
    fun `the mount caches switch composes no cache mount and forwards no cache variable`() {
        val cache = home.resolve(".cache/uv").createDirectories()
        val view = compose(
            base(
                cwdHomeAware = facts(
                    toolEnv = mapOf("UV_CACHE_DIR" to cache.toString(), "UV_LINK_MODE" to "symlink"),
                ),
                mountCaches = false
            )
        )
        assertTrue(view.tokens().none { it.contains("uv") }, "no cache mount, argv: ${view.tokens()}")
        assertTrue(!view.environment.containsKey("UV_CACHE_DIR"), "no cache variable, was ${view.environment}")
        assertTrue(
            !view.environment.containsKey("UV_LINK_MODE"),
            "the non-path cache settings follow the switch too, was ${view.environment}",
        )
    }

    @Test
    fun `an explicit cache is identity bound and forwarded with its configured spelling`() {
        val cache = root.resolve("explicit-cache").createDirectories()
        val configured = "$cache/"
        val view = compose(base(cwdHomeAware = facts(toolEnv = mapOf("UV_CACHE_DIR" to configured))))
        assertEquals(listOf("--bind", cache.toString(), cache.toString()), view.bind(cache.toString()))
        assertEquals(
            1,
            view.operations.filterIsInstance<RwBind>().count { it.destination == cache.toString() },
            "the normalized host path must be mounted exactly once",
        )
        assertEquals(configured, view.environment["UV_CACHE_DIR"])
    }

    @Test
    fun `a default cache candidate is mounted where it lies and its variable pinned to it`() {
        // Without an explicit variable the tool's own default resolves under the *private* home,
        // which would make the cache per-command. The view mounts the host directory where it
        // lies and pins the variable to it, so the next command sees the written content.
        val cache = home.resolve(".cache/uv").createDirectories()
        val view = compose()
        assertTrue(
            view.tokens().containsAll(listOf("--bind", cache.toString(), cache.toString())),
            "the default candidate is bound where it lies, argv: ${view.tokens()}",
        )
        assertEquals(cache.toString(), view.environment["UV_CACHE_DIR"], "the variable must name the mount")
    }

    @Test
    fun `an explicit android sdk is identity bound and both variables are pinned`() {
        val sdk = root.resolve("android-sdk").createDirectories()
        val configured = "$sdk/"
        val view = compose(base(cwdHomeAware = facts(toolEnv = mapOf("ANDROID_HOME" to configured))))
        assertEquals(listOf("--bind", sdk.toString(), sdk.toString()), view.bind(sdk.toString()))
        assertEquals(configured, view.environment["ANDROID_HOME"])
        assertEquals(configured, view.environment["ANDROID_SDK_ROOT"])
    }

    @Test
    fun `android home wins over android sdk root`() {
        val sdk = root.resolve("android-home").createDirectories()
        val other = root.resolve("android-sdk-root").createDirectories()
        val view = compose(
            base(
                cwdHomeAware = facts(
                    toolEnv = mapOf("ANDROID_HOME" to sdk.toString(), "ANDROID_SDK_ROOT" to other.toString()),
                ),
            ),
        )
        assertEquals(sdk.toString(), view.environment["ANDROID_HOME"])
        assertEquals(sdk.toString(), view.environment["ANDROID_SDK_ROOT"])
        assertTrue(view.bind(sdk.toString()) != null)
        assertTrue(view.bind(other.toString()) == null, "the non-selected SDK must not be mounted")
    }

    @Test
    fun `an unusable android home does not fall back to android sdk root`() {
        val validRoot = root.resolve("valid-sdk-root").createDirectories()
        val missingHome = root.resolve("missing-android-home").toString()
        val failure = assertFailsWith<InnerSandboxException> {
            compose(
                base(
                    cwdHomeAware = facts(
                        toolEnv = mapOf(
                            "ANDROID_HOME" to missingHome,
                            "ANDROID_SDK_ROOT" to validRoot.toString(),
                        ),
                    ),
                ),
            )
        }
        assertEquals("ANDROID_HOME: $missingHome is not a directory on the host", failure.message)
    }

    @Test
    fun `the default android sdk is bound where it lies`() {
        val sdk = home.resolve("Android/Sdk").createDirectories()
        val view = compose()
        assertEquals(listOf("--bind", sdk.toString(), sdk.toString()), view.bind(sdk.toString()))
        assertEquals(sdk.toString(), view.environment["ANDROID_HOME"])
        assertEquals(sdk.toString(), view.environment["ANDROID_SDK_ROOT"])
    }

    @Test
    fun `an android sdk inside the cwd needs no additional mount but keeps its host path`() {
        val sdk = project.resolve("android-sdk").createDirectories()
        val view = compose(base(cwdHomeAware = facts(toolEnv = mapOf("ANDROID_HOME" to sdk.toString()))))
        assertTrue(view.bind(sdk.toString()) == null, "the cwd mount already covers the SDK")
        assertEquals(sdk.toString(), view.environment["ANDROID_HOME"])
        assertEquals(sdk.toString(), view.environment["ANDROID_SDK_ROOT"])
    }

    @Test
    fun `a missing default android sdk composes no mount or variable`() {
        val view = compose()
        assertFalse(home.resolve("Android/Sdk").toFile().exists())
        assertTrue(view.tokens().none { it.contains("Android/Sdk") })
        assertFalse(view.environment.containsKey("ANDROID_HOME"))
        assertFalse(view.environment.containsKey("ANDROID_SDK_ROOT"))
    }

    @Test
    fun `an unusable selected android sdk fails naming its variable`() {
        val missing = root.resolve("missing-sdk").toString()
        listOf(
            Triple("ANDROID_HOME", "relative/sdk", "ANDROID_HOME: relative/sdk is not an absolute host path"),
            Triple("ANDROID_HOME", "/", "ANDROID_HOME: / cannot be the Android SDK directory"),
            Triple("ANDROID_HOME", "//", "ANDROID_HOME: / cannot be the Android SDK directory"),
            Triple(
                "ANDROID_SDK_ROOT",
                missing,
                "ANDROID_SDK_ROOT: $missing is not a directory on the host",
            ),
        ).forEach { (name, value, expected) ->
            val failure = assertFailsWith<InnerSandboxException> {
                compose(base(cwdHomeAware = facts(toolEnv = mapOf(name to value))))
            }
            assertEquals(expected, failure.message)
        }
    }

    @Test
    fun `the cache switch disables android sdk sharing and validation`() {
        val view = compose(
            base(
                cwdHomeAware = facts(toolEnv = mapOf("ANDROID_HOME" to "relative/sdk")),
                mountCaches = false,
            ),
        )
        assertTrue(view.tokens().none { it.contains("sdk") })
        assertFalse(view.environment.containsKey("ANDROID_HOME"))
        assertFalse(view.environment.containsKey("ANDROID_SDK_ROOT"))
    }

    @Test
    fun `the android user home is shared where it lies, so the debug keystore survives`() {
        // The keystore and adb's key must be the host's own files: a key generated under the
        // private home would be new for every command and differ from the IDE build.
        val androidHome = home.resolve(".android").createDirectories()
        androidHome.resolve("debug.keystore").writeText("keystore")
        val view = compose()
        assertEquals(
            listOf("--bind", androidHome.toString(), androidHome.toString()),
            view.bind(androidHome.toString())
        )
        assertEquals(androidHome.toString(), view.environment["ANDROID_USER_HOME"])
    }

    @Test
    fun `a relocated android user home keeps adbs own home and a missing one is reported, not created`() {
        val adbHome = home.resolve(".android").createDirectories()
        val prefs = root.resolve("android-prefs").createDirectories()
        val view = compose(base(cwdHomeAware = facts(toolEnv = mapOf("ANDROID_USER_HOME" to prefs.toString()))))
        assertEquals(listOf("--bind", prefs.toString(), prefs.toString()), view.bind(prefs.toString()))
        assertEquals(
            listOf("--bind", adbHome.toString(), adbHome.toString()),
            view.bind(adbHome.toString()),
            "adb ignores ANDROID_USER_HOME and reads only \$HOME/.android",
        )
        assertEquals(prefs.toString(), view.environment["ANDROID_USER_HOME"])

        val missing = root.resolve("no-android").createDirectories()
        val bare = compose(
            base(cwdHomeAware = facts(home = missing.toString()), apiKeyFile = null),
            session = session(cwd = project.toString()),
        )
        assertTrue(bare.findings.any { it.contains("Android user home not found") }, bare.findings.toString())
        assertFalse(missing.resolve(".android").toFile().exists(), "a missing default is never created")
    }

    @Test
    fun `the gradle home is private and keeps only its cache leaves`() {
        val gradle = home.resolve(".gradle")
        gradle.resolve("caches/modules-2").createDirectories()
        gradle.resolve("caches/jars-9").createDirectories()
        gradle.resolve("wrapper/dists").createDirectories()
        gradle.resolve("daemon").createDirectories()
        gradle.resolve("gradle.properties").writeText("org.gradle.jvmargs=-Xmx1g\n")
        val view = compose()
        val privateHome = view.operations.filterIsInstance<Tmpfs>().single { it.destination == gradle.toString() }
        assertEquals("0700", privateHome.perms)
        assertTrue(
            view.tokens().containsAll(
                listOf(
                    "--bind",
                    gradle.resolve("caches/modules-2").toString(),
                    gradle.resolve("caches/modules-2").toString()
                ),
            ),
        )
        assertTrue(view.tokens().none { it.contains("daemon") || it.contains("gradle.properties") })
    }

    @Test
    fun `a gradle home inside the cwd composes no private mount but pins the variable`() {
        val gradle = project.resolve(".gradle")
        gradle.resolve("caches/modules-2").createDirectories()
        val view = compose(base(cwdHomeAware = facts(toolEnv = mapOf("GRADLE_USER_HOME" to gradle.toString()))))
        assertTrue(
            view.operations.filterIsInstance<Tmpfs>().none { it.destination == gradle.toString() },
            "the cwd's mount already shows it; a tmpfs would hide the project's data",
        )
        // Without the pin Gradle would resolve its home under the *private* $HOME instead.
        assertEquals(gradle.toString(), view.environment["GRADLE_USER_HOME"])
    }

    @Test
    fun `a relocated gradle home is composed there and the variable points at it`() {
        // Without the pin Gradle would resolve $HOME/.gradle inside the *private* home, silently
        // ignoring the composed home and its shared leaves.
        val relocated = root.resolve("relocated-gradle").createDirectories()
        relocated.resolve("caches/modules-2").createDirectories()
        val view = compose(base(cwdHomeAware = facts(toolEnv = mapOf("GRADLE_USER_HOME" to relocated.toString()))))
        assertTrue(
            view.operations.filterIsInstance<Tmpfs>().any { it.destination == relocated.toString() },
            "the private home sits at the resolved path, argv: ${view.tokens()}",
        )
        assertEquals(relocated.toString(), view.environment["GRADLE_USER_HOME"])
    }

    @Test
    fun `the composition writes nothing to the host`() {
        project.resolve(".env.local").writeText("SECRET=1\n")
        project.resolve("sub").createDirectories().resolve("a.txt").writeText("x")
        tier.resolve("b.txt").writeText("y")
        val before = snapshotTree(root)
        compose(session = session(readable = listOf(tier.toString())))
        assertEquals(before, snapshotTree(root), "the composition must not create, delete or modify anything")
    }

    /** Path to size and modification time, so a create, delete or rewrite is visible. */
    private fun snapshotTree(directory: Path): Map<String, Long> = Files.walk(directory).use { stream ->
        stream.toList().associate { path ->
            val attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
            path.toString() to (attributes.size() * 31 + attributes.lastModifiedTime().toMillis())
        }
    }

    private companion object {
        fun fixturesBase(): Path = Path.of("build").toAbsolutePath().also { it.createDirectories() }
    }
}
