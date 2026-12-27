package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.EmbeddedResourceResource
import net.dontdrinkandroot.acpagent.llm.ModelCapabilities
import net.dontdrinkandroot.acpagent.llm.dataUri
import net.dontdrinkandroot.acpagent.llm.models.ResponseContentPart
import net.dontdrinkandroot.acpagent.llm.models.ResponseContentPart.*
import net.dontdrinkandroot.acpagent.tools.*
import java.net.URI
import java.util.*
import kotlin.math.min

/**
 * Converts prompt content blocks into Responses-API input content parts.
 * Text stays one `input_text` part; any multimodal block becomes its own part.
 * Images are forwarded as base64 data URIs only when the session model accepts
 * image input, otherwise the block degrades to a text placeholder so the model
 * learns it was omitted; a recognised raster image is normalised (area budget,
 * tiling, cap, hint), unrecognised data passes unchanged. A PDF blob follows the
 * same media gate as `read_pdf`: an `input_file` part for a file-capable model,
 * rasterised first pages for an image-only model, a placeholder otherwise - an
 * unusable blob degrades instead of failing the prompt. Pure mapping, pinned by
 * [AgentSessionPromptContentTest].
 */
internal fun contentBlocksToInputParts(
    blocks: List<ContentBlock>,
    capabilities: ModelCapabilities,
): List<ResponseContentPart> {
    val text = StringBuilder()
    val parts = mutableListOf<ResponseContentPart>()
    fun writeLine(line: String) {
        if (line.isEmpty()) return
        if (text.isNotEmpty()) text.append('\n')
        text.append(line)
    }

    fun flush() {
        if (text.isEmpty()) return
        parts += InputText(text.toString())
        text.clear()
    }

    for (block in blocks) {
        when (block) {
            is ContentBlock.Text -> writeLine(block.text)
            is ContentBlock.ResourceLink -> writeLine(resourceLinkText(block))
            is ContentBlock.Resource -> when (val resource = block.resource) {
                is EmbeddedResourceResource.TextResourceContents ->
                    writeLine("Resource ${resource.uri}:\n${resource.text}")

                is EmbeddedResourceResource.BlobResourceContents -> {
                    flush()
                    parts += blobResourceParts(resource, capabilities)
                }
            }

            is ContentBlock.Image -> {
                flush()
                parts += imageParts(block, capabilities)
            }

            is ContentBlock.Audio -> {
                flush()
                parts += InputText("(audio content is not supported)")
            }
        }
    }
    flush()
    if (parts.isEmpty()) return listOf(InputText("(empty message)"))
    return parts
}

private fun resourceLinkText(block: ContentBlock.ResourceLink): String {
    val label = block.title?.takeIf { it.isNotBlank() }
        ?: block.name.takeIf { it.isNotBlank() }
        ?: return block.uri
    return "[$label](${block.uri})"
}

private fun imageParts(block: ContentBlock.Image, capabilities: ModelCapabilities): List<ResponseContentPart> {
    if (!capabilities.image) {
        return listOf(InputText("(image omitted: the selected model does not support image input)"))
    }
    if (block.data.isEmpty()) {
        return listOf(InputText("(image omitted: no data provided)"))
    }
    val mime = block.mimeType.ifEmpty { "image/png" }
    val bytes = decodeBase64OrNull(block.data)
    val format = bytes?.let { sniffRasterFormat(it) }
    // A normalisation failure must never fail the prompt: the block is forwarded unchanged.
    val delivered = if (bytes != null && format != null) {
        runCatching { normaliseRasterImage(bytes, format) }.getOrNull()
    } else {
        null
    }
    if (bytes == null || format == null || delivered == null) {
        // Unrecognised or undecodable image data is forwarded unchanged.
        return listOf(InputImage(dataUri(mime, block.data)))
    }
    val canonicalBase64 = Base64.getEncoder().encodeToString(bytes)
    val unchanged = !delivered.tiled &&
            delivered.deliveredWidth == delivered.originalWidth &&
            delivered.deliveredHeight == delivered.originalHeight &&
            delivered.images.single().data == canonicalBase64
    if (unchanged) {
        return listOf(InputImage(dataUri(delivered.images.single().mimeType, delivered.images.single().data)))
    }
    return buildList {
        add(
            InputText(
                (listOf(rasterDeliveryHint("Image", delivered)) + tileIndexLines(delivered)).joinToString("\n")
            )
        )
        delivered.images.forEach { add(InputImage(dataUri(it.mimeType, it.data))) }
    }
}

private fun blobResourceParts(
    resource: EmbeddedResourceResource.BlobResourceContents,
    capabilities: ModelCapabilities,
): List<ResponseContentPart> {
    val uri = resource.uri
    if (resource.mimeType != "application/pdf" || (!capabilities.file && !capabilities.image)) {
        return listOf(InputText("(binary resource $uri omitted)"))
    }
    val bytes = decodeBase64OrNull(resource.blob)
        ?: return listOf(pdfBlobPlaceholder(uri, "the blob is not valid base64"))
    if (!isPdfContent(bytes)) {
        return listOf(pdfBlobPlaceholder(uri, "the content is not a PDF"))
    }
    if (capabilities.file) {
        if (bytes.size > PDF_NATIVE_CAP_BYTES) {
            return listOf(
                pdfBlobPlaceholder(
                    uri,
                    "it exceeds the ${formatBytes(PDF_NATIVE_CAP_BYTES, exact = true)} native delivery cap"
                )
            )
        }
        try {
            pdfPageCount(bytes)
        } catch (e: PdfReadException) {
            return listOf(pdfBlobPlaceholder(uri, e.message ?: "the PDF cannot be read"))
        }
        return listOf(
            InputFile(
                filename = blobUriPath(uri),
                fileData = dataUri("application/pdf", Base64.getEncoder().encodeToString(bytes)),
            )
        )
    }
    if (bytes.size > PDF_RASTER_SOURCE_CAP_BYTES) {
        return listOf(
            pdfBlobPlaceholder(
                uri,
                "it exceeds the ${formatBytes(PDF_RASTER_SOURCE_CAP_BYTES, exact = true)} raster source cap"
            )
        )
    }
    val pageCount = try {
        pdfPageCount(bytes)
    } catch (e: PdfReadException) {
        return listOf(pdfBlobPlaceholder(uri, e.message ?: "the PDF cannot be read"))
    }
    // Prompt blobs carry no page selection: the first pages within the per-call cap.
    val selection = (1..min(MAX_PDF_PAGES_PER_CALL, pageCount)).toList()
    val pages = try {
        renderPdfPages(bytes, selection)
    } catch (e: PdfReadException) {
        return listOf(pdfBlobPlaceholder(uri, e.message ?: "the PDF cannot be rendered"))
    }
    val hint = buildList {
        add("PDF $uri: $pageCount page(s)")
        addAll(renderedPageHintLines(pages, pageCount))
        omittedPagesHint(pageCount, selection)?.let { add(it) }
    }.joinToString("\n")
    return buildList {
        add(InputText(hint))
        pages.flatMap { it.images }.forEach { add(InputImage(dataUri(it.mimeType, it.data))) }
    }
}

private fun pdfBlobPlaceholder(uri: String, cause: String): ResponseContentPart =
    InputText("(PDF resource $uri omitted: $cause)")

private fun decodeBase64OrNull(data: String): ByteArray? =
    runCatching { Base64.getDecoder().decode(data) }.getOrNull()

/** The path of a blob resource's URI (the `input_file.filename` a replay rebuilds its link from). */
private fun blobUriPath(uri: String): String =
    runCatching { URI(uri).path }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri
