package net.dontdrinkandroot.acpagent.sandbox

import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.ConfigFile
import net.dontdrinkandroot.acpagent.config.ConfigSources
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * The private config copy the container reads (design decision 19): exactly the configuration
 * files the agent needs and the key - never the rest of the host config directory - with
 * owner-only modes, so the agent can consume (unlink) the key inside one container namespace.
 */
@Pins("docker-sandbox", "The configuration reaches the container as a private copy")
class ConfigCopyTest {

    private val root: Path = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "config-copy-")
    private val configDir: Path = root.resolve("config/ddr-acp-agent").createDirectories()

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    private fun writeConfig() {
        configDir.resolve(Config.CONFIG_FILE_NAME).writeText("{}")
        configDir.resolve("work.json").writeText("{}")
        configDir.resolve("other.json").writeText("{}")
        configDir.resolve("backup.json.old").writeText("{}")
        val keyFile = configDir.resolve(Config.DEFAULT_API_KEY_FILE_NAME)
        keyFile.writeText("sk-test\n")
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"))
    }

    private fun sources(apiKeyFile: String? = null) = ConfigSources(
        configDir = configDir,
        base = ConfigFile.parse(
            if (apiKeyFile == null) "{}" else """{"openRouter": {"apiKeyFile": "$apiKeyFile"}}""",
        ),
        project = null,
    )

    private fun copy(configFileName: String? = null, apiKeyFile: String? = null): Path =
        Path.of(materializeConfigCopy(sources(apiKeyFile), configFileName)!!)

    @Test
    fun `the copy carries the config file and the key, and nothing else`() {
        writeConfig()
        val copyDir = copy()
        try {
            assertEquals(
                setOf(Config.CONFIG_FILE_NAME, Config.DEFAULT_API_KEY_FILE_NAME),
                copyDir.listDirectoryEntries().map { it.name }.toSet(),
            )
            assertEquals(
                "rw-------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(copyDir.resolve(Config.DEFAULT_API_KEY_FILE_NAME)))
            )
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(copyDir)))
        } finally {
            copyDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a selected profile travels next to the default file`() {
        writeConfig()
        val copyDir = copy(configFileName = "work.json")
        try {
            assertEquals(
                setOf(Config.CONFIG_FILE_NAME, "work.json", Config.DEFAULT_API_KEY_FILE_NAME),
                copyDir.listDirectoryEntries().map { it.name }.toSet(),
            )
        } finally {
            copyDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a key outside the config directory is not carried`() {
        writeConfig()
        val outside = root.resolve("elsewhere/openrouter.key").also {
            Files.createDirectories(it.parent)
            it.writeText("sk-test\n")
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rw-------"))
        }
        val copyDir = copy(apiKeyFile = outside.toString())
        try {
            assertTrue(
                copyDir.listDirectoryEntries().none { it.name == Config.DEFAULT_API_KEY_FILE_NAME },
                "only a key inside the config directory can be carried: ${copyDir.listDirectoryEntries()}",
            )
            // The agent's own startup error for a key outside the mounted copy stands.
            assertTrue(Files.exists(outside), "the host key file must stay untouched")
        } finally {
            copyDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a missing config directory yields no copy`() {
        assertNull(
            materializeConfigCopy(
                ConfigSources(
                    configDir = root.resolve("absent"),
                    base = ConfigFile(),
                    project = null
                ), null
            )
        )
    }
}
