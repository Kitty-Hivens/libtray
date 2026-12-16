package dev.hivens.libtray.linux

import dev.hivens.libtray.EventDispatcher
import dev.hivens.libtray.IconScaling
import dev.hivens.libtray.Tray
import dev.hivens.libtray.TrayBuilder
import dev.hivens.libtray.TrayEvent
import dev.hivens.libtray.TrayEventListener
import dev.hivens.libtray.TrayMenu
import dev.hivens.libtray.TrayMenuItem
import dev.hivens.libtray.TraySubscription
import dev.hivens.libtray.joinPastInterrupt
import dev.hivens.libtray.scrolled
import dev.hivens.libtray.snapshot
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Linux tray backend — `org.kde.StatusNotifierItem` over D-Bus session
 * bus, registered with `org.kde.StatusNotifierWatcher`, or with
 * `org.freedesktop.StatusNotifierWatcher` where only that one is owned. Pure libdbus via
 * Project Panama (see [DBusBindings]); no GTK / GLib / libayatana
 * transitive dependencies.
 *
 * Wire-level dance, in order:
 *   1. Connect to the session bus on a private connection
 *      (`dbus_bus_get_private`) -- we run our own pop_message loop, so a
 *      shared connection's single queue would let another libdbus user in
 *      the process steal our incoming property queries.
 *   2. Request our own well-known name. By default this is
 *      `org.kde.StatusNotifierItem-PID-N` (PID + a per-process counter for
 *      the rare multi-tray case); callers can supply a Flatpak-compatible
 *      name via [TrayBuilder.linuxBusName].
 *   3. The desktop's tray host (KDE plasmashell, GNOME's SNI extension,
 *      waybar on Hyprland, etc.) listens on
 *      `org.kde.StatusNotifierWatcher.RegisterStatusNotifierItem` —
 *      we call it with our well-known name.
 *   4. The host then queries our `/StatusNotifierItem` object's
 *      properties via `org.freedesktop.DBus.Properties.Get` and
 *      `GetAll` and renders the icon. Property responses are the bulk
 *      of [dispatchOne] below.
 *   5. User clicks: host invokes `Activate` / `SecondaryActivate` /
 *      `ContextMenu` / `Scroll` on us. We fire the matching
 *      [TrayEvent] to subscribers.
 *   6. State change: we emit `NewIcon` / `NewToolTip` / `NewStatus`
 *      signals so the host re-fetches.
 *
 * Polling-loop dispatch (thread `libtray-sni-PID`): no Panama upcall
 * stubs needed; libdbus messages are pulled with
 * `dbus_connection_pop_message` and dispatched on our thread. Trade-
 * off vs `dbus_connection_register_object_path` (would need
 * `Linker.upcallStub` to give libdbus a callable C function pointer
 * — significantly more complex).
 *
 * That one thread owns the connection outright: each iteration sends
 * whatever the public API and the previous iteration's replies left in
 * [outgoing], then polls the socket, then dispatches what arrived. No
 * other thread touches the connection: setters only build messages, under
 * [nativeLock], and leave them in [outgoing]. That is what keeps reply
 * latency at the bare bus round-trip. See [outgoing] for why a second
 * sender thread cannot.
 *
 * Menu: the full DBusMenu (`com.canonical.dbusmenu`) protocol is served
 * from `/MenuBar`, so the desktop's own menu UI renders the [TrayMenu] —
 * see [handleMenuGetLayout] and [DBusMenuLayout] for the int-id mapping.
 * The `Menu` property always advertises `/MenuBar`, even with no menu
 * set. Right-click additionally fires [TrayEvent.MenuRequested] for hosts
 * that want to know; it is informational, the host has already opened the
 * menu by then.
 */
internal class SniTrayImpl internal constructor(
    private val bindings: DBusBindings,
    private val connection: MemorySegment,
    private val itemId: String,
    initial: TrayBuilder,
    initialHost: Boolean = false,
    registrationRefused: Boolean = false,
) : Tray {

    private val log = LoggerFactory.getLogger("libtray.SniTray")

    /**
     * SNI `Id` property — must be a stable, application-wide slug per spec
     * ("name that should be unique for this application and consistent
     * between sessions"). KDE Plasma surfaces this in tooltips when it
     * doesn't recognise the app, so leaking the auto-generated bus name
     * (`org.kde.StatusNotifierItem-PID-N`) here produces visually broken
     * tooltips of the form `<bus-name> • <Title> — <ToolTip.body>`.
     * Derive a slug from the human title instead.
     */
    private val appId: String = slugifyForSni(initial.title)

    /**
     * SNI `Title` property base — used when no [setTooltip] override has
     * been pushed yet. After the first setTooltip call, the override
     * wins. We never *compose* (e.g. "$appTitle — $tooltip"): hosts that
     * also resolve a `.desktop` Name from [appId] would render that
     * resolved name AND our composed Title, producing visible
     * duplication ("App — App — status"). Single string, fully
     * caller-controlled, no host can double-up.
     */
    private val appTitle: String = initial.title

    /** Returns the Title currently shown to hosts: tooltip override if any, else appTitle. */
    private fun currentTitle(): String = tooltip.ifBlank { appTitle }

    /** See [dev.hivens.libtray.TrayBuilder.maxIconSize]; null disables scaling. */
    private val maxIconSize: Int? = initial.maxIconSize

    /** See [dev.hivens.libtray.TrayBuilder.subsampleOversizedIcons]. */
    private val subsampleOversized: Boolean = initial.subsampleOversizedIcons

    @Volatile private var iconPixmap: List<Pixmap> =
        IconScaling.fit(initial.iconBytes, maxIconSize, log, subsampleOversized)?.let(::pngToPixmaps).orEmpty().ifEmpty {
            log.warn("The initial tray icon ({} bytes) could not be used, the tray has none", initial.iconBytes.size)
            emptyList()
        }
    @Volatile private var tooltip: String = initial.tooltip ?: ""
    private val menuIds = AtomicInteger(0)
    @Volatile private var menuLayout: DBusMenuLayout =
        DBusMenuLayout(initial.menu?.snapshot()?.takeIf(::fitsOneMessage), menuIds)

    /**
     * One setMenu at a time, since each layout is built from the one before
     * it. The I/O thread also holds it while it builds and queues a
     * GetLayout, GetGroupProperties or GetProperty reply, so a reply and the
     * signal of a concurrent setMenu reach [outgoing] in the order the
     * layouts changed, and a reply never pairs one layout with another one's
     * revision. Never taken while [nativeLock] is held.
     */
    private val menuLock = Any()
    private val layoutRevision = AtomicInteger(0)
    private val open = AtomicBoolean(true)

    /** The watcher's last word on whether a tray host is registered. Written by the I/O thread. */
    @Volatile private var hostRegistered: Boolean = initialHost

    /** Serial of the [queryHost] call still unanswered, or 0. I/O thread only. */
    private var hostQuerySerial = 0

    /** Index in [WATCHER_NAMES] of the watcher that call went to. I/O thread only. */
    private var hostQueryWatcher = 0

    /** Serial of the [register] call still unanswered, or 0. I/O thread only. */
    private var registrationSerial = 0

    /** Index in [WATCHER_NAMES] of the watcher that call went to. I/O thread only. */
    private var registrationWatcher = 0

    /** How often the current watcher has refused the item. I/O thread only. */
    private var registrationRefusals = 0

    /** [System.nanoTime] at which to register again, or null. I/O thread only. */
    private var registrationDueAt: Long? = null

    /** I/O thread only. */
    private val scroll = HostScroll()

    private val events = EventDispatcher("libtray-events-${ProcessHandle.current().pid()}")

    /** The single D-Bus I/O thread — sends [outgoing], polls, dispatches. */
    private val ioThread = Thread({ dispatchLoop() }, "libtray-sni-${ProcessHandle.current().pid()}").apply {
        isDaemon = true
    }

    /**
     * Outgoing D-Bus messages awaiting send. Public API methods (setTooltip,
     * setMenu, setIcon) and the replies built in [dispatchOne] enqueue here
     * and return immediately; the I/O thread picks each one up at the top of
     * its next iteration and hands it to `dbus_connection_send`.
     *
     * Three problems shaped this, in order.
     *
     * First, every public call did send + flush + unref synchronously on the
     * caller thread. `dbus_connection_flush` blocks until the message
     * actually leaves on the wire, which on a busy session bus can take up
     * to several hundred ms per call. UI consumers (Compose Desktop, Swing)
     * call this from the EDT — so during a state-change burst (e.g. a
     * "launch starting" tray-status update emits two signals back to back)
     * the EDT could stall for 1-2 s, producing a fully-frozen application
     * window. Captured in the field as `AWT-EventQueue-0` `RUNNABLE
     * inNative=true` deep in `DowncallStub.invoke` -> `sendAndUnref`.
     *
     * Second, the queue's first form drained on a *separate* sender thread,
     * which traded the freeze for host-visible latency. libdbus serialises
     * all socket work behind a per-connection io-path lock, and
     * `dbus_connection_read_write` holds that lock for the entire duration
     * of its blocking poll — with no way to interrupt it early. A flush
     * issued from any other thread therefore waited out the poll, so every
     * reply to the tray host was delayed by up to the poll timeout: a
     * right-click costs the host an AboutToShow plus a GetLayout, which
     * meant roughly two seconds before the menu appeared. Draining from the
     * polling thread itself, between iterations, removes the contention
     * rather than shortening the wait.
     *
     * Third, that drain flushed after every send, and `dbus_connection_flush`
     * blocks until the socket has taken the whole message. Against a bus
     * daemon that stopped reading, the socket buffer fills and the flush
     * never returns, so close() could not join this thread and had to leak
     * the connection. Nothing flushes now: `dbus_connection_send` only
     * appends to libdbus's own outgoing queue, and the
     * `dbus_connection_read_write` at the end of the same iteration writes
     * whatever the socket accepts before it waits, never longer than
     * [POLL_TIMEOUT_MS].
     *
     * Unbounded by design. The realistic upper bound on queue depth is
     * tens of messages (setMenu fans out into a single LayoutUpdated;
     * setTooltip fans out into two; setIcon into one). While the bus is not
     * reading, the backlog waits in libdbus's queue rather than holding up
     * this thread.
     */
    // internal (not private) so the I/O-thread tests can enqueue
    // recognizable segments directly and assert drain / ordering without
    // a live session bus. See SniTrayImplOutgoingTest.
    internal val outgoing = LinkedBlockingQueue<MemorySegment>()

    /**
     * Held by a setter's libdbus calls and by close() while it frees the
     * connection and the arena, so a setter never builds a message on bindings
     * that are going away, and a message it built is always handed on or freed.
     */
    private val nativeLock = Any()

    // Last, so the I/O thread never sees a field that is not yet initialised.
    init {
        if (registrationRefused) retryRegistration("the first attempt")
        ioThread.start()
    }

    override val isOpen: Boolean get() = open.get()

    override val hasHost: Boolean get() = open.get() && hostRegistered

    override fun setTooltip(text: String): Boolean {
        if (!open.get()) return false
        tooltip = text
        // Both signals: Title is what most hosts read for the hover label
        // (since ToolTip is left empty deliberately — see comment on the
        // "ToolTip" property branch below for the why), so NewTitle has to
        // fire when tooltip text changes. NewToolTip is kept for hosts
        // that strictly key on the ToolTip-changed signal.
        return signalling("setTooltip") {
            emitSignal("NewTitle")
            emitSignal("NewToolTip")
        }
    }

    override fun setIcon(iconBytes: ByteArray): Boolean {
        if (!open.get()) return false
        if (iconBytes.isEmpty()) {
            log.warn("setIcon got no bytes, keeping the current icon")
            return false
        }
        // Null when the icon is past the pixel budget, which fit has already logged.
        val fitted = IconScaling.fit(iconBytes, maxIconSize, log, subsampleOversized) ?: return false
        val pixmaps = pngToPixmaps(fitted)
        if (pixmaps.isEmpty()) {
            log.warn("Could not decode the new tray icon ({} bytes), keeping the current one", iconBytes.size)
            return false
        }
        iconPixmap = pixmaps
        return signalling("setIcon") { emitSignal("NewIcon") }
    }

    override fun setMenu(menu: TrayMenu?): Boolean {
        if (!open.get()) return false
        val snapshot = if (menu == null) null else menu.snapshot() ?: run {
            log.warn("setMenu got a menu with a list emptied after it was built, keeping the current menu")
            return false
        }
        if (snapshot != null && !fitsOneMessage(snapshot)) return false
        synchronized(menuLock) {
            val previous = menuLayout
            val next = DBusMenuLayout(snapshot, menuIds, previous)
            menuLayout = next
            // Hosts keep the items that stayed and take their new labels and
            // flags from the first signal, as a layout update alone does not
            // make every host read them again. Menus whose items are the same
            // get no layout update, which leaves an open submenu open.
            val (updated, removed) = next.propertyChangesSince(previous)
            val menus = next.menusChangedSince(previous)
            if (updated.isEmpty() && menus.isEmpty()) return true
            if (menus.isNotEmpty()) layoutRevision.incrementAndGet()
            return signalling("setMenu") {
                if (updated.isNotEmpty()) emitItemsPropertiesUpdated(updated, removed)
                for (id in menus) emitLayoutUpdated(id)
            }
        }
    }

    /**
     * Whether a GetLayout reply for [menu] stays within the nesting libdbus
     * allows. Past it, the bus daemon disconnects the item at the host's
     * first GetLayout, and the tray is gone while [isOpen] stays true.
     */
    private fun fitsOneMessage(menu: TrayMenu): Boolean {
        val depth = submenuDepth(menu.items)
        if (depth <= MAX_SUBMENU_DEPTH) return true
        log.warn("Menu is {} submenus deep, past the {} one D-Bus message can carry, so it is not used", depth, MAX_SUBMENU_DEPTH)
        return false
    }

    /** The libdbus half of a setter. False once the tray is closed. */
    private inline fun signalling(what: String, emit: () -> Unit): Boolean = synchronized(nativeLock) {
        if (!open.get()) return false
        try {
            emit()
            true
        } catch (t: Throwable) {
            log.warn("{} could not signal the tray host", what, t)
            false
        }
    }

    override fun onEvent(listener: TrayEventListener): TraySubscription = events.subscribe(listener)

    override fun onEvent(executor: Executor, listener: TrayEventListener): TraySubscription =
        events.subscribe(listener, executor)

    override fun close() {
        if (!open.compareAndSet(true, false)) return
        events.close()
        // dispatchLoop checks open.get() and exits within its next poll
        // (~POLL_TIMEOUT_MS). Don't hard-interrupt — that could leave the
        // connection in a weird half-closed state with the watcher still
        // expecting our service, and could abandon a half-built outgoing
        // message mid-FFM call.
        ioThread.joinPastInterrupt(JOIN_TIMEOUT_MS)
        // Everything below frees memory the I/O thread may still be reading.
        // Every blocking call it makes is bounded below the join budget, so
        // this is a backstop: if it did not stop in time anyway, unreffing
        // the connection out from under a live `dbus_*` call is a segfault
        // inside libdbus. Leaking one connection at shutdown is the better
        // trade, so bail out and say why.
        if (ioThread.isAlive) {
            log.warn(
                "libtray-sni did not stop within {} ms; leaving the D-Bus connection open rather " +
                    "than freeing memory it is still using. The icon is gone either way.",
                JOIN_TIMEOUT_MS,
            )
            return
        }
        synchronized(nativeLock) {
            // Final drain, a backstop: sendAndUnref already frees what a setter
            // queues after the I/O thread's last drain, so this normally finds
            // nothing. Anything it does find would otherwise leak.
            val unref = bindings.handle("dbus_message_unref")
            while (true) {
                val leftover = outgoing.poll() ?: break
                runCatching { unref.invokeExact(leftover) as Unit }
            }
            // Private connection: close (detach from the bus, release the socket)
            // before the final unref. A shared dbus_bus_get connection must never
            // be closed, but this backend owns a private one.
            runCatching { bindings.handle("dbus_connection_close").invokeExact(connection) as Unit }
                .onFailure { log.warn("dbus_connection_close threw on shutdown", it) }
            try {
                bindings.handle("dbus_connection_unref").invokeExact(connection) as Unit
            } catch (t: Throwable) {
                log.warn("dbus_connection_unref threw on shutdown", t)
            }
            // Release the shared arena (library lookup + every downcall handle).
            // Safe now that the I/O thread is provably gone. The SNI backend uses
            // no upcall stubs, so unlike Win32 and macOS there is no separate
            // long-lived arena that must outlive close().
            runCatching { bindings.arena.close() }
        }
    }

    // ── D-Bus I/O loop ───────────────────────────────────────────────────

    /**
     * The whole D-Bus I/O loop, on one thread. Order within an iteration
     * matters: [drainOutgoing] runs *first*, so a reply that [dispatchOne]
     * queued at the end of the previous iteration is in libdbus's queue
     * when `dbus_connection_read_write` runs, and that call writes it
     * before it waits for input. Reply latency is then the bus round-trip,
     * not the poll interval.
     *
     * No call here blocks for longer than [POLL_TIMEOUT_MS]: calls to the
     * watcher are answered through this loop like everything else. A bus
     * that stops reading leaves messages queued in libdbus instead of this
     * thread stuck in a write, so close() can always join it. Consumer
     * listeners never run here: [fire] hands events to [EventDispatcher].
     */
    private fun dispatchLoop() {
        val popMessage = bindings.handle("dbus_connection_pop_message")
        val readWrite  = bindings.handle("dbus_connection_read_write")
        val send       = bindings.handle("dbus_connection_send")
        val unref      = bindings.handle("dbus_message_unref")
        while (open.get()) {
            try {
                drainOutgoing(send, unref)
                registerIfDue()
                val live = readWrite.invokeExact(connection, POLL_TIMEOUT_MS) as Int
                if (live == 0) {
                    // FALSE == the connection disconnected (session bus gone).
                    // With exit_on_disconnect off it no longer _exit()s us, but
                    // read_write now returns immediately -- sleep so a dead bus
                    // doesn't pin a core. Nothing to recover until a fresh launch.
                    setHost(false)
                    Thread.sleep(1_000)
                    continue
                }
                while (open.get()) {
                    val msg = popMessage.invokeExact(connection) as MemorySegment
                    if (msg.address() == 0L) break
                    try {
                        dispatchOne(msg)
                    } catch (t: Throwable) {
                        log.warn("Message dispatch threw, dropping message", t)
                    } finally {
                        runCatching { unref.invokeExact(msg) as Unit }
                    }
                }
            } catch (t: Throwable) {
                // A broken bus repeats this twice a second, so the stack is debug only.
                log.warn("D-Bus I/O iteration threw: {}", t.toString())
                log.debug("D-Bus I/O iteration threw", t)
                // Sleep briefly so a permanently-broken bus doesn't
                // burn CPU at 100% logging.
                Thread.sleep(500)
            }
        }
        // Final drain: anything queued between the last drain and the
        // open=false transition. We unref without sending so libdbus's
        // outgoing queue doesn't hold our refs past connection_unref —
        // the host was already told we're going away, so racing one last
        // NewTitle out the door has no value.
        while (true) {
            val msg = outgoing.poll() ?: break
            runCatching { unref.invokeExact(msg) as Unit }
        }
    }

    /**
     * Hand every queued message to libdbus and drop our reference. Runs on
     * the I/O thread, and `dbus_connection_send` only queues, so this never
     * waits on the socket. The write itself happens in the
     * `dbus_connection_read_write` that follows (see [outgoing]).
     *
     * Stops as soon as [open] flips so a concurrent [close] doesn't have to
     * wait out a long queue; whatever is left is unrefed unsent by the
     * final drain in [dispatchLoop].
     */
    private fun drainOutgoing(send: MethodHandle, unref: MethodHandle) {
        while (open.get()) {
            val msg = outgoing.poll() ?: break
            try {
                Arena.ofConfined().use { call ->
                    val serial = call.allocate(ValueLayout.JAVA_INT)
                    send.invokeExact(connection, msg, serial) as Int
                }
            } catch (t: Throwable) {
                log.warn("send failed, dropping message", t)
            } finally {
                runCatching { unref.invokeExact(msg) as Unit }
            }
        }
    }

    private fun dispatchOne(msg: MemorySegment) {
        val type   = bindings.handle("dbus_message_get_type").invokeExact(msg) as Int
        // Replies carry no member. They answer this loop's own calls to the watcher.
        if (type == DBusBindings.DBUS_MESSAGE_TYPE_METHOD_RETURN || type == DBusBindings.DBUS_MESSAGE_TYPE_ERROR) {
            handleReply(msg, type)
            return
        }
        val member = readMessageString(bindings.handle("dbus_message_get_member"),    msg) ?: return
        val path   = readMessageString(bindings.handle("dbus_message_get_path"),      msg) ?: ""
        val iface  = readMessageString(bindings.handle("dbus_message_get_interface"), msg) ?: run {
            // Only a method call can leave the interface out. Every member here
            // is looked up by interface, so it gets an error rather than no reply.
            if (type == DBusBindings.DBUS_MESSAGE_TYPE_METHOD_CALL) {
                replyError(msg, "org.freedesktop.DBus.Error.UnknownMethod", "No interface given for $member")
            }
            return
        }

        // Bus signals first. NameOwnerChanged tells us the StatusNotifierWatcher
        // restarted (issue #10). Only the bus daemon's own counts: any client can
        // address a signal to us past the match rule.
        if (type == DBusBindings.DBUS_MESSAGE_TYPE_SIGNAL) {
            if (iface == "org.freedesktop.DBus" && member == "NameOwnerChanged" && isFromBus(msg)) {
                handleNameOwnerChanged(msg)
            } else if (iface in WATCHER_NAMES && member in HOST_SIGNALS) {
                // The signal is one host's, so the watcher is asked what is
                // left. That also makes a forged one harmless.
                if (member == HOST_REGISTERED) scroll.reset()
                queryHost()
            }
            return
        }

        // Everything below is a method call we answer.
        if (type != DBusBindings.DBUS_MESSAGE_TYPE_METHOD_CALL) return

        when (iface) {
            "org.freedesktop.DBus.Properties" -> when {
                // Only the two objects this item serves have properties to ask about.
                path != "/StatusNotifierItem" && path != "/MenuBar" ->
                    replyError(msg, "org.freedesktop.DBus.Error.UnknownObject", "No object at $path")
                member == "Get"    -> handlePropertiesGet(msg)
                member == "GetAll" -> handlePropertiesGetAll(msg)
                else               -> replyUnknownMethod(msg, iface, member)
            }
            "org.kde.StatusNotifierItem" -> {
                // SNI methods exist only on /StatusNotifierItem; a call routed
                // to another object path is not ours to honour.
                if (path != "/StatusNotifierItem") {
                    replyUnknownMethod(msg, iface, member)
                    return
                }
                when (member) {
                    "Activate"          -> { fire(TrayEvent.Activated);       replyEmpty(msg) }
                    "SecondaryActivate" -> { fire(TrayEvent.MiddleActivated); replyEmpty(msg) }
                    "ContextMenu"       -> { fire(TrayEvent.MenuRequested);   replyEmpty(msg) }
                    "Scroll"            -> handleScroll(msg)
                    else                -> replyUnknownMethod(msg, iface, member)
                }
            }
            "org.freedesktop.DBus.Introspectable" -> when (member) {
                "Introspect" -> handleIntrospect(msg, path)
                else         -> replyUnknownMethod(msg, iface, member)
            }
            "com.canonical.dbusmenu" -> {
                if (path != "/MenuBar") {
                    replyUnknownMethod(msg, iface, member)
                    return
                }
                when (member) {
                    "GetLayout"          -> handleMenuGetLayout(msg)
                    "GetGroupProperties" -> handleMenuGetGroupProperties(msg)
                    "GetProperty"        -> handleMenuGetProperty(msg)
                    "Event"              -> handleMenuEvent(msg)
                    "EventGroup"         -> handleMenuEventGroup(msg)
                    "AboutToShow"        -> handleMenuAboutToShow(msg)
                    "AboutToShowGroup"   -> handleMenuAboutToShowGroup(msg)
                    else                 -> replyUnknownMethod(msg, iface, member)
                }
            }
            else -> replyUnknownMethod(msg, iface, member)
        }
    }

    /** Whether [msg] was sent by the bus daemon, the only sender of a genuine NameOwnerChanged. */
    private fun isFromBus(msg: MemorySegment): Boolean =
        readMessageString(bindings.handle("dbus_message_get_sender"), msg) == "org.freedesktop.DBus"

    /**
     * Re-register the item when a StatusNotifierWatcher (re)appears. A fresh
     * watcher process starts with an empty registry, so without this the icon
     * vanishes on a tray-host restart and never returns (issue #10). Also
     * covers cold start: an item created before any watcher registers the
     * moment one shows up.
     */
    private fun handleNameOwnerChanged(msg: MemorySegment) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(bindings.messageIterLayout)
            if ((bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int) == 0) return
            val name = readBasicString(call, iter) ?: return
            if (name != WATCHER_NAME_KDE && name != WATCHER_NAME_FDO) return
            bindings.handle("dbus_message_iter_next").invokeExact(iter) as Int  // skip old_owner
            bindings.handle("dbus_message_iter_next").invokeExact(iter) as Int  // to new_owner
            val newOwner = readBasicString(call, iter) ?: ""
            if (newOwner.isNotEmpty()) {
                log.info("StatusNotifierWatcher gained a new owner ({}); re-registering {}", name, itemId)
                registrationRefusals = 0
                register()
                scroll.reset()
            }
            queryHost()
        }
    }

    /**
     * Announce the item to the watcher, the first of [WATCHER_NAMES] somebody
     * owns. Like [queryHost] this does not wait, and the outcome arrives in
     * [handleRegistrationReply]. I/O thread only.
     */
    private fun register(watcher: Int = 0) {
        registrationDueAt = null
        registrationWatcher = watcher
        registrationSerial = Arena.ofConfined().use { call ->
            sendCall(newRegistration(bindings, WATCHER_NAMES[watcher], itemId, call), call)
        }
    }

    private fun registerIfDue() {
        val due = registrationDueAt ?: return
        if (System.nanoTime() - due >= 0) register()
    }

    /**
     * A watcher that is still starting can own its name before it answers on
     * it. It gets a few more tries, further and further apart. One nobody owns
     * needs none, since its arrival is a NameOwnerChanged.
     */
    private fun retryRegistration(error: String) {
        if (registrationRefusals >= MAX_REGISTRATION_RETRIES) {
            log.warn("StatusNotifierWatcher keeps refusing {} ({}), the icon may not appear", itemId, error)
            return
        }
        val delayMs = REGISTRATION_RETRY_MS shl registrationRefusals
        registrationRefusals++
        registrationDueAt = System.nanoTime() + delayMs * 1_000_000
        log.info("StatusNotifierWatcher refused {} ({}), trying again in {} ms", itemId, error, delayMs)
    }

    private fun handleRegistrationReply(error: String?) {
        when {
            error == null -> registrationRefusals = 0
            error !in NO_OWNER_ERRORS -> retryRegistration(error)
            registrationWatcher + 1 < WATCHER_NAMES.size -> register(registrationWatcher + 1)
        }
    }

    /** Queue [msg], a method call this frees, and return the serial its reply will carry, or 0. I/O thread only. */
    private fun sendCall(msg: MemorySegment?, call: Arena): Int {
        if (msg == null) return 0
        val serial = call.allocate(ValueLayout.JAVA_INT)
        val sent = try {
            bindings.handle("dbus_connection_send").invokeExact(connection, msg, serial) as Int
        } finally {
            bindings.handle("dbus_message_unref").invokeExact(msg) as Unit
        }
        return if (sent == 0) 0 else serial.get(ValueLayout.JAVA_INT, 0)
    }

    private fun handleReply(msg: MemorySegment, type: Int) {
        val serial = bindings.handle("dbus_message_get_reply_serial").invokeExact(msg) as Int
        if (serial == 0) return
        val error = if (type == DBusBindings.DBUS_MESSAGE_TYPE_ERROR) {
            readMessageString(bindings.handle("dbus_message_get_error_name"), msg) ?: ""
        } else null
        when (serial) {
            registrationSerial -> {
                registrationSerial = 0
                handleRegistrationReply(error)
            }
            hostQuerySerial -> {
                hostQuerySerial = 0
                handleHostReply(msg, error)
            }
        }
    }

    /**
     * Ask the watcher whether a tray host is registered. The answer arrives in
     * [handleHostReply] through the dispatch loop, so a watcher that hangs
     * holds up neither this thread nor close(). A newer query replaces an
     * unanswered one. I/O thread only.
     */
    private fun queryHost(watcher: Int = 0) {
        hostQueryWatcher = watcher
        hostQuerySerial = Arena.ofConfined().use { call ->
            sendCall(newHostQuery(bindings, WATCHER_NAMES[watcher], call), call)
        }
    }

    private fun handleHostReply(msg: MemorySegment, error: String?) {
        when {
            error == null -> setHost(Arena.ofConfined().use { call -> readHostReply(bindings, msg, call) })
            error in NO_OWNER_ERRORS && hostQueryWatcher + 1 < WATCHER_NAMES.size -> queryHost(hostQueryWatcher + 1)
            else -> setHost(error !in NO_WATCHER_ERRORS)
        }
    }

    private fun setHost(registered: Boolean) {
        if (hostRegistered == registered) return
        hostRegistered = registered
        log.info("Tray host {}", if (registered) "registered" else "gone")
        fire(TrayEvent.HostChanged(registered))
    }

    /** Scroll(delta: i, orientation: s). See [HostScroll] for what hosts put in delta. */
    private fun handleScroll(msg: MemorySegment) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int
            val delta = readInt(call, iter) ?: return replyInvalidArgs(msg, "Scroll takes (is)")
            bindings.handle("dbus_message_iter_next").invokeExact(iter) as Int
            val orientation = readBasicString(call, iter) ?: return replyInvalidArgs(msg, "Scroll takes (is)")
            val horizontal = orientation.equals("horizontal", ignoreCase = true)
            val steps = scroll.steps(delta, horizontal)
            if (steps != 0) fire(scrolled(steps, horizontal))
            replyEmpty(msg)
        }
    }

    /**
     * Send a D-Bus error reply (UnknownMethod / UnknownInterface / ...) in
     * answer to a method call. Skipped when the caller set NO_REPLY_EXPECTED.
     */
    private fun replyError(msg: MemorySegment, errorName: String, errorMessage: String) {
        if ((bindings.handle("dbus_message_get_no_reply").invokeExact(msg) as Int) != 0) return
        Arena.ofConfined().use { call ->
            val nameSeg = call.allocateUtf8(errorName)
            val msgSeg  = call.allocateUtf8(errorMessage)
            val reply = bindings.handle("dbus_message_new_error").invokeExact(msg, nameSeg, msgSeg) as MemorySegment
            if (reply.address() == 0L) return
            sendAndUnref(reply)
        }
    }

    /**
     * Answer an unhandled method call with UnknownMethod. Leaving a method
     * call unanswered blocks the caller to its own timeout (~25 s) -- some
     * hosts probe objects before subscribing and would stall on startup.
     */
    private fun replyUnknownMethod(msg: MemorySegment, iface: String, member: String) {
        log.debug("Unhandled method {}.{} -- replying UnknownMethod", iface, member)
        replyError(msg, "org.freedesktop.DBus.Error.UnknownMethod", "No such method $iface.$member")
    }

    private fun replyInvalidArgs(msg: MemorySegment, why: String) =
        replyError(msg, "org.freedesktop.DBus.Error.InvalidArgs", why)

    private fun fire(event: TrayEvent) = events.fire(event)

    // ── Properties dispatch ──────────────────────────────────────────────

    private fun handlePropertiesGet(msg: MemorySegment) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(bindings.messageIterLayout)
            (bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int)
            val ifaceName = readBasicString(call, iter) ?: return replyInvalidArgs(msg, "Get takes (ss)")
            (bindings.handle("dbus_message_iter_next").invokeExact(iter) as Int)
            val propName  = readBasicString(call, iter) ?: return replyInvalidArgs(msg, "Get takes (ss)")

            val properties = PROPERTIES[ifaceName] ?: return replyError(
                msg, "org.freedesktop.DBus.Error.UnknownInterface", "No properties for interface $ifaceName",
            )
            if (propName !in properties) {
                replyError(msg, "org.freedesktop.DBus.Error.UnknownProperty", "No property $propName")
                return
            }
            val reply = (bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment)
            val replyIter = call.allocate(bindings.messageIterLayout)
            (bindings.handle("dbus_message_iter_init_append").invokeExact(reply, replyIter) as Unit)
            appendVariantForProperty(call, replyIter, ifaceName, propName)
            sendAndUnref(reply)
        }
    }

    private fun handlePropertiesGetAll(msg: MemorySegment) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(bindings.messageIterLayout)
            (bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int)
            val ifaceName = readBasicString(call, iter) ?: return replyInvalidArgs(msg, "GetAll takes (s)")
            val properties = PROPERTIES[ifaceName] ?: return replyError(
                msg, "org.freedesktop.DBus.Error.UnknownInterface", "No properties for interface $ifaceName",
            )

            val reply = (bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment)
            val replyIter = call.allocate(bindings.messageIterLayout)
            (bindings.handle("dbus_message_iter_init_append").invokeExact(reply, replyIter) as Unit)

            // a{sv} dict
            val sigPtr = call.allocateUtf8("{sv}")
            val arrIter = call.allocate(bindings.messageIterLayout)
            openContainer(replyIter, DBusBindings.DBUS_TYPE_ARRAY, sigPtr, arrIter)
            for (prop in properties.keys) {
                appendDictEntry(call, arrIter, ifaceName, prop)
            }
            closeContainer(replyIter, arrIter)
            sendAndUnref(reply)
        }
    }

    private fun appendDictEntry(call: Arena, parent: MemorySegment, iface: String, propName: String) {
        val entry = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_DICT_ENTRY, MemorySegment.NULL, entry)
        appendBasicString(call, entry, DBusBindings.DBUS_TYPE_STRING, propName)
        appendVariantForProperty(call, entry, iface, propName)
        closeContainer(parent, entry)
    }

    private fun appendVariantForProperty(call: Arena, parent: MemorySegment, iface: String, propName: String) =
        if (iface == MENU_IFACE) appendMenuServerProperty(call, parent, propName) else appendItemProperty(call, parent, propName)

    /** The properties of the dbusmenu object itself, the same for every menu. */
    private fun appendMenuServerProperty(call: Arena, parent: MemorySegment, propName: String) {
        when (propName) {
            "Version"       -> appendVariantInt(call, parent, DBUSMENU_VERSION, DBusBindings.DBUS_TYPE_UINT32)
            "TextDirection" -> appendVariantString(call, parent, "ltr")
            "Status"        -> appendVariantString(call, parent, "normal")
            "IconThemePath" -> appendVariantEmptyStringArray(call, parent)
            else -> error("no value for property $propName")
        }
    }

    private fun appendItemProperty(call: Arena, parent: MemorySegment, propName: String) {
        when (propName) {
            "Category"      -> appendVariantString(call, parent, "ApplicationStatus")
            "Id"            -> appendVariantString(call, parent, appId)
            // Title is the single host-visible hover string. Caller-
            // controlled via [setTooltip] — if you want "AppName —
            // status" the caller passes that whole string in. libtray
            // does NOT add a prefix because some hosts resolve the
            // application name from the SNI Id and prepend it on their
            // own; with libtray composing the same prefix the result
            // would be "App — App — status".
            "Title"         -> appendVariantString(call, parent, currentTitle())
            "Status"        -> appendVariantString(call, parent, "Active")
            "WindowId"      -> appendVariantInt(call, parent, 0)
            "IconName"      -> appendVariantString(call, parent, "")
            "IconPixmap"    -> appendVariantIconPixmap(call, parent, iconPixmap)
            "OverlayIconName"   -> appendVariantString(call, parent, "")
            "AttentionIconName" -> appendVariantString(call, parent, "")
            // Typed a(iiay) by the spec even though libtray never sets them.
            "OverlayIconPixmap"   -> appendVariantIconPixmap(call, parent, emptyList())
            "AttentionIconPixmap" -> appendVariantIconPixmap(call, parent, emptyList())
            "AttentionMovieName"  -> appendVariantString(call, parent, "")
            // ToolTip deliberately empty — see [currentTitle] for the
            // single-source-of-truth rationale. Sending an empty struct
            // (rather than dropping the property) keeps the variant well-
            // typed for hosts that GET it before any LayoutUpdated.
            "ToolTip"       -> appendVariantToolTip(call, parent, "")
            // Always advertise /MenuBar so the host knows where to fetch
            // the dbusmenu, even when there's currently no menu set —
            // GetLayout responds with an empty root in that case. Toggling
            // Menu between "/" and "/MenuBar" mid-life confuses some hosts
            // (KDE plasmashell drops the icon on the toggle).
            "Menu"          -> appendVariantObjectPath(call, parent, "/MenuBar")
            "ItemIsMenu"    -> appendVariantBoolean(call, parent, false)
            // Get checks the name against PROPERTIES and GetAll walks them, so
            // only a property added there without a branch here lands on this.
            else -> error("no value for property $propName")
        }
    }

    // ── Property variant builders ────────────────────────────────────────

    private fun appendVariantString(call: Arena, parent: MemorySegment, value: String) {
        val sig = call.allocateUtf8("s")
        val variant = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_VARIANT, sig, variant)
        appendBasicString(call, variant, DBusBindings.DBUS_TYPE_STRING, value)
        closeContainer(parent, variant)
    }

    private fun appendVariantObjectPath(call: Arena, parent: MemorySegment, value: String) {
        val sig = call.allocateUtf8("o")
        val variant = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_VARIANT, sig, variant)
        appendBasicString(call, variant, DBusBindings.DBUS_TYPE_OBJECT_PATH, value)
        closeContainer(parent, variant)
    }

    private fun appendVariantEmptyStringArray(call: Arena, parent: MemorySegment) {
        val variant = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_VARIANT, call.allocateUtf8("as"), variant)
        val array = call.allocate(bindings.messageIterLayout)
        openContainer(variant, DBusBindings.DBUS_TYPE_ARRAY, call.allocateUtf8("s"), array)
        closeContainer(variant, array)
        closeContainer(parent, variant)
    }

    /** [value] as a variant of [type], one of the 32-bit integer types. */
    private fun appendVariantInt(call: Arena, parent: MemorySegment, value: Int, type: Byte = DBusBindings.DBUS_TYPE_INT32) {
        val sig = call.allocateUtf8(type.toInt().toChar().toString())
        val variant = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_VARIANT, sig, variant)
        val intBuf = call.allocate(ValueLayout.JAVA_INT)
        intBuf.set(ValueLayout.JAVA_INT, 0, value)
        bindings.handle("dbus_message_iter_append_basic")
            .invokeExact(variant, type.toInt(), intBuf) as Int
        closeContainer(parent, variant)
    }

    private fun appendVariantBoolean(call: Arena, parent: MemorySegment, value: Boolean) {
        val sig = call.allocateUtf8("b")
        val variant = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_VARIANT, sig, variant)
        val boolBuf = call.allocate(ValueLayout.JAVA_INT)  // dbus_bool_t is 4 bytes
        boolBuf.set(ValueLayout.JAVA_INT, 0, if (value) 1 else 0)
        bindings.handle("dbus_message_iter_append_basic")
            .invokeExact(variant, DBusBindings.DBUS_TYPE_BOOLEAN.toInt(), boolBuf) as Int
        closeContainer(parent, variant)
    }

    private fun appendVariantToolTip(call: Arena, parent: MemorySegment, body: String) {
        // ToolTip signature: (sa(iiay)ss) — (icon_name, icon_data, title, body).
        //
        // KDE Plasma renders ToolTip as `<title> (bold) <body>` *and* shows
        // SNI `Title` above. If we set tooltip-title=appTitle we get the
        // app name twice; if we set it to itemId we leak the bus name.
        // Empty title gives the cleanest result: `<Title>  <body>`.
        val sig = call.allocateUtf8("(sa(iiay)ss)")
        val variant = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_VARIANT, sig, variant)

        val struct = call.allocate(bindings.messageIterLayout)
        openContainer(variant, DBusBindings.DBUS_TYPE_STRUCT, MemorySegment.NULL, struct)
        appendBasicString(call, struct, DBusBindings.DBUS_TYPE_STRING, "")           // icon_name
        // empty a(iiay)
        val emptyArrSig = call.allocateUtf8("(iiay)")
        val emptyArr = call.allocate(bindings.messageIterLayout)
        openContainer(struct, DBusBindings.DBUS_TYPE_ARRAY, emptyArrSig, emptyArr)
        closeContainer(struct, emptyArr)
        appendBasicString(call, struct, DBusBindings.DBUS_TYPE_STRING, "")           // title (deliberately empty — see comment above)
        appendBasicString(call, struct, DBusBindings.DBUS_TYPE_STRING, body)         // body
        closeContainer(variant, struct)

        closeContainer(parent, variant)
    }

    private fun appendVariantIconPixmap(call: Arena, parent: MemorySegment, pixmaps: List<Pixmap>) {
        // IconPixmap signature: a(iiay) — array of (width, height, ARGB32-network-order bytes).
        // Variant outer signature is the FULL type "a(iiay)"; the array's
        // element signature is the struct alone "(iiay)". Initial commit
        // had both as "(iiay)" which made libdbus reject the array open
        // ("Writing an element of type array, but the expected type here
        // is struct") — caught by manual smoke on Hyprland.
        val variantSig = call.allocateUtf8("a(iiay)")
        val elementSig = call.allocateUtf8("(iiay)")
        val variant = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_VARIANT, variantSig, variant)
        val arr = call.allocate(bindings.messageIterLayout)
        openContainer(variant, DBusBindings.DBUS_TYPE_ARRAY, elementSig, arr)

        for (px in pixmaps) {
            val struct = call.allocate(bindings.messageIterLayout)
            openContainer(arr, DBusBindings.DBUS_TYPE_STRUCT, MemorySegment.NULL, struct)

            val intBuf = call.allocate(ValueLayout.JAVA_INT)
            intBuf.set(ValueLayout.JAVA_INT, 0, px.width)
            bindings.handle("dbus_message_iter_append_basic")
                .invokeExact(struct, DBusBindings.DBUS_TYPE_INT32.toInt(), intBuf) as Int
            intBuf.set(ValueLayout.JAVA_INT, 0, px.height)
            bindings.handle("dbus_message_iter_append_basic")
                .invokeExact(struct, DBusBindings.DBUS_TYPE_INT32.toInt(), intBuf) as Int

            // ay (byte array) — open, bulk-append the ARGB bytes, close.
            // append_fixed_array marshals the whole run in one downcall.
            // Per-byte append_basic (what this used to do) cost one FFM
            // downcall per byte: 16 KiB of downcalls for a 64x64 icon and
            // 4.2 million for a 1024x1024 one, on every property query the
            // host makes.
            val byteSig = call.allocateUtf8("y")
            val byteArr = call.allocate(bindings.messageIterLayout)
            openContainer(struct, DBusBindings.DBUS_TYPE_ARRAY, byteSig, byteArr)
            if (px.argbNetworkOrder.isNotEmpty()) {
                val bytes = call.allocate(px.argbNetworkOrder.size.toLong())
                MemorySegment.copy(
                    px.argbNetworkOrder, 0, bytes, ValueLayout.JAVA_BYTE, 0,
                    px.argbNetworkOrder.size,
                )
                // libdbus dereferences `value` once, so hand it the address
                // of a slot holding the buffer pointer, not the buffer.
                val bytesPtr = call.allocate(ValueLayout.ADDRESS)
                bytesPtr.set(ValueLayout.ADDRESS, 0, bytes)
                bindings.handle("dbus_message_iter_append_fixed_array").invokeExact(
                    byteArr, DBusBindings.DBUS_TYPE_BYTE.toInt(), bytesPtr,
                    px.argbNetworkOrder.size,
                ) as Int
            }
            closeContainer(struct, byteArr)

            closeContainer(arr, struct)
        }

        closeContainer(variant, arr)
        closeContainer(parent, variant)
    }

    // ── Introspection (for hosts that probe before subscribing) ──────────

    private fun handleIntrospect(msg: MemorySegment, path: String) {
        // Each object only at its own path, and the root listing both, so a
        // host that walks the tree from / finds the item where its methods
        // answer.
        val xml = when (path) {
            "/StatusNotifierItem" -> INTROSPECTION_XML_ITEM
            "/MenuBar"            -> INTROSPECTION_XML_MENU
            "/"                   -> INTROSPECTION_XML_ROOT
            else -> return replyError(msg, "org.freedesktop.DBus.Error.UnknownObject", "No object at $path")
        }
        Arena.ofConfined().use { call ->
            val reply = (bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment)
            val iter = call.allocate(bindings.messageIterLayout)
            (bindings.handle("dbus_message_iter_init_append").invokeExact(reply, iter) as Unit)
            appendBasicString(call, iter, DBusBindings.DBUS_TYPE_STRING, xml)
            sendAndUnref(reply)
        }
    }

    // ── DBusMenu protocol (com.canonical.dbusmenu) ───────────────────────

    /**
     * GetLayout(parentId, recursionDepth, propertyNames)
     *   → (revision, root) where root is (id, properties, children).
     *
     * Hosts call this to fetch the menu structure on first show + on
     * every LayoutUpdated signal we emit. recursionDepth = -1 means
     * "give me everything"; finite values let the host page the tree.
     */
    private fun handleMenuGetLayout(msg: MemorySegment): Unit = synchronized(menuLock) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int
            val parentId = readInt(call, iter) ?: 0
            bindings.handle("dbus_message_iter_next").invokeExact(iter) as Int
            val depth = readInt(call, iter) ?: -1
            // One layout for the whole reply: setMenu can swap it in the meantime,
            // and mixing the two would pair one menu's ids with another's labels.
            val layout = menuLayout
            if (layout.nodeOf(parentId) == null) return replyInvalidArgs(msg, "No menu item $parentId")
            // We ignore propertyNames and just send everything we know —
            // the protocol allows unrequested properties in the response,
            // and our property set is small enough that filtering would
            // cost more code than it saves.

            val reply = bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment
            val replyIter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init_append").invokeExact(reply, replyIter) as Unit

            // Revision (uint32)
            val intBuf = call.allocate(ValueLayout.JAVA_INT)
            intBuf.set(ValueLayout.JAVA_INT, 0, layoutRevision.get())
            bindings.handle("dbus_message_iter_append_basic")
                .invokeExact(replyIter, DBusBindings.DBUS_TYPE_UINT32.toInt(), intBuf) as Int

            // Root struct (ia{sv}av), the recursive subtree from parentId.
            marshallNode(call, replyIter, layout, parentId, depth)
            sendAndUnref(reply)
        }
    }

    private fun marshallNode(call: Arena, parent: MemorySegment, layout: DBusMenuLayout?, nodeId: Int, depthRemaining: Int) {
        val struct = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_STRUCT, MemorySegment.NULL, struct)

        // int32 id
        val intBuf = call.allocate(ValueLayout.JAVA_INT)
        intBuf.set(ValueLayout.JAVA_INT, 0, nodeId)
        bindings.handle("dbus_message_iter_append_basic")
            .invokeExact(struct, DBusBindings.DBUS_TYPE_INT32.toInt(), intBuf) as Int

        // a{sv} properties dict
        val dictSig = call.allocateUtf8("{sv}")
        val dictArr = call.allocate(bindings.messageIterLayout)
        openContainer(struct, DBusBindings.DBUS_TYPE_ARRAY, dictSig, dictArr)
        val props = layout?.propertiesOf(nodeId).orEmpty()
        for ((name, value) in props) {
            appendMenuPropertyEntry(call, dictArr, name, value)
        }
        closeContainer(struct, dictArr)

        // av children — array of variants of (ia{sv}av)
        val childSig = call.allocateUtf8("v")
        val childArr = call.allocate(bindings.messageIterLayout)
        openContainer(struct, DBusBindings.DBUS_TYPE_ARRAY, childSig, childArr)
        if (depthRemaining != 0) {
            val nextDepth = if (depthRemaining < 0) -1 else depthRemaining - 1
            for (childId in layout?.childrenOf(nodeId).orEmpty()) {
                val variant = call.allocate(bindings.messageIterLayout)
                val variantSig = call.allocateUtf8("(ia{sv}av)")
                openContainer(childArr, DBusBindings.DBUS_TYPE_VARIANT, variantSig, variant)
                marshallNode(call, variant, layout, childId, nextDepth)
                closeContainer(childArr, variant)
            }
        }
        closeContainer(struct, childArr)

        closeContainer(parent, struct)
    }

    private fun appendMenuPropertyEntry(call: Arena, parent: MemorySegment, name: String, value: DBusMenuLayout.PropertyValue) {
        val entry = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_DICT_ENTRY, MemorySegment.NULL, entry)
        appendBasicString(call, entry, DBusBindings.DBUS_TYPE_STRING, name)
        when (value) {
            is DBusMenuLayout.PropertyValue.Str  -> appendVariantString(call, entry, value.value)
            is DBusMenuLayout.PropertyValue.Bool -> appendVariantBoolean(call, entry, value.value)
            is DBusMenuLayout.PropertyValue.Int32 -> appendVariantInt(call, entry, value.value)
        }
        closeContainer(parent, entry)
    }

    /**
     * GetGroupProperties(ids, propertyNames) → a(ia{sv})
     *   array of (id, properties_dict), of every item when ids is empty.
     */
    private fun handleMenuGetGroupProperties(msg: MemorySegment): Unit = synchronized(menuLock) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int
            val ids = readIntArray(call, iter)
            // We ignore propertyNames; same reasoning as GetLayout.

            val reply = bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment
            val replyIter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init_append").invokeExact(reply, replyIter) as Unit

            val arrSig = call.allocateUtf8("(ia{sv})")
            val arr = call.allocate(bindings.messageIterLayout)
            openContainer(replyIter, DBusBindings.DBUS_TYPE_ARRAY, arrSig, arr)
            val layout = menuLayout  // one layout for the whole reply, as in GetLayout
            // An id this menu does not have is left out rather than answered
            // with no properties, which a host would read as a blank item.
            for (id in if (ids.isEmpty()) layout.nodesById.keys.sorted() else ids.filter { layout.nodeOf(it) != null }) {
                val struct = call.allocate(bindings.messageIterLayout)
                openContainer(arr, DBusBindings.DBUS_TYPE_STRUCT, MemorySegment.NULL, struct)
                val intBuf = call.allocate(ValueLayout.JAVA_INT)
                intBuf.set(ValueLayout.JAVA_INT, 0, id)
                bindings.handle("dbus_message_iter_append_basic")
                    .invokeExact(struct, DBusBindings.DBUS_TYPE_INT32.toInt(), intBuf) as Int
                val dictSig = call.allocateUtf8("{sv}")
                val dict = call.allocate(bindings.messageIterLayout)
                openContainer(struct, DBusBindings.DBUS_TYPE_ARRAY, dictSig, dict)
                for ((name, value) in layout.propertiesOf(id)) {
                    appendMenuPropertyEntry(call, dict, name, value)
                }
                closeContainer(struct, dict)
                closeContainer(arr, struct)
            }
            closeContainer(replyIter, arr)
            sendAndUnref(reply)
        }
    }

    /** GetProperty(id, name) → variant. Niche; hosts mostly use GetGroupProperties. */
    private fun handleMenuGetProperty(msg: MemorySegment): Unit = synchronized(menuLock) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int
            val id = readInt(call, iter) ?: return replyInvalidArgs(msg, "GetProperty takes (is)")
            bindings.handle("dbus_message_iter_next").invokeExact(iter) as Int
            val propName = readBasicString(call, iter) ?: return replyInvalidArgs(msg, "GetProperty takes (is)")

            val layout = menuLayout
            if (layout.nodeOf(id) == null) return replyInvalidArgs(msg, "No menu item $id")
            val value = layout.propertiesOf(id)[propName] ?: DBusMenuLayout.SPEC_DEFAULTS[propName]
            val reply = bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment
            val replyIter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init_append").invokeExact(reply, replyIter) as Unit
            when (value) {
                is DBusMenuLayout.PropertyValue.Str  -> appendVariantString(call, replyIter, value.value)
                is DBusMenuLayout.PropertyValue.Bool -> appendVariantBoolean(call, replyIter, value.value)
                is DBusMenuLayout.PropertyValue.Int32 -> appendVariantInt(call, replyIter, value.value)
                null                                  -> appendVariantString(call, replyIter, "")
            }
            sendAndUnref(reply)
        }
    }

    /**
     * Translate a dbusmenu node id back into a [TrayEvent.MenuItemSelected]
     * for the caller-supplied string id.
     *
     * Only [dev.hivens.libtray.TrayMenuItem.Standard] entries that are
     * enabled produce an event, which is what the other two backends can
     * physically deliver: a greyed HMENU item yields no command from
     * TrackPopupMenu, a separator has none, and an `MF_POPUP` / submenu
     * parent opens the submenu instead of returning a command. Anything the
     * host sends outside that set — nothing stops it, the node ids are
     * public over the bus — is dropped rather than handed to a consumer
     * that would never see it on Windows or macOS.
     *
     * An item setMenu removed still counts, as the host may show the menu it
     * fetched before and the user clicked what they saw, which is what the
     * other two backends deliver as well. False when no recent layout knows
     * [nodeId] at all.
     */
    private fun fireMenuClick(layout: DBusMenuLayout, nodeId: Int): Boolean {
        val node = layout.clickTarget(nodeId) ?: return false
        if (node.kind == DBusMenuLayout.NodeKind.Standard && node.enabled) {
            fire(TrayEvent.MenuItemSelected(node.originalId))
        }
        return true
    }

    /**
     * Event(id, eventId, data, timestamp) — host tells us about user
     * interaction. We care about "clicked"; everything else is acked
     * with an empty reply.
     */
    private fun handleMenuEvent(msg: MemorySegment) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int
            val id = readInt(call, iter) ?: return replyInvalidArgs(msg, "Event takes (isvu)")
            bindings.handle("dbus_message_iter_next").invokeExact(iter) as Int
            val eventId = readBasicString(call, iter) ?: return replyInvalidArgs(msg, "Event takes (isvu)")
            // data + timestamp ignored — we don't expose them as event fields.
            val layout = menuLayout
            if (layout.clickTarget(id) == null) return replyInvalidArgs(msg, "No menu item $id")
            if (eventId == "clicked") fireMenuClick(layout, id)
            replyEmpty(msg)
        }
    }

    /**
     * EventGroup(events: a(isvu)), a batched Event. Reply: ai of the ids no
     * recent layout knows, or an error when that is all of them, as the spec
     * asks.
     *
     * Types are checked before each recurse. Anything on the session bus can
     * call this, and `dbus_message_iter_recurse` on a value that is not a
     * container takes the whole process down inside libdbus.
     */
    private fun handleMenuEventGroup(msg: MemorySegment) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init").invokeExact(msg, iter) as Int
            val outerType = bindings.handle("dbus_message_iter_get_arg_type").invokeExact(iter) as Int
            if (outerType.toByte() != DBusBindings.DBUS_TYPE_ARRAY) return replyInvalidArgs(msg, EVENT_GROUP_ARGS)
            val arrIter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_recurse").invokeExact(iter, arrIter) as Unit
            val layout = menuLayout
            val unknown = mutableListOf<Int>()
            var events = 0
            // Walk each (i s v u) tuple — pull id + event_id, ignore data + ts.
            while (true) {
                val argType = bindings.handle("dbus_message_iter_get_arg_type").invokeExact(arrIter) as Int
                if (argType.toByte() == DBusBindings.DBUS_TYPE_INVALID) break
                if (argType.toByte() != DBusBindings.DBUS_TYPE_STRUCT) return replyInvalidArgs(msg, EVENT_GROUP_ARGS)
                val structIter = call.allocate(bindings.messageIterLayout)
                bindings.handle("dbus_message_iter_recurse").invokeExact(arrIter, structIter) as Unit
                val id = readInt(call, structIter) ?: 0
                bindings.handle("dbus_message_iter_next").invokeExact(structIter) as Int
                val eventId = readBasicString(call, structIter) ?: ""
                events++
                if (layout.clickTarget(id) == null) {
                    unknown += id
                } else if (eventId == "clicked") {
                    fireMenuClick(layout, id)
                }
                bindings.handle("dbus_message_iter_next").invokeExact(arrIter) as Int
            }
            if (events > 0 && unknown.size == events) return replyInvalidArgs(msg, "None of the menu items $unknown exist")

            val reply = bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment
            val replyIter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init_append").invokeExact(reply, replyIter) as Unit
            appendIntArray(call, replyIter, unknown)
            sendAndUnref(reply)
        }
    }

    /** AboutToShow(id) → bool needsUpdate. We never need a layout refresh on demand. */
    private fun handleMenuAboutToShow(msg: MemorySegment) {
        Arena.ofConfined().use { call ->
            val args = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init").invokeExact(msg, args) as Int
            val id = readInt(call, args) ?: return replyInvalidArgs(msg, "AboutToShow takes (i)")
            if (menuLayout.nodeOf(id) == null) return replyInvalidArgs(msg, "No menu item $id")
            val reply = bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init_append").invokeExact(reply, iter) as Unit
            val boolBuf = call.allocate(ValueLayout.JAVA_INT)
            boolBuf.set(ValueLayout.JAVA_INT, 0, 0)  // no update needed
            bindings.handle("dbus_message_iter_append_basic")
                .invokeExact(iter, DBusBindings.DBUS_TYPE_BOOLEAN.toInt(), boolBuf) as Int
            sendAndUnref(reply)
        }
    }

    /**
     * AboutToShowGroup(ids) → (ai updatesNeeded, ai idErrors). No update is
     * ever needed. idErrors lists the ids this menu does not have, and when
     * that is all of them the spec asks for an error instead.
     */
    private fun handleMenuAboutToShowGroup(msg: MemorySegment) {
        Arena.ofConfined().use { call ->
            val args = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init").invokeExact(msg, args) as Int
            val ids = readIntArray(call, args)
            val layout = menuLayout
            val unknown = ids.filter { layout.nodeOf(it) == null }
            if (ids.isNotEmpty() && unknown.size == ids.size) return replyInvalidArgs(msg, "None of the menu items $unknown exist")
            val reply = bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init_append").invokeExact(reply, iter) as Unit
            appendIntArray(call, iter, emptyList())
            appendIntArray(call, iter, unknown)
            sendAndUnref(reply)
        }
    }

    private fun appendIntArray(call: Arena, parent: MemorySegment, values: List<Int>) {
        val arr = call.allocate(bindings.messageIterLayout)
        openContainer(parent, DBusBindings.DBUS_TYPE_ARRAY, call.allocateUtf8("i"), arr)
        val intBuf = call.allocate(ValueLayout.JAVA_INT)
        for (value in values) {
            intBuf.set(ValueLayout.JAVA_INT, 0, value)
            bindings.handle("dbus_message_iter_append_basic")
                .invokeExact(arr, DBusBindings.DBUS_TYPE_INT32.toInt(), intBuf) as Int
        }
        closeContainer(parent, arr)
    }

    /**
     * ItemsPropertiesUpdated(a(ia{sv}) updatedProps, a(ias) removedProps): the
     * new properties of the items in [updated], and for each item in
     * [removed] the properties it no longer sets, which hosts reset to their
     * spec default. Hosts apply it to the menu they built, keyed by id.
     */
    private fun emitItemsPropertiesUpdated(
        updated: Map<Int, Map<String, DBusMenuLayout.PropertyValue>>,
        removed: Map<Int, List<String>>,
    ) {
        Arena.ofConfined().use { call ->
            val sig = bindings.handle("dbus_message_new_signal").invokeExact(
                call.allocateUtf8("/MenuBar"), call.allocateUtf8("com.canonical.dbusmenu"),
                call.allocateUtf8("ItemsPropertiesUpdated"),
            ) as MemorySegment
            if (sig.address() == 0L) return
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init_append").invokeExact(sig, iter) as Unit
            val intBuf = call.allocate(ValueLayout.JAVA_INT)

            val updatedArr = call.allocate(bindings.messageIterLayout)
            openContainer(iter, DBusBindings.DBUS_TYPE_ARRAY, call.allocateUtf8("(ia{sv})"), updatedArr)
            for ((id, props) in updated) {
                val struct = call.allocate(bindings.messageIterLayout)
                openContainer(updatedArr, DBusBindings.DBUS_TYPE_STRUCT, MemorySegment.NULL, struct)
                intBuf.set(ValueLayout.JAVA_INT, 0, id)
                bindings.handle("dbus_message_iter_append_basic")
                    .invokeExact(struct, DBusBindings.DBUS_TYPE_INT32.toInt(), intBuf) as Int
                val dict = call.allocate(bindings.messageIterLayout)
                openContainer(struct, DBusBindings.DBUS_TYPE_ARRAY, call.allocateUtf8("{sv}"), dict)
                for ((name, value) in props) appendMenuPropertyEntry(call, dict, name, value)
                closeContainer(struct, dict)
                closeContainer(updatedArr, struct)
            }
            closeContainer(iter, updatedArr)

            val removedArr = call.allocate(bindings.messageIterLayout)
            openContainer(iter, DBusBindings.DBUS_TYPE_ARRAY, call.allocateUtf8("(ias)"), removedArr)
            for ((id, names) in removed) {
                val struct = call.allocate(bindings.messageIterLayout)
                openContainer(removedArr, DBusBindings.DBUS_TYPE_STRUCT, MemorySegment.NULL, struct)
                intBuf.set(ValueLayout.JAVA_INT, 0, id)
                bindings.handle("dbus_message_iter_append_basic")
                    .invokeExact(struct, DBusBindings.DBUS_TYPE_INT32.toInt(), intBuf) as Int
                val nameArr = call.allocate(bindings.messageIterLayout)
                openContainer(struct, DBusBindings.DBUS_TYPE_ARRAY, call.allocateUtf8("s"), nameArr)
                for (name in names) appendBasicString(call, nameArr, DBusBindings.DBUS_TYPE_STRING, name)
                closeContainer(struct, nameArr)
                closeContainer(removedArr, struct)
            }
            closeContainer(iter, removedArr)
            sendAndUnref(sig)
        }
    }

    /** Tell hosts the items of menu [parentId] changed. They re-call GetLayout. */
    private fun emitLayoutUpdated(parentId: Int) {
        Arena.ofConfined().use { call ->
            val path = call.allocateUtf8("/MenuBar")
            val iface = call.allocateUtf8("com.canonical.dbusmenu")
            val member = call.allocateUtf8("LayoutUpdated")
            val sig = bindings.handle("dbus_message_new_signal")
                .invokeExact(path, iface, member) as MemorySegment
            if (sig.address() == 0L) return
            val iter = call.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init_append").invokeExact(sig, iter) as Unit
            val intBuf = call.allocate(ValueLayout.JAVA_INT)
            intBuf.set(ValueLayout.JAVA_INT, 0, layoutRevision.get())
            bindings.handle("dbus_message_iter_append_basic")
                .invokeExact(iter, DBusBindings.DBUS_TYPE_UINT32.toInt(), intBuf) as Int
            intBuf.set(ValueLayout.JAVA_INT, 0, parentId)
            bindings.handle("dbus_message_iter_append_basic")
                .invokeExact(iter, DBusBindings.DBUS_TYPE_INT32.toInt(), intBuf) as Int
            sendAndUnref(sig)
        }
    }

    // ── Signal emission ──────────────────────────────────────────────────

    private fun emitSignal(name: String) {
        Arena.ofConfined().use { call ->
            val path = call.allocateUtf8("/StatusNotifierItem")
            val iface = call.allocateUtf8("org.kde.StatusNotifierItem")
            val member = call.allocateUtf8(name)
            val sig = (bindings.handle("dbus_message_new_signal")
                .invokeExact(path, iface, member) as MemorySegment)
            if (sig.address() == 0L) {
                log.warn("dbus_message_new_signal returned NULL for {}", name)
                return
            }
            sendAndUnref(sig)
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private fun readMessageString(handle: MethodHandle, msg: MemorySegment): String? {
        val ptr = handle.invokeExact(msg) as MemorySegment
        return if (ptr.address() == 0L) null else ptr.reinterpret(Long.MAX_VALUE).getString(0)
    }

    private fun readBasicString(call: Arena, iter: MemorySegment): String? {
        val argType = (bindings.handle("dbus_message_iter_get_arg_type").invokeExact(iter) as Int).toByte()
        // STRING, OBJECT_PATH and SIGNATURE are all NUL-terminated char* on the
        // wire; accept all three so path/signature args don't silently read null.
        if (argType != DBusBindings.DBUS_TYPE_STRING &&
            argType != DBusBindings.DBUS_TYPE_OBJECT_PATH &&
            argType != DBusBindings.DBUS_TYPE_SIGNATURE
        ) {
            return null
        }
        val out = call.allocate(ValueLayout.ADDRESS)
        bindings.handle("dbus_message_iter_get_basic").invokeExact(iter, out) as Unit
        val ptr = out.get(ValueLayout.ADDRESS, 0)
        return if (ptr.address() == 0L) null else ptr.reinterpret(Long.MAX_VALUE).getString(0)
    }

    private fun readInt(call: Arena, iter: MemorySegment): Int? {
        val argType = bindings.handle("dbus_message_iter_get_arg_type").invokeExact(iter) as Int
        // Accept INT32 / UINT32 / BOOLEAN — they're all 32-bit on the wire.
        if (argType.toByte() != DBusBindings.DBUS_TYPE_INT32 &&
            argType.toByte() != DBusBindings.DBUS_TYPE_UINT32 &&
            argType.toByte() != DBusBindings.DBUS_TYPE_BOOLEAN) return null
        val out = call.allocate(ValueLayout.JAVA_INT)
        bindings.handle("dbus_message_iter_get_basic").invokeExact(iter, out) as Unit
        return out.get(ValueLayout.JAVA_INT, 0)
    }

    /** Walk an `ai` array iterator and collect ints. Iterator must be at the array start. */
    private fun readIntArray(call: Arena, iter: MemorySegment): List<Int> {
        val argType = bindings.handle("dbus_message_iter_get_arg_type").invokeExact(iter) as Int
        if (argType.toByte() != DBusBindings.DBUS_TYPE_ARRAY) return emptyList()
        val sub = call.allocate(bindings.messageIterLayout)
        bindings.handle("dbus_message_iter_recurse").invokeExact(iter, sub) as Unit
        val result = mutableListOf<Int>()
        while (true) {
            val elementType = bindings.handle("dbus_message_iter_get_arg_type").invokeExact(sub) as Int
            if (elementType.toByte() == DBusBindings.DBUS_TYPE_INVALID) break
            val v = readInt(call, sub) ?: break
            result += v
            bindings.handle("dbus_message_iter_next").invokeExact(sub) as Int
        }
        return result
    }

    private fun appendBasicString(call: Arena, iter: MemorySegment, type: Byte, value: String) {
        val strSeg = call.allocateUtf8(value)
        val ptrBuf = call.allocate(ValueLayout.ADDRESS)
        ptrBuf.set(ValueLayout.ADDRESS, 0, strSeg)
        bindings.handle("dbus_message_iter_append_basic")
            .invokeExact(iter, type.toInt(), ptrBuf) as Int
    }

    private fun openContainer(parent: MemorySegment, type: Byte, signature: MemorySegment, sub: MemorySegment) {
        bindings.handle("dbus_message_iter_open_container")
            .invokeExact(parent, type.toInt(), signature, sub) as Int
    }

    private fun closeContainer(parent: MemorySegment, sub: MemorySegment) {
        bindings.handle("dbus_message_iter_close_container").invokeExact(parent, sub) as Int
    }

    private fun replyEmpty(msg: MemorySegment) {
        val reply = bindings.handle("dbus_message_new_method_return").invokeExact(msg) as MemorySegment
        if (reply.address() == 0L) return
        sendAndUnref(reply)
    }

    /**
     * Queue an outgoing message for the I/O thread to send and unref.
     * Returns immediately; the native work happens on the I/O thread. See
     * [outgoing]'s KDoc for the EDT-freeze incident that drove this
     * off-thread refactor.
     *
     * Null/zero-address segments are dropped silently — the prior
     * synchronous version would have crashed in `dbus_connection_send`;
     * we keep that contract by short-circuiting earlier.
     */
    private fun sendAndUnref(reply: MemorySegment) {
        if (reply.address() == 0L) return
        if (!open.get()) {
            // Already closing: don't enqueue (the I/O thread may have exited).
            // Drop the ref directly so libdbus's internal refcount goes
            // to zero and the message memory is reclaimed.
            runCatching { bindings.handle("dbus_message_unref").invokeExact(reply) as Unit }
            return
        }
        // Always succeeds without a capacity bound, and unlike put it does not
        // throw on a caller whose interrupt flag is set.
        outgoing.offer(reply)
        // The I/O thread can run its final drain between the check above and
        // this offer, which would leave the message queued forever with its
        // ref held. Re-check and drain what nobody is coming back for. poll()
        // is atomic, so a message still reaches exactly one unref.
        if (!open.get()) {
            val unref = bindings.handle("dbus_message_unref")
            while (true) {
                val stranded = outgoing.poll() ?: break
                runCatching { unref.invokeExact(stranded) as Unit }
            }
        }
    }

    private data class Pixmap(val width: Int, val height: Int, val argbNetworkOrder: ByteArray)

    /**
     * Decode a PNG (or any ImageIO-supported format) into the ARGB32
     * network-byte-order layout that StatusNotifierItem's `IconPixmap`
     * property expects. SNI accepts an array of multi-resolution
     * pixmaps; we ship just one matching the input image's size.
     */
    private fun pngToPixmaps(bytes: ByteArray): List<Pixmap> {
        return runCatching {
            val img = IconScaling.decode(bytes, subsampleOversized, log, IconScaling.MAX_SUBSAMPLED_PIXELS) ?: return emptyList()
            val w = img.width
            val h = img.height
            // Past the D-Bus array limit, libdbus either aborts the process
            // inside the append or builds a reply the bus daemon disconnects
            // the item for, at the host's first IconPixmap query, which comes
            // on its own schedule. Only reachable with scaling off.
            if (w.toLong() * h * 4 > MAX_PIXMAP_BYTES) {
                log.warn("Icon {}x{} is too large to send over D-Bus, keep it a little below 4096x4096 or leave maxIconSize on", w, h)
                return emptyList()
            }
            val argb = IntArray(w * h)
            img.getRGB(0, 0, w, h, argb, 0, w)
            val out = ByteArray(w * h * 4)
            for (i in argb.indices) {
                val px = argb[i]
                // Network byte order: A R G B.
                out[i * 4]     = ((px ushr 24) and 0xFF).toByte()
                out[i * 4 + 1] = ((px ushr 16) and 0xFF).toByte()
                out[i * 4 + 2] = ((px ushr 8)  and 0xFF).toByte()
                out[i * 4 + 3] = (px and 0xFF).toByte()
            }
            listOf(Pixmap(w, h, out))
        }.getOrElse {
            log.warn("Icon decode failed", it)
            emptyList()
        }
    }

    internal companion object {
        private val log = LoggerFactory.getLogger("libtray.SniTray")
        private val itemCounter = AtomicInteger(0)

        private const val WATCHER_NAME_KDE = "org.kde.StatusNotifierWatcher"
        private const val WATCHER_NAME_FDO = "org.freedesktop.StatusNotifierWatcher"

        /** The watcher names in the order they are tried. */
        private val WATCHER_NAMES = listOf(WATCHER_NAME_KDE, WATCHER_NAME_FDO)

        private const val HOST_REGISTERED = "StatusNotifierHostRegistered"
        private val HOST_SIGNALS = listOf(HOST_REGISTERED, "StatusNotifierHostUnregistered")

        /** What the bus answers for a name nobody owns. */
        private val NO_OWNER_ERRORS = setOf(
            "org.freedesktop.DBus.Error.ServiceUnknown",
            "org.freedesktop.DBus.Error.NameHasNoOwner",
        )

        /**
         * Errors that mean no watcher answered, empty standing for a call that
         * could not be made. Any other comes from a watcher that is there and
         * does not know the property.
         */
        private val NO_WATCHER_ERRORS = NO_OWNER_ERRORS + setOf(
            "",
            "org.freedesktop.DBus.Error.NoReply",
            "org.freedesktop.DBus.Error.Timeout",
            "org.freedesktop.DBus.Error.TimedOut",
            "org.freedesktop.DBus.Error.Disconnected",
            "org.freedesktop.DBus.Error.AccessDenied",
        )
        private const val EVENT_GROUP_ARGS = "EventGroup takes a(isvu)"

        /** `DBUS_MAXIMUM_ARRAY_LENGTH` from dbus-protocol.h: 64 MiB of array data. */
        private const val DBUS_MAXIMUM_ARRAY_LENGTH: Long = 64L * 1024 * 1024

        /**
         * The most pixel data an icon may have. A `GetAll` reply carries it
         * inside the array of all properties, so the tooltip and the rest
         * count against the same limit. They get 64 KiB, and
         * IconScaling aims below the same size when it subsamples.
         */
        private const val MAX_PIXMAP_BYTES: Long = DBUS_MAXIMUM_ARRAY_LENGTH - 64 * 1024

        /**
         * Most submenus one menu may nest. A GetLayout reply nests a variant,
         * a struct and an array for every level, on top of the root and the
         * innermost item's properties, and libdbus refuses a message whose
         * containers, variants included, nest deeper than 64. With 19 levels
         * the innermost value sits at exactly 64.
         */
        private const val MAX_SUBMENU_DEPTH = 19

        private fun submenuDepth(items: List<TrayMenuItem>): Int =
            items.maxOfOrNull { if (it is TrayMenuItem.Submenu) 1 + submenuDepth(it.items) else 0 } ?: 0

        /**
         * How long `dbus_connection_read_write` blocks per iteration. It
         * bounds two things: how long a state change pushed from the caller
         * (setTooltip / setIcon / setMenu) waits before its signal is sent,
         * and how long close() waits for the I/O thread to notice. Replies
         * to the tray host are not bounded by it — those are queued during
         * dispatch and sent at the top of the very next iteration.
         */
        private const val POLL_TIMEOUT_MS: Int = 100

        /**
         * How long close() waits for the I/O thread before giving up and
         * leaving the connection allocated. Every blocking libdbus call the
         * thread can be inside is bounded below this, so a healthy backend
         * always joins.
         */
        private const val JOIN_TIMEOUT_MS: Long = 2_000

        /**
         * Reply timeout for the calls [create] makes to the watcher on the
         * caller's thread, where an application may be waiting to draw.
         */
        private const val WATCHER_REPLY_TIMEOUT_MS: Int = 1_000

        /** Pause before the first repeated registration, doubled for each one after it. */
        private const val REGISTRATION_RETRY_MS: Long = 500

        /** With the doubling, the last try comes about 30 seconds after the first. */
        private const val MAX_REGISTRATION_RETRIES = 6

        /** How many other generated names to try when one is taken. */
        private const val MAX_NAME_RETRIES = 5

        private const val ITEM_IFACE = "org.kde.StatusNotifierItem"
        private const val MENU_IFACE = "com.canonical.dbusmenu"
        private const val DBUSMENU_VERSION = 3

        /**
         * Release a DBusError. `dbus_error_free` is safe whether or not the
         * error is set (it resets to the init state), so call it on every
         * failure path after `dbus_error_init` rather than leak the heap
         * strings libdbus fills in.
         */
        private fun freeError(bindings: DBusBindings, error: MemorySegment) {
            runCatching { bindings.handle("dbus_error_free").invokeExact(error) as Unit }
        }

        /**
         * Derive an SNI `Id` from the human-readable title. The spec asks for
         * "a name that should be unique for this application and consistent
         * between sessions", so the title is lowercased and only its letters
         * and digits are kept, in whatever script. `Id` is a D-Bus string,
         * which is UTF-8, so only bus names and object paths are held to
         * ASCII. A title with neither, such as emoji alone, falls back to
         * "tray", since some hosts reject an empty Id.
         */
        internal fun slugifyForSni(title: String): String {
            val slug = buildString(title.length) {
                for (ch in title.lowercase()) {
                    if (ch.isLetterOrDigit()) append(ch)
                }
            }
            return slug.ifEmpty { "tray" }
        }

        internal fun busNameFor(builder: TrayBuilder): String = builder.linuxBusName
            ?: "org.kde.StatusNotifierItem-${ProcessHandle.current().pid()}-${itemCounter.incrementAndGet()}"

        /**
         * A generated name for when [busNameFor]'s is taken. Sandboxed apps
         * have PID namespaces of their own, so two of them can share both PID
         * and counter.
         */
        private fun randomBusName(): String =
            "org.kde.StatusNotifierItem-${ProcessHandle.current().pid()}-${ThreadLocalRandom.current().nextInt(1_000_000, Int.MAX_VALUE)}"

        /** The properties of each interface with their D-Bus types: what Get and GetAll serve and Introspect declares. */
        private val PROPERTIES: Map<String, Map<String, String>> = mapOf(
            ITEM_IFACE to linkedMapOf(
                "Category" to "s", "Id" to "s", "Title" to "s", "Status" to "s", "WindowId" to "i",
                "IconName" to "s", "IconPixmap" to "a(iiay)",
                "OverlayIconName" to "s", "OverlayIconPixmap" to "a(iiay)",
                "AttentionIconName" to "s", "AttentionIconPixmap" to "a(iiay)", "AttentionMovieName" to "s",
                "ToolTip" to "(sa(iiay)ss)", "Menu" to "o", "ItemIsMenu" to "b",
            ),
            MENU_IFACE to linkedMapOf(
                "Version" to "u", "TextDirection" to "s", "Status" to "s", "IconThemePath" to "as",
            ),
        )

        private fun propertyXml(iface: String): String =
            PROPERTIES.getValue(iface).entries.joinToString("") { (name, type) ->
                "<property name=\"$name\" type=\"$type\" access=\"read\"/>"
            }

        // Hosts that build their proxy from introspection only see what is
        // declared here: qtile drops an item whose properties are missing.
        // Lists the methods, signals and properties we actually implement on
        // each path — /StatusNotifierItem and /MenuBar are dispatched
        // separately by [handleIntrospect].
        private val INTROSPECTION_XML_ITEM = """
            <!DOCTYPE node PUBLIC "-//freedesktop//DTD D-BUS Object Introspection 1.0//EN"
              "http://www.freedesktop.org/standards/dbus/1.0/introspect.dtd">
            <node>
              <interface name="org.kde.StatusNotifierItem">
                <method name="Activate"><arg name="x" type="i" direction="in"/><arg name="y" type="i" direction="in"/></method>
                <method name="SecondaryActivate"><arg name="x" type="i" direction="in"/><arg name="y" type="i" direction="in"/></method>
                <method name="ContextMenu"><arg name="x" type="i" direction="in"/><arg name="y" type="i" direction="in"/></method>
                <method name="Scroll"><arg name="delta" type="i" direction="in"/><arg name="orientation" type="s" direction="in"/></method>
                <signal name="NewTitle"/>
                <signal name="NewIcon"/>
                <signal name="NewToolTip"/>
                <signal name="NewStatus"><arg type="s"/></signal>
                ${propertyXml(ITEM_IFACE)}
              </interface>
              <interface name="org.freedesktop.DBus.Properties">
                <method name="Get"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method>
                <method name="GetAll"><arg type="s" direction="in"/><arg type="a{sv}" direction="out"/></method>
              </interface>
              <interface name="org.freedesktop.DBus.Introspectable">
                <method name="Introspect"><arg type="s" direction="out"/></method>
              </interface>
            </node>
        """.trimIndent()

        private val INTROSPECTION_XML_ROOT = """
            <!DOCTYPE node PUBLIC "-//freedesktop//DTD D-BUS Object Introspection 1.0//EN"
              "http://www.freedesktop.org/standards/dbus/1.0/introspect.dtd">
            <node>
              <interface name="org.freedesktop.DBus.Introspectable">
                <method name="Introspect"><arg type="s" direction="out"/></method>
              </interface>
              <node name="StatusNotifierItem"/>
              <node name="MenuBar"/>
            </node>
        """.trimIndent()

        private val INTROSPECTION_XML_MENU = """
            <!DOCTYPE node PUBLIC "-//freedesktop//DTD D-BUS Object Introspection 1.0//EN"
              "http://www.freedesktop.org/standards/dbus/1.0/introspect.dtd">
            <node>
              <interface name="com.canonical.dbusmenu">
                <method name="GetLayout">
                  <arg type="i" direction="in"/><arg type="i" direction="in"/><arg type="as" direction="in"/>
                  <arg type="u" direction="out"/><arg type="(ia{sv}av)" direction="out"/>
                </method>
                <method name="GetGroupProperties">
                  <arg type="ai" direction="in"/><arg type="as" direction="in"/>
                  <arg type="a(ia{sv})" direction="out"/>
                </method>
                <method name="GetProperty">
                  <arg type="i" direction="in"/><arg type="s" direction="in"/>
                  <arg type="v" direction="out"/>
                </method>
                <method name="Event">
                  <arg type="i" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="in"/><arg type="u" direction="in"/>
                </method>
                <method name="EventGroup">
                  <arg type="a(isvu)" direction="in"/>
                  <arg type="ai" direction="out"/>
                </method>
                <method name="AboutToShow">
                  <arg type="i" direction="in"/>
                  <arg type="b" direction="out"/>
                </method>
                <method name="AboutToShowGroup">
                  <arg type="ai" direction="in"/>
                  <arg type="ai" direction="out"/><arg type="ai" direction="out"/>
                </method>
                <signal name="LayoutUpdated">
                  <arg type="u"/><arg type="i"/>
                </signal>
                <signal name="ItemsPropertiesUpdated">
                  <arg type="a(ia{sv})"/><arg type="a(ias)"/>
                </signal>
                ${propertyXml(MENU_IFACE)}
              </interface>
              <interface name="org.freedesktop.DBus.Properties">
                <method name="Get"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method>
                <method name="GetAll"><arg type="s" direction="in"/><arg type="a{sv}" direction="out"/></method>
              </interface>
              <interface name="org.freedesktop.DBus.Introspectable">
                <method name="Introspect"><arg type="s" direction="out"/></method>
              </interface>
            </node>
        """.trimIndent()

        fun create(builder: TrayBuilder): Tray? {
            val bindings = DBusBindings.load() ?: run {
                log.info("libdbus not loadable — SNI tray unavailable")
                return null
            }
            return Arena.ofConfined().use { setup ->
                val error = setup.allocate(bindings.errorLayout)
                bindings.handle("dbus_error_init").invokeExact(error) as Unit

                // Private, not shared: see the dbus_bus_get_private note in
                // DBusBindings.LOAD_SET -- a shared connection lets another
                // libdbus user in the process pop our incoming property
                // queries off the single shared queue, so the icon silently
                // never renders.
                val conn = bindings.handle("dbus_bus_get_private").invokeExact(
                    DBusBindings.DBUS_BUS_SESSION, error,
                ) as MemorySegment
                if (conn.address() == 0L) {
                    log.info("dbus_bus_get_private returned NULL -- no session bus, SNI unavailable")
                    freeError(bindings, error)
                    // Nothing was constructed, so nothing will ever close the
                    // bindings arena -- do it here or every failed create()
                    // (a headless CI run retrying, say) leaks the library
                    // lookup plus a downcall handle per LOAD_SET entry.
                    runCatching { bindings.arena.close() }
                    return@use null
                }
                // Don't let a dropped session bus _exit() the host application.
                bindings.handle("dbus_connection_set_exit_on_disconnect")
                    .invokeExact(conn, 0) as Unit

                val flags = DBusBindings.DBUS_NAME_FLAG_REPLACE_EXISTING or DBusBindings.DBUS_NAME_FLAG_DO_NOT_QUEUE
                fun requestName(name: String): Int =
                    bindings.handle("dbus_bus_request_name").invokeExact(conn, setup.allocateUtf8(name), flags, error) as Int

                var itemId = busNameFor(builder)
                var nameResult = requestName(itemId)
                // A name the caller chose is theirs to resolve, see TrayBuilder.linuxBusName.
                var retries = 0
                while (nameResult == DBusBindings.DBUS_REQUEST_NAME_REPLY_EXISTS &&
                    builder.linuxBusName == null && retries++ < MAX_NAME_RETRIES
                ) {
                    itemId = randomBusName()
                    nameResult = requestName(itemId)
                }
                if (nameResult != DBusBindings.DBUS_REQUEST_NAME_REPLY_PRIMARY_OWNER) {
                    log.warn("dbus_bus_request_name returned {} for {} -- SNI registration failed",
                        nameResult, itemId)
                    freeError(bindings, error)
                    runCatching { bindings.handle("dbus_connection_close").invokeExact(conn) as Unit }
                    runCatching { bindings.handle("dbus_connection_unref").invokeExact(conn) as Unit }
                    runCatching { bindings.arena.close() }
                    return@use null
                }

                // Before the registration and the host query below, so a watcher
                // or host that comes or goes in between is not missed. The
                // signals wait in the connection's queue for the I/O thread.
                for (text in MATCH_RULES) {
                    runCatching {
                        bindings.handle("dbus_bus_add_match").invokeExact(conn, setup.allocateUtf8(text), error) as Unit
                        // add_match fills the DBusError on failure, and libdbus
                        // heap-allocates its name / message strings -- the
                        // confined arena does not own them.
                        freeError(bindings, error)
                    }.onFailure { log.warn("AddMatch failed for {}", text, it) }
                }

                // Tell the desktop's tray host we're here. Failure isn't
                // fatal — the host might come up later and discover us
                // via well-known name listing — but log so a "no icon
                // shows up" investigation has a starting point.
                val registrationError = registerBlocking(bindings, conn, itemId, setup)
                if (registrationError != null) {
                    log.info("StatusNotifierWatcher registration failed for {} ({}), the icon may not appear " +
                        "until a tray host comes online", itemId, registrationError)
                }

                val hasHost = askForHost(bindings, conn, setup)
                if (!hasHost) log.info("No tray host is registered yet")
                SniTrayImpl(
                    bindings, conn, itemId, builder, hasHost,
                    registrationRefused = registrationError != null && registrationError !in NO_OWNER_ERRORS,
                )
            }
        }

        /**
         * NameOwnerChanged, to register again when the watcher restarts (issue
         * #10) and to recover the cold-start case, and the host signals of
         * either watcher. [dispatchOne] filters what they let through.
         */
        private val MATCH_RULES: List<String> = listOf(
            "type='signal',sender='org.freedesktop.DBus'," +
                "interface='org.freedesktop.DBus',member='NameOwnerChanged'",
        ) + WATCHER_NAMES.flatMap { watcher ->
            HOST_SIGNALS.map { "type='signal',sender='$watcher',interface='$watcher',member='$it'" }
        }

        /** `Properties.Get` of the watcher's IsStatusNotifierHostRegistered, or null when it could not be built. */
        private fun newHostQuery(bindings: DBusBindings, watcher: String, arena: Arena): MemorySegment? =
            newWatcherCall(bindings, watcher, "org.freedesktop.DBus.Properties", "Get",
                listOf(watcher, "IsStatusNotifierHostRegistered"), arena)

        /** The watcher's RegisterStatusNotifierItem for [itemId]. [watcher] also names its interface. */
        private fun newRegistration(bindings: DBusBindings, watcher: String, itemId: String, arena: Arena): MemorySegment? =
            newWatcherCall(bindings, watcher, watcher, "RegisterStatusNotifierItem", listOf(itemId), arena)

        private fun newWatcherCall(
            bindings: DBusBindings,
            watcher: String,
            iface: String,
            member: String,
            arguments: List<String>,
            arena: Arena,
        ): MemorySegment? {
            val msg = bindings.handle("dbus_message_new_method_call").invokeExact(
                arena.allocateUtf8(watcher), arena.allocateUtf8("/StatusNotifierWatcher"),
                arena.allocateUtf8(iface), arena.allocateUtf8(member),
            ) as MemorySegment
            if (msg.address() == 0L) return null
            val iter = arena.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_init_append").invokeExact(msg, iter) as Unit
            for (argument in arguments) {
                val ptr = arena.allocate(ValueLayout.ADDRESS)
                ptr.set(ValueLayout.ADDRESS, 0, arena.allocateUtf8(argument))
                bindings.handle("dbus_message_iter_append_basic")
                    .invokeExact(iter, DBusBindings.DBUS_TYPE_STRING.toInt(), ptr) as Int
            }
            return msg
        }

        /** The boolean in a reply to [newHostQuery]. A watcher that answers with anything else has not said no. */
        private fun readHostReply(bindings: DBusBindings, reply: MemorySegment, arena: Arena): Boolean {
            val argType = bindings.handle("dbus_message_iter_get_arg_type")
            val iter = arena.allocate(bindings.messageIterLayout)
            if ((bindings.handle("dbus_message_iter_init").invokeExact(reply, iter) as Int) == 0) return true
            // Checked first: recursing into a value that is no container ends the process.
            if ((argType.invokeExact(iter) as Int) != DBusBindings.DBUS_TYPE_VARIANT.toInt()) return true
            val value = arena.allocate(bindings.messageIterLayout)
            bindings.handle("dbus_message_iter_recurse").invokeExact(iter, value) as Unit
            if ((argType.invokeExact(value) as Int) != DBusBindings.DBUS_TYPE_BOOLEAN.toInt()) return true
            val out = arena.allocate(ValueLayout.JAVA_INT)
            bindings.handle("dbus_message_iter_get_basic").invokeExact(value, out) as Unit
            return out.get(ValueLayout.JAVA_INT, 0) != 0
        }

        /** The host query made while the tray is created, before there is an I/O thread to answer to. */
        private fun askForHost(bindings: DBusBindings, conn: MemorySegment, setup: Arena): Boolean {
            for (watcher in WATCHER_NAMES) {
                var registered = false
                val error = runCatching {
                    val msg = newHostQuery(bindings, watcher, setup) ?: return@runCatching ""
                    callBlocking(bindings, conn, msg, setup) { registered = readHostReply(bindings, it, setup) }
                }.getOrDefault("")
                if (error == null) return registered
                if (error !in NO_OWNER_ERRORS) return error !in NO_WATCHER_ERRORS
            }
            return false
        }

        /**
         * Send [msg], which this frees, wait for the reply and hand it to
         * [read]. Null on success, otherwise the D-Bus error name.
         */
        private inline fun callBlocking(
            bindings: DBusBindings,
            conn: MemorySegment,
            msg: MemorySegment,
            setup: Arena,
            read: (MemorySegment) -> Unit,
        ): String? {
            val error = setup.allocate(bindings.errorLayout)
            bindings.handle("dbus_error_init").invokeExact(error) as Unit
            val reply = bindings.handle("dbus_connection_send_with_reply_and_block").invokeExact(
                conn, msg, WATCHER_REPLY_TIMEOUT_MS, error,
            ) as MemorySegment
            bindings.handle("dbus_message_unref").invokeExact(msg) as Unit
            if (reply.address() != 0L) {
                try {
                    read(reply)
                } finally {
                    bindings.handle("dbus_message_unref").invokeExact(reply) as Unit
                }
            }
            if ((bindings.handle("dbus_error_is_set").invokeExact(error) as Int) == 0) return null
            // DBusError starts with its name, a const char*.
            val name = error.get(ValueLayout.ADDRESS, 0)
            val errorName = if (name.address() == 0L) "" else name.reinterpret(Long.MAX_VALUE).getString(0)
            freeError(bindings, error)
            return errorName
        }

        /**
         * Announce [itemId] to the StatusNotifierWatcher while the tray is
         * created. Every tray host in use owns `org.kde.StatusNotifierWatcher`,
         * so that comes first. The freedesktop name from the spec draft is
         * tried only when nobody owns the KDE one, which the bus answers at
         * once. Null on success, otherwise the D-Bus error name, or an empty
         * string when the call could not be made.
         */
        private fun registerBlocking(bindings: DBusBindings, conn: MemorySegment, itemId: String, setup: Arena): String? {
            var error: String? = ""
            for (watcher in WATCHER_NAMES) {
                error = runCatching {
                    val msg = newRegistration(bindings, watcher, itemId, setup) ?: return@runCatching ""
                    callBlocking(bindings, conn, msg, setup) {}
                }.getOrDefault("")
                if (error == null || error !in NO_OWNER_ERRORS) return error
            }
            return error
        }
    }
}
