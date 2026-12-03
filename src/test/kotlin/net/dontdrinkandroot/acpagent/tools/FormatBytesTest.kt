package net.dontdrinkandroot.acpagent.tools

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins both renderings of the shared byte formatter: the default one (decimal
 * `KB`/`MB`) so every existing size message keeps its wording, and the exact
 * 1024-based one the AGENTS.md budget tool reports with.
 */
class FormatBytesTest {

    @Test
    fun `default rendering keeps the existing wording`() {
        assertEquals("57 KB", formatBytes(57L * 1024))
        assertEquals("4.2 MB", formatBytes(4_404_019))
        assertEquals("512 bytes", formatBytes(512))
    }

    @Test
    fun `exact rendering uses binary units and drops a trailing zero`() {
        assertEquals("49 KiB", formatBytes(50_176, exact = true))
        assertEquals("58.3 KiB", formatBytes(59_699, exact = true))
        assertEquals("48 KiB", formatBytes(49_152, exact = true))
        assertEquals("1.2 MiB", formatBytes(1_258_291, exact = true))
        assertEquals("512 bytes", formatBytes(512, exact = true))
    }
}
