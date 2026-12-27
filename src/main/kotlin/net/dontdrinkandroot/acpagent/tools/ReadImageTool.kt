package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path

/**
 * `read_image`: reads a local image (format by magic bytes, never by extension) under
 * the file tools' path policy and delivers it to the model as an `input_image` part.
 * Strict gate: a model that does not list image input is refused - no parser, no
 * fallback representation. Reading is local, never through the client filesystem proxy.
 */
public class ReadImageTool : AgentTool {
    override val name = "read_image"
    override val description =
        "Read a local image (PNG, JPEG, GIF or WebP, identified by its content) and deliver it to the model. " +
                "Requires a model that accepts image input and is refused otherwise. Images are normalised to a " +
                "2-megapixel area budget (large images are scaled down, extreme aspect ratios are tiled); the result " +
                "text names the original and delivered dimensions. " +
                "Files matching an exclusion rule are refused."
    override val kind = ToolKind.READ
    override val mutating = false
    override val parameters: JsonObject = jsonSchema(
        required("path", PropType.STRING, "Image file path, absolute or relative to the working directory."),
    )

    override fun title(arguments: JsonObject): String? = formatToolTitle(name, arguments)

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = toolCall {
        val rawPath = arguments.requiredString("path")
        val path = resolveToolTarget(context, rawPath).pathOrReject { return@toolCall it }
        val capabilities = context.modelCapabilities()
        if (!capabilities.image) {
            return@toolCall ToolResult(
                "${capabilities.modelLabel} does not accept image input; read_image was not executed. " +
                        "Do not retry it with this model.",
                isError = true,
            )
        }
        val file = Path.of(path)
        if (!Files.exists(file)) {
            return@toolCall ToolResult("Read image failed: '$path' does not exist", isError = true)
        }
        if (!Files.isRegularFile(file)) {
            return@toolCall ToolResult("Read image failed: '$path' is not a regular file", isError = true)
        }
        executeSafely("Read image failed") { readImage(path, file) }
    }

    private fun readImage(path: String, file: Path): ToolResult {
        val size = Files.size(file)
        if (size > MAX_IMAGE_SOURCE_BYTES) {
            return ToolResult(
                "Read image failed: $path is ${formatBytes(size)}, limit ${
                    formatBytes(
                        MAX_IMAGE_SOURCE_BYTES,
                        exact = true
                    )
                }",
                true,
            )
        }
        val bytes = Files.readAllBytes(file)
        val format = sniffRasterFormat(bytes)
            ?: return ToolResult(
                "Read image failed: $path is not an image (expected $SUPPORTED_RASTER_FORMATS)",
                true,
            )
        val delivered = normaliseRasterImage(bytes, format)
            ?: return ToolResult("Read image failed: $path could not be decoded as ${format.mimeType}", true)
        val text = buildList {
            add(rasterDeliveryHint("Image $path", delivered))
            addAll(tileIndexLines(delivered))
        }.joinToString("\n")
        return ToolResult(text = text, media = delivered.images)
    }
}
