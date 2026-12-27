package net.dontdrinkandroot.acpagent.agent

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import net.dontdrinkandroot.acpagent.llm.ChatCompleter
import net.dontdrinkandroot.acpagent.llm.OpenRouterModel
import net.dontdrinkandroot.acpagent.llm.ProviderPreferences
import net.dontdrinkandroot.acpagent.llm.forModel
import net.dontdrinkandroot.acpagent.providerrouting.ProviderRouting

/** What one `/compact` invocation produced. */
internal sealed interface CompactionOutcome {

    data class Success(
        val itemsSummarized: Int,
        val itemsKept: Int,
        val tokensBefore: Int,
        val tokensAfter: Int,
        val summary: String,
    ) : CompactionOutcome

    /** Nothing to do: unknown context length, or no history older than the retained tail. */
    data class Refused(val reason: String) : CompactionOutcome

    /** The summarize run failed; the previous state stays untouched. */
    data class Failed(val reason: String) : CompactionOutcome
}

/**
 * Runs one manual compaction: picks the cut by the size budget, summarizes the
 * replaced range through [ChatCompleter] (folding it in chunks when one
 * request cannot carry it) and records the new state on success. The stored
 * history is never rewritten; only the model view projection changes.
 */
internal class ContextCompactor(
    private val state: SessionState,
    private val chatCompleter: ChatCompleter,
    private val providerRouting: ProviderRouting?,
    private val sessionConfigOptions: SessionConfigOptions,
    private val models: List<OpenRouterModel>,
) {

    suspend fun compact(): CompactionOutcome {
        val input = state.compactionInput()
        val model = state.currentModel
        val contextLength = models.forModel(model)?.contextLength ?: 0
        val boundary = when (val cut = findCompactionBoundary(input.history, input.active, contextLength)) {
            CompactionCut.UnknownContextLength ->
                return CompactionOutcome.Refused("cannot compact: model '$model' reports no context length")

            CompactionCut.NothingToCompact ->
                return CompactionOutcome.Refused(nothingToCompactReason(input.active != null))

            is CompactionCut.Range -> cut.boundary
        }
        val activeBoundary = input.active?.boundary?.coerceIn(0, input.history.size) ?: 0
        if (boundary <= activeBoundary) {
            return CompactionOutcome.Refused(nothingToCompactReason(input.active != null))
        }

        val systemWire = compactionSystemWire()
        val instructionWire = compactionInstructionWire(input.plan)
        // 75% of the context window in characters (tokens * 4 chars), leaving room for
        // the summary output; system prompt and instruction are subtracted first.
        val summarizeBudgetChars = contextLength.toLong() * 3
        val chunkBudgetChars = summarizeBudgetChars - encodedChars(systemWire) - encodedChars(instructionWire)
        if (chunkBudgetChars <= 0) {
            return CompactionOutcome.Failed("the compaction prompt alone exceeds the summarize request budget")
        }

        val rangeWire = input.history.subList(activeBoundary, boundary).map { it.toWire() }
        // Chunking measures the placeholder-substituted view: an item whose base64 media
        // exceeds any chunk budget is still summarized instead of being refused as too
        // large, and the summarize request never carries media.
        val chunkWire = rangeWire.map { it.replaceMediaWithPlaceholders() }
        val prefixChars = LongArray(chunkWire.size + 1)
        chunkWire.forEachIndexed { index, wire -> prefixChars[index + 1] = prefixChars[index] + encodedChars(wire) }
        val prefixTokens = LongArray(rangeWire.size + 1)
        rangeWire.forEachIndexed { index, wire -> prefixTokens[index + 1] = prefixTokens[index] + estimateTokens(wire) }
        val cuts = safeCuts(rangeWire)

        var start = 0
        var previousSummary = input.active?.summary
        var previousSummaryTokens = previousSummary
            ?.let { estimateTokens(compactionSummaryMessage(it).toWire()).toLong() }
            ?: 0L
        while (start < chunkWire.size) {
            val previousSummaryChars =
                previousSummary?.let { encodedChars(compactionSummaryMessage(it).toWire()).toLong() } ?: 0L
            val availableChars = chunkBudgetChars - previousSummaryChars
            if (availableChars <= 0) {
                return CompactionOutcome.Failed("the previous summary is too large to fit a summarize request")
            }
            val end = chooseChunkEnd(cuts, prefixChars, start, availableChars)
            if (end < 0) {
                return CompactionOutcome.Failed("a single history item is too large to summarize within the model's context window")
            }
            val chunk = chunkWire.subList(start, end)
            val replacedTokens = previousSummaryTokens + (prefixTokens[end] - prefixTokens[start])
            val summarized = summarizeOnce(chunk, previousSummary, systemWire, instructionWire, model)
            val summary = when (summarized) {
                is SummarizeResult.Ok -> summarized.text.trim()
                is SummarizeResult.Error -> return CompactionOutcome.Failed(summarized.reason)
            }
            if (summary.isEmpty()) {
                return CompactionOutcome.Failed("the summarizer returned an empty reply")
            }
            // The comparison counts the replaced media at its fixed cost (estimated tokens),
            // not the base64 length it carried.
            val summaryTokens = estimateTokens(compactionSummaryMessage(summary).toWire()).toLong()
            if (summaryTokens >= replacedTokens) {
                return CompactionOutcome.Failed("the summary is not smaller than the range it replaced")
            }
            previousSummary = summary
            previousSummaryTokens = summaryTokens
            start = end
        }

        val newSummary = previousSummary ?: return CompactionOutcome.Failed("the summarizer returned no summary")
        val tokensBefore = estimateViewTokens(compactionViewWire(input.history, input.active))
        state.recordCompaction(boundary = boundary, summary = newSummary)
        val tokensAfter = estimateViewTokens(
            compactionViewWire(input.history, CompactionRecord(id = "", boundary = boundary, summary = newSummary))
        )
        return CompactionOutcome.Success(
            itemsSummarized = boundary - activeBoundary,
            itemsKept = input.history.size - boundary,
            tokensBefore = tokensBefore,
            tokensAfter = tokensAfter,
            summary = newSummary,
        )
    }

    /** The largest safe cut after [start] whose chunk fits within [availableChars], or -1 when none fits. */
    private fun chooseChunkEnd(
        cuts: List<Int>,
        prefixChars: LongArray,
        start: Int,
        availableChars: Long,
    ): Int {
        var best = -1
        for (cut in cuts) {
            if (cut <= start) continue
            val chunkChars = prefixChars[cut] - prefixChars[start]
            if (chunkChars > availableChars) break
            best = cut
        }
        return best
    }

    private fun nothingToCompactReason(afterCompaction: Boolean): String =
        if (afterCompaction) {
            "nothing to compact: no new history older than the retained tail since the last compaction"
        } else {
            "nothing to compact: the conversation already fits within the retained tail"
        }

    private suspend fun summarizeOnce(
        chunk: List<JsonObject>,
        previousSummary: String?,
        systemWire: JsonObject,
        instructionWire: JsonObject,
        model: String,
    ): SummarizeResult {
        val input = buildList {
            add(systemWire)
            previousSummary?.let { add(compactionSummaryMessage(it).toWire()) }
            addAll(chunk)
            add(instructionWire)
        }
        return try {
            val provider = effectiveProvider(model)
            collectSummary(input, model, provider)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SummarizeResult.Error("the summarize request failed: ${e.message ?: e::class.simpleName}")
        }
    }

    private suspend fun effectiveProvider(model: String): ProviderPreferences? =
        when (val slug = sessionConfigOptions.effectiveProviderSlug()) {
            "" -> providerRouting?.providerFor(model)
            else -> ProviderPreferences(order = listOf(slug))
        }

    /**
     * Collects one summarize response's text without relaying it to the client.
     * A non-completed terminal status fails the call: an incomplete summary
     * must replace nothing.
     */
    private suspend fun collectSummary(
        input: List<JsonObject>,
        model: String,
        provider: ProviderPreferences?,
    ): SummarizeResult {
        val deltas = StringBuilder()
        var itemText: String? = null
        var status: String? = null
        chatCompleter.responsesStream(
            input = input,
            tools = emptyList(),
            reasoning = sessionConfigOptions.effectiveReasoning(),
            model = model,
            provider = provider,
        ).collect { event ->
            when (event.stringField("type")) {
                "response.content_part.delta", "response.output_text.delta" ->
                    event.stringField("delta")?.let(deltas::append)

                "response.output_item.added", "response.output_item.done" -> {
                    val item = event.jsonObjectOrNull("item") ?: return@collect
                    if (item.isAssistantMessage) item.textContent()?.let { itemText = it }
                }

                "response.completed", "response.done", "response.incomplete" -> {
                    val response = event.jsonObjectOrNull("response")
                    status = response?.stringField("status")
                        ?: if (event.stringField("type") == "response.incomplete") "incomplete" else "completed"
                }
            }
        }
        if (status != null && status != "completed") {
            return SummarizeResult.Error("the summarizer response was incomplete (status: $status)")
        }
        return SummarizeResult.Ok(itemText ?: deltas.toString())
    }

    private sealed interface SummarizeResult {
        data class Ok(val text: String) : SummarizeResult
        data class Error(val reason: String) : SummarizeResult
    }
}
