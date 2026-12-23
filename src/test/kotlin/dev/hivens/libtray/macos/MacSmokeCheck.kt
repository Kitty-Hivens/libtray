package dev.hivens.libtray.macos

import dev.hivens.libtray.Tray
import dev.hivens.libtray.TrayBuilder
import dev.hivens.libtray.TrayEvent
import dev.hivens.libtray.TrayMenu
import dev.hivens.libtray.TrayMenuItem
import dev.hivens.libtray.expect
import dev.hivens.libtray.fail
import dev.hivens.libtray.solidPng
import dev.hivens.libtray.startWatchdog
import dev.hivens.libtray.step
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * Non-interactive macOS check for CI, run by `./gradlew macSmokeCheck`. With
 * no UI toolkit to run the Cocoa application, it creates its trays on the main
 * thread and runs `[NSApp run]` there itself, so it is a program launched with
 * -XstartOnFirstThread rather than a JUnit test.
 *
 * Clicks are built as `NSEvent`s in-process and sent straight to the click
 * overlay's mouse handlers, the path a real click takes once AppKit has hit
 * tested it. Posting them through the window server instead would need an
 * accessibility grant the runner does not have. Covered:
 *
 *  - create, update, and fire a menu item through AppKit
 *  - a large icon reaches the status button as given, and the button scales
 *    it down to fit
 *  - a second tray's menu item reaches that tray, not the first
 *  - bytes that are no icon replace it with the text placeholder
 *  - a setter on the main thread comes after the ones other threads queued
 *  - a tray in an application that is set up keeps its activation policy
 *  - primary press and release with macosMenuOnPrimaryClick false: Activated,
 *    and nothing when the release is away from the icon
 *  - middle release: MiddleActivated
 *  - wheel and touchpad scrolling in each direction: Scrolled
 *  - a press on the button itself, as VoiceOver does: Activated
 *  - right press opens the menu, and close() from the MenuRequested listener
 *    tears the item down while the menu is still tracking
 *  - close() from a background thread while the main thread runs the loop
 *
 * Exit code 0 means every step passed.
 */
fun main() {
    startWatchdog()

    val bindings = ObjcBindings.load() ?: fail("ObjcBindings.load returned null")
    val clicks = SyntheticClicks(bindings)

    val events = LinkedBlockingQueue<TrayEvent>()
    val tray = openTray(menuOnPrimaryClick = false)
    tray.onEvent { events.add(it) }
    step("created")

    check(tray.setTooltip("updated")) { "setTooltip" }
    check(tray.setIcon(solidPng(22))) { "setIcon" }
    check(tray.setIcon(solidPng(300))) { "setIcon with an icon larger than the status bar" }
    step("updated")

    // libtray hands NSImage the bytes as they are, so the image keeps its 300
    // pixels and the button has to shrink it to the bar. This runs on the main
    // thread, so the icon is already set.
    val shownWidth = shownIconWidth(bindings, (tray as AppKitTrayImpl).statusButtonHandle)
    if (shownWidth != 300L) fail("the status button shows a $shownWidth px icon, expected the 300 px given")
    val scaling = bindings.handle("objc_msgSend_long").invokeExact(tray.statusButtonHandle, bindings.sel("imageScaling")) as Long
    if (scaling != AppKitTrayImpl.NS_IMAGE_SCALE_PROPORTIONALLY_DOWN) fail("the status button scales its image with mode $scaling")
    // What a status button scales with when nobody sets it, from one libtray
    // did not make. When that is the same mode, the check above cannot tell
    // whether libtray set it.
    val defaultScaling = defaultStatusButtonScaling(bindings)
    if (defaultScaling == scaling) {
        step("a large icon shown as given, scaled down by the button, which a status button does by default too")
    } else {
        step("a large icon shown as given, scaled down by the button (default mode $defaultScaling)")
    }
    if (tray.setIcon(ByteArray(0))) fail("setIcon with no bytes returned true")
    if (shownIconWidth(bindings, tray.statusButtonHandle) != shownWidth) fail("setIcon with no bytes replaced the icon")
    step("setIcon with no bytes refused, icon kept")

    // The button draws image and title side by side, so the placeholder only
    // stands in for the icon when the image is gone.
    tray.setIcon(byteArrayOf(1, 2, 3))
    val msgSend = bindings.handle("objc_msgSend_id")
    val leftover = msgSend.invokeExact(tray.statusButtonHandle, bindings.sel("image")) as MemorySegment
    if (leftover.address() != 0L) fail("bytes that are no icon left the old image beside the placeholder")
    val title = msgSend.invokeExact(tray.statusButtonHandle, bindings.sel("title")) as MemorySegment
    val titleText = (msgSend.invokeExact(title, bindings.sel("UTF8String")) as MemorySegment).reinterpret(Long.MAX_VALUE).getString(0)
    if (titleText.isEmpty()) fail("bytes that are no icon left neither an image nor the placeholder")
    check(tray.setIcon(solidPng(22))) { "setIcon after bytes that are no icon" }
    if (shownIconWidth(bindings, tray.statusButtonHandle) != 22L) fail("the icon did not come back after the placeholder")
    step("bytes that are no icon show the placeholder alone")

    // No loop runs yet, so what the other thread queues is still waiting when
    // the main thread makes its own change.
    Thread { tray.setTooltip("older") }.apply { start(); join() }
    check(tray.setTooltip("newer")) { "setTooltip on the main thread" }
    runMainLoopFor(bindings, 0.2)
    if (tray.shownTooltip() != "newer") fail("an older setTooltip from another thread won over the main thread's")
    step("setters keep their order across threads")
    check(tray.setMenu(menu())) { "setMenu" }

    // [menu performActionForItemAtIndex:0] sends the item's action to its
    // target, which is the path a real click on the item takes.
    val nsMenu = tray.currentMenuHandle
    if (nsMenu.address() == 0L) fail("no NSMenu was built")
    bindings.handle("objc_msgSend_void_long")
        .invokeExact(nsMenu, bindings.sel("performActionForItemAtIndex:"), 0L) as Unit
    expect(events, TrayEvent.MenuItemSelected("noop"), "menu item action")

    // setMenu keeps the NSMenu and the items still in it, and relabels in
    // place, so a menu on screen updates instead of going stale.
    val msgSendId = bindings.handle("objc_msgSend_id")
    fun firstItem(menu: MemorySegment): MemorySegment {
        val items = msgSendId.invokeExact(menu, bindings.sel("itemArray")) as MemorySegment
        return msgSendId.invokeExact(items, bindings.sel("firstObject")) as MemorySegment
    }
    fun text(nsString: MemorySegment): String =
        (msgSendId.invokeExact(nsString, bindings.sel("UTF8String")) as MemorySegment).reinterpret(Long.MAX_VALUE).getString(0)
    val menuBefore = tray.currentMenuHandle
    val noopItem = firstItem(menuBefore)
    // Our own reference, so the item outlives its removal below.
    bindings.handle("objc_retain").invokeExact(noopItem) as MemorySegment
    check(tray.setMenu(TrayMenu(TrayMenuItem.Standard("noop", "Noop again"), TrayMenuItem.Standard("exit", "Exit")))) { "setMenu relabel" }
    if (tray.currentMenuHandle.address() != menuBefore.address()) fail("setMenu replaced the NSMenu instead of updating it")
    if (firstItem(menuBefore).address() != noopItem.address()) fail("setMenu replaced an item that stayed in the menu")
    val shownTitle = text(msgSendId.invokeExact(noopItem, bindings.sel("title")) as MemorySegment)
    if (shownTitle != "Noop again") fail("the relabelled item shows \"$shownTitle\"")
    step("setMenu updated the menu in place")

    // A click on an item setMenu removed, as from a menu still open, still
    // names that item: it carries its own id, like the other backends deliver.
    check(tray.setMenu(TrayMenu(TrayMenuItem.Standard("other", "Other")))) { "setMenu with other items" }
    val target = msgSendId.invokeExact(noopItem, bindings.sel("target")) as MemorySegment
    bindings.handle("objc_msgSend_void_id").invokeExact(target, bindings.sel("onMenuItem:"), noopItem) as Unit
    expect(events, TrayEvent.MenuItemSelected("noop"), "click on an item setMenu removed")
    bindings.handle("objc_release").invokeExact(noopItem) as Unit
    check(tray.setMenu(menu())) { "setMenu back to the first menu" }

    // What SWT and GLFW look like: an application with a Dock icon whose
    // events the toolkit pumps itself, so [NSApp isRunning] says no.
    val application = msgSend.invokeExact(bindings.cls("NSApplication"), bindings.sel("sharedApplication")) as MemorySegment
    val setPolicy = bindings.handle("objc_msgSend_void_long")
    setPolicy.invokeExact(application, bindings.sel("setActivationPolicy:"), NS_APP_POLICY_REGULAR) as Unit
    openTray(menuOnPrimaryClick = false).close()
    val policy = bindings.handle("objc_msgSend_long").invokeExact(application, bindings.sel("activationPolicy")) as Long
    if (policy != NS_APP_POLICY_REGULAR) fail("creating a tray changed the activation policy to $policy")
    setPolicy.invokeExact(application, bindings.sel("setActivationPolicy:"), ObjcBindings.NS_APP_POLICY_ACCESSORY) as Unit
    step("creating a tray left a regular application regular")

    // A second tray built the same way must get its own menu clicks. Its items
    // would carry the same tags as the first tray's if tags were per tray.
    val other = openTray(menuOnPrimaryClick = false)
    val otherEvents = LinkedBlockingQueue<TrayEvent>()
    other.onEvent { otherEvents.add(it) }
    check(other.setMenu(menu())) { "setMenu on the second tray" }
    val otherMenu = (other as AppKitTrayImpl).currentMenuHandle
    bindings.handle("objc_msgSend_void_long")
        .invokeExact(otherMenu, bindings.sel("performActionForItemAtIndex:"), 0L) as Unit
    expect(otherEvents, TrayEvent.MenuItemSelected("noop"), "second tray's menu item action")
    val strayEvent = events.poll(200, TimeUnit.MILLISECONDS)
    if (strayEvent != null) fail("the first tray received $strayEvent for the second tray's menu")
    other.close()

    val overlay = tray.statusViewHandle
    if (overlay.address() == 0L) fail("no click overlay was installed")
    clicks.send(overlay, "mouseDown:", NS_LEFT_MOUSE_DOWN)
    clicks.send(overlay, "mouseUp:", NS_LEFT_MOUSE_UP)
    expect(events, TrayEvent.Activated, "primary click")
    clicks.sendAt(overlay, "mouseDown:", NS_LEFT_MOUSE_DOWN, x = 5.0, y = 5.0)
    clicks.sendAt(overlay, "mouseUp:", NS_LEFT_MOUSE_UP, x = 5.0, y = 5.0)
    expect(events, TrayEvent.Activated, "primary click with the release over the icon")
    clicks.sendAt(overlay, "mouseDown:", NS_LEFT_MOUSE_DOWN, x = 5.0, y = 5.0)
    clicks.sendAt(overlay, "mouseUp:", NS_LEFT_MOUSE_UP, x = 5.0, y = -300.0)
    val calledOff = events.poll(300, TimeUnit.MILLISECONDS)
    if (calledOff != null) fail("a press released away from the icon still fired $calledOff")
    step("a press released away from the icon fires nothing")

    clicks.send(overlay, "otherMouseUp:", NS_OTHER_MOUSE_UP, button = 2)
    expect(events, TrayEvent.MiddleActivated, "middle click")

    clicks.scroll(overlay, CG_SCROLL_LINES, vertical = 1)
    expect(events, TrayEvent.Scrolled(TrayEvent.ScrollDirection.UP, 1), "wheel up")
    clicks.scroll(overlay, CG_SCROLL_LINES, vertical = -1)
    expect(events, TrayEvent.Scrolled(TrayEvent.ScrollDirection.DOWN, 1), "wheel down")
    clicks.scroll(overlay, CG_SCROLL_LINES, horizontal = 1)
    expect(events, TrayEvent.Scrolled(TrayEvent.ScrollDirection.LEFT, 1), "wheel left")
    clicks.scroll(overlay, CG_SCROLL_LINES, horizontal = -1)
    expect(events, TrayEvent.Scrolled(TrayEvent.ScrollDirection.RIGHT, 1), "wheel right")
    clicks.scroll(overlay, CG_SCROLL_LINES, vertical = 7)
    expect(events, TrayEvent.Scrolled(TrayEvent.ScrollDirection.UP, 1), "an accelerated wheel notch")
    // 30 points are short of a step, 60 complete one.
    clicks.scroll(overlay, CG_SCROLL_PIXELS, vertical = 30)
    clicks.scroll(overlay, CG_SCROLL_PIXELS, vertical = 30)
    expect(events, TrayEvent.Scrolled(TrayEvent.ScrollDirection.UP, 1), "touchpad up")
    val extraScroll = events.poll(200, TimeUnit.MILLISECONDS)
    if (extraScroll != null) fail("60 points of touchpad movement also fired $extraScroll")
    // 20 points are left over. A new gesture drops them, so its 30 are no step
    // yet, and neither are momentum or the smaller axis counted.
    clicks.scroll(overlay, CG_SCROLL_PIXELS, vertical = 30, phase = CG_PHASE_BEGAN)
    clicks.scroll(overlay, CG_SCROLL_PIXELS, vertical = 80, momentumPhase = CG_MOMENTUM_CONTINUES)
    clicks.scroll(overlay, CG_SCROLL_PIXELS, vertical = 1, horizontal = 2)
    val tooEarly = events.poll(200, TimeUnit.MILLISECONDS)
    if (tooEarly != null) fail("a new gesture short of a step, or momentum, fired $tooEarly")
    clicks.scroll(overlay, CG_SCROLL_PIXELS, vertical = 10)
    expect(events, TrayEvent.Scrolled(TrayEvent.ScrollDirection.UP, 1), "a gesture that completes its step")
    if (!tray.hasHost) fail("hasHost is false on an open macOS tray")

    // Button actions this soon after overlay activity are dropped on purpose.
    Thread.sleep(700)
    val button = tray.statusButtonHandle
    bindings.handle("objc_msgSend_void_id").invokeExact(button, bindings.sel("performClick:"), MemorySegment.NULL) as Unit
    expect(events, TrayEvent.Activated, "button action (VoiceOver path)")

    // Something else on the machine can dismiss the menu before close() lands,
    // and then there is no tracking loop to close it from.
    var menuTray: AppKitTrayImpl = tray
    var attempts = 1
    while (!closeDuringMenuTracking(bindings, clicks, menuTray)) {
        if (attempts++ == 3) fail("the menu closed on its own before close(), three times in a row")
        step("the menu closed on its own before close(), trying again")
        menuTray = openTray(menuOnPrimaryClick = false) as AppKitTrayImpl
    }

    // close() from a thread other than main has to get its teardown run by
    // the main queue, so the Cocoa loop has to be running for it.
    val second = openTray(menuOnPrimaryClick = true)
    Thread({
        Thread.sleep(500)
        val start = System.nanoTime()
        second.close()
        val tookMs = (System.nanoTime() - start) / 1_000_000
        if (second.isOpen) fail("still open after close()")
        if (tookMs >= 2_000) fail("close() fell back to the timeout ($tookMs ms)")
        step("closed from a background thread in $tookMs ms")
        step("PASS")
        exitProcess(0)
    }, "mac-check-closer").start()

    val app = bindings.handle("objc_msgSend_id")
        .invokeExact(bindings.cls("NSApplication"), bindings.sel("sharedApplication")) as MemorySegment
    bindings.handle("objc_msgSend_void").invokeExact(app, bindings.sel("run")) as Unit
    fail("[NSApp run] returned")
}

/**
 * Right press: MenuRequested fires, then performClick: tracks the menu on this
 * thread. The listener closes the tray from the event thread, so the teardown
 * has to run from the main queue inside the menu's tracking loop. False when
 * the menu was gone before that. The tray is closed either way, which then
 * takes a run loop on this thread.
 */
private fun closeDuringMenuTracking(bindings: ObjcBindings, clicks: SyntheticClicks, tray: AppKitTrayImpl): Boolean {
    val closeTookMs = AtomicLong(-1)
    val closed = CountDownLatch(1)
    tray.onEvent {
        if (it == TrayEvent.MenuRequested) {
            Thread.sleep(300)  // let the menu come up
            val start = System.nanoTime()
            tray.close()
            closeTookMs.set((System.nanoTime() - start) / 1_000_000)
            closed.countDown()
        }
    }
    clicks.send(tray.statusViewHandle, "rightMouseDown:", NS_RIGHT_MOUSE_DOWN, button = 1)
    val duringMenu = tray.isTornDown

    val deadline = System.nanoTime() + 10_000_000_000L
    while (closed.count > 0) {
        if (System.nanoTime() > deadline) fail("close() from the MenuRequested listener did not return")
        runMainLoopFor(bindings, 0.05)
    }
    if (tray.isOpen) fail("still open after close() from the MenuRequested listener")
    if (closeTookMs.get() >= 2_000) fail("close() from the MenuRequested listener fell back to the timeout (${closeTookMs.get()} ms)")
    if (duringMenu) step("closed during menu tracking in ${closeTookMs.get()} ms")
    return duringMenu
}

/** `[[NSRunLoop currentRunLoop] runUntilDate:]`, [seconds] from now. Main thread. */
private fun runMainLoopFor(bindings: ObjcBindings, seconds: Double) {
    val loop = bindings.handle("objc_msgSend_id")
        .invokeExact(bindings.cls("NSRunLoop"), bindings.sel("currentRunLoop")) as MemorySegment
    val until = bindings.handle("objc_msgSend_id_double")
        .invokeExact(bindings.cls("NSDate"), bindings.sel("dateWithTimeIntervalSinceNow:"), seconds) as MemorySegment
    bindings.handle("objc_msgSend_void_id").invokeExact(loop, bindings.sel("runUntilDate:"), until) as Unit
}

/**
 * Builds mouse `NSEvent`s and sends them to a view. Each event starts as a
 * `CGEvent` that is given a type, a button number and cleared modifier flags,
 * then is wrapped by `[NSEvent eventWithCGEvent:]`. Creating a `CGEvent` does
 * not post it, so no permission is involved. The two call shapes here that the
 * library itself does not use are registered for GraalVM native image under
 * the test resources, as are those that create scroll events and events at a
 * position in a window.
 */
private class SyntheticClicks(private val bindings: ObjcBindings) {
    private val arena = Arena.ofShared()
    private val coreGraphics = SymbolLookup.libraryLookup("/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics", arena)
    private val linker = Linker.nativeLinker()

    private fun bind(name: String, descriptor: FunctionDescriptor): MethodHandle =
        linker.downcallHandle(coreGraphics.find(name).orElseThrow(), descriptor)

    // CGEventRef CGEventCreate(CGEventSourceRef)
    private val create = bind("CGEventCreate", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    // void CGEventSetType(CGEventRef, CGEventType)
    private val setType = bind("CGEventSetType", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
    // void CGEventSetIntegerValueField(CGEventRef, CGEventField, int64_t)
    private val setField = bind(
        "CGEventSetIntegerValueField",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG),
    )
    // void CGEventSetFlags(CGEventRef, CGEventFlags)
    private val setFlags = bind("CGEventSetFlags", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG))

    // CGEventRef CGEventCreateScrollWheelEvent2(CGEventSourceRef, CGScrollEventUnit, uint32_t count, int32_t, int32_t, int32_t)
    private val createScroll = bind(
        "CGEventCreateScrollWheelEvent2",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
        ),
    )

    // id msgSend(id, SEL, NSEventType, NSPoint, flags, timestamp, windowNumber, context, eventNumber, clickCount, pressure).
    // An NSPoint argument travels in the same registers as two doubles.
    private val mouseEvent = linker.downcallHandle(
        SymbolLookup.libraryLookup("libobjc.A.dylib", arena).find("objc_msgSend").orElseThrow(),
        FunctionDescriptor.of(
            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_LONG, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_FLOAT,
        ),
    )

    /** A left button event at [x], [y] in [view]'s window, which unlike the CGEvent ones knows that window. */
    fun sendAt(view: MemorySegment, selector: String, type: Long, x: Double, y: Double) {
        val window = bindings.handle("objc_msgSend_id").invokeExact(view, bindings.sel("window")) as MemorySegment
        if (window.address() == 0L) fail("the overlay is in no window")
        val number = bindings.handle("objc_msgSend_long").invokeExact(window, bindings.sel("windowNumber")) as Long
        val event = mouseEvent.invokeExact(
            bindings.cls("NSEvent"),
            bindings.sel("mouseEventWithType:location:modifierFlags:timestamp:windowNumber:context:eventNumber:clickCount:pressure:"),
            type, x, y, 0L, 0.0, number, MemorySegment.NULL, 0L, 1L, 1.0f,
        ) as MemorySegment
        if (event.address() == 0L) fail("mouseEventWithType: returned nil")
        val eventWindow = bindings.handle("objc_msgSend_id").invokeExact(event, bindings.sel("window")) as MemorySegment
        if (eventWindow.address() != window.address()) fail("the event built for window $number does not name it")
        bindings.handle("objc_msgSend_void_id").invokeExact(view, bindings.sel(selector), event) as Unit
    }

    /** One scroll event in [unit], positive up and left, sent to [view]'s `scrollWheel:`. */
    fun scroll(
        view: MemorySegment, unit: Int, vertical: Int = 0, horizontal: Int = 0, phase: Long = 0, momentumPhase: Long = 0,
    ) {
        val cgEvent = createScroll.invokeExact(MemorySegment.NULL, unit, 2, vertical, horizontal, 0) as MemorySegment
        if (cgEvent.address() == 0L) fail("CGEventCreateScrollWheelEvent2 returned NULL")
        if (phase != 0L) setField.invokeExact(cgEvent, CG_SCROLL_PHASE, phase) as Unit
        if (momentumPhase != 0L) setField.invokeExact(cgEvent, CG_SCROLL_MOMENTUM_PHASE, momentumPhase) as Unit
        val event = bindings.handle("objc_msgSend_id_id")
            .invokeExact(bindings.cls("NSEvent"), bindings.sel("eventWithCGEvent:"), cgEvent) as MemorySegment
        if (event.address() == 0L) fail("eventWithCGEvent: returned nil for a scroll event")
        bindings.handle("objc_msgSend_void_id").invokeExact(view, bindings.sel("scrollWheel:"), event) as Unit
    }

    fun send(view: MemorySegment, selector: String, type: Long, button: Long = 0) {
        val cgEvent = create.invokeExact(MemorySegment.NULL) as MemorySegment
        if (cgEvent.address() == 0L) fail("CGEventCreate returned NULL")
        setType.invokeExact(cgEvent, type.toInt()) as Unit
        setField.invokeExact(cgEvent, CG_MOUSE_EVENT_BUTTON_NUMBER, button) as Unit
        setFlags.invokeExact(cgEvent, 0L) as Unit
        val event = bindings.handle("objc_msgSend_id_id")
            .invokeExact(bindings.cls("NSEvent"), bindings.sel("eventWithCGEvent:"), cgEvent) as MemorySegment
        if (event.address() == 0L) fail("eventWithCGEvent: returned nil for type $type")
        val reported = bindings.handle("objc_msgSend_long").invokeExact(event, bindings.sel("buttonNumber")) as Long
        if (reported != button) fail("event of type $type reports button $reported, built with $button")
        bindings.handle("objc_msgSend_void_id").invokeExact(view, bindings.sel(selector), event) as Unit
    }
}

// CGScrollEventUnit.
private const val CG_SCROLL_PIXELS = 0
private const val CG_SCROLL_LINES = 1

// kCGScrollWheelEventScrollPhase and kCGScrollWheelEventMomentumPhase, and a value of each.
private const val CG_SCROLL_PHASE = 99
private const val CG_SCROLL_MOMENTUM_PHASE = 123
private const val CG_PHASE_BEGAN = 1L
private const val CG_MOMENTUM_CONTINUES = 2L

/** `NSApplicationActivationPolicyRegular`. */
private const val NS_APP_POLICY_REGULAR = 0L

private const val NS_LEFT_MOUSE_DOWN = 1L
private const val NS_LEFT_MOUSE_UP = 2L
private const val NS_RIGHT_MOUSE_DOWN = 3L
private const val NS_OTHER_MOUSE_UP = 26L

// CGEventType values match NSEventType for mouse events. kCGMouseEventButtonNumber.
private const val CG_MOUSE_EVENT_BUTTON_NUMBER = 3

private fun openTray(menuOnPrimaryClick: Boolean): Tray = Tray.create(
    TrayBuilder(
        title = "libtray-mac-check",
        iconBytes = solidPng(32),
        tooltip = "libtray check",
        menu = menu(),
        macosMenuOnPrimaryClick = menuOnPrimaryClick,
    ),
) ?: fail("Tray.create returned null")

private fun menu() = TrayMenu(TrayMenuItem.Standard("noop", "Noop"), TrayMenuItem.Standard("exit", "Exit"))

/** The image scaling of the button of a status item made without libtray, which is removed again. */
private fun defaultStatusButtonScaling(bindings: ObjcBindings): Long {
    val msgSendId = bindings.handle("objc_msgSend_id")
    val bar = msgSendId.invokeExact(bindings.cls("NSStatusBar"), bindings.sel("systemStatusBar")) as MemorySegment
    val item = bindings.handle("objc_msgSend_id_double").invokeExact(
        bar, bindings.sel("statusItemWithLength:"), ObjcBindings.NS_SQUARE_STATUS_ITEM_LENGTH,
    ) as MemorySegment
    try {
        val button = msgSendId.invokeExact(item, bindings.sel("button")) as MemorySegment
        return bindings.handle("objc_msgSend_long").invokeExact(button, bindings.sel("imageScaling")) as Long
    } finally {
        bindings.handle("objc_msgSend_void_id").invokeExact(bar, bindings.sel("removeStatusItem:"), item) as Unit
    }
}

/** `[[[button image] representations] firstObject] pixelsWide`, the width of the icon the button shows. */
private fun shownIconWidth(bindings: ObjcBindings, button: MemorySegment): Long {
    val msgSendId = bindings.handle("objc_msgSend_id")
    val image = msgSendId.invokeExact(button, bindings.sel("image")) as MemorySegment
    if (image.address() == 0L) fail("the status button has no image")
    val representations = msgSendId.invokeExact(image, bindings.sel("representations")) as MemorySegment
    val representation = msgSendId.invokeExact(representations, bindings.sel("firstObject")) as MemorySegment
    if (representation.address() == 0L) fail("the status button's image has no representation")
    return bindings.handle("objc_msgSend_long").invokeExact(representation, bindings.sel("pixelsWide")) as Long
}
