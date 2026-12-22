package dev.hivens.libtray.windows

import dev.hivens.libtray.functionDescriptor
import org.slf4j.Logger
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Decodes icons with the Windows Imaging Component, the system's own decoder,
 * which reads PNG, JPEG, GIF, BMP, ICO and TIFF and whatever codecs are
 * installed on top. libtray decodes nothing itself.
 *
 * WIC is COM, so every call after `CoCreateInstance` goes through an
 * interface's vtable: the object's first pointer leads to a table of function
 * pointers, and each method is called with the object as its first argument.
 * The slots are the order of the methods in `wincodec.h` and `objidl.h`,
 * counted from IUnknown's three. One downcall handle per call shape takes the
 * function pointer as its first argument, which [DOWNCALL_DESCRIPTORS] lists
 * for the GraalVM metadata.
 *
 * The bindings live in an arena of their own for the life of the process,
 * unlike a tray's [Win32Bindings]. A decode runs on the caller's thread
 * outside the tray's lock, so close() must not be able to unload what it
 * calls.
 */
internal object WicDecoder {

    /** A decoded icon: [bgra] holds [width] x [height] pixels row by row from the top, alpha not premultiplied. */
    class Pixels(val width: Int, val height: Int, val bgra: ByteArray)

    /** The longest edge an icon keeps. `CreateIcon` is documented for icon sizes up to this. */
    const val MAX_EDGE: Int = 256

    /**
     * Most pixels an icon may have before it is decoded: 4096 x 4096, 64 MiB as
     * BGRA. The size comes from the image header, so a few dozen bytes of PNG
     * that declare 8000 x 8000 never get a raster allocated.
     */
    const val MAX_PIXELS: Long = 4096L * 4096

    private val linker = Linker.nativeLinker()

    private val bound: Map<String, MethodHandle>? by lazy {
        runCatching {
            val ole32 = SymbolLookup.libraryLookup("ole32", Arena.global())
            EXPORTS.associate { (name, ret, args) ->
                name to linker.downcallHandle(ole32.find(name).orElseThrow(), functionDescriptor(ret, args))
            }
        }.getOrNull()
    }

    private val vtableCalls: Map<FunctionDescriptor, MethodHandle> by lazy {
        VTABLE_SHAPES.associateWith { linker.downcallHandle(it) }
    }

    /**
     * Decode [bytes], scaled down to fit [MAX_EDGE] with the aspect ratio kept,
     * or null when WIC does not read them or they are past [MAX_PIXELS], which
     * is logged. From a multi-image format such as ICO the largest image within
     * [MAX_PIXELS] is taken. Any thread.
     */
    fun decode(bytes: ByteArray, log: Logger): Pixels? = withSession(log) { decode(bytes) }

    /** The pixel format WIC decodes [bytes] to, as a GUID, or null. For the tests' failure messages. */
    internal fun pixelFormatOf(bytes: ByteArray, log: Logger): String? =
        withSession(log) { openFrame(bytes)?.let { pixelFormat(it) } }

    /**
     * Run [block] in a COM apartment and a [Session] that releases what it
     * made. Null when that fails. A virtual thread hands the work to a
     * platform thread: COM pairs CoInitializeEx with CoUninitialize per OS
     * thread, and a virtual thread can move to another one between the two.
     */
    private fun <T> withSession(log: Logger, block: Session.() -> T?): T? {
        if (!Thread.currentThread().isVirtual) return inApartment(log, block)
        var result: T? = null
        val worker = Thread.ofPlatform().name("libtray-wic").start { result = inApartment(log, block) }
        var interrupted = false
        while (true) {
            try {
                worker.join()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return result
    }

    private fun <T> inApartment(log: Logger, block: Session.() -> T?): T? {
        val exports = bound ?: run {
            log.warn("ole32 is not loadable, so the icon cannot be decoded")
            return null
        }
        val init = exports.getValue("CoInitializeEx").invokeExact(MemorySegment.NULL, COINIT_MULTITHREADED) as Int
        // A thread already in a single-threaded apartment says so and keeps it,
        // which WIC works in as well. Only a successful call is undone.
        if (init < 0 && init != RPC_E_CHANGED_MODE) {
            log.warn("CoInitializeEx failed (0x{}), the icon cannot be decoded", hex(init))
            return null
        }
        try {
            return Arena.ofConfined().use { arena ->
                val session = Session(arena, log)
                try {
                    session.block()
                } finally {
                    session.releaseAll()
                }
            }
        } catch (t: Throwable) {
            log.warn("Decoding the icon with WIC threw", t)
            return null
        } finally {
            if (init >= 0) exports.getValue("CoUninitialize").invokeExact() as Unit
        }
    }

    /** One decode: the COM objects it creates, released together at the end. */
    private class Session(private val arena: Arena, private val log: Logger) {
        private val held = ArrayList<MemorySegment>()
        private var factory: MemorySegment = MemorySegment.NULL

        fun releaseAll() {
            for (obj in held.asReversed()) {
                try {
                    vtable(RELEASE).invokeExact(method(obj, SLOT_RELEASE), obj) as Int
                } catch (_: Throwable) {
                    // Releasing is cleanup, and the rest still has to be released.
                }
            }
            held.clear()
        }

        /** The largest image of [bytes], held, or null when WIC does not read them, which is logged. */
        fun openFrame(bytes: ByteArray): MemorySegment? {
            factory = create() ?: return null
            val stream = out { vtable(PTR).invokeExact(method(factory, FACTORY_CREATE_STREAM), factory, it) as Int }
                ?: return failed("CreateStream")
            val data = arena.allocate(bytes.size.toLong())
            MemorySegment.copy(bytes, 0, data, ValueLayout.JAVA_BYTE, 0, bytes.size)
            val initialized = vtable(PTR_INT).invokeExact(method(stream, STREAM_INITIALIZE_FROM_MEMORY), stream, data, bytes.size) as Int
            succeeded(initialized, "InitializeFromMemory") ?: return null

            val decoder = out {
                vtable(PTR_PTR_INT_PTR).invokeExact(
                    method(factory, FACTORY_CREATE_DECODER_FROM_STREAM), factory, stream, MemorySegment.NULL, DECODE_CACHE_ON_DEMAND, it,
                ) as Int
            } ?: run {
                log.warn("WIC has no decoder for the icon ({} bytes), so it is not used", bytes.size)
                return null
            }
            return largestFrame(decoder)
        }

        fun decode(bytes: ByteArray): Pixels? {
            val frame = openFrame(bytes) ?: return null
            val (width, height) = size(frame) ?: return failed("GetSize")
            if (width <= 0 || height <= 0) {
                // A size past 2^31 reads as negative here.
                log.warn("WIC reports the icon as {}x{}, which is no size it can have, so it is not used", width, height)
                return null
            }
            if (width.toLong() * height > MAX_PIXELS) {
                log.warn(
                    "Tray icon is {}x{}, past the {} pixel budget, so it is not used. Pass a smaller icon.",
                    width, height, MAX_PIXELS,
                )
                return null
            }

            val scale = minOf(1.0, MAX_EDGE.toDouble() / max(width, height))
            val targetWidth = max(1, (width * scale).roundToInt())
            val targetHeight = max(1, (height * scale).roundToInt())
            var source = frame
            if (targetWidth != width || targetHeight != height) {
                // Scaled with premultiplied alpha, so the colour a transparent
                // pixel happens to carry does not bleed into the icon's edge.
                val premultiplied = convert(frame, PIXEL_FORMAT_32BPP_PBGRA) ?: return null
                val scaler = out { vtable(PTR).invokeExact(method(factory, FACTORY_CREATE_BITMAP_SCALER), factory, it) as Int }
                    ?: return failed("CreateBitmapScaler")
                val scaled = vtable(PTR_INT_INT_INT).invokeExact(
                    method(scaler, SCALER_INITIALIZE), scaler, premultiplied, targetWidth, targetHeight, INTERPOLATION_FANT,
                ) as Int
                succeeded(scaled, "scaler Initialize") ?: return null
                source = scaler
            }

            val converter = convert(source, PIXEL_FORMAT_32BPP_BGRA) ?: return null
            val stride = targetWidth * 4
            val buffer = arena.allocate(stride.toLong() * targetHeight)
            val copied = vtable(PTR_INT_INT_PTR).invokeExact(
                method(converter, SOURCE_COPY_PIXELS), converter, MemorySegment.NULL, stride, buffer.byteSize().toInt(), buffer,
            ) as Int
            succeeded(copied, "CopyPixels") ?: return null
            return Pixels(targetWidth, targetHeight, buffer.toArray(ValueLayout.JAVA_BYTE))
        }

        /** A converter from [source] to the pixel format [format], held, or null when WIC has none. */
        private fun convert(source: MemorySegment, format: String): MemorySegment? {
            val converter = out { vtable(PTR).invokeExact(method(factory, FACTORY_CREATE_FORMAT_CONVERTER), factory, it) as Int }
                ?: return failed("CreateFormatConverter")
            val converted = vtable(CONVERTER_INIT).invokeExact(
                method(converter, CONVERTER_INITIALIZE), converter, source, guid(format),
                DITHER_NONE, MemorySegment.NULL, 0.0, PALETTE_CUSTOM,
            ) as Int
            return succeeded(converted, "converter Initialize")?.let { converter }
        }

        /** The pixel format GUID of [source] as text, or null when WIC does not say. */
        fun pixelFormat(source: MemorySegment): String? {
            val out = arena.allocate(16, 4)
            val hr = vtable(PTR).invokeExact(method(source, SOURCE_GET_PIXEL_FORMAT), source, out) as Int
            if (hr < 0) return null
            val data4 = (0 until 8).joinToString("") { "%02x".format(out.get(ValueLayout.JAVA_BYTE, 8L + it)) }
            return "%08x-%04x-%04x-%s-%s".format(
                out.get(ValueLayout.JAVA_INT_UNALIGNED, 0),
                out.get(ValueLayout.JAVA_SHORT_UNALIGNED, 4),
                out.get(ValueLayout.JAVA_SHORT_UNALIGNED, 6),
                data4.substring(0, 4), data4.substring(4),
            )
        }

        /** A new imaging factory, held. */
        private fun create(): MemorySegment? {
            val exports = checkNotNull(bound)
            return out {
                exports.getValue("CoCreateInstance").invokeExact(
                    guid(CLSID_WIC_IMAGING_FACTORY), MemorySegment.NULL, CLSCTX_INPROC_SERVER, guid(IID_WIC_IMAGING_FACTORY), it,
                ) as Int
            } ?: failed("CoCreateInstance(WICImagingFactory)")
        }

        /**
         * The frame with the most pixels within [MAX_PIXELS], held, so an ICO
         * whose largest image is too big still shows a smaller one. Where every
         * frame is too big, the largest, for [decode] to refuse. Most formats
         * have one frame.
         */
        private fun largestFrame(decoder: MemorySegment): MemorySegment? {
            val countOut = arena.allocate(ValueLayout.JAVA_INT)
            val counted = vtable(PTR).invokeExact(method(decoder, DECODER_GET_FRAME_COUNT), decoder, countOut) as Int
            val count = if (counted >= 0) countOut.get(ValueLayout.JAVA_INT, 0) else 1
            var best: MemorySegment? = null
            var bestPixels = -1L
            var largest: MemorySegment? = null
            var largestPixels = -1L
            for (index in 0 until count.coerceIn(1, MAX_FRAMES)) {
                val frame = out { vtable(INT_PTR).invokeExact(method(decoder, DECODER_GET_FRAME), decoder, index, it) as Int } ?: continue
                val (width, height) = size(frame) ?: continue
                val pixels = width.toLong() * height
                if (pixels > largestPixels) {
                    largest = frame
                    largestPixels = pixels
                }
                if (pixels in (bestPixels + 1)..MAX_PIXELS) {
                    best = frame
                    bestPixels = pixels
                }
            }
            return best ?: largest ?: failed("GetFrame")
        }

        private fun size(source: MemorySegment): Pair<Int, Int>? {
            val width = arena.allocate(ValueLayout.JAVA_INT)
            val height = arena.allocate(ValueLayout.JAVA_INT)
            val hr = vtable(PTR_PTR).invokeExact(method(source, SOURCE_GET_SIZE), source, width, height) as Int
            if (hr < 0) return null
            return width.get(ValueLayout.JAVA_INT, 0) to height.get(ValueLayout.JAVA_INT, 0)
        }

        /** Run [create] with a slot for an interface pointer, and hold what it puts there. Null when it fails. */
        private inline fun out(create: (MemorySegment) -> Int): MemorySegment? {
            val slot = arena.allocate(ValueLayout.ADDRESS)
            val hr = create(slot)
            val obj = slot.get(ValueLayout.ADDRESS, 0)
            if (obj.address() != 0L) held += obj
            return if (hr >= 0 && obj.address() != 0L) obj else null
        }

        /** Unit when [hr] succeeded, otherwise null after logging which call failed. */
        private fun succeeded(hr: Int, what: String): Unit? = if (hr >= 0) Unit else {
            log.warn("WIC {} failed (0x{}), the icon is not used", what, hex(hr))
            null
        }

        private fun <T> failed(what: String): T? {
            log.warn("WIC {} failed, the icon is not used", what)
            return null
        }

        /** A GUID in memory: Data1 to Data3 little-endian, Data4 as written. */
        private fun guid(text: String): MemorySegment {
            val hex = text.replace("-", "")
            val out = arena.allocate(16, 4)
            out.set(ValueLayout.JAVA_INT_UNALIGNED, 0, hex.substring(0, 8).toLong(16).toInt())
            out.set(ValueLayout.JAVA_SHORT_UNALIGNED, 4, hex.substring(8, 12).toInt(16).toShort())
            out.set(ValueLayout.JAVA_SHORT_UNALIGNED, 6, hex.substring(12, 16).toInt(16).toShort())
            for (i in 0 until 8) out.set(ValueLayout.JAVA_BYTE, 8L + i, hex.substring(16 + i * 2, 18 + i * 2).toInt(16).toByte())
            return out
        }

    }

    /** The function pointer in [slot] of the vtable of COM object [obj]. */
    private fun method(obj: MemorySegment, slot: Int): MemorySegment {
        val pointer = ValueLayout.ADDRESS.byteSize()
        val vtable = obj.reinterpret(pointer).get(ValueLayout.ADDRESS, 0)
        return vtable.reinterpret((slot + 1) * pointer).get(ValueLayout.ADDRESS, slot * pointer)
    }

    /** The handle that calls a function pointer of [shape], which it takes first. */
    private fun vtable(shape: FunctionDescriptor): MethodHandle = checkNotNull(vtableCalls[shape])

    private fun hex(hr: Int): String = Integer.toHexString(hr)

    // ── ole32 ───────────────────────────────────────────────────────────────

    private val EXPORTS: List<Triple<String, MemoryLayout?, List<MemoryLayout>>> = listOf(
        // HRESULT CoInitializeEx(LPVOID reserved, DWORD coInit)
        Triple("CoInitializeEx", ValueLayout.JAVA_INT, listOf(ValueLayout.ADDRESS, ValueLayout.JAVA_INT)),
        // void CoUninitialize()
        Triple("CoUninitialize", null, emptyList()),
        // HRESULT CoCreateInstance(REFCLSID, LPUNKNOWN outer, DWORD clsContext, REFIID, LPVOID* out)
        Triple(
            "CoCreateInstance", ValueLayout.JAVA_INT,
            listOf(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        ),
    )

    // ── vtable call shapes: every method returns an HRESULT and takes the object first ──

    private fun shape(vararg args: MemoryLayout): FunctionDescriptor =
        functionDescriptor(ValueLayout.JAVA_INT, listOf(ValueLayout.ADDRESS) + args)

    private val RELEASE = shape()
    private val PTR = shape(ValueLayout.ADDRESS)
    private val PTR_PTR = shape(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
    private val PTR_INT = shape(ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
    private val INT_PTR = shape(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
    private val PTR_PTR_INT_PTR =
        shape(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
    private val PTR_INT_INT_INT = shape(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
    private val PTR_INT_INT_PTR = shape(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)

    // IWICFormatConverter::Initialize(source, REFWICPixelFormatGUID, WICBitmapDitherType,
    // IWICPalette*, double alphaThresholdPercent, WICBitmapPaletteType)
    private val CONVERTER_INIT = shape(
        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE,
        ValueLayout.JAVA_INT,
    )

    private val VTABLE_SHAPES: List<FunctionDescriptor> =
        listOf(RELEASE, PTR, PTR_PTR, PTR_INT, INT_PTR, PTR_PTR_INT_PTR, PTR_INT_INT_INT, PTR_INT_INT_PTR, CONVERTER_INIT)

    /** Every downcall shape this binds, for the GraalVM native-image metadata. */
    internal val DOWNCALL_DESCRIPTORS: List<FunctionDescriptor> =
        EXPORTS.map { (_, ret, args) -> functionDescriptor(ret, args) } + VTABLE_SHAPES

    // ── vtable slots ────────────────────────────────────────────────────────

    private const val SLOT_RELEASE = 2                           // IUnknown::Release
    private const val FACTORY_CREATE_DECODER_FROM_STREAM = 4     // IWICImagingFactory
    private const val FACTORY_CREATE_FORMAT_CONVERTER = 10
    private const val FACTORY_CREATE_BITMAP_SCALER = 11
    private const val FACTORY_CREATE_STREAM = 14
    private const val STREAM_INITIALIZE_FROM_MEMORY = 16         // IWICStream, after IStream's 14
    private const val DECODER_GET_FRAME_COUNT = 12               // IWICBitmapDecoder
    private const val DECODER_GET_FRAME = 13
    private const val SOURCE_GET_SIZE = 3                        // IWICBitmapSource, frames and converters alike
    private const val SOURCE_GET_PIXEL_FORMAT = 4
    private const val SOURCE_COPY_PIXELS = 7
    private const val SCALER_INITIALIZE = 8                      // IWICBitmapScaler, after IWICBitmapSource's 8
    private const val CONVERTER_INITIALIZE = 8                   // IWICFormatConverter, likewise

    // ── constants from objbase.h, winerror.h and wincodec.h ─────────────────

    private const val COINIT_MULTITHREADED = 0
    private const val RPC_E_CHANGED_MODE = 0x80010106.toInt()
    private const val CLSCTX_INPROC_SERVER = 1
    private const val DECODE_CACHE_ON_DEMAND = 0
    private const val INTERPOLATION_FANT = 3
    private const val DITHER_NONE = 0
    private const val PALETTE_CUSTOM = 0

    /** Frames looked at in one file. An ICO holds a few, a GIF can hold thousands of the same size. */
    private const val MAX_FRAMES = 64

    private const val CLSID_WIC_IMAGING_FACTORY = "cacaf262-9370-4615-a13b-9f5539da4c0a"
    private const val IID_WIC_IMAGING_FACTORY = "ec5ec8a9-c395-4314-9c77-54d7a935ff70"
    private const val PIXEL_FORMAT_32BPP_BGRA = "6fddc324-4e03-4bfe-b185-3d77768dc90f"
    private const val PIXEL_FORMAT_32BPP_PBGRA = "6fddc324-4e03-4bfe-b185-3d77768dc910"
}
