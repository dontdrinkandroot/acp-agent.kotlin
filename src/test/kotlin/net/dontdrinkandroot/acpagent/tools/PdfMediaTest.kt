package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.*

@Pins("media-tools", "PDF page selection bounds the rasterised delivery")
class PdfMediaTest {

    @Test
    fun `the default selection is the first five pages`() {
        assertEquals(listOf(1, 2, 3, 4, 5), parsePdfPageSelection(null, 20))
        assertEquals(listOf(1, 2, 3), parsePdfPageSelection(null, 3))
    }

    @Test
    fun `ranges and single pages select in document order, deduplicated`() {
        assertEquals(listOf(3, 4, 5, 8), parsePdfPageSelection("3-5,8", 20))
        assertEquals(listOf(1, 2, 5), parsePdfPageSelection("5,1-2,1", 20))
    }

    @Test
    fun `a page beyond the document is refused naming the page count`() {
        val error = assertFailsWith<PdfReadException> { parsePdfPageSelection("99", 3) }
        assertTrue(error.message!!.contains("3 page(s)"), error.message)
    }

    @Test
    fun `a selection over the per-call limit is refused`() {
        val error = assertFailsWith<PdfReadException> { parsePdfPageSelection("1-6", 20) }
        assertTrue(error.message!!.contains("at most 5"), error.message)
    }

    @Test
    fun `a malformed selection is refused`() {
        assertFailsWith<PdfReadException> { parsePdfPageSelection("abc", 20) }
        assertFailsWith<PdfReadException> { parsePdfPageSelection("5-3", 20) }
        assertFailsWith<PdfReadException> { parsePdfPageSelection("1-", 20) }
    }

    @Test
    fun `omitted pages are compressed into runs`() {
        assertEquals("pages 6-20 omitted", omittedPagesHint(20, listOf(1, 2, 3, 4, 5)))
        assertEquals("pages 2, 4-5 omitted", omittedPagesHint(5, listOf(1, 3)))
        assertNull(omittedPagesHint(3, listOf(1, 2, 3)))
    }

    @Test
    fun `a page renders at 144 dpi through the normalisation`() {
        // A4 (595x842 pt) -> 1190x1684 px at 144 dpi, within the 2 MP budget: one image.
        val pages = renderPdfPages(pdfBytes(1, 595f, 842f), listOf(1))
        val page = pages.single()
        assertEquals(1, page.number)
        assertEquals(595f, page.widthPoints)
        assertEquals(842f, page.heightPoints)
        assertEquals(1, page.images.size)
        val hint = renderedPageHintLines(pages, 1).single()
        assertEquals("page 1 of 1 (595x842 pt)", hint)
    }

    @Test
    fun `an extreme page shape is split into strips`() {
        // 100x2000 pt -> 200x4000 px at 144 dpi; the fit loses too much area, so it tiles.
        val pages = renderPdfPages(pdfBytes(1, 100f, 2000f), listOf(1))
        val page = pages.single()
        assertTrue(page.tiled)
        assertEquals(2, page.tileCount)
        assertEquals(2, page.images.size)
        val hint = renderedPageHintLines(pages, 1).single()
        assertTrue(hint.contains("page 1 of 1 (100x2000 pt)"), hint)
        assertTrue(hint.contains("2 strips"), hint)
    }

    @Test
    fun `an encrypted pdf is refused naming the cause`() {
        val error = assertFailsWith<PdfReadException> { pdfPageCount(encryptedPdfBytes()) }
        assertTrue(error.message!!.contains("encrypted"), error.message)
    }

    @Test
    fun `a corrupt pdf is refused naming the cause`() {
        val error = assertFailsWith<PdfReadException> { pdfPageCount("%PDF-1.7 not really a pdf".toByteArray()) }
        assertTrue(error.message!!.contains("cannot be parsed"), error.message)
    }
}
