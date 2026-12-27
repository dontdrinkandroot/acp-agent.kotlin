package net.dontdrinkandroot.acpagent.agent

import kotlinx.serialization.json.JsonObject
import net.dontdrinkandroot.acpagent.llm.*
import net.dontdrinkandroot.acpagent.tools.ToolMedia
import net.dontdrinkandroot.acpagent.tools.fileDisplayName

/**
 * The media mapping over the shared wire-part walker: reads the media items of a
 * history item's content parts and builds the two derived views - the request
 * projection for a model without the matching modality (placeholder text) and the
 * summarize-input view of compaction (media replaced by placeholders).
 */

/** The media items of an item's content parts (data-URI images and files), in order. */
internal fun wireMedia(parts: List<JsonObject>): List<ToolMedia> = parts.mapNotNull { part -> part.toToolMedia() }

/** One content part as a [ToolMedia], or null for a non-media or unparsable part. */
internal fun JsonObject.toToolMedia(): ToolMedia? = when {
    isInputImagePart() -> parseDataUri(stringMember("image_url").orEmpty())
        ?.let { ToolMedia.Image(data = it.data, mimeType = it.mimeType) }

    isInputFilePart() -> parseDataUri(stringMember("file_data").orEmpty())
        ?.let { ToolMedia.File(filename = stringMember("filename").orEmpty(), mimeType = it.mimeType, data = it.data) }

    else -> null
}

/** The text of the text parts of [parts], joined by newline. */
internal fun wireText(parts: List<JsonObject>): String =
    parts.filter { it.isInputTextPart() }.mapNotNull { it.stringMember("text") }.joinToString("\n")

/**
 * Degrades the media parts of one wire item for a model without the matching modality:
 * an `input_image` part becomes an `input_text` placeholder when the model does not
 * list image input, an `input_file` part likewise for file input. Text parts stay in
 * place, so the item's text always reaches the model.
 */
internal fun JsonObject.degradeMediaFor(capabilities: ModelCapabilities): JsonObject =
    mapContentParts { part ->
        when {
            part.isInputImagePart() && !capabilities.image ->
                inputTextPart("(image omitted: the selected model does not support image input)")

            part.isInputFilePart() && !capabilities.file ->
                inputTextPart("(file omitted: the selected model does not support file input)")

            else -> part
        }
    }

/**
 * The summarize-input view of compaction: every image or file part is replaced by a
 * short placeholder text naming the omitted media, so the summarize request carries
 * no media (and never needs the `native` plugin pin).
 */
internal fun JsonObject.replaceMediaWithPlaceholders(): JsonObject =
    mapContentParts { part ->
        when {
            part.isInputImagePart() -> inputTextPart("(image omitted)")
            part.isInputFilePart() -> {
                val name = part.stringMember("filename")?.let { fileDisplayName(it) }
                inputTextPart(if (name.isNullOrBlank()) "(file omitted)" else "(file omitted: $name)")
            }

            else -> part
        }
    }
