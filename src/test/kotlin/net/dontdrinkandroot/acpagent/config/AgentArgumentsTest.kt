package net.dontdrinkandroot.acpagent.config

import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.*

@Pins("agent-process", "Startup arguments are strict")
@Pins("configuration", "A profile selects another configuration file")
class AgentArgumentsTest {

    @Test
    fun `no arguments select the default profile`() {
        assertEquals(AgentArguments(), parseAgentArguments(emptyList()))
    }

    @Test
    fun `the two switches are parsed and may be repeated`() {
        val parsed = parseAgentArguments(listOf("--no-inner-sandbox", "--no-inner-sandbox"))
        assertTrue(parsed.noInnerSandbox)
        assertFalse(parsed.consumeApiKey)
        // The supervisor adds its own occurrences on top of the forwarded ones.
        val consumable = parseAgentArguments(
            listOf("--profile", "work", "--no-inner-sandbox", "--consume-api-key", "--consume-api-key"),
        )
        assertEquals("work.json", consumable.configFileName)
        assertTrue(consumable.noInnerSandbox)
        assertTrue(consumable.consumeApiKey)
    }

    @Test
    fun `the key consumption is valid only with the disabled inner sandbox`() {
        assertEquals(
            "--consume-api-key is valid only together with --no-inner-sandbox; refusing to delete the API key file",
            assertFailsWith<IllegalArgumentException> { parseAgentArguments(listOf("--consume-api-key")) }.message,
        )
        val paired = parseAgentArguments(listOf("--no-inner-sandbox", "--consume-api-key"))
        assertTrue(paired.consumeApiKey)
    }

    @Test
    fun `profile selects a json file name`() {
        assertEquals("work.json", parseAgentArguments(listOf("--profile", "work")).configFileName)
    }

    @Test
    fun `the default profile name is reserved`() {
        assertEquals(
            "--profile must not be 'default': that is the implicit default profile",
            assertFailsWith<IllegalArgumentException> { parseAgentArguments(listOf("--profile", "default")) }.message,
        )
    }

    @Test
    fun `a json suffix is rejected so the suffix cannot double`() {
        assertEquals(
            "--profile takes a profile name, not a file name; pass 'work' instead of 'work.json'",
            assertFailsWith<IllegalArgumentException> { parseAgentArguments(listOf("--profile", "work.json")) }.message,
        )
    }

    @Test
    fun `an unknown argument is an error naming it`() {
        assertEquals(
            "unknown argument '--profil'; the agent accepts --profile <name>, --no-inner-sandbox and --consume-api-key",
            assertFailsWith<IllegalArgumentException> { parseAgentArguments(listOf("--profil", "work")) }.message,
        )
        // The removed launcher flag is not special-cased either.
        assertEquals(
            "unknown argument '--skip-pull'; the agent accepts --profile <name>, --no-inner-sandbox and --consume-api-key",
            assertFailsWith<IllegalArgumentException> { parseAgentArguments(listOf("--skip-pull")) }.message,
        )
    }

    @Test
    fun `a missing or duplicated profile value is an error`() {
        assertEquals(
            "--profile requires a profile name",
            assertFailsWith<IllegalArgumentException> { parseAgentArguments(listOf("--profile")) }.message,
        )
        assertEquals(
            "--profile may be given only once",
            assertFailsWith<IllegalArgumentException> {
                parseAgentArguments(listOf("--profile", "work", "--profile", "home"))
            }.message,
        )
        assertEquals(
            "--profile requires a profile name, got '--rebuild'",
            assertFailsWith<IllegalArgumentException> { parseAgentArguments(listOf("--profile", "--rebuild")) }.message,
        )
    }

    @Test
    fun `a profile is a bare name, never a path`() {
        assertEquals(
            "--profile must be a profile name, not a path, got '../work'",
            assertFailsWith<IllegalArgumentException> { parseAgentArguments(listOf("--profile", "../work")) }.message,
        )
        assertEquals(
            "--profile must be a profile name, got '..'",
            assertFailsWith<IllegalArgumentException> { parseAgentArguments(listOf("--profile", "..")) }.message,
        )
    }
}
