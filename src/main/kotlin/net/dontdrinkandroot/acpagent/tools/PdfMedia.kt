package net.dontdrinkandroot.acpagent.tools

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.rendering.PDFRenderer
import java.util.*
import kotlin.math.ceil
import kotlin.math.min

/**
 * The PDF side of the media tools: page-bounds checks, page selection and local
 * rasterisation through Apache PDFBox. Shared by `read_pdf` and prompt PDF blobs so
 * both deliver the same pages through the same image normalisation. Rasterisation
 * renders pixels only - no PDF text is extracted and no server-side parser is used.
 */

/** The raw-size cap of a natively delivered PDF (the whole file goes to the model). */
internal const val PDF_NATIVE_CAP_BYTES: Long = 10L shl 20

/** The raw-size cap of a PDF used as a rasterisation source. */
internal const val PDF_RASTER_SOURCE_CAP_BYTES: Long = 50L shl 20

/** At most this many pages are rendered per call (a split page counts once). */
internal const val MAX_PDF_PAGES_PER_CALL: Int = 5

/** The original resolution of a page box: 144 dpi, 2 px per point. */
internal const val PDF_PAGE_SCALE: Float = 2f

/** A readable-PDF failure (encrypted, corrupt, bad selection) with its user-facing cause. */
internal class PdfReadException(message: String) : Exception(message)

/** One rendered page: its index, its box size in points and its delivered image parts. */
internal data class RenderedPdfPage(
    val number: Int,
    val widthPoints: Float,
    val heightPoints: Float,
    val images: List<ToolMedia.Image>,
    val tiled: Boolean,
    val tileCount: Int,
)

/** The page count of a PDF; raises [PdfReadException] for an encrypted or corrupt file. */
internal fun pdfPageCount(bytes: ByteArray): Int = withDocument(bytes) { it.numberOfPages }

/**
 * Parses a `pages` selection (`1-3,5`) against a document of [pageCount] pages:
 * 1-based numbers and ascending ranges, deduplicated in document order, at most
 * [MAX_PDF_PAGES_PER_CALL] pages. Without a selection the first
 * [MAX_PDF_PAGES_PER_CALL] pages are returned.
 */
internal fun parsePdfPageSelection(spec: String?, pageCount: Int): List<Int> {
    if (spec == null) return (1..min(MAX_PDF_PAGES_PER_CALL, pageCount)).toList()
    val selected = sortedSetOf<Int>()
    for (rawToken in spec.split(',')) {
        val token = rawToken.trim()
        val dash = token.indexOf('-')
        val range = if (dash < 0) {
            val page = token.toIntOrNull()
                ?: throw PdfReadException("invalid page selection '$spec': expected numbers or ranges such as 1-3,5")
            page..page
        } else {
            val from = token.substring(0, dash).trim().toIntOrNull()
            val to = token.substring(dash + 1).trim().toIntOrNull()
            if (from == null || to == null || from < 1 || to < from) {
                throw PdfReadException("invalid page selection '$spec': expected numbers or ranges such as 1-3,5")
            }
            from..to
        }
        for (page in range) {
            if (page < 1) {
                throw PdfReadException("invalid page selection '$spec': pages are 1-based")
            }
            if (page > pageCount) {
                throw PdfReadException("page $page is beyond the document's $pageCount page(s)")
            }
            selected += page
        }
    }
    if (selected.size > MAX_PDF_PAGES_PER_CALL) {
        throw PdfReadException(
            "at most $MAX_PDF_PAGES_PER_CALL pages can be rendered per call (selection names ${selected.size})"
        )
    }
    return selected.toList()
}

/**
 * Renders the selected [pageNumbers] through the shared image normalisation: a page's
 * original resolution is 144 dpi (`s0 = 2` px per point), the same rule as an image
 * decides between one page image and full-resolution strips (at most 8 per page).
 */
internal fun renderPdfPages(bytes: ByteArray, pageNumbers: List<Int>): List<RenderedPdfPage> =
    withDocument(bytes) { document ->
        val renderer = PDFRenderer(document)
        try {
            pageNumbers.map { number -> renderPage(renderer, document.getPage(number - 1), number) }
        } catch (e: PdfReadException) {
            throw e
        } catch (e: Exception) {
            throw PdfReadException("cannot be rendered: ${e.message ?: e::class.simpleName}")
        }
    }

private fun renderPage(renderer: PDFRenderer, page: PDPage, number: Int): RenderedPdfPage {
    val pageIndex = number - 1
    val box = page.cropBox
    val quarterTurned = Math.floorMod(page.rotation, 180) != 0
    val widthPoints = if (quarterTurned) box.height else box.width
    val heightPoints = if (quarterTurned) box.width else box.height
    val fullWidth = ceil(widthPoints * PDF_PAGE_SCALE).toInt().coerceAtLeast(1)
    val fullHeight = ceil(heightPoints * PDF_PAGE_SCALE).toInt().coerceAtLeast(1)
    val plan = planRasterDelivery(fullWidth, fullHeight)
    val images = if (!plan.tiled) {
        val scale = PDF_PAGE_SCALE * plan.scaledWidth.toDouble() / fullWidth
        listOf(encodeImageWithinCap(renderer.renderImage(pageIndex, scale.toFloat())))
    } else {
        val full = renderer.renderImage(pageIndex, PDF_PAGE_SCALE)
        plan.tiles.map { tile -> encodeImageWithinCap(cropToTile(full, tile)) }
    }
    return RenderedPdfPage(
        number = number,
        widthPoints = widthPoints,
        heightPoints = heightPoints,
        images = images,
        tiled = plan.tiled,
        tileCount = plan.tiles.size,
    )
}

/** The per-page hint lines of a rasterised delivery ("page 3 of 20 (595x842 pt)"). */
internal fun renderedPageHintLines(pages: List<RenderedPdfPage>, pageCount: Int): List<String> =
    pages.map { page ->
        val base =
            "page ${page.number} of $pageCount (${formatPoints(page.widthPoints)}x${formatPoints(page.heightPoints)} pt)"
        if (page.tiled) "$base: delivered as ${page.tileCount} strips" else base
    }

/**
 * The omission hint for the pages that were not delivered ("pages 6-20 omitted"),
 * compressed into runs, or null when every page is delivered.
 */
internal fun omittedPagesHint(pageCount: Int, delivered: List<Int>): String? {
    val deliveredSet = delivered.toSet()
    val omitted = (1..pageCount).filter { it !in deliveredSet }
    if (omitted.isEmpty()) return null
    val ranges = mutableListOf<String>()
    var start = omitted.first()
    var previous = start
    for (page in omitted.drop(1)) {
        if (page == previous + 1) {
            previous = page
        } else {
            ranges += if (start == previous) "$start" else "$start-$previous"
            start = page
            previous = page
        }
    }
    ranges += if (start == previous) "$start" else "$start-$previous"
    return "pages ${ranges.joinToString(", ")} omitted"
}

/** "595" for a whole point value, "595.5" otherwise. */
internal fun formatPoints(points: Float): String =
    if (points == points.toInt().toFloat()) points.toInt().toString()
    else String.format(Locale.ROOT, "%.1f", points)

private fun <T> withDocument(bytes: ByteArray, block: (PDDocument) -> T): T {
    val document = try {
        Loader.loadPDF(bytes)
    } catch (e: InvalidPasswordException) {
        throw PdfReadException("the PDF is encrypted")
    } catch (e: Exception) {
        throw PdfReadException("cannot be parsed: ${e.message ?: e::class.simpleName}")
    }
    return document.use(block)
}
