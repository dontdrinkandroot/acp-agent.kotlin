package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.PlanEntry
import kotlinx.serialization.json.JsonObject
import net.dontdrinkandroot.acpagent.llm.*

/**
 * The preamble framing a compaction summary when it is projected into the
 * model view. Stored summaries are raw; the framing is added here so a future
 * ACP `compaction_update` can carry the stored text as its user-displayable
 * summary without internal instructions.
 */
internal const val COMPACTION_CONTINUATION_PREAMBLE =
    "This session is being continued from a previous conversation that ran out of context. " +
            "The summary below covers the earlier portion of the conversation."

/** The fixed token cost of one `input_image` part in the size estimate. */
internal const val IMAGE_PART_TOKEN_COST: Int = 2_000

/** The fixed token cost of one `input_file` part in the size estimate. */
internal const val FILE_PART_TOKEN_COST: Int = 8_000

/**
 * The estimated size of one wire item in tokens: the item's encoded JSON characters
 * divided by four for text, but each media part at a fixed cost - 2,000 tokens per
 * image and 8,000 per `input_file` - instead of the encoded length of its base64 data
 * (one 2 MP image would otherwise count as ~700k tokens). The project has no
 * tokenizer; the estimate errs toward compacting slightly early rather than too late.
 */
internal fun estimateTokens(wire: JsonObject): Int {
    val mediaParts = wire.contentParts().filter { it.isMediaPart() }
    if (mediaParts.isEmpty()) return encodedChars(wire) / 4
    val fixedCost = mediaParts.sumOf { part ->
        if (part.isInputFilePart()) FILE_PART_TOKEN_COST else IMAGE_PART_TOKEN_COST
    }
    val textOnly = wire.mapContentParts { part -> if (part.isMediaPart()) null else part }
    return encodedChars(textOnly) / 4 + fixedCost
}

/** The encoded character count of one wire item. */
internal fun encodedChars(wire: JsonObject): Int =
    llmWireJson.encodeToString(JsonObject.serializer(), wire).length

/** The estimated token count of a whole wire view. */
internal fun estimateViewTokens(view: List<JsonObject>): Int = view.sumOf { estimateTokens(it) }

/** The summary as the user message inserted at the start of the derived model view. */
internal fun compactionSummaryMessage(summary: String): HistoryItem =
    userMessageItem("$COMPACTION_CONTINUATION_PREAMBLE\n\n$summary")

/**
 * The derived model view: without a compaction state the repaired history
 * itself; otherwise the active summary as one user message followed by the
 * verbatim history from the active boundary onward.
 */
internal fun compactionViewWire(history: List<HistoryItem>, active: CompactionRecord?): List<JsonObject> {
    if (active == null) return history.map { it.toWire() }
    val boundary = active.boundary.coerceIn(0, history.size)
    return buildList {
        add(compactionSummaryMessage(active.summary).toWire())
        history.subList(boundary, history.size).forEach { add(it.toWire()) }
    }
}

/**
 * One atomic snapshot for a compaction run: the repaired history, the current
 * plan and the active (last) compaction entry, all read under the history lock.
 */
internal data class CompactionInput(
    val history: List<HistoryItem>,
    val plan: List<PlanEntry>,
    val active: CompactionRecord?,
)

/** The outcome of choosing the cut between summarized prefix and verbatim tail. */
internal sealed interface CompactionCut {

    /** The cut at history index [boundary]: history[0..boundary) is summarized, [boundary..n) stays verbatim. */
    data class Range(val boundary: Int) : CompactionCut

    /** The selected model reports no usable context length. */
    data object UnknownContextLength : CompactionCut

    /** No history item is older than the retained tail (or no new history older than it). */
    data object NothingToCompact : CompactionCut
}

/**
 * Ceiling for the verbatim tail: a quarter of a large context window would
 * exceed the conversation itself and make `/compact` refuse a quarter-full
 * session, so the retained tail stops growing at this size.
 */
internal const val MAX_RETAINED_TAIL_TOKENS = 15_000

/**
 * Chooses the cut by size over the current model view: everything older than
 * the newest quarter of the selected model's context length, capped at
 * [MAX_RETAINED_TAIL_TOKENS] tokens, is summarized, the tail stays verbatim,
 * and the cut never splits a tool call from its result.
 * With an active compaction the view starts with its summary message, so the
 * returned boundary points into history and is always after the active one.
 */
internal fun findCompactionBoundary(
    history: List<HistoryItem>,
    active: CompactionRecord?,
    contextLength: Int,
): CompactionCut {
    if (contextLength <= 0) return CompactionCut.UnknownContextLength
    val tailBudgetTokens = (contextLength / 4).coerceAtMost(MAX_RETAINED_TAIL_TOKENS)
    val activeBoundary = active?.boundary?.coerceIn(0, history.size)
    val view = if (active == null || activeBoundary == null) {
        compactionViewWire(history, null)
    } else {
        compactionViewWire(history, active.copy(boundary = activeBoundary))
    }

    var boundary = view.size
    var usedTokens = 0
    while (boundary > 0) {
        val cost = estimateTokens(view[boundary - 1])
        // The newest item always stays verbatim: a single oversized tool output
        // must not be summarized into an empty tail, and the latest user or
        // assistant text stays with the model.
        if (boundary < view.size && usedTokens + cost > tailBudgetTokens) break
        usedTokens += cost
        boundary--
    }
    boundary = safeCuts(view).lastOrNull { cut -> cut <= boundary } ?: 0

    if (active == null || activeBoundary == null) {
        return if (boundary <= 0 || boundary >= view.size) {
            CompactionCut.NothingToCompact
        } else {
            CompactionCut.Range(boundary)
        }
    }
    // view[0] is the previous summary; view[1] maps to history[activeBoundary].
    if (boundary <= 1) return CompactionCut.NothingToCompact
    val historyBoundary = activeBoundary + (boundary - 1)
    if (historyBoundary <= activeBoundary || historyBoundary >= history.size) {
        return CompactionCut.NothingToCompact
    }
    return CompactionCut.Range(historyBoundary)
}

/**
 * Every cut index (0..size) that separates the list without splitting a
 * `function_call` item from its `function_call_output`: a cut at [i] is unsafe
 * when a call sits before [i] and its result at or after [i].
 */
internal fun safeCuts(items: List<JsonObject>): List<Int> {
    val n = items.size
    if (n == 0) return listOf(0)
    val callPositions = mutableMapOf<String, Int>()
    items.forEachIndexed { index, item ->
        if (item.isFunctionCall) item.stringField("call_id")?.let { callPositions[it] = index }
    }
    val forbidden = BooleanArray(n + 1)
    items.forEachIndexed { index, item ->
        if (item.stringField("type") == "function_call_output") {
            val callId = item.stringField("call_id") ?: return@forEachIndexed
            val callIndex = callPositions[callId] ?: return@forEachIndexed
            for (cut in (callIndex + 1)..index) {
                if (cut in 0..n) forbidden[cut] = true
            }
        }
    }
    return (0..n).filter { cut -> !forbidden[cut] }
}
