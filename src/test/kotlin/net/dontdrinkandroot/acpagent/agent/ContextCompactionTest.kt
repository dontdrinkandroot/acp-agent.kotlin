package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.SessionId
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.Secret
import net.dontdrinkandroot.acpagent.llm.isMediaPart
import net.dontdrinkandroot.acpagent.llm.mapContentParts
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.ToolMedia
import net.dontdrinkandroot.acpagent.tools.ToolRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The pure size-budget boundary over the repaired history view and the derived
 * model view: what stays verbatim, what is summarized, and where a cut may
 * never fall.
 */
@Pins("context-compaction", "Compaction replaces an older prefix in the model view only")
@Pins("context-compaction", "Media counts at a fixed token cost in the size estimate")
@Pins("context-compaction", "The summarized range is chosen by a size budget over a safe boundary")
@Pins("context-compaction", "The compaction state is persisted with the session record")
class ContextCompactionTest {

    private fun stateWith(
        history: List<HistoryItem>,
        compactions: List<CompactionRecord> = emptyList(),
        outcomes: Map<String, String> = emptyMap(),
    ) = SessionState(
        sessionId = SessionId("sess_compactiontest1"),
        cwd = "/project",
        toolRegistry = ToolRegistry(),
        config = Config(Secret("k"), "m", "http://127.0.0.1:1"),
        restored = SessionRecord(
            sessionId = "sess_compactiontest1",
            cwd = "/project",
            mode = "build",
            title = "t",
            updatedAt = 0,
            history = wireHistory(*history.toTypedArray()),
            toolOutcomes = outcomes,
            compactions = compactions,
        ),
        sessionStore = null,
        closeResources = {},
    )

    @Test
    fun `older items are summarized and the newest items within the tail budget stay verbatim`() {
        val history = listOf(
            userMessage("a".repeat(400)),
            userMessage("b".repeat(100)),
            userMessage("c".repeat(100)),
        )
        val tailTokens = estimateTokens(history[1].toWire()) + estimateTokens(history[2].toWire())
        val cut = findCompactionBoundary(history, active = null, contextLength = tailTokens * 4)
        assertEquals(CompactionCut.Range(1), cut)
    }

    @Test
    fun `the retained tail is capped for a large context window`() {
        val history = listOf(
            userMessage("a".repeat(400_000)),
            userMessage("b".repeat(50_000)),
            userMessage("c".repeat(50_000)),
        )
        val cut = findCompactionBoundary(history, active = null, contextLength = 1_000_000)
        assertEquals(
            CompactionCut.Range(2),
            cut,
            "a quarter of 1M would keep everything; the cap keeps only the newest item",
        )
    }

    @Test
    fun `the cut respects tool-call pairing`() {
        val history = listOf(
            userMessage("a".repeat(400)),
            functionCall("call_1", "bash", "{}"),
            toolOutput("call_1", "done"),
        )
        val tailTokens = estimateTokens(history[2].toWire())
        val cut = findCompactionBoundary(history, active = null, contextLength = tailTokens * 4)
        assertEquals(
            CompactionCut.Range(1),
            cut,
            "a cut between a tool call and its output must move back to include the call",
        )
    }

    @Test
    fun `an unknown context length refuses`() {
        val history = listOf(userMessage("hello"))
        assertEquals(CompactionCut.UnknownContextLength, findCompactionBoundary(history, null, 0))
        assertEquals(CompactionCut.UnknownContextLength, findCompactionBoundary(history, null, -5))
    }

    @Test
    fun `a conversation that fits within the retained tail is nothing to compact`() {
        val history = listOf(userMessage("hello"), userMessage("world"))
        assertEquals(CompactionCut.NothingToCompact, findCompactionBoundary(history, null, 100_000))
        assertEquals(CompactionCut.NothingToCompact, findCompactionBoundary(emptyList(), null, 100_000))
    }

    @Test
    fun `the newest item always stays verbatim even when it exceeds the tail budget`() {
        val history = listOf(userMessage("a".repeat(100)), userMessage("b".repeat(4_000)))
        val cut = findCompactionBoundary(history, active = null, contextLength = 100)
        assertEquals(
            CompactionCut.Range(1),
            cut,
            "a single oversized newest item must not be summarized into an empty tail",
        )
    }

    @Test
    fun `safe cuts never fall inside a tool call and its result batch`() {
        val items = listOf(
            userMessage("start"),
            functionCall("call_1", "bash", "{}"),
            functionCall("call_2", "bash", "{}"),
            toolOutput("call_1", "one"),
            toolOutput("call_2", "two"),
            userMessage("done"),
        ).map { it.toWire() }
        val cuts = safeCuts(items)
        assertTrue(1 in cuts, "a cut before the batch is safe")
        assertTrue(5 in cuts, "a cut after the batch is safe")
        (2..4).forEach { inside ->
            assertTrue(inside !in cuts, "cut $inside would split the call batch from its results")
        }
    }

    @Test
    fun `the derived view is summary as a user message followed by the verbatim tail`() {
        val history = listOf(
            userMessage("first"),
            assistantMessage("second"),
            userMessage("third"),
        )
        val active = CompactionRecord(id = "cmp_1", boundary = 1, summary = "The first exchange happened.")
        val view = compactionViewWire(history, active)
        assertEquals(3, view.size, "summary message plus the two retained items")
        val summaryText = view.first().textContent().orEmpty()
        assertTrue(summaryText.contains("The first exchange happened."), "the summary is the first item")
        assertTrue(
            summaryText.contains("continued from a previous conversation"),
            "the view carries the continuation preamble"
        )
        assertEquals(history[1].toWire(), view[1])
        assertEquals(history[2].toWire(), view[2])
    }

    @Test
    fun `the state projects the derived view while keeping history, outcomes and replay complete`() {
        val history = listOf(
            userMessage("first"),
            functionCall("call_1", "bash", "{}"),
            toolOutput("call_1", "done"),
        )
        val state = stateWith(
            history = history,
            compactions = listOf(CompactionRecord(id = "cmp_1", boundary = 1, summary = "The first exchange.")),
            outcomes = mapOf("call_1" to TOOL_OUTCOME_COMPLETED),
        )

        val view = state.historyWireSnapshot
        assertEquals(3, view.size, "summary message plus the verbatim tail")
        assertTrue(view.first().textContent().orEmpty().contains("The first exchange."))
        assertEquals(history[1].toWire(), view[1])
        assertEquals(history[2].toWire(), view[2])

        assertEquals(history.map { it.toWire() }, state.historySnapshot.map { it.toWire() })
        val (replayHistory, _, outcomes) = state.replaySnapshot()
        assertEquals(
            history.map { it.toWire() },
            replayHistory.map { it.toWire() },
            "replay still reproduces the full conversation",
        )
        assertTrue(replayHistory.none { item -> (item.asSummaryTextOrNull())?.contains("The first exchange.") == true })
        assertEquals(TOOL_OUTCOME_COMPLETED, outcomes["call_1"])
        val record = state.buildRecord()
        assertEquals(history.map { it.toWire() }, record.history)
        assertEquals(mapOf("call_1" to TOOL_OUTCOME_COMPLETED), record.toolOutcomes)
        assertEquals(1, record.compactions.size)
    }

    @Test
    fun `the boundary stays stable when later turns append to the history`() {
        val state = stateWith(history = listOf(userMessage("first"), userMessage("second")))
        state.recordCompaction(boundary = 1, summary = "First settled.")

        state.appendToHistory(userMessage("third"))

        val view = state.historyWireSnapshot
        assertEquals(3, view.size, "summary message plus the original tail and the new item")
        assertTrue(view.first().textContent().orEmpty().contains("First settled."))
        assertEquals(userMessage("second").toWire(), view[1], "the retained tail still starts at the same item")
        assertEquals(userMessage("third").toWire(), view[2])
    }

    @Test
    fun `an image counts at a fixed token cost not its base64 length`() {
        val hugeImage = ToolMedia.Image("A".repeat(400_000), "image/png")
        val withMedia = HistoryItem.ToolOutput("call_1", "Image /x.png: 10x10", media = listOf(hugeImage))
        val stripped = withMedia.toWire().mapContentParts { part -> if (part.isMediaPart()) null else part }

        assertEquals(
            encodedChars(stripped) / 4 + IMAGE_PART_TOKEN_COST,
            estimateTokens(withMedia.toWire()),
            "the image counts 2,000 tokens, not its base64 length",
        )
        assertTrue(estimateTokens(withMedia.toWire()) < 3_000)
        assertTrue(
            encodedChars(withMedia.toWire()) / 4 > 100_000,
            "encodedChars keeps its literal meaning (the encoded character count)",
        )
    }

    @Test
    fun `a file counts at the fixed PDF cost`() {
        val withFile = HistoryItem.ToolOutput(
            "call_1",
            "PDF /x.pdf",
            media = listOf(ToolMedia.File("/x.pdf", "application/pdf", "A".repeat(40_000))),
        )
        val stripped = withFile.toWire().mapContentParts { part -> if (part.isMediaPart()) null else part }
        assertEquals(encodedChars(stripped) / 4 + FILE_PART_TOKEN_COST, estimateTokens(withFile.toWire()))
    }

    @Test
    fun `a media item is kept verbatim in the retained tail by its fixed cost`() {
        val history = listOf(
            userMessage("a".repeat(4_000)),
            HistoryItem.ToolOutput(
                "call_1",
                "Image /x.png: 10x10",
                media = listOf(ToolMedia.Image("A".repeat(400_000), "image/png")),
            ),
        )
        // A quarter of 12,000 is 3,000 tokens: the image item (~2,050 tokens) fits the
        // tail, the 1,000-token user message before it does not. Counting the base64
        // length would drop the image out of the tail and refuse the command.
        assertEquals(CompactionCut.Range(1), findCompactionBoundary(history, active = null, contextLength = 12_000))
    }
}

private fun HistoryItem.asSummaryTextOrNull(): String? = when (this) {
    is HistoryItem.UserMessage -> textOrNull()
    is HistoryItem.Captured -> null
    else -> null
}
