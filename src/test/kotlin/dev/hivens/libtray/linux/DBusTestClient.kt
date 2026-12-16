package dev.hivens.libtray.linux

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The other end of the bus for [SniHostTest]: a private libdbus connection
 * that calls into a tray item the way a tray host does, built on the same
 * [DBusBindings] the backend uses. Only the shapes the tests need are
 * covered.
 */
internal class DBusTestClient : AutoCloseable {

    val bindings: DBusBindings = DBusBindings.load() ?: error("libdbus not loadable")
    val connection: MemorySegment

    init {
        Arena.ofConfined().use { arena ->
            val error = newError(arena)
            connection = bindings.handle("dbus_bus_get_private")
                .invokeExact(DBusBindings.DBUS_BUS_SESSION, error) as MemorySegment
            check(connection.address() != 0L) { "no session bus: ${errorText(error)}" }
            bindings.handle("dbus_connection_set_exit_on_disconnect").invokeExact(connection, 0) as Unit
        }
    }

    /** One argument of a method call. */
    sealed interface Arg {
        data class Str(val value: String) : Arg
        data class Int32(val value: Int) : Arg
        data class UInt32(val value: Int) : Arg
        data class VariantInt32(val value: Int) : Arg
        data object EmptyStringArray : Arg
        data class Int32Array(val values: List<Int>) : Arg
        data class Struct(val fields: List<Arg>) : Arg

        /** The `a(isvu)` of a dbusmenu `EventGroup`, one "clicked" event per id. */
        data class MenuClicks(val ids: List<Int>) : Arg
    }

    /**
     * Call [member] and hand the reply to [read] before it is freed. Throws
     * with the D-Bus error name when the call fails. A null [iface] sends the
     * call without an interface, which D-Bus allows for method calls.
     */
    fun <T> call(
        destination: String,
        path: String,
        iface: String?,
        member: String,
        args: List<Arg> = emptyList(),
        read: (reply: MemorySegment, arena: Arena) -> T,
    ): T = Arena.ofConfined().use { arena ->
        val msg = bindings.handle("dbus_message_new_method_call").invokeExact(
            arena.allocateUtf8(destination), arena.allocateUtf8(path),
            iface?.let { arena.allocateUtf8(it) } ?: MemorySegment.NULL, arena.allocateUtf8(member),
        ) as MemorySegment
        check(msg.address() != 0L) { "could not build $iface.$member" }
        val iter = arena.allocate(bindings.messageIterLayout)
        bindings.handle("dbus_message_iter_init_append").invokeExact(msg, iter) as Unit
        for (arg in args) append(arena, iter, arg)

        val error = newError(arena)
        val reply = bindings.handle("dbus_connection_send_with_reply_and_block")
            .invokeExact(connection, msg, CALL_TIMEOUT_MS, error) as MemorySegment
        bindings.handle("dbus_message_unref").invokeExact(msg) as Unit
        if (reply.address() == 0L) error("$iface.$member failed: ${errorText(error)}")
        try {
            read(reply, arena)
        } finally {
            bindings.handle("dbus_message_unref").invokeExact(reply) as Unit
        }
    }

    fun callNoResult(destination: String, path: String, iface: String?, member: String, args: List<Arg> = emptyList()) =
        call(destination, path, iface, member, args) { _, _ -> }

    /**
     * Send a signal to [destination] alone. A signal with a destination
     * reaches that connection whatever its match rules say, which is how any
     * client on the bus can hand a tray item a signal it did not ask for.
     */
    fun sendSignal(destination: String, path: String, iface: String, member: String, args: List<Arg>) {
        Arena.ofConfined().use { arena ->
            val msg = bindings.handle("dbus_message_new_signal").invokeExact(
                arena.allocateUtf8(path), arena.allocateUtf8(iface), arena.allocateUtf8(member),
            ) as MemorySegment
            check(msg.address() != 0L) { "could not build $iface.$member" }
            try {
                check((setDestination.invokeExact(msg, arena.allocateUtf8(destination)) as Int) != 0) { "set_destination failed" }
                val iter = arena.allocate(bindings.messageIterLayout)
                bindings.handle("dbus_message_iter_init_append").invokeExact(msg, iter) as Unit
                for (arg in args) append(arena, iter, arg)
                bindings.handle("dbus_connection_send").invokeExact(
                    connection, msg, arena.allocate(ValueLayout.JAVA_INT),
                ) as Int
                bindings.handle("dbus_connection_flush").invokeExact(connection) as Unit
            } finally {
                bindings.handle("dbus_message_unref").invokeExact(msg) as Unit
            }
        }
    }

    // Bound here rather than in DBusBindings, since the library never sets a
    // destination. Lazy, so the native check, which uses this client too, never
    // needs metadata for it.
    private val setDestination: MethodHandle by lazy {
        val symbol = SymbolLookup.libraryLookup("libdbus-1.so.3", bindings.arena)
            .find("dbus_message_set_destination").orElseThrow()
        Linker.nativeLinker().downcallHandle(
            symbol, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }

    // The library only writes fixed arrays, so reading one back is bound here.
    // The native check uses it, and its shape, void(ptr, ptr, ptr), is one the
    // shipped metadata already registers for dbus_bus_add_match.
    private val getFixedArray: MethodHandle by lazy {
        val symbol = SymbolLookup.libraryLookup("libdbus-1.so.3", bindings.arena)
            .find("dbus_message_iter_get_fixed_array").orElseThrow()
        Linker.nativeLinker().downcallHandle(
            symbol, FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }

    /** `Properties.Get` of a string or object path property. */
    fun getStringProperty(destination: String, name: String): String =
        call(destination, ITEM_PATH, "org.freedesktop.DBus.Properties", "Get",
            listOf(Arg.Str(ITEM_IFACE), Arg.Str(name))) { reply, arena ->
            val iter = firstArg(reply, arena)
            val variant = recurse(iter, arena)
            readString(variant, arena)
        }

    /** The D-Bus type code of the value inside the variant `Properties.Get` returns for [name]. */
    fun propertyType(destination: String, name: String): Byte =
        call(destination, ITEM_PATH, "org.freedesktop.DBus.Properties", "Get",
            listOf(Arg.Str(ITEM_IFACE), Arg.Str(name))) { reply, arena ->
            argType(recurse(firstArg(reply, arena), arena))
        }

    /** The introspection XML [destination] gives for [path]. */
    fun introspect(destination: String, path: String): String =
        call(destination, path, "org.freedesktop.DBus.Introspectable", "Introspect") { reply, arena ->
            readString(firstArg(reply, arena), arena)
        }

    /** Width and height of the first pixmap in `IconPixmap`, or null when the array is empty. */
    fun firstIconPixmapSize(destination: String): Pair<Int, Int>? =
        call(destination, ITEM_PATH, "org.freedesktop.DBus.Properties", "Get",
            listOf(Arg.Str(ITEM_IFACE), Arg.Str("IconPixmap"))) { reply, arena ->
            val array = recurse(recurse(firstArg(reply, arena), arena), arena)
            if (argType(array) == DBusBindings.DBUS_TYPE_INVALID) return@call null
            val struct = recurse(array, arena)
            val width = readInt(struct, arena)
            bindings.handle("dbus_message_iter_next").invokeExact(struct) as Int
            width to readInt(struct, arena)
        }

    /** One `IconPixmap` entry: [argb] holds the pixels row by row from the top. */
    class Pixmap(val width: Int, val height: Int, val argb: IntArray) {
        fun pixel(x: Int, y: Int): Int = argb[y * width + x]
    }

    /** The first pixmap in `IconPixmap` with its pixels, or null when the array is empty. */
    fun firstIconPixmap(destination: String): Pixmap? =
        call(destination, ITEM_PATH, "org.freedesktop.DBus.Properties", "Get",
            listOf(Arg.Str(ITEM_IFACE), Arg.Str("IconPixmap"))) { reply, arena ->
            val array = recurse(recurse(firstArg(reply, arena), arena), arena)
            if (argType(array) == DBusBindings.DBUS_TYPE_INVALID) return@call null
            val struct = recurse(array, arena)
            val width = readInt(struct, arena)
            bindings.handle("dbus_message_iter_next").invokeExact(struct) as Int
            val height = readInt(struct, arena)
            bindings.handle("dbus_message_iter_next").invokeExact(struct) as Int
            val bytesIter = recurse(struct, arena)
            val data = arena.allocate(ValueLayout.ADDRESS)
            val count = arena.allocate(ValueLayout.JAVA_INT)
            getFixedArray.invokeExact(bytesIter, data, count) as Unit
            val n = count.get(ValueLayout.JAVA_INT, 0)
            check(n == width * height * 4) { "IconPixmap holds $n bytes for ${width}x$height" }
            val bytes = data.get(ValueLayout.ADDRESS, 0).reinterpret(n.toLong())
            Pixmap(width, height, IntArray(width * height) { i -> bytes.get(ARGB_NETWORK_ORDER, i * 4L) })
        }

    /** The D-Bus type codes of everything `GetAll` returns for [iface] on [path], by property. */
    fun allPropertyTypes(destination: String, path: String, iface: String): Map<String, Byte> =
        call(destination, path, "org.freedesktop.DBus.Properties", "GetAll", listOf(Arg.Str(iface))) { reply, arena ->
            val entries = recurse(firstArg(reply, arena), arena)
            val types = LinkedHashMap<String, Byte>()
            while (argType(entries) != DBusBindings.DBUS_TYPE_INVALID) {
                val entry = recurse(entries, arena)
                val name = readString(entry, arena)
                bindings.handle("dbus_message_iter_next").invokeExact(entry) as Int
                types[name] = argType(recurse(entry, arena))
                bindings.handle("dbus_message_iter_next").invokeExact(entries) as Int
            }
            types
        }

    /** The item ids `GetGroupProperties` answers for [ids]. */
    fun menuGroupIds(destination: String, ids: List<Int>): List<Int> =
        call(destination, MENU_PATH, "com.canonical.dbusmenu", "GetGroupProperties",
            listOf(Arg.Int32Array(ids), Arg.EmptyStringArray)) { reply, arena ->
            val entries = recurse(firstArg(reply, arena), arena)
            val found = mutableListOf<Int>()
            while (argType(entries) != DBusBindings.DBUS_TYPE_INVALID) {
                found += readInt(recurse(entries, arena), arena)
                bindings.handle("dbus_message_iter_next").invokeExact(entries) as Int
            }
            found
        }

    /** The `enabled` dbusmenu reports for menu item [id]. Fails when it is no boolean. */
    fun menuItemEnabled(destination: String, id: Int): Boolean =
        call(destination, MENU_PATH, "com.canonical.dbusmenu", "GetProperty",
            listOf(Arg.Int32(id), Arg.Str("enabled"))) { reply, arena ->
            val value = recurse(firstArg(reply, arena), arena)
            check(argType(value) == DBusBindings.DBUS_TYPE_BOOLEAN) { "enabled is no boolean" }
            readInt(value, arena) != 0
        }

    /** The `label` dbusmenu reports for menu item [id]. */
    fun menuItemLabel(destination: String, id: Int): String =
        call(destination, MENU_PATH, "com.canonical.dbusmenu", "GetProperty",
            listOf(Arg.Int32(id), Arg.Str("label"))) { reply, arena ->
            readString(recurse(firstArg(reply, arena), arena), arena)
        }

    /** Start receiving the dbusmenu signals tray items send, for [menuSignals]. */
    fun watchMenu() = Arena.ofConfined().use { arena ->
        val error = newError(arena)
        bindings.handle("dbus_bus_add_match").invokeExact(
            connection, arena.allocateUtf8("type='signal',interface='com.canonical.dbusmenu'"), error,
        ) as Unit
        check((bindings.handle("dbus_error_is_set").invokeExact(error) as Int) == 0) { "AddMatch failed: ${errorText(error)}" }
    }

    /**
     * The dbusmenu signals that arrive within [waitMs], in order. A
     * LayoutUpdated comes as "LayoutUpdated N", N being the menu it names.
     */
    fun menuSignals(waitMs: Long): List<String> {
        val members = mutableListOf<String>()
        val deadline = System.nanoTime() + waitMs * 1_000_000
        while (System.nanoTime() < deadline) {
            bindings.handle("dbus_connection_read_write").invokeExact(connection, 50) as Int
            while (true) {
                val msg = bindings.handle("dbus_connection_pop_message").invokeExact(connection) as MemorySegment
                if (msg.address() == 0L) break
                try {
                    val type = bindings.handle("dbus_message_get_type").invokeExact(msg) as Int
                    val iface = bindings.handle("dbus_message_get_interface").invokeExact(msg) as MemorySegment
                    val member = bindings.handle("dbus_message_get_member").invokeExact(msg) as MemorySegment
                    // The bus also sends this connection its own NameAcquired.
                    val fromMenu = iface.address() != 0L &&
                        iface.reinterpret(Long.MAX_VALUE).getString(0) == "com.canonical.dbusmenu"
                    if (type == DBusBindings.DBUS_MESSAGE_TYPE_SIGNAL && fromMenu && member.address() != 0L) {
                        val name = member.reinterpret(Long.MAX_VALUE).getString(0)
                        members += if (name != "LayoutUpdated") name else Arena.ofConfined().use { arena ->
                            val args = firstArg(msg, arena)
                            bindings.handle("dbus_message_iter_next").invokeExact(args) as Int  // skip revision
                            "$name ${readInt(args, arena)}"
                        }
                    }
                } finally {
                    bindings.handle("dbus_message_unref").invokeExact(msg) as Unit
                }
            }
        }
        return members
    }

    /** Number of top-level children in the root of a dbusmenu `GetLayout` reply. */
    fun menuRootChildCount(destination: String): Int = menuRevisionAndRootChildCount(destination).second

    /** The layout revision and the number of top-level children of one `GetLayout` reply. */
    fun menuRevisionAndRootChildCount(destination: String): Pair<Int, Int> =
        call(destination, MENU_PATH, "com.canonical.dbusmenu", "GetLayout",
            listOf(Arg.Int32(0), Arg.Int32(-1), Arg.EmptyStringArray)) { reply, arena ->
            val iter = firstArg(reply, arena)
            val revision = readInt(iter, arena)
            bindings.handle("dbus_message_iter_next").invokeExact(iter) as Int
            val root = recurse(iter, arena)
            bindings.handle("dbus_message_iter_next").invokeExact(root) as Int  // skip id
            bindings.handle("dbus_message_iter_next").invokeExact(root) as Int  // skip properties
            val children = recurse(root, arena)
            var count = 0
            while (argType(children) != DBusBindings.DBUS_TYPE_INVALID) {
                count++
                bindings.handle("dbus_message_iter_next").invokeExact(children) as Int
            }
            revision to count
        }

    /** Own [name] on this connection. False when someone else already holds it. */
    fun requestName(name: String): Boolean = Arena.ofConfined().use { arena ->
        val error = newError(arena)
        val result = bindings.handle("dbus_bus_request_name").invokeExact(
            connection, arena.allocateUtf8(name), DBusBindings.DBUS_NAME_FLAG_DO_NOT_QUEUE, error,
        ) as Int
        bindings.handle("dbus_error_free").invokeExact(error) as Unit
        result == DBusBindings.DBUS_REQUEST_NAME_REPLY_PRIMARY_OWNER
    }

    override fun close() {
        bindings.handle("dbus_connection_close").invokeExact(connection) as Unit
        bindings.handle("dbus_connection_unref").invokeExact(connection) as Unit
        bindings.arena.close()
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private fun append(arena: Arena, iter: MemorySegment, arg: Arg) {
        val appendBasic = bindings.handle("dbus_message_iter_append_basic")
        when (arg) {
            is Arg.Str -> {
                val ptr = arena.allocate(ValueLayout.ADDRESS)
                ptr.set(ValueLayout.ADDRESS, 0, arena.allocateUtf8(arg.value))
                appendBasic.invokeExact(iter, DBusBindings.DBUS_TYPE_STRING.toInt(), ptr) as Int
            }
            is Arg.Int32 -> appendBasic.invokeExact(iter, DBusBindings.DBUS_TYPE_INT32.toInt(), int(arena, arg.value)) as Int
            is Arg.UInt32 -> appendBasic.invokeExact(iter, DBusBindings.DBUS_TYPE_UINT32.toInt(), int(arena, arg.value)) as Int
            is Arg.VariantInt32 -> {
                val variant = arena.allocate(bindings.messageIterLayout)
                bindings.handle("dbus_message_iter_open_container").invokeExact(
                    iter, DBusBindings.DBUS_TYPE_VARIANT.toInt(), arena.allocateUtf8("i"), variant,
                ) as Int
                appendBasic.invokeExact(variant, DBusBindings.DBUS_TYPE_INT32.toInt(), int(arena, arg.value)) as Int
                bindings.handle("dbus_message_iter_close_container").invokeExact(iter, variant) as Int
            }
            Arg.EmptyStringArray -> {
                val array = arena.allocate(bindings.messageIterLayout)
                bindings.handle("dbus_message_iter_open_container").invokeExact(
                    iter, DBusBindings.DBUS_TYPE_ARRAY.toInt(), arena.allocateUtf8("s"), array,
                ) as Int
                bindings.handle("dbus_message_iter_close_container").invokeExact(iter, array) as Int
            }
            is Arg.Int32Array -> appendArray(arena, iter, "i", arg.values.map { Arg.Int32(it) })
            is Arg.Struct -> {
                val struct = arena.allocate(bindings.messageIterLayout)
                bindings.handle("dbus_message_iter_open_container").invokeExact(
                    iter, DBusBindings.DBUS_TYPE_STRUCT.toInt(), MemorySegment.NULL, struct,
                ) as Int
                for (field in arg.fields) append(arena, struct, field)
                bindings.handle("dbus_message_iter_close_container").invokeExact(iter, struct) as Int
            }
            is Arg.MenuClicks -> appendArray(arena, iter, "(isvu)", arg.ids.map { id ->
                Arg.Struct(listOf(Arg.Int32(id), Arg.Str("clicked"), Arg.VariantInt32(0), Arg.UInt32(0)))
            })
        }
    }

    private fun appendArray(arena: Arena, iter: MemorySegment, elementSignature: String, elements: List<Arg>) {
        val array = arena.allocate(bindings.messageIterLayout)
        bindings.handle("dbus_message_iter_open_container").invokeExact(
            iter, DBusBindings.DBUS_TYPE_ARRAY.toInt(), arena.allocateUtf8(elementSignature), array,
        ) as Int
        for (element in elements) append(arena, array, element)
        bindings.handle("dbus_message_iter_close_container").invokeExact(iter, array) as Int
    }

    private fun int(arena: Arena, value: Int): MemorySegment =
        arena.allocate(ValueLayout.JAVA_INT).also { it.set(ValueLayout.JAVA_INT, 0, value) }

    private fun firstArg(msg: MemorySegment, arena: Arena): MemorySegment {
        val iter = arena.allocate(bindings.messageIterLayout)
        check((bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int) != 0) { "empty reply" }
        return iter
    }

    private fun recurse(iter: MemorySegment, arena: Arena): MemorySegment {
        val sub = arena.allocate(bindings.messageIterLayout)
        bindings.handle("dbus_message_iter_recurse").invokeExact(iter, sub) as Unit
        return sub
    }

    private fun argType(iter: MemorySegment): Byte =
        (bindings.handle("dbus_message_iter_get_arg_type").invokeExact(iter) as Int).toByte()

    private fun readString(iter: MemorySegment, arena: Arena): String {
        val out = arena.allocate(ValueLayout.ADDRESS)
        bindings.handle("dbus_message_iter_get_basic").invokeExact(iter, out) as Unit
        return out.get(ValueLayout.ADDRESS, 0).reinterpret(Long.MAX_VALUE).getString(0)
    }

    private fun readInt(iter: MemorySegment, arena: Arena): Int {
        val out = arena.allocate(ValueLayout.JAVA_INT)
        bindings.handle("dbus_message_iter_get_basic").invokeExact(iter, out) as Unit
        return out.get(ValueLayout.JAVA_INT, 0)
    }

    private fun newError(arena: Arena): MemorySegment =
        arena.allocate(bindings.errorLayout).also { bindings.handle("dbus_error_init").invokeExact(it) as Unit }

    private fun errorText(error: MemorySegment): String {
        if ((bindings.handle("dbus_error_is_set").invokeExact(error) as Int) == 0) return "no error set"
        fun field(offset: Long): String {
            val ptr = error.get(ValueLayout.ADDRESS, offset)
            return if (ptr.address() == 0L) "" else ptr.reinterpret(Long.MAX_VALUE).getString(0)
        }
        val text = "${field(0)}: ${field(8)}"
        bindings.handle("dbus_error_free").invokeExact(error) as Unit
        return text
    }

    /**
     * A minimal StatusNotifierWatcher under [name]: owns it and records every
     * `RegisterStatusNotifierItem` argument in [registrations]. Close it to
     * drop the name, which a tray item sees as the watcher going away.
     *
     * [hosts] is how many tray hosts it claims to have. Null stands for a
     * watcher without the property, which answers the query with an error.
     * The first [refusals] registrations get an error too, as from a watcher
     * that owns its name before it is ready. They are still recorded.
     */
    class Watcher(
        private val name: String = WATCHER_NAME,
        @Volatile private var hosts: Int? = 1,
        private var refusals: Int = 0,
    ) : AutoCloseable {
        private val signals = LinkedBlockingQueue<String>()
        val registrations = LinkedBlockingQueue<String>()
        private val client = DBusTestClient()
        private val running = AtomicBoolean(true)
        private val loop: Thread

        init {
            // A watcher closed just before may not have lost the name yet:
            // the daemon handles its disconnect on its own schedule.
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!client.requestName(name)) {
                check(System.nanoTime() < deadline) { "$name is already owned on this bus" }
                Thread.sleep(20)
            }
            loop = thread(name = "test-sni-watcher", isDaemon = true) { serve() }
        }

        fun addHost() {
            hosts = (hosts ?: 0) + 1
            signals.add("StatusNotifierHostRegistered")
        }

        fun removeHost() {
            hosts = checkNotNull(hosts) - 1
            signals.add("StatusNotifierHostUnregistered")
        }

        /** Announce a host without having one. */
        fun announceHostOnly() {
            signals.add("StatusNotifierHostRegistered")
        }

        private fun emit(member: String) = Arena.ofConfined().use { arena ->
            val b = client.bindings
            val msg = b.handle("dbus_message_new_signal").invokeExact(
                arena.allocateUtf8("/StatusNotifierWatcher"), arena.allocateUtf8(name), arena.allocateUtf8(member),
            ) as MemorySegment
            b.handle("dbus_connection_send").invokeExact(client.connection, msg, arena.allocate(ValueLayout.JAVA_INT)) as Int
            b.handle("dbus_message_unref").invokeExact(msg) as Unit
        }

        /** The reply to `Properties.Get` of IsStatusNotifierHostRegistered. */
        private fun hostReply(call: MemorySegment, arena: Arena): MemorySegment {
            val b = client.bindings
            val count = hosts ?: return b.handle("dbus_message_new_error").invokeExact(
                call, arena.allocateUtf8("org.freedesktop.DBus.Error.UnknownProperty"), arena.allocateUtf8("no such property"),
            ) as MemorySegment
            val reply = b.handle("dbus_message_new_method_return").invokeExact(call) as MemorySegment
            val iter = arena.allocate(b.messageIterLayout)
            b.handle("dbus_message_iter_init_append").invokeExact(reply, iter) as Unit
            val variant = arena.allocate(b.messageIterLayout)
            b.handle("dbus_message_iter_open_container").invokeExact(
                iter, DBusBindings.DBUS_TYPE_VARIANT.toInt(), arena.allocateUtf8("b"), variant,
            ) as Int
            b.handle("dbus_message_iter_append_basic").invokeExact(
                variant, DBusBindings.DBUS_TYPE_BOOLEAN.toInt(), client.int(arena, if (count > 0) 1 else 0),
            ) as Int
            b.handle("dbus_message_iter_close_container").invokeExact(iter, variant) as Int
            return reply
        }

        private fun serve() {
            val b = client.bindings
            while (running.get()) {
                while (true) emit(signals.poll() ?: break)
                b.handle("dbus_connection_read_write").invokeExact(client.connection, 50) as Int
                while (true) {
                    val msg = b.handle("dbus_connection_pop_message").invokeExact(client.connection) as MemorySegment
                    if (msg.address() == 0L) break
                    try {
                        handle(msg)
                    } finally {
                        b.handle("dbus_message_unref").invokeExact(msg) as Unit
                    }
                }
            }
        }

        private fun handle(msg: MemorySegment) {
            val b = client.bindings
            val type = b.handle("dbus_message_get_type").invokeExact(msg) as Int
            if (type != DBusBindings.DBUS_MESSAGE_TYPE_METHOD_CALL) return
            val memberPtr = b.handle("dbus_message_get_member").invokeExact(msg) as MemorySegment
            val member = if (memberPtr.address() == 0L) "" else memberPtr.reinterpret(Long.MAX_VALUE).getString(0)
            Arena.ofConfined().use { arena ->
                if (member == "RegisterStatusNotifierItem") {
                    registrations.add(client.readString(client.firstArg(msg, arena), arena))
                }
                val reply = when {
                    member == "Get" -> hostReply(msg, arena)
                    member == "RegisterStatusNotifierItem" && refusals-- > 0 -> b.handle("dbus_message_new_error").invokeExact(
                        msg, arena.allocateUtf8("org.freedesktop.DBus.Error.UnknownObject"), arena.allocateUtf8("not ready"),
                    ) as MemorySegment
                    else -> b.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment
                }
                b.handle("dbus_connection_send").invokeExact(
                    client.connection, reply, arena.allocate(ValueLayout.JAVA_INT),
                ) as Int
                b.handle("dbus_connection_flush").invokeExact(client.connection) as Unit
                b.handle("dbus_message_unref").invokeExact(reply) as Unit
            }
        }

        override fun close() {
            running.set(false)
            loop.join(2_000)
            client.close()
        }
    }

    companion object {
        const val ITEM_PATH = "/StatusNotifierItem"
        const val MENU_PATH = "/MenuBar"
        const val ITEM_IFACE = "org.kde.StatusNotifierItem"
        const val WATCHER_NAME = "org.kde.StatusNotifierWatcher"
        const val FDO_WATCHER_NAME = "org.freedesktop.StatusNotifierWatcher"

        /** One `IconPixmap` pixel: ARGB32 in network byte order, so A, R, G, B. */
        private val ARGB_NETWORK_ORDER: ValueLayout.OfInt = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
        private const val CALL_TIMEOUT_MS = 2_000
    }
}
