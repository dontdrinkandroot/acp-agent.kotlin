package net.dontdrinkandroot.acpagent.tools

import javax.imageio.ImageIO
import kotlin.test.*

class MediaFormatsTest {

    @Test
    fun `magic bytes identify every supported raster format`() {
        assertEquals(RasterFormat.PNG, sniffRasterFormat(pngBytes(4, 4)))
        assertEquals(RasterFormat.JPEG, sniffRasterFormat(jpegBytes(4, 4)))
        assertEquals(RasterFormat.GIF, sniffRasterFormat("GIF89a...".toByteArray()))
        assertEquals(RasterFormat.WEBP, sniffRasterFormat("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray()))
    }

    @Test
    fun `a non-image content has no raster format`() {
        assertNull(sniffRasterFormat("hello world".toByteArray()))
        assertNull(sniffRasterFormat(ByteArray(0)))
        assertNull(sniffRasterFormat("RIFF\u0000\u0000\u0000\u0000WAVEfmt ".toByteArray()))
    }

    @Test
    fun `the pdf signature is recognized`() {
        assertTrue(isPdfContent(pdfBytes(1)))
        assertTrue(isPdfContent("%PDF-1.7".toByteArray()))
        assertFalse(isPdfContent(pngBytes(4, 4)))
    }

    @Test
    fun `the WebP ImageIO plugin finds a reader for image webp`() {
        assertTrue(
            ImageIO.getImageReadersByMIMEType("image/webp").hasNext(),
            "TwelveMonkeys imageio-webp must register a reader for image/webp",
        )
    }
}
