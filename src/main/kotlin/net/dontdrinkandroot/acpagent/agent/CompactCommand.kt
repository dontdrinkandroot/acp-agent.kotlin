package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.AvailableCommand
import com.agentclientprotocol.model.ContentBlock

/** The advertised command name; the spec carries names without the leading slash. */
internal const val COMPACT_COMMAND_NAME = "compact"

/** The command's advertised surface, next to the recognizer that intercepts it. */
internal fun compactAvailableCommand(): AvailableCommand = AvailableCommand(
    name = COMPACT_COMMAND_NAME,
    description = "Summarize older conversation history and replace it in the model's context",
)

/** The extra text of a `/compact` invocation, or null when [content] is no invocation at all. */
internal fun compactCommandRemainder(content: List<ContentBlock>): String? =
    slashCommandRemainder(content, COMPACT_COMMAND_NAME)

/**
 * The `/compact` reply as one Markdown message: the stats line and the full
 * summary on success; the reason on refusal or failure; the discarded-text note
 * leads when the invocation carried extra text.
 */
internal fun renderCompactionReply(outcome: CompactionOutcome, discardedText: String): String = buildString {
    if (discardedText.isNotEmpty()) {
        appendLine(discardedTextNote(COMPACT_COMMAND_NAME, discardedText))
        appendLine()
    }
    when (outcome) {
        is CompactionOutcome.Success -> {
            appendLine(
                "Summarized ${outcome.itemsSummarized} items, kept ${outcome.itemsKept} verbatim. " +
                        "Estimated model view: ${outcome.tokensBefore} → ${outcome.tokensAfter} tokens."
            )
            appendLine()
            append(outcome.summary)
        }

        is CompactionOutcome.Refused -> append(outcome.reason)
        is CompactionOutcome.Failed -> append("Compaction failed: ${outcome.reason}")
    }
}.trimEnd()
