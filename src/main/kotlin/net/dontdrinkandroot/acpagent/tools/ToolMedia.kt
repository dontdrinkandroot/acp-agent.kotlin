package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ContentBlock
import java.nio.file.Path

/**
 * One media item a tool result carries beside its text, delivered to the model as an
 * `input_image` or `input_file` part. [data] is base64 (no data-URI prefix).
 */
public sealed interface ToolMedia {
    /** The media type of the payload (`image/png`, `application/pdf`, ...). */
    public val mimeType: String

    /** The base64-encoded payload. */
    public val data: String

    /** An image payload delivered as an `input_image` part. */
    public data class Image(override val data: String, override val mimeType: String) : ToolMedia

    /**
     * A file payload delivered as an `input_file` part. [filename] is the resolved local
     * path (a prompt blob's source URI path for prompt media) - its basename is the display
     * name, so a replay rebuilds the same resource link from the recorded part.
     */
    public data class File(
        public val filename: String,
        override val mimeType: String,
        override val data: String,
    ) : ToolMedia
}

/**
 * Aggregate base64 budget of the client-facing media blocks of one update. The NDJSON
 * pipe carries the protocol; a rasterised PDF's image parts could otherwise push
 * megabytes onto it. The budget is UI-only: the model channel and the record are
 * unaffected.
 */
internal const val MAX_DISPLAY_MEDIA_BASE64 = 4 shl 20

/**
 * Builds the client-facing media blocks of one update under the display budget: one
 * `Image` block per delivered image and a `ResourceLink` for a file (never its bytes).
 * An image is either sent whole or omitted - base64 is never truncated; once an image
 * does not fit the remaining budget, it and the following images are omitted and a
 * trailing text block names the count (a dropped payload is never silent).
 */
internal fun mediaDisplayBlocks(media: List<ToolMedia>): List<ContentBlock> = buildList {
    var usedBase64Chars = 0
    var omittedImages = 0
    media.forEach { item ->
        when (item) {
            is ToolMedia.Image -> if (omittedImages == 0 && usedBase64Chars + item.data.length <= MAX_DISPLAY_MEDIA_BASE64) {
                usedBase64Chars += item.data.length
                add(ContentBlock.Image(item.data, item.mimeType))
            } else {
                omittedImages++
            }

            is ToolMedia.File -> add(
                ContentBlock.ResourceLink(
                    name = fileDisplayName(item.filename),
                    uri = fileUri(item.filename),
                    mimeType = item.mimeType,
                )
            )
        }
    }
    if (omittedImages > 0) {
        add(ContentBlock.Text("$omittedImages further image(s) not shown: display budget exceeded"))
    }
}

/** The display name of a file media item: the basename of its path. */
internal fun fileDisplayName(filename: String): String =
    runCatching { Path.of(filename).fileName?.toString() }.getOrNull() ?: filename

/** The link URI of a file media item: the path as a percent-encoded `file:` URI. */
internal fun fileUri(filename: String): String =
    runCatching { Path.of(filename).toUri().toString() }.getOrNull() ?: filename
