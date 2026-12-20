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
internal fun solidPngOf(width: Int, height: Int, argb: Int = 0xFFBB86FC.toInt()): ByteArray {
    val row = ByteArray(1 + width * 4)  // filter byte 0, then RGBA per pixel
    for (x in 0 until width) {
        row[1 + x * 4] = (argb ushr 16).toByte()
        row[2 + x * 4] = (argb ushr 8).toByte()
        row[3 + x * 4] = argb.toByte()
        row[4 + x * 4] = (argb ushr 24).toByte()
    }
    val raw = ByteArrayOutputStream().apply { repeat(height) { write(row) } }.toByteArray()
    val deflater = Deflater().apply { setInput(raw); finish() }
    val compressed = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (!deflater.finished()) compressed.write(buffer, 0, deflater.deflate(buffer))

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

/**
 * A PNG whose header declares [width] x [height] but whose data is a single
 * row, as a hostile PNG of a few dozen bytes can be. A decoder that trusts the
 * header allocates the full raster before it finds out.
 */
internal fun pngDeclaring(width: Int, height: Int): ByteArray {
    val deflater = Deflater().apply { setInput(ByteArray(1 + width * 4)); finish() }
    val compressed = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (!deflater.finished()) compressed.write(buffer, 0, deflater.deflate(buffer))
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
    val header = ByteArrayOutputStream().also {
        DataOutputStream(it).apply {
            writeInt(width); writeInt(height)
            writeByte(8); writeByte(6); writeByte(0); writeByte(0); writeByte(0)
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
