package net.dontdrinkandroot.acpagent.tools

/**
 * The raster image formats the media tools deliver, identified by their magic bytes -
 * the file extension never decides.
 */
internal enum class RasterFormat(val mimeType: String) {
    PNG("image/png"),
    JPEG("image/jpeg"),
    GIF("image/gif"),
    WEBP("image/webp"),
}

/** The human-readable list of supported raster formats for refusal messages. */
internal const val SUPPORTED_RASTER_FORMATS = "PNG, JPEG, GIF or WebP"

/** Identifies the raster image format of [this] content by its magic bytes, or null. */
internal fun sniffRasterFormat(bytes: ByteArray): RasterFormat? = when {
    bytes.matches(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> RasterFormat.PNG
    bytes.matches(0, 0xFF, 0xD8, 0xFF) -> RasterFormat.JPEG
    bytes.matches(0, 0x47, 0x49, 0x46, 0x38) -> RasterFormat.GIF
    bytes.matches(0, 0x52, 0x49, 0x46, 0x46) && bytes.matches(8, 0x57, 0x45, 0x42, 0x50) -> RasterFormat.WEBP
    else -> null
}

/** True when [this] content starts with the PDF signature (`%PDF-`). */
internal fun isPdfContent(bytes: ByteArray): Boolean = bytes.matches(0, 0x25, 0x50, 0x44, 0x46, 0x2D)

private fun ByteArray.matches(offset: Int, vararg expected: Int): Boolean {
    if (offset < 0 || offset + expected.size > size) return false
    return expected.withIndex().all { (index, value) -> (this[offset + index].toInt() and 0xFF) == value }
}
