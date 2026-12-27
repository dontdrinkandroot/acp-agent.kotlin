package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject
import net.dontdrinkandroot.acpagent.llm.ModelCapabilities
import java.nio.file.Files
import java.nio.file.Path
import java.util.*

/**
 * `read_pdf`: reads a local PDF (`%PDF-` signature) under the file tools' path policy
 * and delivers it in two stages - as a native `input_file` part when the model lists
 * file input, otherwise as locally rasterised page images when it lists image input,
 * otherwise the call is refused. No PDF is ever passed to an OCR or text-extraction
 * engine; reading is local, never through the client filesystem proxy.
 */
public class ReadPdfTool : AgentTool {
    override val name = "read_pdf"
    override val description =
        "Read a local PDF and deliver it to the model: natively as a file when the model accepts file input, " +
                "otherwise as locally rasterised page images when it accepts image input; refused for a model with " +
                "neither modality. At most $MAX_PDF_PAGES_PER_CALL pages are rendered per call. " +
                "Files matching an exclusion rule are refused."
    override val kind = ToolKind.READ
    override val mutating = false
    override val parameters: JsonObject = jsonSchema(
        required("path", PropType.STRING, "PDF file path, absolute or relative to the working directory."),
        optional(
            "pages",
            PropType.STRING,
            "Pages to rasterise (1-based numbers and ranges such as 1-3,5; at most $MAX_PDF_PAGES_PER_CALL per " +
                    "call, default the first $MAX_PDF_PAGES_PER_CALL). Applies to rasterised delivery only.",
        ),
    )

    override fun title(arguments: JsonObject): String? = formatToolTitle(name, arguments)

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = toolCall {
        val rawPath = arguments.requiredString("path")
        val pagesSpec = arguments.optionalString("pages")
        val path = resolveToolTarget(context, rawPath).pathOrReject { return@toolCall it }
        val capabilities = context.modelCapabilities()
        if (!capabilities.file && !capabilities.image) {
            return@toolCall ToolResult(
                "${capabilities.modelLabel} accepts neither file nor image input; read_pdf was not executed. " +
                        "Do not retry it with this model.",
                isError = true,
            )
        }
        val file = Path.of(path)
        if (!Files.exists(file)) {
            return@toolCall ToolResult("Read PDF failed: '$path' does not exist", isError = true)
        }
        if (!Files.isRegularFile(file)) {
            return@toolCall ToolResult("Read PDF failed: '$path' is not a regular file", isError = true)
        }
        executeSafely("Read PDF failed") { readPdf(path, file, pagesSpec, capabilities) }
    }

    private fun readPdf(path: String, file: Path, pagesSpec: String?, capabilities: ModelCapabilities): ToolResult {
        val size = Files.size(file)
        if (capabilities.file) {
            return deliverNative(path, file, size)
        }
        return deliverRasterised(path, file, size, pagesSpec)
    }

    private fun deliverNative(path: String, file: Path, size: Long): ToolResult {
        if (size > PDF_NATIVE_CAP_BYTES) {
            return ToolResult(
                "Read PDF failed: $path is ${formatBytes(size)}, " +
                        "limit ${formatBytes(PDF_NATIVE_CAP_BYTES, exact = true)} for native delivery",
                true,
            )
        }
        val bytes = Files.readAllBytes(file)
        if (!isPdfContent(bytes)) return notPdf(path)
        val pageCount = try {
            pdfPageCount(bytes)
        } catch (e: PdfReadException) {
            return failed(path, e)
        }
        return ToolResult(
            text = "PDF $path: $pageCount page(s), delivered natively as the whole file; " +
                    "page selection applies to rasterised delivery only.",
            media = listOf(
                ToolMedia.File(
                    filename = path,
                    mimeType = "application/pdf",
                    data = Base64.getEncoder().encodeToString(bytes),
                )
            ),
        )
    }

    private fun deliverRasterised(path: String, file: Path, size: Long, pagesSpec: String?): ToolResult {
        if (size > PDF_RASTER_SOURCE_CAP_BYTES) {
            return ToolResult(
                "Read PDF failed: $path is ${formatBytes(size)}, " +
                        "limit ${formatBytes(PDF_RASTER_SOURCE_CAP_BYTES, exact = true)} for rasterised delivery",
                true,
            )
        }
        val bytes = Files.readAllBytes(file)
        if (!isPdfContent(bytes)) return notPdf(path)
        val pageCount = try {
            pdfPageCount(bytes)
        } catch (e: PdfReadException) {
            return failed(path, e)
        }
        val selection = try {
            parsePdfPageSelection(pagesSpec, pageCount)
        } catch (e: PdfReadException) {
            return ToolResult("Read PDF failed: ${e.message}", true)
        }
        val pages = try {
            renderPdfPages(bytes, selection)
        } catch (e: PdfReadException) {
            return failed(path, e)
        }
        val text = buildList {
            add("PDF $path: $pageCount page(s)")
            addAll(renderedPageHintLines(pages, pageCount))
            omittedPagesHint(pageCount, selection)?.let { add(it) }
        }.joinToString("\n")
        return ToolResult(text = text, media = pages.flatMap { it.images })
    }

    private fun notPdf(path: String): ToolResult =
        ToolResult("Read PDF failed: $path is not a PDF (expected the %PDF- signature)", true)

    private fun failed(path: String, exception: PdfReadException): ToolResult =
        ToolResult("Read PDF failed: $path: ${exception.message}", true)
}
