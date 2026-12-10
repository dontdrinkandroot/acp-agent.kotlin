package net.dontdrinkandroot.acpagent.mounts

import net.dontdrinkandroot.acpagent.sandbox.FixtureProbes
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The resolution of the Android user home: the preference directory the Android tools read
 * (`ANDROID_USER_HOME`, default `$HOME/.android`) and adb's own `$HOME/.android`, which adb reads
 * regardless of the variable (AOSP issue 264750809).
 */
class AndroidUserHomeTest {

    private fun facts(toolEnv: Map<String, String> = emptyMap()) = HostFacts(
        uid = 1001,
        gid = 1001,
        home = "/fixtures/home",
        configDir = "/fixtures/home/.config/ddr-acp-agent",
        toolEnv = toolEnv,
    )

    private fun resolve(toolEnv: Map<String, String> = emptyMap(), vararg directories: String) =
        resolveAndroidUserHome(facts(toolEnv), FixtureProbes(directories.toList(), emptyList()))

    private fun refusal(toolEnv: Map<String, String>): String =
        assertFailsWith<CacheConfigurationException> { resolve(toolEnv) }.message!!

    @Test
    fun `the Android user home is read as a tool-owned variable`() {
        // The resolver only sees what HostFacts carries, so the variable must be in the
        // tool-owned allowlist, not just in the resolver's expectations.
        val facts = resolveHostFacts(
            mapOf("ANDROID_USER_HOME" to "/fixtures/prefs/android"),
            Path.of("/fixtures/home"),
        )
        assertEquals("/fixtures/prefs/android", facts.toolEnv["ANDROID_USER_HOME"])
    }

    @Test
    fun `an explicit Android user home is validated and forwarded verbatim`() {
        val resolution = resolve(
            toolEnv = mapOf("ANDROID_USER_HOME" to "/fixtures/prefs/android/"),
            directories = arrayOf("/fixtures/prefs/android"),
        )!!
        assertEquals("/fixtures/prefs/android", resolution.preferencesDir)
        assertEquals("/fixtures/prefs/android/", resolution.configuredValue)
        assertNull(resolution.adbDir, "no host default, so adb has no directory of its own")
    }

    @Test
    fun `a relocated preference directory keeps adb's own home`() {
        val resolution = resolve(
            toolEnv = mapOf("ANDROID_USER_HOME" to "/fixtures/prefs/android"),
            directories = arrayOf("/fixtures/prefs/android", "/fixtures/home/.android"),
        )!!
        assertEquals("/fixtures/prefs/android", resolution.preferencesDir)
        assertEquals("/fixtures/home/.android", resolution.adbDir)
    }

    @Test
    fun `an explicit value naming the default needs no second directory`() {
        val resolution = resolve(
            toolEnv = mapOf("ANDROID_USER_HOME" to "/fixtures/home/.android"),
            directories = arrayOf("/fixtures/home/.android"),
        )!!
        assertEquals("/fixtures/home/.android", resolution.preferencesDir)
        assertNull(resolution.adbDir)
    }

    @Test
    fun `the default directory serves both roles`() {
        val resolution = resolve(directories = arrayOf("/fixtures/home/.android"))!!
        assertEquals("/fixtures/home/.android", resolution.preferencesDir)
        assertNull(resolution.configuredValue, "a default candidate is pinned by the renderer")
        assertNull(resolution.adbDir)
    }

    @Test
    fun `no Android user home without an explicit value or a default directory`() {
        assertNull(resolve())
    }

    @Test
    fun `an unusable explicit Android user home is refused naming the variable`() {
        assertEquals(
            "ANDROID_USER_HOME: relative/home is not an absolute host path",
            refusal(mapOf("ANDROID_USER_HOME" to "relative/home")),
        )
        assertEquals(
            "ANDROID_USER_HOME: / cannot be the Android user home",
            refusal(mapOf("ANDROID_USER_HOME" to "/")),
        )
        assertEquals(
            "ANDROID_USER_HOME: /fixtures/does-not-exist is not a directory on the host",
            refusal(mapOf("ANDROID_USER_HOME" to "/fixtures/does-not-exist")),
        )
    }
}
