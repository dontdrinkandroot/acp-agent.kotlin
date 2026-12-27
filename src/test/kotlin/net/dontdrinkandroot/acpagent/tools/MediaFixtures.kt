package net.dontdrinkandroot.acpagent.tools

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import javax.imageio.ImageIO

/**
 * Media fixtures generated in code (no binary fixtures under `src/test/resources`):
 * `BufferedImage` + `ImageIO` for raster images, PDFBox `PDDocument` for PDFs.
 */

internal fun rasterBytes(
    width: Int,
    height: Int,
    format: String = "png",
    color: Color = Color(200, 30, 40)
): ByteArray {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val graphics = image.createGraphics()
    try {
        graphics.color = color
        graphics.fillRect(0, 0, width, height)
    } finally {
        graphics.dispose()
    }
    val output = ByteArrayOutputStream()
    check(ImageIO.write(image, format, output)) { "no ImageIO writer for $format" }
    return output.toByteArray()
}

internal fun pngBytes(width: Int, height: Int, color: Color = Color(200, 30, 40)): ByteArray =
    rasterBytes(width, height, "png", color)

internal fun jpegBytes(width: Int, height: Int, color: Color = Color(200, 30, 40)): ByteArray =
    rasterBytes(width, height, "jpg", color)

/** A decodable PDF with [pageCount] blank pages of the given box size in points. */
internal fun pdfBytes(
    pageCount: Int,
    widthPoints: Float = 595f,
    heightPoints: Float = 842f,
): ByteArray {
    val document = PDDocument()
    try {
        repeat(pageCount) { document.addPage(PDPage(PDRectangle(widthPoints, heightPoints))) }
        val output = ByteArrayOutputStream()
        document.save(output)
        return output.toByteArray()
    } finally {
        document.close()
    }
}

/** A password-protected PDF (loading it without the password raises InvalidPasswordException). */
internal fun encryptedPdfBytes(): ByteArray {
    val document = PDDocument()
    try {
        document.addPage(PDPage(PDRectangle(595f, 842f)))
        val policy = StandardProtectionPolicy("owner-secret", "user-secret", AccessPermission())
        policy.encryptionKeyLength = 128
        document.protect(policy)
        val output = ByteArrayOutputStream()
        document.save(output)
        return output.toByteArray()
    } finally {
        document.close()
    }
}

/** A sparse PDF-prefixed file of exactly [size] bytes (for the size-cap checks). */
internal fun sparsePdfFile(path: String, size: Long) {
    RandomAccessFile(path, "rw").use { file ->
        file.write("%PDF-1.7\n".toByteArray())
        file.setLength(size)
    }
}
