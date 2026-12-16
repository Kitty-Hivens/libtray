package dev.hivens.libtray.windows

import dev.hivens.libtray.EventDispatcher
import dev.hivens.libtray.IconScaling
import dev.hivens.libtray.Tray
import dev.hivens.libtray.TrayBuilder
import dev.hivens.libtray.TrayEvent
import dev.hivens.libtray.TrayEventListener
import dev.hivens.libtray.TrayMenu
import dev.hivens.libtray.TrayMenuItem
import dev.hivens.libtray.TraySubscription
import dev.hivens.libtray.UpcallTarget
import dev.hivens.libtray.awaitPastInterrupt
import dev.hivens.libtray.joinPastInterrupt
import dev.hivens.libtray.snapshot
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Windows tray backend on top of `Shell_NotifyIcon` + a hidden top-level
 * window. Project Panama bindings only — no JNA, no
 * COM, no GDI+ — and one Panama upcall stub for the WndProc.
 *
 * Structural mirror of [dev.hivens.libtray.linux.SniTrayImpl]:
 *
 *   1. Bind [Win32Bindings] (kernel32 / user32 / shell32 / gdi32).
 *   2. Register a unique window class — name suffixed with PID + counter
 *      so multiple Tray instances in the same process don't collide on
 *      `RegisterClassExW`.
 *   3. Create a top-level window that is never shown. It receives the
 *      `WM_USER+1` dispatches from Shell_NotifyIcon, and unlike a
 *      message-only window it also gets the `TaskbarCreated` broadcast a
 *      restarted Explorer sends and can take the foreground, which the popup
 *      menu needs to close on a click elsewhere.
 *   4. Spin a daemon pump thread that drains the window's message queue
 *      via `GetMessageW` + `DispatchMessageW`.
 *   5. WndProc routes `WM_DESTROY` / `WM_USER+1` / `WM_COMMAND` and
 *      `TaskbarCreated` to Kotlin-side handlers; everything else gets
 *      `DefWindowProcW`.
 *   6. `Shell_NotifyIcon` NIM_ADD registers the icon (built from the
 *      builder's PNG via [iconPixels] and [createHicon]), or keeps trying while
 *      there is no shell to take it (see [putIconUp]). NIM_SETVERSION opts into
 *      the v4 mouse-message format, NIM_MODIFY carries later icon / tooltip
 *      changes, and NIM_DELETE removes the entry on [close].
 *
 * Menu: no HMENU is held across calls. [setMenu] only stores the
 * [TrayMenu]; the popup is built, tracked and destroyed inside
 * [showContextMenu] on each right-click, which is what keeps repeated
 * setMenu calls from leaking GDI handles.
 */
internal class Win32TrayImpl private constructor(
    private val bindings: Win32Bindings,
    private val classNameSeg: MemorySegment,
    private val hInstance: MemorySegment,
    private val initial: TrayBuilder,
) : Tray {

    private val log = LoggerFactory.getLogger("libtray.Win32Tray")

    private val open = AtomicBoolean(true)
    private val events = EventDispatcher("libtray-events-${ProcessHandle.current().pid()}")

    /**
     * The HWND for the hidden window. Set by the pump thread once
     * `CreateWindowExW` returns. Read by the main thread after the
     * [readyLatch] fires; written and read on the pump thread thereafter.
     *
     * Must be created on the pump thread because Win32 messages
     * (including the WM_USER+1 callbacks Shell_NotifyIcon dispatches for
     * mouse events) are posted to the *creating thread's* message queue.
     * If we created the window on the main thread but pumped on a
     * separate daemon, mouse callbacks would queue up on main forever
     * and the pump would see nothing — exactly the "icon visible, no
     * events" symptom seen on the first Windows test.
     */
    @Volatile private var hwnd: MemorySegment = MemorySegment.NULL

    /** The hidden window, for tests that post it the callbacks the shell would. */
    internal val windowHandle: MemorySegment get() = hwnd

    /**
     * Signals "pump thread has either created the window and offered the
     * shell the icon, or failed and is exiting". `await`'d in
     * [Companion.create] so the public `Tray.create` doesn't return a
     * Tray that's still mid-init.
     */
    private val readyLatch = CountDownLatch(1)

    /** Set true by the pump thread once the window is up, before the shell is offered the icon. */
    @Volatile private var windowUp: Boolean = false

    /** Set when create() returns this tray. Nobody can listen for events before that. */
    @Volatile private var handedOut: Boolean = false

    /** Whether the shell has taken the icon. Written by the pump thread. */
    @Volatile private var iconShown: Boolean = false

    /** Attempts left before [putIconUp] only waits for TaskbarCreated. Pump thread only. */
    private var retriesLeft: Int = ICON_RETRIES

    /** Whether NIM_SETVERSION took, which decides how a right click arrives. Pump thread only. */
    private var version4: Boolean = false

    /**
     * The id Windows gave the `TaskbarCreated` message, or 0 when registering
     * it failed. Pump thread only, set before the window exists.
     */
    private var taskbarCreated: Int = 0

    /**
     * Reusable NOTIFYICONDATAW struct. Allocated once on the bindings
     * arena, mutated for each NIM_ADD / NIM_MODIFY / NIM_DELETE call.
     * The shell takes a snapshot of the struct contents during each
     * Shell_NotifyIcon call, so reuse is safe.
     */
    private val notifyIconData: MemorySegment = bindings.arena.allocate(bindings.notifyIconDataLayout)

    /**
     * Guards [notifyIconData], [iconHandle] and the closing of the arena. The
     * setters may run on any thread and check [open] under it, and close()
     * clears [open] before taking it, so a setter holding it can rely on the
     * arena being open.
     */
    private val shellLock = Any()

    /** Call state for Shell_NotifyIconW and CreateIcon, which only run under [shellLock]. */
    private val shellCallState: MemorySegment = bindings.arena.allocate(Win32Bindings.CALL_STATE_LAYOUT)

    /** Call state for the calls only the pump thread makes. */
    private val pumpCallState: MemorySegment = bindings.arena.allocate(Win32Bindings.CALL_STATE_LAYOUT)

    /**
     * Currently-installed HICON. Replaced atomically when [setIcon]
     * fires; the prior HICON gets DestroyIcon'd on success so we don't
     * leak GDI handles. Initially holds the icon built from the
     * builder's iconBytes.
     */
    private val iconHandle = AtomicReference<MemorySegment?>(null)

    /** The HICON the shell has now, for tests that read its pixels back. */
    internal val currentIconHandle: MemorySegment? get() = iconHandle.get()

    /** Tracks the latest tooltip string for re-applying after setIcon. */
    @Volatile private var tooltip: String = initial.tooltip ?: ""

    /**
     * Latest menu set via [setMenu], or null if no menu attached. Stored
     * by reference rather than rebuilt-into-HMENU on each set: Win32
     * popup menus are short-lived (built on right-click, destroyed when
     * dismissed), so `setMenu` is just a state update — the HMENU is
     * constructed lazily inside [showContextMenu] each time the user
     * right-clicks the icon. Avoids the GDI handle leak that comes from
     * holding HMENUs across multiple setMenu calls.
     */
    @Volatile private var currentMenu: TrayMenu? = initial.menu?.snapshot()

    /** Background pump thread running the `GetMessageW` + `DispatchMessageW` loop. */
    private val pumpThread = Thread({ pumpLoop() }, "libtray-win32-${ProcessHandle.current().pid()}").apply {
        isDaemon = true
    }

    init {
        // Window creation, instance registration, Shell_NotifyIcon
        // NIM_ADD, and the pump loop ALL run on pumpThread — see the
        // comment on [hwnd] for why. Main thread blocks on [readyLatch]
        // inside Companion.create until the pump signals success/failure.
        pumpThread.start()
    }

    override val isOpen: Boolean get() = open.get()

    override val hasHost: Boolean get() = open.get() && iconShown

    override fun setTooltip(text: String): Boolean = synchronized(shellLock) {
        if (!open.get()) return false
        tooltip = text
        writeWideStringField(notifyIconData, "szTip", 128, text)
        // The struct now holds it for putIconUp, and a shell that is not
        // answering would only block this thread.
        if (!iconShown) return false
        notifyIconDataFlags(Win32Bindings.NIF_MESSAGE or Win32Bindings.NIF_ICON or Win32Bindings.NIF_TIP or Win32Bindings.NIF_SHOWTIP)
        shellNotifyIcon(Win32Bindings.NIM_MODIFY)
    }

    override fun setIcon(iconBytes: ByteArray): Boolean {
        if (!open.get()) return false
        if (iconBytes.isEmpty()) {
            log.warn("setIcon got no bytes, keeping the current icon")
            return false
        }
        // Scaling, decoding and the pixel conversion are plain JVM work and stay
        // outside the lock. CreateIcon runs under it, so close() cannot free the
        // arena between creating the HICON and handing it to the shell or
        // destroying it.
        // Null when the icon is past the pixel budget, which fit has already logged.
        val fitted = IconScaling.fit(iconBytes, initial.maxIconSize, log, initial.subsampleOversizedIcons) ?: return false
        val pixels = iconPixels(fitted) ?: run {
            log.warn("The new icon could not be converted for CreateIcon, setIcon ignored")
            return false
        }
        return synchronized(shellLock) {
            if (!open.get()) return false
            val newIcon = createHicon(pixels) ?: return false
            // Destroy the old icon only after the shell has the new one, so
            // the struct never points at a freed HICON.
            val prev = iconHandle.getAndSet(newIcon)
            notifyIconData.set(
                ValueLayout.ADDRESS,
                bindings.notifyIconDataLayout.byteOffset(MemoryLayout.PathElement.groupElement("hIcon")),
                newIcon,
            )
            notifyIconDataFlags(Win32Bindings.NIF_MESSAGE or Win32Bindings.NIF_ICON or Win32Bindings.NIF_TIP or Win32Bindings.NIF_SHOWTIP)
            val ok = iconShown && shellNotifyIcon(Win32Bindings.NIM_MODIFY)
            prev?.let(::destroyIcon)
            ok
        }
    }

    private fun destroyIcon(icon: MemorySegment) {
        if (icon.address() != 0L) runCatching { bindings.handle("DestroyIcon").invokeExact(icon) as Int }
    }

    override fun setMenu(menu: TrayMenu?): Boolean {
        if (!open.get()) return false
        // A copy, since the pump thread reads it at every right click, long
        // after the caller may have changed the lists it passed.
        currentMenu = if (menu == null) null else menu.snapshot() ?: run {
            log.warn("setMenu got a menu with a list emptied after it was built, keeping the current menu")
            return false
        }
        return true
    }

    override fun onEvent(listener: TrayEventListener): TraySubscription = events.subscribe(listener)

    override fun onEvent(executor: Executor, listener: TrayEventListener): TraySubscription =
        events.subscribe(listener, executor)

    override fun close() {
        if (!open.compareAndSet(true, false)) return
        events.close()
        // Remove the tray icon BEFORE tearing down the window — once the
        // HWND is destroyed the shell may still hold an entry pointed at
        // a stale handle, which can leave a ghost icon until the next
        // explorer.exe restart. NIM_DELETE first is the documented order.
        synchronized(shellLock) {
            runCatching { shellNotifyIcon(Win32Bindings.NIM_DELETE) }
            iconHandle.getAndSet(null)?.let(::destroyIcon)
        }
        // Post WM_CLOSE so the pump thread wakes up out of GetMessage
        // and exits cleanly. DefWindowProc translates WM_CLOSE -> DestroyWindow,
        // which fires WM_DESTROY on the same thread -> PostQuitMessage(0)
        // in the WndProc -> GetMessage returns 0 -> loop exits.
        // If a context menu is open, the pump thread is parked inside
        // TrackPopupMenu's own modal loop and will never see WM_CLOSE, so
        // the join below would time out for as long as the user
        // holds the menu. WM_CANCELMODE posted to the owner window is the
        // documented cross-thread way to cancel a tracked popup menu, so
        // TrackPopupMenu returns and the pump can then process WM_CLOSE.
        // (EndMenu would only end the CALLING thread's menu, not the pump's.)
        //
        // Only with a real window. PostMessageW treats a NULL hWnd as
        // PostThreadMessage to the CALLING thread -- so on the "window
        // creation failed, tear the half-built instance down" path this
        // would push WM_CANCELMODE and WM_CLOSE into the queue of whatever
        // thread called close(), which for a UI consumer is the EDT. The
        // pump has already exited in that case; there is nothing to signal.
        if (hwnd.address() != 0L) {
            runCatching {
                bindings.handle("PostMessageW").invokeExact(
                    hwnd, Win32Bindings.WM_CANCELMODE, 0L, 0L,
                ) as Int
            }
            runCatching {
                bindings.handle("PostMessageW").invokeExact(
                    hwnd, Win32Bindings.WM_CLOSE, 0L, 0L,
                ) as Int
            }
        }
        // Everything after the join frees what a live pump thread is still
        // using: its WndProc looks the instance up in HWND_INSTANCES, the class
        // cannot be unregistered while its window exists, and the arena cannot
        // close while GetMessageW holds the MSG buffer. Leak them instead.
        if (!pumpThread.joinPastInterrupt(PUMP_JOIN_TIMEOUT_MS)) {
            log.warn(
                "libtray-win32 did not stop within {} ms. Leaving its window class and native handles " +
                    "allocated, the icon is gone either way.",
                PUMP_JOIN_TIMEOUT_MS,
            )
            return
        }
        HWND_INSTANCES.remove(hwnd.address())
        // Class is per-instance; unregister so a fresh Tray.create can
        // re-register the same name without ERROR_CLASS_ALREADY_EXISTS.
        runCatching {
            bindings.handle("UnregisterClassW").invokeExact(classNameSeg, hInstance) as Int
        }
        // Release the bindings arena (downcall handles + the reusable
        // NOTIFYICONDATA struct). Safe now that the window is destroyed and the
        // pump thread joined, so no WndProc will dereference these handles
        // again. The process-wide WndProc upcall stub lives in its own arena
        // (ensureWndProcStub) and is deliberately left open. Under the lock, so
        // a setter that got past its own open check finishes first.
        synchronized(shellLock) { runCatching { bindings.arena.close() } }
    }

    // ── Shell_NotifyIcon helpers ─────────────────────────────────────────

    /** Callers hold [shellLock], which guards the struct and [shellCallState]. */
    private fun shellNotifyIcon(message: Int): Boolean {
        if (shellHook?.invoke() == false) return false
        return runCatching {
            (bindings.handle("Shell_NotifyIconW").invokeExact(shellCallState, message, notifyIconData) as Int) != 0
        }.getOrElse { t ->
            log.warn("Shell_NotifyIcon (msg={}) threw", message, t)
            false
        }
    }

    private fun initNotifyIconData(initialIcon: MemorySegment?) {
        val data = notifyIconData
        val layout = bindings.notifyIconDataLayout
        // Zero everything first — the struct is reused, and stale bits
        // in szInfo / guidItem fields would confuse the shell.
        for (i in 0 until layout.byteSize()) {
            data.set(ValueLayout.JAVA_BYTE, i, 0.toByte())
        }
        data.set(ValueLayout.JAVA_INT, off("cbSize"), layout.byteSize().toInt())
        data.set(ValueLayout.ADDRESS, off("hWnd"), hwnd)
        data.set(ValueLayout.JAVA_INT, off("uID"), Win32Bindings.TRAY_ICON_UID)
        data.set(ValueLayout.JAVA_INT, off("uCallbackMessage"), Win32Bindings.WM_TRAY_CALLBACK)
        data.set(ValueLayout.ADDRESS, off("hIcon"), initialIcon ?: MemorySegment.NULL)
        data.set(ValueLayout.JAVA_INT, off("uTimeoutOrVersion"), Win32Bindings.NOTIFYICON_VERSION_4)
        writeWideStringField(data, "szTip", 128, tooltip)
        notifyIconDataFlags(Win32Bindings.NIF_MESSAGE or Win32Bindings.NIF_ICON or Win32Bindings.NIF_TIP or Win32Bindings.NIF_SHOWTIP)
    }

    /** Mutate just the uFlags field — every NIM_MODIFY needs the flags it wants applied. */
    private fun notifyIconDataFlags(flags: Int) {
        notifyIconData.set(ValueLayout.JAVA_INT, off("uFlags"), flags)
    }

    private fun off(name: String): Long =
        bindings.notifyIconDataLayout.byteOffset(MemoryLayout.PathElement.groupElement(name))

    /**
     * Write a wide-string into a fixed-size WCHAR array field, NUL-padded
     * to the field length, cut by [win32FieldText] so there's room for the
     * terminator. Used for szTip and friends.
     */
    private fun writeWideStringField(data: MemorySegment, fieldName: String, maxChars: Int, value: String) {
        val fieldOffset = off(fieldName)
        // Zero the whole field first to wipe any prior longer value.
        for (i in 0 until maxChars) {
            data.set(ValueLayout.JAVA_SHORT, fieldOffset + i * 2L, 0.toShort())
        }
        for ((i, ch) in win32FieldText(value, maxChars).withIndex()) {
            data.set(ValueLayout.JAVA_SHORT, fieldOffset + i * 2L, ch.code.toShort())
        }
    }

    // ── PNG → HICON conversion ───────────────────────────────────────────
    //
    // Decode via ImageIO (zero-extra-deps; libtray's Linux backend uses the
    // same path), convert ARGB->BGRA, call CreateIcon. With a 32bpp icon +
    // a zero AND mask, modern Windows uses the alpha channel for
    // transparency.
    //
    // Row order is top-down: CreateIcon builds DDBs (it calls CreateBitmap
    // internally), and DDB scanlines run top-to-bottom. The bottom-up
    // default only applies to DIBs (CreateDIBitmap with positive height).
    // Feeding bottom-up rows here paints the glyph upside down (issue #4).

    /** An icon converted to the two bitmaps CreateIcon takes. */
    private class IconPixels(val width: Int, val height: Int, val xorBytes: ByteArray, val andBytes: ByteArray)

    /** Decode [bytes] and convert them for CreateIcon. JVM work only, no native call. */
    private fun iconPixels(bytes: ByteArray): IconPixels? {
        val img = runCatching { IconScaling.decode(bytes, initial.subsampleOversizedIcons, log) }.getOrNull() ?: run {
            log.warn("ImageIO could not decode PNG ({} bytes)", bytes.size)
            return null
        }
        val w = img.width
        val h = img.height
        if (w <= 0 || h <= 0 || w > 256 || h > 256) {
            log.warn("PNG dimensions out of range: {}x{} (expected 1..256)", w, h)
            return null
        }
        val argb = IntArray(w * h)
        img.getRGB(0, 0, w, h, argb, 0, w)

        // XOR bits = BGRA, top-down (see row-order note above).
        val xorBytes = ByteArray(w * h * 4)
        for (y in 0 until h) {
            val srcRowStart = y * w
            val dstRowStart = y * w * 4
            for (x in 0 until w) {
                val px = argb[srcRowStart + x]
                val a = (px ushr 24) and 0xff
                val r = (px ushr 16) and 0xff
                val g = (px ushr 8) and 0xff
                val b = px and 0xff
                xorBytes[dstRowStart + x * 4    ] = b.toByte()
                xorBytes[dstRowStart + x * 4 + 1] = g.toByte()
                xorBytes[dstRowStart + x * 4 + 2] = r.toByte()
                xorBytes[dstRowStart + x * 4 + 3] = a.toByte()
            }
        }

        // AND mask: 1bpp, scanlines aligned to 4-byte boundary. All zeros
        // tells Windows "use alpha from XOR bits"; correct on Vista+.
        val maskScanline = ((w + 31) / 32) * 4
        val andBytes = ByteArray(maskScanline * h)
        return IconPixels(w, h, xorBytes, andBytes)
    }

    /** CreateIcon from converted pixels. Callers hold [shellLock], since this uses the arena. */
    private fun createHicon(pixels: IconPixels): MemorySegment? {
        // Confined arena for the bitmap bytes. CreateIcon copies them
        // into the icon resource synchronously, so we can free as soon
        // as the call returns. Without this they'd accumulate in
        // bindings.arena (shared, JVM-lifetime) on every setIcon call,
        // about 4KB per 32x32 update, which adds up on apps that animate
        // the tray glyph.
        val createIcon = bindings.handle("CreateIcon")
        val hicon = Arena.ofConfined().use { tmp ->
            val xorSeg = tmp.allocate(pixels.xorBytes.size.toLong())
            xorSeg.asByteBuffer().put(pixels.xorBytes)
            val andSeg = tmp.allocate(pixels.andBytes.size.toLong())
            andSeg.asByteBuffer().put(pixels.andBytes)
            createIcon.invokeExact(
                shellCallState, hInstance, pixels.width, pixels.height, 1.toByte(), 32.toByte(), andSeg, xorSeg,
            ) as MemorySegment
        }
        if (hicon.address() == 0L) {
            log.warn("CreateIcon returned NULL (GetLastError={})", Win32Bindings.lastError(shellCallState))
            return null
        }
        return hicon
    }

    // ── Background dispatch loop ─────────────────────────────────────────

    private fun pumpLoop() {
        // ── Phase 1: bring up window + tray icon (this thread!) ───────────
        // Done here rather than in the constructor because Win32 messages
        // (the WM_USER+1 callbacks Shell_NotifyIcon dispatches for mouse
        // events) queue up to the *creating* thread. We pump on this
        // thread, so we MUST create the window on this thread too.
        taskbarCreated = registerTaskbarCreated()
        val createdHwnd = createHiddenWindow()
        if (createdHwnd == null || createdHwnd.address() == 0L) {
            log.warn("CreateWindowExW failed on pump thread (GetLastError={})", Win32Bindings.lastError(pumpCallState))
            readyLatch.countDown()
            return
        }
        hwnd = createdHwnd
        windowUp = true
        HWND_INSTANCES[createdHwnd.address()] = this
        log.info("Win32 tray window up: hwnd=0x{}", createdHwnd.address().toString(16))
        allowTaskbarCreated(createdHwnd)

        val initialPixels = IconScaling.fit(initial.iconBytes, initial.maxIconSize, log, initial.subsampleOversizedIcons)
            ?.let(::iconPixels)
        // Under the lock and only while open. Once a create() that gave up on a
        // slow startup has called close(), an icon added here would outlive the
        // tray close() just tore down, whichever of the two got the lock first.
        val stillOpen = synchronized(shellLock) {
            if (!open.get()) return@synchronized false
            val initialIcon = initialPixels?.let(::createHicon)
            if (initialIcon == null) {
                log.warn("The initial icon could not be created, the tray entry will register without one")
            } else {
                iconHandle.set(initialIcon)
            }
            initNotifyIconData(initialIcon)
            putIconUp()
            true
        }
        if (!stillOpen) {
            // close() may have run before the window existed and posted nothing
            // that would end this thread, so take the window down here. Anything
            // it did post goes away with the window.
            runCatching { bindings.handle("DestroyWindow").invokeExact(createdHwnd) as Int }
            HWND_INSTANCES.remove(createdHwnd.address())
            readyLatch.countDown()
            return
        }

        readyLatch.countDown()

        // ── Phase 2: drain message queue until WM_QUIT ────────────────────
        // GetMessage sleeps until there is a message, so an idle tray costs no
        // wakeups. close() ends the loop by destroying the window, whose
        // WM_DESTROY posts the WM_QUIT that makes GetMessage return 0.
        val msg = bindings.arena.allocate(bindings.msgLayout)
        val getMessage = bindings.handle("GetMessageW")
        val translateMessage = bindings.handle("TranslateMessage")
        val dispatchMessage = bindings.handle("DispatchMessageW")
        while (true) {
            try {
                val got = getMessage.invokeExact(
                    pumpCallState,
                    msg,
                    MemorySegment.NULL,                      // any of this thread's windows
                    0,                                        // wMsgFilterMin
                    0,                                        // wMsgFilterMax
                ) as Int
                if (got == 0) return
                check(got != -1) { "GetMessageW failed (GetLastError=${Win32Bindings.lastError(pumpCallState)})" }
                translateMessage.invokeExact(msg) as Int
                dispatchMessage.invokeExact(msg) as Long
            } catch (t: Throwable) {
                log.warn("Win32 pump iteration threw: {}", t.toString())
                log.debug("Win32 pump iteration threw", t)
                if (!open.get()) return
                // Back off. Without this a permanently-failing call spins this
                // daemon thread at 100% for the life of the process, writing a
                // warn line per iteration.
                Thread.sleep(500)
            }
        }
    }

    /**
     * Create the hidden top-level HWND. Runs on the pump thread (see
     * thread-affinity comment on [hwnd]). All other window-init work
     * (class registration, hInstance lookup) happened on the main
     * thread inside [Companion.createInternal] — that work is per-process
     * and thread-safe.
     *
     * Without WS_VISIBLE and never passed to ShowWindow, it has no screen
     * presence. It has no parent, since a message-only window (parent
     * HWND_MESSAGE) gets no broadcasts and cannot take the foreground.
     */
    private fun createHiddenWindow(): MemorySegment? {
        return runCatching {
            val windowName = allocateUtf16(bindings.arena, initial.title)
            bindings.handle("CreateWindowExW").invokeExact(
                pumpCallState,
                Win32Bindings.WS_EX_TOOLWINDOW,         // dwExStyle
                classNameSeg,                           // lpClassName
                windowName,                             // lpWindowName
                0,                                      // dwStyle, not WS_VISIBLE
                0, 0, 0, 0,                            // x, y, w, h (never shown)
                MemorySegment.NULL,                     // hWndParent, top-level
                MemorySegment.NULL,                     // hMenu
                hInstance,                              // hInstance
                MemorySegment.NULL,                     // lpParam
            ) as MemorySegment
        }.onFailure { log.warn("CreateWindowExW threw", it) }.getOrNull()
    }

    /** The id of the message a restarted Explorer broadcasts, or 0 if Windows did not give one. */
    private fun registerTaskbarCreated(): Int {
        val id = runCatching {
            Arena.ofConfined().use { tmp ->
                bindings.handle("RegisterWindowMessageW").invokeExact(allocateUtf16(tmp, "TaskbarCreated")) as Int
            }
        }.getOrDefault(0)
        if (id == 0) log.warn("RegisterWindowMessageW(TaskbarCreated) failed, the icon will not come back after an Explorer restart")
        return id
    }

    /**
     * Let TaskbarCreated through when this process runs elevated. Windows
     * drops messages a lower integrity process such as Explorer sends to it
     * unless the window allows them.
     */
    private fun allowTaskbarCreated(window: MemorySegment) {
        if (taskbarCreated == 0) return
        val ok = runCatching {
            bindings.handle("ChangeWindowMessageFilterEx").invokeExact(
                pumpCallState, window, taskbarCreated, Win32Bindings.MSGFLT_ALLOW, MemorySegment.NULL,
            ) as Int
        }.getOrDefault(0)
        if (ok == 0) log.debug("ChangeWindowMessageFilterEx failed (GetLastError={})", Win32Bindings.lastError(pumpCallState))
    }

    /**
     * Offer the shell the icon, with the pixels, tooltip and callback the
     * struct holds. Runs at creation, and again when Explorer announces a new
     * taskbar, which knows nothing of the old entry.
     *
     * An application started at login can be ahead of Explorer, or find it too
     * busy to answer, and a TaskbarCreated it was not there for does not come
     * again. So a refusal is followed by another attempt a second later, for
     * [ICON_RETRIES] of them. After that only TaskbarCreated brings one.
     * Pump thread only, since the timer belongs to the window.
     */
    private fun putIconUp(): Unit = synchronized(shellLock) {
        if (!open.get()) return
        notifyIconDataFlags(Win32Bindings.NIF_MESSAGE or Win32Bindings.NIF_ICON or Win32Bindings.NIF_TIP or Win32Bindings.NIF_SHOWTIP)
        val added = shellNotifyIcon(Win32Bindings.NIM_ADD)
        val addError = if (added) 0 else Win32Bindings.lastError(shellCallState)
        // Windows also sends TaskbarCreated when the display DPI changes, with
        // the icon still in place. NIM_ADD fails then and NIM_MODIFY does not.
        // Not after a timeout: a shell that hangs would hold the lock twice as
        // long, and the retry finds an icon it took after all.
        val shown = added || (addError != Win32Bindings.ERROR_TIMEOUT && shellNotifyIcon(Win32Bindings.NIM_MODIFY))
        if (shown) {
            // NIM_SETVERSION must come AFTER NIM_ADD per MSDN. It switches
            // the icon entry to NOTIFYICON_VERSION_4 mouse-message format.
            version4 = shellNotifyIcon(Win32Bindings.NIM_SETVERSION)
            log.info("The notification area has the icon (added={}, version 4={})", added, version4)
        } else if (retriesLeft > 0) {
            if (retriesLeft == ICON_RETRIES) log.warn("The shell did not take the icon (GetLastError={}), trying again", addError)
            retriesLeft--
            val timer = bindings.handle("SetTimer").invokeExact(hwnd, RETRY_TIMER, ICON_RETRY_MS, MemorySegment.NULL) as Long
            if (timer == 0L) log.warn("SetTimer failed, the icon waits for the next TaskbarCreated")
        } else {
            log.warn("The shell still does not take the icon (GetLastError={}), waiting for a new taskbar", addError)
        }
        if (iconShown == shown) return
        iconShown = shown
        if (handedOut) fire(TrayEvent.HostChanged(shown))
    }

    // ── WndProc dispatch (called from the upcall stub) ───────────────────
    //
    // Returns the LRESULT for the message. Most paths chain to
    // DefWindowProcW; the ones we explicitly handle take the bypass.

    private fun handleMessage(uMsg: Int, wParam: Long, lParam: Long): Long = when {
        // Compared before anything else, and only when registered: an
        // unregistered id of 0 would match WM_NULL.
        taskbarCreated != 0 && uMsg == taskbarCreated -> {
            retriesLeft = ICON_RETRIES
            putIconUp()
            0L
        }
        else -> handleFixedMessage(uMsg, wParam, lParam)
    }

    private fun handleFixedMessage(uMsg: Int, wParam: Long, lParam: Long): Long = when (uMsg) {
        Win32Bindings.WM_DESTROY -> {
            // Window's gone — schedule pump exit. The WM_QUIT this posts
            // is what the pump loop above breaks on.
            runCatching {
                bindings.handle("PostQuitMessage").invokeExact(0) as Unit
            }
            0L
        }

        // Shell_NotifyIcon callback. With NOTIFYICON_VERSION_4 (set
        // during init), the dispatch format is:
        //   wParam = (LOWORD = x, HIWORD = y) cursor position in screen pixels
        //   lParam = (LOWORD = mouse event id, HIWORD = our icon uID)
        // When NIM_SETVERSION failed, the legacy format applies: lParam is the
        // mouse message and wParam the icon uID, with no position at all.
        Win32Bindings.WM_TRAY_CALLBACK -> {
            when (lowWordSigned(lParam)) {
                Win32Bindings.WM_LBUTTONUP -> fire(TrayEvent.Activated)
                Win32Bindings.WM_MBUTTONUP -> fire(TrayEvent.MiddleActivated)
                // A version 4 shell sends WM_RBUTTONUP and then WM_CONTEXTMENU
                // for one right click, and WM_CONTEXTMENU alone for Shift+F10
                // or the menu key. Opening on both would track the popup twice.
                Win32Bindings.WM_CONTEXTMENU -> if (version4) showContextMenu(lowWordSigned(wParam), highWordSigned(wParam))
                Win32Bindings.WM_RBUTTONUP -> if (!version4) {
                    // Where the cursor was when the shell posted the callback,
                    // as the legacy format leaves it to the receiver to ask.
                    val pos = messagePos()
                    showContextMenu(lowWordSigned(pos), highWordSigned(pos))
                }
            }
            0L
        }

        Win32Bindings.WM_TIMER -> {
            if (wParam == RETRY_TIMER) {
                // It would fire again every second otherwise. putIconUp sets it anew if needed.
                bindings.handle("KillTimer").invokeExact(hwnd, RETRY_TIMER) as Int
                putIconUp()
            }
            0L
        }

        // DefWindowProc turns WM_CLOSE into DestroyWindow, which would end the
        // pump with the icon still up. The window is top-level, so other
        // processes can post this (taskkill without /F does). Only close() may
        // end it, and close() clears open before it posts WM_CLOSE.
        Win32Bindings.WM_CLOSE -> if (open.get()) 0L else defWindowProc(uMsg, wParam, lParam)

        // Menu item clicked via the legacy WM_COMMAND path — only fires
        // if we ever pass TrackPopupMenu without TPM_RETURNCMD. We use
        // TPM_RETURNCMD, so the selection comes back from TrackPopupMenu
        // as its return value and this branch shouldn't fire. Defensive.
        Win32Bindings.WM_COMMAND -> 0L

        else -> defWindowProc(uMsg, wParam, lParam)
    }

    /** `GetMessagePos`: the screen position of the cursor when the message being handled was posted. */
    private fun messagePos(): Long = runCatching {
        (bindings.handle("GetMessagePos").invokeExact() as Int).toLong() and 0xffffffffL
    }.getOrDefault(0L)

    private fun lowWordSigned(value: Long): Int = (value and 0xffff).toShort().toInt()
    private fun highWordSigned(value: Long): Int = ((value shr 16) and 0xffff).toShort().toInt()

    /**
     * Build an HMENU from [currentMenu] and pop it at the cursor. Blocks
     * the pump thread until the user picks an item or dismisses the
     * menu — TrackPopupMenu pumps its own messages internally, so the
     * window stays responsive. Selected libtray ids fire as
     * [TrayEvent.MenuItemSelected]; dismissals fire nothing.
     *
     * No menu set → no popup. Standard behaviour: an empty right-click
     * surface is less surprising than an empty popup that opens and
     * immediately closes.
     *
     * [TrayEvent.MenuRequested] fires first, menu or not: it reports that
     * the user asked for the menu. Listeners get it on the event thread, so
     * nothing guarantees it lands before the popup opens.
     */
    private fun showContextMenu(x: Int, y: Int) {
        fire(TrayEvent.MenuRequested)
        val menu = currentMenu ?: return
        if (menu.items.isEmpty()) return

        // Per MSDN: SetForegroundWindow before TrackPopupMenu, otherwise
        // clicks outside the menu don't dismiss it (the menu's owner
        // window has to be foreground for the standard "click-away
        // closes menu" behaviour to kick in).
        runCatching {
            bindings.handle("SetForegroundWindow").invokeExact(hwnd) as Int
        }

        // Confined arena for menu label strings. AppendMenuW (with
        // MF_STRING) copies the LPCWSTR contents into the menu's own
        // storage, so the labels only need to outlive the call —
        // releasing them after the loop avoids growing bindings.arena
        // by ~50 bytes per item on every right-click.
        Arena.ofConfined().use { tmpArena ->
            val cmdToId = HashMap<Int, String>()
            val nextCmd = AtomicInteger(0x1000)

            val rootHmenu = runCatching {
                bindings.handle("CreatePopupMenu").invokeExact() as MemorySegment
            }.getOrNull() ?: return
            if (rootHmenu.address() == 0L) return

            appendItems(rootHmenu, menu.items, cmdToId, nextCmd, tmpArena)

            val flags = Win32Bindings.TPM_RETURNCMD or Win32Bindings.TPM_RIGHTBUTTON
            val selected = runCatching {
                bindings.handle("TrackPopupMenu").invokeExact(
                    rootHmenu, flags, x, y, 0, hwnd, MemorySegment.NULL,
                ) as Int
            }.getOrDefault(0)
            // The TrackPopupMenu documentation asks for this: without a
            // message to the owner after the menu closes, the menu shown the
            // next time can appear and vanish at once.
            runCatching {
                bindings.handle("PostMessageW").invokeExact(hwnd, Win32Bindings.WM_NULL, 0L, 0L) as Int
            }

            // DestroyMenu on the root walks any submenus attached via
            // MF_POPUP — that frees the whole HMENU tree in one call.
            // Per Win32 docs, calling DestroyMenu on an already-attached
            // submenu is forbidden, so we never track them separately.
            runCatching { bindings.handle("DestroyMenu").invokeExact(rootHmenu) as Int }

            if (selected != 0) {
                val libtrayId = cmdToId[selected]
                if (libtrayId != null) {
                    fire(TrayEvent.MenuItemSelected(libtrayId))
                }
            }
        }
    }

    /**
     * Recursively append [items] into [parent] HMENU. Standard items get
     * a fresh command id (0x1000+counter) so TrackPopupMenu's return
     * value can be looked up against [cmdToId] to recover the libtray
     * id. Submenus get a child HMENU built recursively.
     *
     * Label segments are allocated from [tmpArena] — the caller owns
     * the arena and closes it after TrackPopupMenu returns; AppendMenuW
     * has already copied each label into the menu's internal storage by
     * then.
     */
    private fun appendItems(
        parent: MemorySegment,
        items: List<TrayMenuItem>,
        cmdToId: HashMap<Int, String>,
        nextCmd: AtomicInteger,
        tmpArena: Arena,
    ) {
        val appendMenu = bindings.handle("AppendMenuW")
        for (item in items) {
            when (item) {
                is TrayMenuItem.Separator -> {
                    runCatching {
                        appendMenu.invokeExact(parent, Win32Bindings.MF_SEPARATOR, 0L, MemorySegment.NULL) as Int
                    }
                }
                is TrayMenuItem.Standard -> {
                    val cmd = nextCmd.getAndIncrement()
                    cmdToId[cmd] = item.id
                    val labelSeg = allocateUtf16(tmpArena, win32MenuLabel(item.label))
                    var flags = Win32Bindings.MF_STRING
                    if (!item.enabled) flags = flags or Win32Bindings.MF_GRAYED
                    runCatching {
                        appendMenu.invokeExact(parent, flags, cmd.toLong(), labelSeg) as Int
                    }
                }
                is TrayMenuItem.Submenu -> {
                    val child = runCatching {
                        bindings.handle("CreatePopupMenu").invokeExact() as MemorySegment
                    }.getOrNull()
                    if (child != null && child.address() != 0L) {
                        appendItems(child, item.items, cmdToId, nextCmd, tmpArena)
                        val labelSeg = allocateUtf16(tmpArena, win32MenuLabel(item.label))
                        var flags = Win32Bindings.MF_POPUP or Win32Bindings.MF_STRING
                        if (!item.enabled) flags = flags or Win32Bindings.MF_GRAYED
                        runCatching {
                            appendMenu.invokeExact(parent, flags, child.address(), labelSeg) as Int
                        }
                    }
                }
            }
        }
    }

    private fun defWindowProc(uMsg: Int, wParam: Long, lParam: Long): Long =
        bindings.handle("DefWindowProcW").invokeExact(hwnd, uMsg, wParam, lParam) as Long

    private fun fire(event: TrayEvent) = events.fire(event)

    internal companion object {
        private val log = LoggerFactory.getLogger("libtray.Win32Tray")
        private val classCounter = AtomicInteger(0)

        /** Id of the timer behind [putIconUp]'s retries. The window has no other. */
        private const val RETRY_TIMER: Long = 1
        private const val ICON_RETRY_MS: Int = 1_000
        private const val ICON_RETRIES: Int = 60

        /** For tests: runs before each Shell_NotifyIcon call. It can block as a hung shell does, or return false to refuse. */
        @Volatile internal var shellHook: (() -> Boolean)? = null

        /** How long close() waits for the pump thread before leaving its resources allocated. */
        private const val PUMP_JOIN_TIMEOUT_MS: Long = 2_000

        /** How long create() waits for the pump thread to bring the window and icon up. */
        private const val READY_TIMEOUT_MS: Long = 5_000

        /** The one upcall libtray needs on Windows: the OS calls it for every message to our windows. */
        internal val WND_PROC = UpcallTarget(Win32TrayImpl::class.java, "wndProcEntry", Win32Bindings.WNDPROC_DESCRIPTOR)

        /**
         * HWND address → instance map. The WndProc upcall stub gets
         * called by Windows with the HWND as its first argument; we
         * look up the matching Tray instance to dispatch into. Static
         * because the upcall stub is process-wide; instance state lives
         * here.
         */
        private val HWND_INSTANCES = ConcurrentHashMap<Long, Win32TrayImpl>()

        /**
         * Single process-wide upcall stub for WndProc. Created lazily on
         * the first [create] call — Linker.upcallStub allocates from the
         * arena, and we keep both alive for the JVM lifetime since the OS
         * may dispatch into the stub at any time during a Tray's life.
         *
         * The stub bridges to [wndProcEntry] via a static method handle.
         */
        @Volatile private var wndProcStub: MemorySegment? = null
        @Volatile private var wndProcArena: Arena? = null

        /**
         * Static entry point the WndProc upcall stub bridges to. Looks
         * up the per-HWND Win32TrayImpl and forwards. If no instance is
         * registered (e.g. the OS dispatched a CREATE message before we
         * recorded the mapping), we DefWindowProc out of an immutable
         * fallback path.
         */
        @JvmStatic
        fun wndProcEntry(hwnd: MemorySegment, uMsg: Int, wParam: Long, lParam: Long): Long {
            val inst = HWND_INSTANCES[hwnd.address()]
            if (inst != null) {
                return try {
                    inst.handleMessage(uMsg, wParam, lParam)
                } catch (t: Throwable) {
                    log.warn("WndProc dispatch threw, falling back to DefWindowProc", t)
                    // Not the instance's handle: that may be what just threw, and
                    // an exception leaving this upcall ends the JVM.
                    wndProcDefaultFallback(hwnd, uMsg, wParam, lParam)
                }
            }
            // No instance recorded yet — happens for the WM_GETMINMAXINFO
            // / WM_NCCREATE messages CreateWindowExW fires before
            // returning. DefWindowProc gives sane defaults for all of them.
            return wndProcDefaultFallback(hwnd, uMsg, wParam, lParam)
        }

        /**
         * DefWindowProc for messages with no instance yet, and the fallback when
         * an instance's dispatch throws. Resolved onto the same process-lifetime
         * arena as the WndProc stub.
         *
         * It must NOT come from a Win32Bindings instance: those arenas are
         * per-Tray and are closed by close() and by the failed-create path,
         * while this handle is reachable from the process-wide upcall stub
         * for as long as any window exists. A handle whose arena has been
         * closed throws on invoke, the fallback swallows that and returns 0,
         * and returning 0 from WM_NCCREATE makes CreateWindowExW fail -- so a
         * second Tray.create would silently produce no window.
         */
        @Volatile private var defWindowProcHandle: MethodHandle? = null

        private fun wndProcDefaultFallback(
            hwnd: MemorySegment, uMsg: Int, wParam: Long, lParam: Long,
        ): Long {
            val h = defWindowProcHandle ?: return 0L
            return try {
                h.invokeExact(hwnd, uMsg, wParam, lParam) as Long
            } catch (_: Throwable) {
                0L
            }
        }

        fun create(builder: TrayBuilder): Tray? {
            val bindings = Win32Bindings.load() ?: run {
                log.info("Win32 DLLs not loadable — Win32 tray unavailable")
                return null
            }

            var constructed = false
            val tray = runCatching {
                createInternal(bindings, builder) { constructed = true }
            }.onFailure { t ->
                log.warn("Win32 tray construction threw", t)
            }.getOrNull()
            // Once an instance exists its close() owns the arena, and may have
            // left it open on purpose for a pump thread that is still running.
            // Before that, nothing else will ever close it.
            if (tray == null && !constructed) runCatching { bindings.arena.close() }
            return tray
        }

        private fun createInternal(bindings: Win32Bindings, builder: TrayBuilder, onConstructed: () -> Unit): Tray? {
            val arena = bindings.arena

            // hInstance — HMODULE of the calling EXE. Passing NULL to
            // GetModuleHandleW returns the EXE that owns the JVM process.
            // Process-wide handle, safe to acquire on any thread.
            val hInstance = bindings.handle("GetModuleHandleW")
                .invokeExact(MemorySegment.NULL) as MemorySegment
            if (hInstance.address() == 0L) {
                log.warn("GetModuleHandleW returned NULL")
                return null
            }

            // Build the WndProc upcall stub once per JVM, lazily.
            val (stub, _) = ensureWndProcStub() ?: run {
                log.warn("Could not create WndProc upcall stub")
                return null
            }

            // Window class registration is per-process and thread-safe;
            // doing it on the main thread (here) keeps the pump thread's
            // entry path lean. CreateWindowExW itself has to wait until
            // the pump thread runs — that's done inside Win32TrayImpl's
            // pumpLoop, see the thread-affinity comment on [hwnd].
            val className = "LibtrayWin32-${ProcessHandle.current().pid()}-${classCounter.incrementAndGet()}"
            val classNameSeg = allocateUtf16(arena, className)

            val wc = arena.allocate(bindings.wndClassExWLayout)
            val layout = bindings.wndClassExWLayout
            fun off(name: String): Long = layout.byteOffset(MemoryLayout.PathElement.groupElement(name))
            wc.set(ValueLayout.JAVA_INT, off("cbSize"), layout.byteSize().toInt())
            wc.set(ValueLayout.JAVA_INT, off("style"), 0)
            wc.set(ValueLayout.ADDRESS, off("lpfnWndProc"), stub)
            wc.set(ValueLayout.JAVA_INT, off("cbClsExtra"), 0)
            wc.set(ValueLayout.JAVA_INT, off("cbWndExtra"), 0)
            wc.set(ValueLayout.ADDRESS, off("hInstance"), hInstance)
            wc.set(ValueLayout.ADDRESS, off("hIcon"), MemorySegment.NULL)
            wc.set(ValueLayout.ADDRESS, off("hCursor"), MemorySegment.NULL)
            wc.set(ValueLayout.ADDRESS, off("hbrBackground"), MemorySegment.NULL)
            wc.set(ValueLayout.ADDRESS, off("lpszMenuName"), MemorySegment.NULL)
            wc.set(ValueLayout.ADDRESS, off("lpszClassName"), classNameSeg)
            wc.set(ValueLayout.ADDRESS, off("hIconSm"), MemorySegment.NULL)

            val callState = arena.allocate(Win32Bindings.CALL_STATE_LAYOUT)
            val atom = bindings.handle("RegisterClassExW").invokeExact(callState, wc) as Short
            if (atom.toInt() == 0) {
                log.warn("RegisterClassExW failed (GetLastError={})", Win32Bindings.lastError(callState))
                return null
            }
            log.info("Win32 window class registered: {}", className)

            val instance = Win32TrayImpl(bindings, classNameSeg, hInstance, builder)
            onConstructed()
            // Wait for the pump thread to finish window creation and
            // offer the icon before handing the Tray back to the caller. 5s
            // is generous, since these calls return synchronously from the
            // shell and complete in the millisecond range when they
            // succeed at all.
            val ready = instance.readyLatch.awaitPastInterrupt(READY_TIMEOUT_MS)
            if (!instance.windowUp) {
                log.warn("The Win32 tray window did not come up (timed out={})", !ready)
                instance.close()
                return null
            }
            // Shell_NotifyIcon waits several seconds for a shell that hangs, as
            // Explorer can at login. The pump thread goes on offering the icon.
            if (!ready) log.warn("The shell has not answered within {} ms, the icon follows once it does", READY_TIMEOUT_MS)
            instance.handedOut = true
            return instance
        }

        /**
         * Lazy upcall-stub factory. Allocates the stub from a long-lived
         * Arena (`Arena.ofShared`) — the OS may call back into the stub
         * at any time during a window's lifetime, so the stub MUST
         * outlive every window. Cached so multiple Tray instances share
         * the single stub instead of each allocating its own.
         */
        @Synchronized
        private fun ensureWndProcStub(): Pair<MemorySegment, Arena>? {
            wndProcStub?.let { stub -> wndProcArena?.let { arena -> return stub to arena } }
            return runCatching {
                val arena = Arena.ofShared()
                val stub = WND_PROC.stub(arena)
                // Same arena, so the fallback stays callable for as long as
                // the stub the OS holds -- see defWindowProcHandle's KDoc.
                defWindowProcHandle = SymbolLookup.libraryLookup("user32", arena)
                    .find("DefWindowProcW")
                    .map { symbol ->
                        Linker.nativeLinker().downcallHandle(symbol, Win32Bindings.WNDPROC_DESCRIPTOR)
                    }
                    .orElse(null)
                wndProcStub = stub
                wndProcArena = arena
                stub to arena
            }.onFailure {
                log.warn("WndProc upcall stub creation failed", it)
            }.getOrNull()
        }

        /**
         * Allocate a null-terminated UTF-16LE string in the given arena.
         * Win32 wide-string APIs (`*W` suffix) read this format directly.
         */
        private fun allocateUtf16(arena: Arena, text: String): MemorySegment {
            val bytes = text.toByteArray(StandardCharsets.UTF_16LE)
            // +2 for the UTF-16 NUL terminator.
            val seg = arena.allocate((bytes.size + 2).toLong())
            seg.asByteBuffer().put(bytes)
            seg.set(ValueLayout.JAVA_SHORT, bytes.size.toLong(), 0.toShort())
            return seg
        }
    }
}

/**
 * [label] as `AppendMenuW` text that shows it literally. A single `&` marks
 * the next character as the access key and is not shown, a doubled one
 * shows as `&`.
 */
internal fun win32MenuLabel(label: String): String = label.replace("&", "&&")

/**
 * [value] cut to fit a WCHAR array of [maxChars] with its terminator. The
 * cut backs off by one when it would keep only the high half of a surrogate
 * pair, which the shell would draw as a stray glyph.
 */
internal fun win32FieldText(value: String, maxChars: Int): String {
    if (value.length < maxChars) return value
    val end = if (Character.isHighSurrogate(value[maxChars - 2])) maxChars - 2 else maxChars - 1
    return value.substring(0, end)
}
