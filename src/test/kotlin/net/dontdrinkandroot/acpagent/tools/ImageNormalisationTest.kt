package net.dontdrinkandroot.acpagent.tools

import net.dontdrinkandroot.acpagent.spec.Pins
import java.awt.Color
import java.awt.image.BufferedImage
import java.util.*
import kotlin.random.Random
import kotlin.test.*

@Pins("media-tools", "An image is normalised to an area budget with tiling for extreme shapes")
class ImageNormalisationTest {

    @Test
    fun `a small image is delivered unchanged with its media type`() {
        val bytes = pngBytes(100, 80)
        val delivered = assertNotNull(normaliseRasterImage(bytes, RasterFormat.PNG))
        assertFalse(delivered.tiled)
        assertEquals(1, delivered.images.size)
        assertEquals("image/png", delivered.images.single().mimeType)
        assertEquals(Base64.getEncoder().encodeToString(bytes), delivered.images.single().data)
        assertEquals(100, delivered.deliveredWidth)
        assertEquals(80, delivered.deliveredHeight)
        assertEquals("Image /x.png: 100x80", rasterDeliveryHint("Image /x.png", delivered))
    }

    @Test
    fun `a large image is scaled into the area budget`() {
        val delivered = assertNotNull(normaliseRasterImage(pngBytes(4000, 3000), RasterFormat.PNG))
        assertFalse(delivered.tiled, "4000x3000 is scaled into the budget, not tiled")
        val image = delivered.images.single()
        val decoded = assertNotNull(decodeImage(Base64.getDecoder().decode(image.data)))
        assertTrue(decoded.width.toLong() * decoded.height <= IMAGE_AREA_BUDGET, "${decoded.width}x${decoded.height}")
        assertEquals(4000, delivered.originalWidth)
        assertEquals(3000, delivered.originalHeight)
        val hint = rasterDeliveryHint("Image /x.png", delivered)
        assertTrue(hint.contains("original 4000x3000"), hint)
        assertTrue(hint.contains("delivered ${delivered.deliveredWidth}x${delivered.deliveredHeight}"), hint)
    }

    @Test
    fun `a narrow tall receipt is tiled into three 600x2000 tiles`() {
        // The geometry plan is pure; the rendered tiles use the shared normaliser.
        val plan = planRasterDelivery(600, 6000)
        assertTrue(plan.tiled)
        assertEquals(3, plan.tiles.size)
        plan.tiles.forEach { tile ->
            assertEquals(600, tile.width)
            assertEquals(2000, tile.height)
        }

        val delivered = assertNotNull(normaliseRasterImage(pngBytes(600, 6000), RasterFormat.PNG))
        assertTrue(delivered.tiled)
        assertEquals(3, delivered.images.size)
        assertEquals(600, delivered.deliveredWidth)
        assertEquals(2000, delivered.deliveredHeight)
        val hintLines = listOf(rasterDeliveryHint("Image /receipt.png", delivered)) + tileIndexLines(delivered)
        assertTrue(hintLines.first().contains("600x6000"), hintLines.toString())
        assertTrue(hintLines.first().contains("3 tiles of 600x2000"), hintLines.toString())
        assertEquals(
            listOf("tile 1/3: 600x2000", "tile 2/3: 600x2000", "tile 3/3: 600x2000"),
            hintLines.drop(1),
        )
        delivered.images.forEach { tile ->
            val decoded = assertNotNull(decodeImage(Base64.getDecoder().decode(tile.data)))
            assertEquals(600, decoded.width)
            assertEquals(2000, decoded.height)
        }
    }

    @Test
    fun `a 1000x5000 image is tiled in three tiles`() {
        val plan = planRasterDelivery(1000, 5000)
        assertTrue(plan.tiled)
        assertEquals(3, plan.tiles.size)
        plan.tiles.forEach { tile ->
            assertEquals(1000, tile.width)
            assertTrue(tile.height in 1666..1667, "tile height ${tile.height}")
            assertTrue(tile.width.toLong() * tile.height <= IMAGE_AREA_BUDGET)
        }
    }

    @Test
    fun `the tile hint names each tile's actual dimensions`() {
        // An uneven split (5000 / 3) gives 1666, 1667, 1667: the per-tile lines say so
        // instead of repeating the first tile's size.
        val delivered = assertNotNull(normaliseRasterImage(pngBytes(1000, 5000), RasterFormat.PNG))
        assertEquals(
            listOf("tile 1/3: 1000x1666", "tile 2/3: 1000x1667", "tile 3/3: 1000x1667"),
            tileIndexLines(delivered),
        )
    }

    @Test
    fun `an extreme strip is capped at eight tiles`() {
        val plan = planRasterDelivery(100, 30000)
        assertTrue(plan.tiled)
        assertEquals(8, plan.tiles.size)
        plan.tiles.forEach { tile ->
            assertTrue(tile.width <= IMAGE_EDGE_CAP)
            assertTrue(tile.height <= IMAGE_EDGE_CAP)
            assertTrue(tile.width.toLong() * tile.height <= IMAGE_AREA_BUDGET)
        }
        assertEquals(16000, plan.scaledHeight)
    }

    @Test
    fun `the fit rule keeps one image when it loses at most a quarter of the area`() {
        val within = planRasterDelivery(1400, 1400)
        assertFalse(within.tiled)
        assertEquals(1400, within.scaledWidth)
        assertEquals(1400, within.scaledHeight)

        val scaled = planRasterDelivery(1800, 1800)
        assertFalse(scaled.tiled, "the fit fills the area budget exactly, so no tiling is needed")
        assertTrue(scaled.scaledWidth.toLong() * scaled.scaledHeight <= IMAGE_AREA_BUDGET)
        assertEquals(1, scaled.tiles.size)
    }

    @Test
    fun `an image over the base64 cap is re-encoded until it fits`() {
        val random = Random(42)
        val noise = BufferedImage(1900, 1000, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until noise.height) {
            for (x in 0 until noise.width) {
                noise.setRGB(x, y, Color(random.nextInt(256), random.nextInt(256), random.nextInt(256)).rgb)
            }
        }
        val encoded = encodeWithinCap(noise, ImageEncoding.PNG)
        assertTrue(base64Length(Base64.getDecoder().decode(encoded.base64).size) <= MAX_IMAGE_BASE64_CHARS)
        assertEquals("image/jpeg", encoded.mimeType, "a PNG over the cap is re-encoded as JPEG")
        assertTrue(encoded.base64.length <= MAX_IMAGE_BASE64_CHARS)
        assertNotNull(decodeImage(Base64.getDecoder().decode(encoded.base64)))
    }

    @Test
    fun `undecodable raster content is refused by the normaliser`() {
        assertEquals(null, normaliseRasterImage("not an image".toByteArray(), RasterFormat.PNG))
    }
}
