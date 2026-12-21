package dev.hivens.libtray

import kotlin.math.abs

/**
 * An icon file under src/test/resources/icons with what it is and what it
 * decodes to: [kind] as [fileKind] reads it from the bytes, [corner] and
 * [opposite] as the ARGB at the two [samplePoints] without colour management,
 * and [shownSize] as the edge Windows keeps: the largest image of the file,
 * scaled to fit 256 by WIC.
 * Together they cover the colour models, bit depths and formats a system
 * decoder goes through.
 *
 * Every icon has a top-left quadrant that differs from the rest. A single
 * colour only shows that the decoder produced it somewhere, while two points
 * in opposite quadrants also catch an image that comes out flipped, mirrored,
 * with its channels swapped or with the wrong row stride.
 */
internal class IconFixture(
    val name: String,
    val kind: String,
    val corner: Int,
    val opposite: Int,
    val shownSize: Int = 32,
) {
    fun bytes(): ByteArray =
        IconFixture::class.java.getResourceAsStream("/icons/$name")?.use { it.readAllBytes() }
            ?: error("missing test icon $name")

    /**
     * Whether [shown], the ARGB at the two sample points, is this icon. RGB
     * only, as alpha is the platform's to treat its own way. A lossy format
     * may come out a few levels off, as decoders round differently.
     */
    fun matches(shown: List<Int>): Boolean {
        val tolerance = if (kind == "jpeg") 3 else 0
        return shown.size == 2 && listOf(corner, opposite).zip(shown).all { (want, got) ->
            (0..16 step 8).all { shift -> abs((want ushr shift and 0xFF) - (got ushr shift and 0xFF)) <= tolerance }
        }
    }
}

private const val TEAL = 0xFF03DAC6.toInt()
private const val PURPLE = 0xFFBB86FC.toInt()
// The gray icons store 0x40 and 0xBC. ImageIO showed them as 0x89 and 0xDF,
// as it reads gray as linear and lightens it on the way to sRGB.
private const val DARK_GRAY = 0xFF404040.toInt()
private const val LIGHT_GRAY = 0xFFBCBCBC.toInt()

internal val ICON_FIXTURES = listOf(
    IconFixture("rgba8-32.png", "png depth=8 colourType=6", TEAL, PURPLE),
    IconFixture("rgb8-32.png", "png depth=8 colourType=2", TEAL, PURPLE),
    IconFixture("gray8-32.png", "png depth=8 colourType=0", DARK_GRAY, LIGHT_GRAY),
    IconFixture("graya8-32.png", "png depth=8 colourType=4", DARK_GRAY, LIGHT_GRAY),
    IconFixture("pal8-32.png", "png depth=8 colourType=3", TEAL, PURPLE),
    IconFixture("pal4-32.png", "png depth=4 colourType=3", TEAL, PURPLE),
    IconFixture("pal1-32.png", "png depth=1 colourType=3", TEAL, PURPLE),
    IconFixture("gray1-32.png", "png depth=1 colourType=0", 0xFF000000.toInt(), 0xFFFFFFFF.toInt()),
    IconFixture("gray16-32.png", "png depth=16 colourType=0", DARK_GRAY, LIGHT_GRAY),
    IconFixture("rgb16-32.png", "png depth=16 colourType=2", TEAL, PURPLE),
    IconFixture("rgba16-32.png", "png depth=16 colourType=6", TEAL, PURPLE),
    // A PNG with an iCCP chunk, as image editors write them. A gradient, so
    // its quadrants differ without a drawn corner.
    IconFixture("rgba16-iccp-32.png", "png depth=16 colourType=6", 0x20DE0021, 0xD72100DE.toInt()),
    // A palette PNG larger than 256, which Windows scales down.
    IconFixture("pal8-300.png", "png depth=8 colourType=3", TEAL, PURPLE, 256),
    IconFixture("plain-32.gif", "gif", TEAL, PURPLE),
    // JPEG is lossy, so the corner comes back one level off the colour drawn.
    IconFixture("plain-32.jpg", "jpeg", 0xFF02DAC5.toInt(), PURPLE),
    // A JPEG with an embedded ICC profile, as Photoshop or an iPhone save
    // them. WIC does not apply the profile, so these are the colours as
    // stored. With it applied they would be ffef0062 and ff6300f0.
    IconFixture("icc-32.jpg", "jpeg", 0xFFDD001F.toInt(), 0xFF2000DF.toInt()),
    IconFixture("plain-32.bmp", "bmp", TEAL, PURPLE),
    // Three sizes, smallest first, so a decoder that takes the first image
    // instead of the largest shows it at 16.
    IconFixture("plain-48.ico", "ico", TEAL, PURPLE, 48),
)

/**
 * The two points compared on a [width] x [height] image: one inside the top-left
 * quadrant and one inside the bottom-right, an eighth in from each edge so a
 * lossy format's blur at the quadrant border does not reach them.
 */
internal fun samplePoints(width: Int, height: Int): List<Pair<Int, Int>> =
    listOf(width / 8 to height / 8, width - 1 - width / 8 to height - 1 - height / 8)

/** The format of [bytes] from their signature, for PNGs with the bit depth and colour type from IHDR. */
internal fun fileKind(bytes: ByteArray): String = when {
    bytes.size > 25 && bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() ->
        "png depth=${bytes[24].toInt() and 0xFF} colourType=${bytes[25].toInt() and 0xFF}"
    bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() -> "gif"
    (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xFF) == 0xD8 -> "jpeg"
    bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte() -> "bmp"
    bytes[0].toInt() == 0 && bytes[1].toInt() == 0 && bytes[2].toInt() == 1 && bytes[3].toInt() == 0 -> "ico"
    else -> "unknown"
}

/** ARGB values as hex, for failure messages. */
internal fun hex(values: List<Int>?): String = values?.joinToString(", ") { it.toUInt().toString(16) } ?: "nothing"
