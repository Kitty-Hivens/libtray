package dev.hivens.libtray.linux

import dev.hivens.libtray.ICON_FIXTURES
import dev.hivens.libtray.IconFixture
import dev.hivens.libtray.Tray
import dev.hivens.libtray.TrayBuilder
import dev.hivens.libtray.TrayEvent
import dev.hivens.libtray.TrayMenu
import dev.hivens.libtray.TrayMenuItem
import dev.hivens.libtray.expect
import dev.hivens.libtray.fail
import dev.hivens.libtray.hex
import dev.hivens.libtray.iconProblem
import dev.hivens.libtray.linux.DBusTestClient.Arg
import dev.hivens.libtray.samplePoints
import dev.hivens.libtray.solidPng
import dev.hivens.libtray.startWatchdog
import dev.hivens.libtray.step
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * The Linux backend driven end to end as a plain program, so it can run as a
 * GraalVM native image as well as on the JVM: no JUnit, no assertion
 * library. It needs a session bus nobody else uses, which the `nativeCheck`
 * and `nativeAgentRun` tasks provide.
 *
 * Covers what a native image is most likely to break: loading libdbus and
 * binding every downcall, decoding every kind of icon in [ICON_FIXTURES] to
 * the pixels the JVM gets and showing it at the right size, scaling an
 * oversized one, the watcher registration, host clicks and a menu click
 * and a scroll reaching the listener, the host going away, and close(). Exit code 0 means every step passed.
 */
fun main() {
    startWatchdog()
    val name = "org.libtray.NativeCheck.Item"
    val watcher = DBusTestClient.Watcher()
    val host = DBusTestClient()
    val events = LinkedBlockingQueue<TrayEvent>()

    val tray = Tray.create(
        TrayBuilder(
            title = "libtray native check",
            iconBytes = solidPng(32),
            menu = TrayMenu(TrayMenuItem.Standard("show", "Show"), TrayMenuItem.Standard("exit", "Exit")),
            linuxBusName = name,
        ),
    ) ?: fail("Tray.create returned null")
    tray.onEvent { events.add(it) }
    if (!tray.hasHost) fail("hasHost is false with a host registered")
    step("created, tray host found")

    if (watcher.registrations.poll(3, TimeUnit.SECONDS) != name) fail("item did not register with the watcher")
    step("registered with the watcher")

    if (host.getStringProperty(name, "Title") != "libtray native check") fail("Title property")
    if (host.firstIconPixmapSize(name) != (32 to 32)) fail("IconPixmap property")
    step("properties read")

    // Past maxIconSize: decoded, averaged down and re-encoded.
    if (!tray.setIcon(solidPng(300))) fail("setIcon")
    val scaled = host.firstIconPixmapSize(name)
    if (scaled != (256 to 256)) fail("oversized icon came back as $scaled, expected 256x256")
    step("oversized icon scaled to 256x256")

    // Every colour model and reader. Each icon follows a 16 px one, so the
    // pixmap size only matches when this icon really replaced it. The pixels
    // are read back as the host gets them, so a wrong byte order or a flipped
    // row order in the IconPixmap marshalling fails here too.
    val problems = ICON_FIXTURES.mapNotNull { icon ->
        if (!tray.setIcon(solidPng(16))) return@mapNotNull "the 16 px baseline was refused"
        iconProblem(icon) { tray.setIcon(it) } ?: pixmapProblem(icon, host.firstIconPixmap(name))
    }
    if (problems.isNotEmpty()) fail("icons that did not decode as on the JVM: $problems")
    step("all ${ICON_FIXTURES.size} icon formats decoded as on the JVM and reached the host the right way up")

    host.callNoResult(name, DBusTestClient.ITEM_PATH, DBusTestClient.ITEM_IFACE, "Activate", listOf(Arg.Int32(0), Arg.Int32(0)))
    expect(events, TrayEvent.Activated)
    host.callNoResult(name, DBusTestClient.MENU_PATH, "com.canonical.dbusmenu", "Event",
        listOf(Arg.Int32(2), Arg.Str("clicked"), Arg.VariantInt32(0), Arg.UInt32(0)))
    expect(events, TrayEvent.MenuItemSelected("exit"))
    host.callNoResult(name, DBusTestClient.ITEM_PATH, DBusTestClient.ITEM_IFACE, "Scroll",
        listOf(Arg.Int32(120), Arg.Str("vertical")))
    expect(events, TrayEvent.Scrolled(TrayEvent.ScrollDirection.UP, 1))
    watcher.removeHost()
    expect(events, TrayEvent.HostChanged(false))

    tray.close()
    if (tray.isOpen) fail("still open after close()")
    step("closed")

    host.close()
    watcher.close()
    step("PASS")
    exitProcess(0)
}

/** What is wrong with the pixmap the host got for [icon], or null if nothing. */
private fun pixmapProblem(icon: IconFixture, pixmap: DBusTestClient.Pixmap?): String? {
    if (pixmap == null) return "${icon.name} reached the host with no pixmap"
    if (pixmap.width != icon.shownSize || pixmap.height != icon.shownSize) {
        return "${icon.name} is shown at ${pixmap.width}x${pixmap.height}, expected ${icon.shownSize}"
    }
    val shown = samplePoints(pixmap.width, pixmap.height).map { (x, y) -> pixmap.pixel(x, y) }
    val expected = listOf(icon.corner, icon.opposite)
    return if (shown == expected) null else "${icon.name} reaches the host as ${hex(shown)}, expected ${hex(expected)}"
}
