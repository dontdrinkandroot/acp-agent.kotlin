package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.ContentBlock
import net.dontdrinkandroot.acpagent.tools.cappedAt

/**
 * Longest discarded remainder rendered in a command's note. A user who pastes
 * a wall of text after a command must not let that text dominate the reply.
 */
internal const val MAX_DISCARDED_TEXT_LENGTH = 200

private val WHITESPACE = Regex("\\s+")

/**
 * The shared strict grammar of a local slash command's prompt:
 *
 * - exactly one text block (any further block could be a real request the
 *   command must not swallow),
 * - whose trimmed text is `/<name>` or starts with `/<name>` and whitespace -
 *   the word boundary keeps `/infofoo` an ordinary prompt, matching the spec's
 *   rule for clients that offer completion,
 * - case-sensitive, so `/INFO` reads as prose rather than as a silent no-op.
 *
 * The remainder is what the turn discards; it is reported back to the user in
 * the command's reply instead of being dropped silently.
 */
internal fun slashCommandRemainder(content: List<ContentBlock>, name: String): String? {
    val commandText = (content.singleOrNull() as? ContentBlock.Text)?.text?.trim() ?: return null
    val invocation = "/$name"
    if (!commandText.startsWith(invocation)) return null
    val remainder = commandText.removePrefix(invocation)
    if (remainder.isNotEmpty() && !remainder.first().isWhitespace()) return null
    return remainder.trim()
}

/** The leading note that reports text a local slash command discarded. */
internal fun discardedTextNote(commandName: String, discardedText: String): String =
    "**Note:** `/$commandName` ignores additional text; discarded: \"${discardedTextNoteText(discardedText)}\""

/** One line, capped, so the note can neither break the block nor grow without bound. */
private fun discardedTextNoteText(discardedText: String): String =
    discardedText.replace(WHITESPACE, " ").trim().cappedAt(MAX_DISCARDED_TEXT_LENGTH, "…")
