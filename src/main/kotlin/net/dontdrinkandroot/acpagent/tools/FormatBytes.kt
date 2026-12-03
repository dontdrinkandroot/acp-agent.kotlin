package net.dontdrinkandroot.acpagent.tools

import java.util.Locale

/**
 * Renders a byte count for user-facing size messages ("4.2 MB", "31 KB",
 * "512 bytes"). The single owner for the file-store and web-fetch caps, the
 * diff-size limits and the AGENTS.md budget (`/info` and the tool result).
 *
 * [exact] switches to the 1024-based units the budget reports with
 * ("48 KiB", "58.3 KiB", "1.2 MiB"): the default keeps the decimal `KB`/`MB`
 * spelling every existing message carries, so a second formatter is not needed.
 */
internal fun formatBytes(bytes: Long, exact: Boolean = false): String =
    if (exact) exactBytes(bytes) else roundedBytes(bytes)

private fun roundedBytes(bytes: Long): String = when {
    bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes bytes"
}

private fun exactBytes(bytes: Long): String = when {
    bytes >= 1L shl 20 -> exactUnit(bytes, 1L shl 20, "MiB")
    bytes >= 1024 -> exactUnit(bytes, 1024, "KiB")
    else -> "$bytes bytes"
}

/** One decimal, with a trailing `.0` dropped: a round budget reads as "48 KiB", not "48.0 KiB". */
private fun exactUnit(bytes: Long, divisor: Long, unit: String): String =
    String.format(Locale.ROOT, "%.1f", bytes / divisor.toDouble()).removeSuffix(".0") + " $unit"
