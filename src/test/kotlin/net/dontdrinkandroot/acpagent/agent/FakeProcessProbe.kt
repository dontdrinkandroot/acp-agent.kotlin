package net.dontdrinkandroot.acpagent.agent

/**
 * A fake `/proc` for the writer guard tests: [currentIdentity] is the process asking, [live] the
 * processes that exist (pid -> identity), so a test can name live foreign writers, dead ones,
 * reused PIDs and other boots without spawning anything.
 */
internal class FakeProcessProbe(
    var currentIdentity: ProcessIdentity,
    val live: MutableMap<Long, ProcessIdentity> = mutableMapOf(),
) : ProcessProbe {
    override fun current(): ProcessIdentity = currentIdentity

    override fun isAlive(identity: ProcessIdentity): Boolean {
        val process = live[identity.pid] ?: return false
        val bootMatches = process.bootId == identity.bootId || process.bootId.isEmpty() || identity.bootId.isEmpty()
        return bootMatches && process.startTime == identity.startTime
    }
}
