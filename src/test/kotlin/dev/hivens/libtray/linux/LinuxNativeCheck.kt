package dev.hivens.libtray.linux

import dev.hivens.libtray.ICON_FIXTURES
import dev.hivens.libtray.Tray
import dev.hivens.libtray.TrayBuilder
import dev.hivens.libtray.TrayEvent
import dev.hivens.libtray.TrayMenu
import dev.hivens.libtray.TrayMenuItem
import dev.hivens.libtray.expect
import dev.hivens.libtray.fail
import dev.hivens.libtray.linux.DBusTestClient.Arg
import dev.hivens.libtray.solidPng
import dev.hivens.libtray.startWatchdog
import dev.hivens.libtray.step
import java.nio.file.Files
import java.nio.file.Path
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
 * binding every downcall, every kind of icon in [ICON_FIXTURES] reaching the
 * host as a file with its bytes untouched, the watcher registration, host
 * clicks and a menu click and a scroll reaching the listener, the host going
 * away, and close(). The host decodes the icons, so no pixels are compared.
 * Exit code 0 means every step passed.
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
    iconProblem(host, name, solidPng(32))?.let { fail("the initial icon: $it") }
    if (host.firstIconPixmapSize(name) != null) fail("IconPixmap carries pixels")
    step("properties read")

    val problems = ICON_FIXTURES.mapNotNull { icon ->
        val bytes = icon.bytes()
        if (!tray.setIcon(bytes)) "${icon.name} was refused" else iconProblem(host, name, bytes)?.let { "${icon.name}: $it" }
    }
    if (problems.isNotEmpty()) fail("icons that did not reach the host: $problems")
    step("all ${ICON_FIXTURES.size} icons reached the host as files with their bytes")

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

/** What is wrong with the icon the item [name] shows the host, expected to be [bytes], or null if nothing. */
private fun iconProblem(host: DBusTestClient, name: String, bytes: ByteArray): String? {
    val file = Path.of(host.getStringProperty(name, "IconName"))
    if (!file.isAbsolute) return "IconName $file is no absolute path"
    if (host.getStringProperty(name, "IconThemePath") != file.parent.toString()) return "IconThemePath is not the directory of $file"
    if (!Files.readAllBytes(file).contentEquals(bytes)) return "$file does not hold the bytes given"
    return null
}
