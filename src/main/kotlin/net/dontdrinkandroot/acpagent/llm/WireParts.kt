package net.dontdrinkandroot.acpagent.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.dontdrinkandroot.acpagent.llm.models.FileParserPlugin
import net.dontdrinkandroot.acpagent.llm.models.ResponseContentPart

/**
 * The shared walker over the content-part arrays of the Responses input dialect:
 * a `message` item's `content` array and a `function_call_output` item's array
 * `output` carry the same part shapes (`input_text`, `input_image`, `input_file`).
 * One place decides which arrays are walked and how a part is classified, so
 * request projection (media degradation), compaction (placeholder substitution and
 * estimate), replay and the `input_file` plugin scan cannot drift apart.
 */

/** A `data:<mime>;base64,<data>` URI split into its media type and its base64 payload. */
internal data class DataUri(val mimeType: String, val data: String)

/** Splits a `data:<mime>;base64,<data>` URI, or null for any other string. */
internal fun parseDataUri(uri: String): DataUri? {
    if (!uri.startsWith("data:")) return null
    val comma = uri.indexOf(',')
    if (comma < 0) return null
    val meta = uri.substring("data:".length, comma).substringBefore(';')
    return DataUri(meta, uri.substring(comma + 1))
}

/** Builds the `data:<mime>;base64,<data>` URI for one media payload. */
internal fun dataUri(mimeType: String, base64Data: String): String = "data:$mimeType;base64,$base64Data"

/** The member holding this item's content parts, or null for an item without a part array. */
private fun JsonObject.partArrayMember(): String? = when (stringMember("type")) {
    "message" -> "content"
    "function_call_output" -> "output"
    else -> null
}

/** A string member of this wire object, or null when absent or not a string. */
internal fun JsonObject.stringMember(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The content parts of this item; empty for a string output or an item without a part array. */
internal fun JsonObject.contentParts(): List<JsonObject> =
    (this[partArrayMember()] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

/**
 * Rewrites every content part of this item's part array through [transform],
 * returning the item with its part array replaced; a null result drops the part.
 * Items without a part array (string outputs, non-part items) return unchanged.
 */
internal fun JsonObject.mapContentParts(transform: (JsonObject) -> JsonObject?): JsonObject {
    val member = partArrayMember() ?: return this
    val parts = this[member] as? JsonArray ?: return this
    val mapped: List<JsonElement> = parts.mapNotNull { element ->
        val part = element as? JsonObject ?: return@mapNotNull element
        transform(part)
    }
    return JsonObject(this + (member to JsonArray(mapped)))
}

/** The `type` discriminator of a content part. */
internal fun JsonObject.partType(): String? = stringMember("type")

internal fun JsonObject.isInputTextPart(): Boolean = partType() == "input_text"
internal fun JsonObject.isInputImagePart(): Boolean = partType() == "input_image"
internal fun JsonObject.isInputFilePart(): Boolean = partType() == "input_file"

/** True for the two media-carrying part types (`input_image`, `input_file`). */
internal fun JsonObject.isMediaPart(): Boolean = isInputImagePart() || isInputFilePart()

/** True when the assembled request input carries any `input_file` part. */
internal fun inputCarriesInputFile(input: List<JsonObject>): Boolean =
    input.any { item -> item.contentParts().any { it.isInputFilePart() } }

/** One `input_text` content part carrying [text]. */
internal fun inputTextPart(text: String): JsonObject =
    llmWireJson.encodeToJsonElement(ResponseContentPart.serializer(), ResponseContentPart.InputText(text)) as JsonObject

/**
 * The plugin list of a request: exactly one `file-parser` entry pinned to the `native`
 * PDF engine when the assembled input carries an `input_file` part, none otherwise.
 */
internal fun fileParserPluginsFor(input: List<JsonObject>): List<FileParserPlugin>? =
    if (inputCarriesInputFile(input)) listOf(FileParserPlugin()) else null
