package dev.hivens.libtray

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * A solid-colour RGBA PNG built without AWT, so the checks that make sure
 * libtray loads no AWT or ImageIO do not load them for it.
 */
internal fun solidPng(size: Int, argb: Int = 0xFFBB86FC.toInt()): ByteArray = solidPngOf(size, size, argb)

/** [solidPng] with its own [width] and [height]. */
internal fun solidPngOf(width: Int, height: Int, argb: Int = 0xFFBB86FC.toInt()): ByteArray = pngOf(width, height) { _, _ -> argb }

/**
 * An 8-bit RGBA PNG whose pixel at x, y is [argb] of it. Rows are compressed
 * one at a time, so a large image costs one row of memory besides its
 * compressed bytes.
 */
internal fun pngOf(width: Int, height: Int, argb: (x: Int, y: Int) -> Int): ByteArray {
    val deflater = Deflater()
    val compressed = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    val row = ByteArray(1 + width * 4)  // filter byte 0, then RGBA per pixel
    for (y in 0 until height) {
        for (x in 0 until width) {
            val pixel = argb(x, y)
            row[1 + x * 4] = (pixel ushr 16).toByte()
            row[2 + x * 4] = (pixel ushr 8).toByte()
            row[3 + x * 4] = pixel.toByte()
            row[4 + x * 4] = (pixel ushr 24).toByte()
        }
        deflater.setInput(row)
        while (!deflater.needsInput()) compressed.write(buffer, 0, deflater.deflate(buffer))
    }
    deflater.finish()
    while (!deflater.finished()) compressed.write(buffer, 0, deflater.deflate(buffer))
    deflater.end()

    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
    val header = ByteArrayOutputStream().also {
        DataOutputStream(it).apply {
            writeInt(width); writeInt(height)
            writeByte(8)   // bit depth
            writeByte(6)   // colour type RGBA
            writeByte(0); writeByte(0); writeByte(0)  // compression, filter, interlace
        }
    }.toByteArray()
    chunk(out, "IHDR", header)
    chunk(out, "IDAT", compressed.toByteArray())
    chunk(out, "IEND", ByteArray(0))
    return out.toByteArray()
}

private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
    val typeBytes = type.toByteArray(Charsets.US_ASCII)
    val crc = CRC32().apply { update(typeBytes); update(data) }
    DataOutputStream(out).apply {
        writeInt(data.size)
        write(typeBytes)
        write(data)
        writeInt(crc.value.toInt())
    }
}
