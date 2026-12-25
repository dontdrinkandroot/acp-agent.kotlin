package net.dontdrinkandroot.acpagent.config

import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

@Pins("configuration", "Session state lives in the XDG state home")
@Pins("configuration", "A profile selects another configuration file")
class SessionStoreDirectoryTest {

    private val home = Path.of("/home/test")
    private val stateEnv = mapOf("XDG_STATE_HOME" to "/state")

    @Test
    fun `no profile selects the default store below the state home`() {
        assertEquals(
            Path.of("/state/ddr-acp-agent/sessions/default"),
            sessionStoreDir(null, stateEnv, home),
        )
    }

    @Test
    fun `a selected profile owns its own store`() {
        assertEquals(
            Path.of("/state/ddr-acp-agent/sessions/work"),
            sessionStoreDir("work", stateEnv, home),
        )
    }

    @Test
    fun `the state home falls back to the home directory`() {
        assertEquals(
            home.resolve(".local/state/ddr-acp-agent/sessions/default"),
            sessionStoreDir(null, emptyMap(), home),
        )
    }

    @Test
    fun `legacy store layouts are never resolved`() {
        val legacyShared = Path.of("/state/ddr-acp-agent/sessions")
        val previousDefault = Path.of("/state/ddr-acp-agent/profiles/default/sessions")
        val previousWork = Path.of("/state/ddr-acp-agent/profiles/work/sessions")
        assertNotEquals(legacyShared, sessionStoreDir(null, stateEnv, home))
        assertNotEquals(legacyShared, sessionStoreDir("work", stateEnv, home))
        assertNotEquals(previousDefault, sessionStoreDir(null, stateEnv, home))
        assertNotEquals(previousWork, sessionStoreDir("work", stateEnv, home))
    }

    @Test
    fun `a store path never escapes the sessions directory`() {
        assertFailsWith<IllegalArgumentException> { sessionStoreDir("../evil", stateEnv, home) }
        assertFailsWith<IllegalArgumentException> { sessionStoreDir("a/b", stateEnv, home) }
    }

    @Test
    fun `the reserved default name cannot be selected explicitly`() {
        assertEquals(
            "--profile must not be 'default': that is the implicit default profile",
            assertFailsWith<IllegalArgumentException> { sessionStoreDir(DEFAULT_PROFILE_NAME, stateEnv, home) }.message,
        )
    }
}
