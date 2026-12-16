package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.ContentBlock
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.*

/** The `/compact` command grammar and its reply rendering. */
@Pins("context-compaction", "The /compact command is advertised and recognized")
@Pins("context-compaction", "The /compact reply reports the outcome")
class CompactCommandTest {

    private fun text(text: String) = listOf(ContentBlock.Text(text))

    @Test
    fun `the advertised command is the one the turn recognizes`() {
        val command = compactAvailableCommand()
        assertEquals(COMPACT_COMMAND_NAME, command.name)
        assertTrue(command.description.isNotBlank())
        assertEquals("", compactCommandRemainder(text("/${command.name}")))
    }

    @Test
    fun `trailing text is returned as the discarded remainder`() {
        assertEquals("now", compactCommandRemainder(text("/compact now")))
        assertEquals("", compactCommandRemainder(text("  /compact \n")))
    }

    @Test
    fun `lookalikes stay ordinary prompts`() {
        assertNull(compactCommandRemainder(text("/compactfoo")))
        assertNull(compactCommandRemainder(text("/COMPACT")))
        assertNull(compactCommandRemainder(text("please run /compact")))
        assertNull(
            compactCommandRemainder(listOf(ContentBlock.Text("/compact"), ContentBlock.Text("and more"))),
            "a second block could be a real request the command must not swallow",
        )
    }

    @Test
    fun `the success reply carries the stats line and the full summary`() {
        val outcome = CompactionOutcome.Success(
            itemsSummarized = 12,
            itemsKept = 5,
            tokensBefore = 45_000,
            tokensAfter = 12_000,
            summary = "## Goal\nDo the thing.",
        )
        val reply = renderCompactionReply(outcome, discardedText = "")
        assertTrue(reply.startsWith("Summarized 12 items, kept 5 verbatim."), reply)
        assertTrue(reply.contains("45000 → 12000"), reply)
        assertTrue(reply.endsWith("## Goal\nDo the thing."), reply)
        assertFalse(reply.contains("**Note:**"))
    }

    @Test
    fun `the discarded text note leads the reply`() {
        val reply = renderCompactionReply(CompactionOutcome.Refused("nothing to compact"), "now check")
        assertTrue(
            reply.startsWith("**Note:** `/compact` ignores additional text; discarded: \"now check\""),
            reply,
        )
        assertTrue(reply.contains("nothing to compact"))
    }

    @Test
    fun `refusals and failures answer with a message naming the reason`() {
        assertEquals(
            "nothing to compact: the conversation already fits",
            renderCompactionReply(CompactionOutcome.Refused("nothing to compact: the conversation already fits"), ""),
        )
        assertEquals(
            "Compaction failed: the summarize request failed: boom",
            renderCompactionReply(CompactionOutcome.Failed("the summarize request failed: boom"), ""),
        )
    }
}
