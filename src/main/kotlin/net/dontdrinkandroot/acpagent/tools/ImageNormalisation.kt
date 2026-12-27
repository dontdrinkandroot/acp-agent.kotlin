package net.dontdrinkandroot.acpagent.tools

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.*
import javax.imageio.ImageIO
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The one image normaliser shared by `read_image`, rasterised PDF pages and prompt
 * images. Token cost is a function of area, so the quality criterion is the pixel
 * area; the edge cap is a wire guard for the strictest provider limits and must not be
 * the scaling rule. An image whose fit would lose more than a quarter of the
 * deliverable area is tiled at full resolution along its long edge instead of being
 * squashed.
 */

/** The pixel-area budget one delivered image fits. */
internal const val IMAGE_AREA_BUDGET: Long = 2_000_000L

/** The edge cap of one delivered image (a wire guard). */
internal const val IMAGE_EDGE_CAP: Int = 2_000

/** At most this many full-resolution tiles per image / strips per PDF page. */
internal const val MAX_IMAGE_TILES: Int = 8

/** No delivered image exceeds this many base64 characters (5 MiB). */
internal const val MAX_IMAGE_BASE64_CHARS: Int = 5 shl 20

/** The raw-read cap of an image source file (20 MiB). */
internal const val MAX_IMAGE_SOURCE_BYTES: Long = 20L shl 20

/** A fit keeping at least this fraction of the deliverable area stays one image. */
private const val MIN_AREA_KEEP_RATIO = 0.75

/** The output encoding of a delivered image. */
internal enum class ImageEncoding { PNG, JPEG }

/** One crop of the (scaled) source image, in pixels of the scaled image. */
internal data class RasterTile(val x: Int, val y: Int, val width: Int, val height: Int)

/**
 * The delivery plan for a full-resolution raster of [scaledWidth] x [scaledHeight]
 * pixels: a single image when the fit into the budget keeps enough of the
 * deliverable area, otherwise full-resolution tiles along the long edge.
 */
internal data class RasterPlan(
    val scaledWidth: Int,
    val scaledHeight: Int,
    val tiled: Boolean,
    val tiles: List<RasterTile>,
)

/**
 * Plans the delivery of a full-resolution raster of [width] x [height] pixels:
 *
 * 1. deliverable area `D = min(W*H, A)`, fit scale `s = min(1, C/W, C/H, sqrt(A/(W*H)))`,
 *    fit area `F = s*s*W*H`;
 * 2. `F >= 0.75*D` -> one image at scale `s` (unchanged when `s == 1`);
 * 3. otherwise tile along the long edge: tiles of at most [edgeCap] on the long edge
 *    and at most [areaBudget] area, more than [maxTiles] needed tiles scale the image
 *    down until [maxTiles] suffice.
 */
internal fun planRasterDelivery(
    width: Int,
    height: Int,
    areaBudget: Long = IMAGE_AREA_BUDGET,
    edgeCap: Int = IMAGE_EDGE_CAP,
    maxTiles: Int = MAX_IMAGE_TILES,
): RasterPlan {
    require(width > 0 && height > 0) { "image dimensions must be positive" }
    val pixels = width.toLong() * height.toLong()
    val deliverable = min(pixels, areaBudget)
    val fitScale = minOf(
        1.0,
        edgeCap.toDouble() / width,
        edgeCap.toDouble() / height,
        sqrt(areaBudget.toDouble() / pixels),
    )
    val fitArea = fitScale * fitScale * pixels
    if (fitArea >= MIN_AREA_KEEP_RATIO * deliverable) {
        val scaledWidth = scaledDimension(width, fitScale)
        val scaledHeight = scaledDimension(height, fitScale)
        return RasterPlan(
            scaledWidth = scaledWidth,
            scaledHeight = scaledHeight,
            tiled = false,
            tiles = listOf(RasterTile(0, 0, scaledWidth, scaledHeight)),
        )
    }

    val longEdge = max(width, height)
    val shortEdge = min(width, height)
    val longIsWidth = width >= height
    // Start as small as the caps allow at maxTiles, then shrink by a hair until the
    // integer tile split actually fits (the rounding margin of the even split).
    var scale = minOf(
        1.0,
        maxTiles.toDouble() * edgeCap / longEdge,
        sqrt(maxTiles.toDouble() * areaBudget / pixels),
    )
    var scaledLong: Int
    var scaledShort: Int
    var tileCount: Int
    while (true) {
        scaledLong = scaledDimension(longEdge, scale)
        scaledShort = scaledDimension(shortEdge, scale)
        val allowedTileLength = minOf(edgeCap.toLong(), areaBudget / scaledShort).coerceAtLeast(1L)
        tileCount = ceilDiv(scaledLong.toLong(), allowedTileLength).toInt()
        if (tileCount <= maxTiles) break
        scale *= 0.99
    }
    val scaledWidth = if (longIsWidth) scaledLong else scaledShort
    val scaledHeight = if (longIsWidth) scaledShort else scaledLong
    val tiles = (0 until tileCount).map { index ->
        val start = (index.toLong() * scaledLong / tileCount).toInt()
        val end = ((index + 1).toLong() * scaledLong / tileCount).toInt()
        if (longIsWidth) {
            RasterTile(start, 0, end - start, scaledHeight)
        } else {
            RasterTile(0, start, scaledWidth, end - start)
        }
    }
    return RasterPlan(scaledWidth = scaledWidth, scaledHeight = scaledHeight, tiled = true, tiles = tiles)
}

/** The delivered images of one normalised raster plus its original and delivered dimensions. */
internal data class DeliveredRaster(
    val images: List<ToolMedia.Image>,
    val originalWidth: Int,
    val originalHeight: Int,
    /** The pixel rectangles of the delivered image parts, in delivery order. */
    val tiles: List<RasterTile>,
    val tiled: Boolean,
) {
    /** The largest delivered tile width (the single image's width when not tiled). */
    val deliveredWidth: Int
        get() = tiles.maxOf { it.width }

    /** The largest delivered tile height (the single image's height when not tiled). */
    val deliveredHeight: Int
        get() = tiles.maxOf { it.height }

    val tileCount: Int
        get() = tiles.size
}

/**
 * Normalises one raster image (PNG, JPEG, GIF, WebP by magic bytes): within the area
 * budget and edge cap the original bytes pass through unchanged; otherwise the image
 * is scaled or tiled and re-encoded, bounded by the 5 MiB base64 cap. Null when the
 * content cannot be decoded as an image.
 */
internal fun normaliseRasterImage(bytes: ByteArray, format: RasterFormat): DeliveredRaster? {
    val image = decodeImage(bytes) ?: return null
    val plan = planRasterDelivery(image.width, image.height)
    val unchanged = !plan.tiled && plan.scaledWidth == image.width && plan.scaledHeight == image.height
    if (unchanged && base64Length(bytes.size) <= MAX_IMAGE_BASE64_CHARS) {
        return DeliveredRaster(
            images = listOf(ToolMedia.Image(Base64.getEncoder().encodeToString(bytes), format.mimeType)),
            originalWidth = image.width,
            originalHeight = image.height,
            tiles = listOf(RasterTile(0, 0, image.width, image.height)),
            tiled = false,
        )
    }
    val encoding = preferredEncoding(format)
    val scaled = scaleImage(image, plan.scaledWidth, plan.scaledHeight)
    val images = plan.tiles.map { tile ->
        val encoded = encodeWithinCap(crop(scaled, tile), encoding)
        ToolMedia.Image(data = encoded.base64, mimeType = encoded.mimeType)
    }
    return DeliveredRaster(
        images = images,
        originalWidth = image.width,
        originalHeight = image.height,
        tiles = plan.tiles,
        tiled = plan.tiled,
    )
}

/**
 * Encodes an already-planned image part (a rasterised PDF page or strip) as it is -
 * the normaliser's cap/re-encode pass, never tiling again.
 */
internal fun encodeImageWithinCap(image: BufferedImage, encoding: ImageEncoding = ImageEncoding.PNG): ToolMedia.Image {
    val encoded = encodeWithinCap(image, encoding)
    return ToolMedia.Image(data = encoded.base64, mimeType = encoded.mimeType)
}

/** The preferred encoding of a source format: JPEG stays JPEG, everything else PNG. */
internal fun preferredEncoding(format: RasterFormat): ImageEncoding =
    if (format == RasterFormat.JPEG) ImageEncoding.JPEG else ImageEncoding.PNG

/** Cuts the scaled canvas into the pixel dimensions of one [plan] tile. */
internal fun cropToTile(scaled: BufferedImage, tile: RasterTile): BufferedImage = crop(scaled, tile)

/** Scales [this] image to [width] x [height] (returned unchanged when dimensions match). */
internal fun scaleImage(image: BufferedImage, width: Int, height: Int): BufferedImage {
    if (image.width == width && image.height == height) return image
    val target = newCanvas(width, height, image.colorModel.hasAlpha())
    val graphics = target.createGraphics()
    try {
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        graphics.drawImage(image, 0, 0, width, height, null)
    } finally {
        graphics.dispose()
    }
    return target
}

/** Decodes raster image bytes to a [BufferedImage] (first frame for GIF/WebP), or null. */
internal fun decodeImage(bytes: ByteArray): BufferedImage? = runCatching {
    ImageIO.read(ByteArrayInputStream(bytes))
}.getOrNull()?.takeIf { it.width > 0 && it.height > 0 }

/** The encodable payload of one image within the base64 cap. */
internal data class EncodedImage(val mimeType: String, val base64: String)

/**
 * Encodes [image] within the base64 cap: the preferred encoding first; a PNG over the
 * cap is re-encoded as JPEG, and an image still over the cap is scaled down stepwise
 * until it fits.
 */
internal fun encodeWithinCap(image: BufferedImage, preferred: ImageEncoding): EncodedImage {
    if (preferred == ImageEncoding.PNG) {
        val png = encodePng(image)
        if (base64Length(png.size) <= MAX_IMAGE_BASE64_CHARS) {
            return EncodedImage("image/png", Base64.getEncoder().encodeToString(png))
        }
    }
    var current = image
    var jpeg = encodeJpeg(current)
    while (base64Length(jpeg.size) > MAX_IMAGE_BASE64_CHARS && (current.width > 1 || current.height > 1)) {
        current = scaleImage(
            current,
            max(1, floor(current.width * 0.8).toInt()),
            max(1, floor(current.height * 0.8).toInt()),
        )
        jpeg = encodeJpeg(current)
    }
    return EncodedImage("image/jpeg", Base64.getEncoder().encodeToString(jpeg))
}

/** The base64 length the encoder produces for [byteCount] raw bytes. */
internal fun base64Length(byteCount: Int): Int = ((byteCount + 2) / 3) * 4

private fun encodePng(image: BufferedImage): ByteArray = encode(image, "png")

private fun encodeJpeg(image: BufferedImage): ByteArray = encode(toOpaqueRgb(image), "jpg")

private fun encode(image: BufferedImage, format: String): ByteArray {
    val output = ByteArrayOutputStream()
    check(ImageIO.write(image, format, output)) { "no ImageIO writer for $format" }
    return output.toByteArray()
}

private fun toOpaqueRgb(image: BufferedImage): BufferedImage {
    if (image.type == BufferedImage.TYPE_INT_RGB) return image
    val rgb = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
    val graphics = rgb.createGraphics()
    try {
        graphics.color = Color.WHITE
        graphics.fillRect(0, 0, image.width, image.height)
        graphics.drawImage(image, 0, 0, null)
    } finally {
        graphics.dispose()
    }
    return rgb
}

private fun crop(image: BufferedImage, tile: RasterTile): BufferedImage =
    image.getSubimage(tile.x, tile.y, tile.width, tile.height)

private fun newCanvas(width: Int, height: Int, alpha: Boolean): BufferedImage =
    BufferedImage(width, height, if (alpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)

private fun scaledDimension(edge: Int, scale: Double): Int =
    if (scale >= 1.0) edge else max(1, floor(edge * scale).toInt())

private fun ceilDiv(value: Long, divisor: Long): Long = (value + divisor - 1) / divisor

/** The hint line of a delivered raster: original dimensions, delivered dimensions and tiles. */
internal fun rasterDeliveryHint(label: String, delivered: DeliveredRaster): String {
    val originalWidth = delivered.originalWidth
    val originalHeight = delivered.originalHeight
    if (!delivered.tiled) {
        return if (delivered.deliveredWidth == originalWidth && delivered.deliveredHeight == originalHeight) {
            "$label: ${originalWidth}x$originalHeight"
        } else {
            "$label: original ${originalWidth}x$originalHeight, delivered ${delivered.deliveredWidth}x${delivered.deliveredHeight}"
        }
    }
    return buildString {
        append("$label: original ${originalWidth}x$originalHeight, delivered as ${delivered.tileCount} tiles of ")
        append("${delivered.deliveredWidth}x${delivered.deliveredHeight}")
    }
}

/** The per-tile index lines ("tile i/n: WxH") for a tiled delivery, each with its own dimensions. */
internal fun tileIndexLines(delivered: DeliveredRaster): List<String> =
    if (!delivered.tiled) {
        emptyList()
    } else {
        delivered.tiles.mapIndexed { index, tile ->
            "tile ${index + 1}/${delivered.tileCount}: ${tile.width}x${tile.height}"
        }
    }

