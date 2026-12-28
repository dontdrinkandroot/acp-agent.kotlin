package net.dontdrinkandroot.acpagent.agent

import java.nio.file.Files
import java.nio.file.Path

/**
 * Who holds a session's writer lease: the process (PID), its start time in clock ticks since
 * boot (`/proc/<pid>/stat` field 22) and the boot it was started in. A PID alone is not enough -
 * a reused PID would keep a session blocked forever, and start ticks restart with every boot.
 */
internal data class ProcessIdentity(val pid: Long, val startTime: Long, val bootId: String)

/**
 * The environment fact behind [ProcessIdentity]: who am I and is that identity still alive.
 * A seam so tests can name live foreign writers, dead ones, reused PIDs and other boots without
 * spawning processes; production reads `/proc` ([ProcProcessProbe]).
 */
internal interface ProcessProbe {
    fun current(): ProcessIdentity
    fun isAlive(identity: ProcessIdentity): Boolean
}

/**
 * The production [ProcessProbe] over Linux `/proc`. The start time is field 22 of
 * `/proc/<pid>/stat`, read after the last `)` because the `comm` field (2) is parenthesized and
 * may contain spaces and parentheses. The boot id comes from `/proc/sys/kernel/random/boot_id`.
 * An unreadable stat file means the process is gone; an unreadable boot id reads as the empty
 * string and leaves the liveness check to PID and start time.
 */
internal class ProcProcessProbe(
    private val procRoot: Path = Path.of("/proc"),
    private val bootIdFile: Path = Path.of("/proc/sys/kernel/random/boot_id"),
    private val currentPid: () -> Long = { ProcessHandle.current().pid() },
) : ProcessProbe {

    override fun current(): ProcessIdentity {
        val pid = currentPid()
        val statPath = statFile(pid)
        val stat = runCatching { Files.readString(statPath) }.getOrNull()
            ?: error("Cannot read own process identity from $statPath")
        val startTime = parseProcessStartTime(stat)
            ?: error("Cannot parse own process start time from $statPath")
        return ProcessIdentity(pid, startTime, readBootId())
    }

    override fun isAlive(identity: ProcessIdentity): Boolean {
        val currentBootId = readBootId()
        if (currentBootId.isNotEmpty() && identity.bootId.isNotEmpty() && currentBootId != identity.bootId) {
            return false
        }
        val stat = runCatching { Files.readString(statFile(identity.pid)) }.getOrNull() ?: return false
        return parseProcessStartTime(stat) == identity.startTime
    }

    private fun statFile(pid: Long): Path = procRoot.resolve(pid.toString()).resolve("stat")

    private fun readBootId(): String = runCatching { Files.readString(bootIdFile).trim() }.getOrDefault("")
}

private const val PROCESS_STATE_FIELD = 3
private const val PROCESS_START_TIME_FIELD = 22

/**
 * Field 22 of a `/proc/<pid>/stat` line: the process start time in clock ticks since boot. The
 * line starts `<pid> (<comm>) <state> ...` and `comm` may contain spaces and parentheses, so the
 * fields are counted after the last `)`. Null when the field is missing or not a number.
 */
internal fun parseProcessStartTime(stat: String): Long? {
    val fields = stat.substringAfterLast(')', missingDelimiterValue = "").trim().split(WHITESPACE)
    // fields[0] is field 3 (state), so field 22 sits at index 22 - 3.
    return fields.getOrNull(PROCESS_START_TIME_FIELD - PROCESS_STATE_FIELD)?.toLongOrNull()
}

private val WHITESPACE = Regex("\\s+")
