package net.dontdrinkandroot.acpagent.config

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the field-wise layering of the AGENTS.md budget: the value type carries
 * the defaults, and an override group replaces only the fields it names.
 */
class AgentsMdBudgetTest {

    @Test
    fun `the defaults are 500 lines and 48 KiB`() {
        val budget = AgentsMdBudget()

        assertEquals(500, budget.lines)
        assertEquals(48, budget.kib)
        assertEquals(49_152L, budget.bytes, "the byte budget is derived from the KiB value")
    }

    @Test
    fun `a full override replaces both fields`() {
        val resolved = AgentsMdBudget().overriddenBy(ConfigFile.Tools.AgentsMdBudget(lines = 300, kib = 32))

        assertEquals(AgentsMdBudget(lines = 300, kib = 32), resolved)
    }

    @Test
    fun `a partial override keeps the inherited field`() {
        val resolved = AgentsMdBudget(lines = 500, kib = 48)
            .overriddenBy(ConfigFile.Tools.AgentsMdBudget(lines = 300))

        assertEquals(AgentsMdBudget(lines = 300, kib = 48), resolved)
    }

    @Test
    fun `an empty group inherits everything`() {
        val inherited = AgentsMdBudget(lines = 500, kib = 48)

        assertEquals(inherited, inherited.overriddenBy(ConfigFile.Tools.AgentsMdBudget()))
    }

    @Test
    fun `an absent group inherits everything`() {
        val inherited = AgentsMdBudget(lines = 500, kib = 48)

        assertEquals(inherited, inherited.overriddenBy(null))
    }
}
