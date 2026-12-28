package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.llm.contentParts
import net.dontdrinkandroot.acpagent.tools.ToolRegistry
import net.dontdrinkandroot.acpagent.tools.mediaDisplayBlocks

/**
 * Builds the `session/load` replay updates from the persisted state snapshot:
 * user/agent text and media as message chunks, `function_call` items as PENDING
 * `tool_call` introductions, tool outputs as terminal `tool_call_update`s and
 * the plan as its update. Pure mapping, pinned by [ReplayHistoryTest].
 *
 * Emission is driven by what an item *means*, not by which variant it is: it
 * reads the item's wire form through the shared content-part walker, so a
 * prompt image, a prompt PDF link and a multimodal tool output replay exactly
 * like their text-only counterparts. One user message keeps one `messageId`
 * across its chunks; the media blocks share the live update's 4 MiB display
 * budget (all-or-nothing per image, a trailing count note for what was omitted).
 *
 * A tool result's status comes from the persisted outcome map, so denied,
 * disabled, unknown and failed calls replay as FAILED (the status they had
 * live) instead of the historical blanket COMPLETED. Records without outcomes
 * (or with an unknown outcome value) replay COMPLETED fail-open.
 *
 * `reasoning` items never reach a record, so replay never renders them.
 */
internal fun buildReplayUpdates(
    history: List<HistoryItem>,
    plan: List<PlanEntry>,
    toolOutcomes: Map<String, String>,
    toolRegistry: ToolRegistry,
    airClient: AirClient? = null,
): List<SessionUpdate> = buildList {
    history.forEach { item ->
        addAll(replayUserMessage(item))
        item.assistantTextOrNull()?.takeIf { it.isNotEmpty() }?.let {
            add(SessionUpdate.AgentMessageChunk(ContentBlock.Text(it), newMessageId()))
        }
        item.toolCallIdOrNull()?.let { callId ->
            val failed = toolOutcomes[callId] == TOOL_OUTCOME_FAILED
            add(
                SessionUpdate.ToolCallUpdate(
                    toolCallId = ToolCallId(callId),
                    status = if (failed) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED,
                    content = replayToolResultContent(item),
                )
            )
        }
        item.capturedFunctionCall()?.let { call ->
            val args = parseArguments(call.arguments)
            val tool = toolRegistry.get(call.name)
            add(
                SessionUpdate.ToolCall(
                    toolCallId = ToolCallId(call.callId),
                    title = tool?.title(args) ?: call.name,
                    kind = tool?.kind ?: ToolKind.OTHER,
                    status = ToolCallStatus.PENDING,
                    locations = tool?.let { toolLocations(it, args) } ?: emptyList(),
                    rawInput = args,
                    _meta = airMcpToolCallMeta(airClient, tool?.mcpIdentity),
                )
            )
        }
    }
    plan.takeIf { it.isNotEmpty() }?.let { add(SessionUpdate.PlanUpdate(it)) }
}

/**
 * The Air `loadReplayEnd` marker: one `session_info_update` carrying
 * `_meta.jetbrains.air = {version: 1, loadReplayEnd: true}` and neither
 * `title` nor `updatedAt` (a null would clear the client's value), sent after
 * the last replayed update. Null for a client that is not Air or did not
 * declare `loadReplayEnd`.
 */
internal fun airLoadReplayEndUpdate(airClient: AirClient?): SessionUpdate.SessionInfoUpdate? =
    if (airClient?.declares(AIR_CAPABILITY_LOAD_REPLAY_END) == true) {
        SessionUpdate.SessionInfoUpdate(_meta = airMeta { put("loadReplayEnd", JsonPrimitive(true)) })
    } else {
        null
    }

/**
 * The user chunks of one user message: its text (if any) followed by the media
 * blocks (images and file links, under the display budget), all sharing one
 * `messageId`. A non-user or empty item yields no chunks.
 */
private fun replayUserMessage(item: HistoryItem): List<SessionUpdate> {
    if (!item.isUserMessage) return emptyList()
    val parts = item.toWire().contentParts()
    val text = wireText(parts)
    val blocks = mediaDisplayBlocks(wireMedia(parts))
    if (text.isEmpty() && blocks.isEmpty()) return emptyList()
    val messageId = newMessageId()
    return buildList {
        if (text.isNotEmpty()) add(SessionUpdate.UserMessageChunk(ContentBlock.Text(text), messageId))
        blocks.forEach { add(SessionUpdate.UserMessageChunk(it, messageId)) }
    }
}

/** The content blocks of a terminal tool-call update: the result text plus its media. */
private fun replayToolResultContent(item: HistoryItem): List<ToolCallContent> {
    val parts = item.toWire().contentParts()
    val text = if (parts.isEmpty()) item.toolOutputTextOrNull().orEmpty() else wireText(parts)
    return buildList {
        add(ToolCallContent.Content(ContentBlock.Text(text)))
        mediaDisplayBlocks(wireMedia(parts)).forEach { add(ToolCallContent.Content(it)) }
    }
}
