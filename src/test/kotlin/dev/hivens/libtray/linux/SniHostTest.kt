package dev.hivens.libtray.linux

import dev.hivens.libtray.Tray
import dev.hivens.libtray.TrayBuilder
import dev.hivens.libtray.TrayEvent
import dev.hivens.libtray.TrayMenu
import dev.hivens.libtray.TrayMenuItem
import dev.hivens.libtray.linux.DBusTestClient.Arg
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import dev.hivens.libtray.solidPng
import dev.hivens.libtray.solidPngOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * End-to-end coverage of the SNI backend against a live session bus, with
 * the test playing the tray host. Runs only in the `sniHostTest` task, which
 * points the JVM at a private bus (see PrivateSessionBus in build.gradle.kts).
 *
 * The latency checks guard the reply path: a property query once took about
 * a second to answer because sends waited out the I/O thread's poll. The
 * bounds are loose enough for a shared CI runner and far below that.
 */
@Tag("sni-host")
class SniHostTest {

    private val host = DBusTestClient()
    private val trays = mutableListOf<Tray>()

    @BeforeEach
    fun requirePrivateBus() {
        // The task is what makes the bus private. Without it this would
        // register test icons on the desktop's real tray.
        check(System.getenv("LIBTRAY_PRIVATE_BUS") == "1") { "run through the sniHostTest task" }
    }

    @AfterEach
    fun tearDown() {
        trays.forEach { it.close() }
        host.close()
    }

    @Test
    fun `exposes the item properties a host reads`() {
        val name = "org.libtray.HostTest.Properties"
        open(name, title = "Host Test")

        host.getStringProperty(name, "Id") shouldBe "hosttest"
        host.getStringProperty(name, "Title") shouldBe "Host Test"
        host.getStringProperty(name, "Status") shouldBe "Active"
        host.getStringProperty(name, "Menu") shouldBe DBusTestClient.MENU_PATH
        host.firstIconPixmapSize(name) shouldBe (32 to 32)
    }

    @Test
    fun `host clicks reach the listener as events`() {
        val name = "org.libtray.HostTest.Clicks"
        val events = LinkedBlockingQueue<TrayEvent>()
        open(name).onEvent { events.add(it) }

        host.callNoResult(name, DBusTestClient.ITEM_PATH, DBusTestClient.ITEM_IFACE, "Activate", xy())
        host.callNoResult(name, DBusTestClient.ITEM_PATH, DBusTestClient.ITEM_IFACE, "SecondaryActivate", xy())
        host.callNoResult(name, DBusTestClient.ITEM_PATH, DBusTestClient.ITEM_IFACE, "ContextMenu", xy())

        listOf(take(events), take(events), take(events)) shouldContainExactly listOf(
            TrayEvent.Activated, TrayEvent.MiddleActivated, TrayEvent.MenuRequested,
        )
    }

    @Test
    fun `menu layout is served and item clicks come back by id`() {
        val name = "org.libtray.HostTest.Menu"
        val events = LinkedBlockingQueue<TrayEvent>()
        open(name).onEvent { events.add(it) }

        // show=1, separator=2, exit=3: dbusmenu ids are assigned depth-first from 1.
        host.menuRootChildCount(name) shouldBe 3
        clickMenu(name, 2)  // separator, must not surface
        clickMenu(name, 3)

        take(events) shouldBe TrayEvent.MenuItemSelected("exit")
        events.poll(200, TimeUnit.MILLISECONDS) shouldBe null
    }

    @Test
    fun `setIcon with undecodable bytes reports failure and keeps the current icon`() {
        val name = "org.libtray.HostTest.UndecodableIcon"
        val tray = open(name)

        tray.setIcon(byteArrayOf(1, 2, 3)) shouldBe false
        // No bytes at all are the same case, not a reason to throw.
        tray.setIcon(ByteArray(0)) shouldBe false

        host.firstIconPixmapSize(name) shouldBe (32 to 32)
    }

    @Test
    fun `an icon whose pixmap would not fit one D-Bus array is refused and the item stays on the bus`() {
        val name = "org.libtray.HostTest.HugeIcon"
        val tray = Tray.create(
            TrayBuilder(title = "huge icon", iconBytes = solidPng(32), maxIconSize = null, linuxBusName = name),
        ) ?: error("Tray.create returned null on the private bus")
        trays += tray

        // 4096 x 4096 x 4 bytes is exactly the 64 MiB a D-Bus array may hold,
        // and the a(iiay) around it adds width, height and a length. Sent, it
        // made the bus daemon drop the item at the host's first IconPixmap
        // query, and a larger one made libdbus abort the process. 4093 x 4099
        // fits that array, but not the one GetAll puts every property in.
        tray.setIcon(solidPng(4096)) shouldBe false
        tray.setIcon(solidPngOf(4093, 4099)) shouldBe false
        host.firstIconPixmapSize(name) shouldBe (32 to 32)

        tray.setIcon(solidPngOf(4096, 4091)) shouldBe true
        host.firstIconPixmapSize(name) shouldBe (4096 to 4091)
        host.allPropertyTypes(name, DBusTestClient.ITEM_PATH, DBusTestClient.ITEM_IFACE).size shouldBe 15
        host.getStringProperty(name, "Status") shouldBe "Active"
    }

    @Test
    fun `with subsampling on, an icon past the D-Bus limit is shown smaller instead of refused`() {
        val name = "org.libtray.HostTest.SubsampledIcon"
        val tray = Tray.create(
            TrayBuilder(
                title = "subsampled icon", iconBytes = solidPng(32), maxIconSize = null,
                linuxBusName = name, subsampleOversizedIcons = true,
            ),
        ) ?: error("Tray.create returned null on the private bus")
        trays += tray

        // Within the decode budget, but too large for one D-Bus array.
        tray.setIcon(solidPng(4096)) shouldBe true
        host.firstIconPixmapSize(name) shouldBe (2048 to 2048)
        tray.setIcon(solidPngOf(4096, 4091)) shouldBe true
        host.firstIconPixmapSize(name) shouldBe (4096 to 4091)
    }

    @Test
    fun `a layout reply never pairs one menu with another menu's revision`() {
        val name = "org.libtray.HostTest.LayoutRevision"
        val tray = open(name)

        // Every setMenu here changes the structure, so the revision goes up by
        // one each time: even revisions carry three items, odd ones two.
        val three = TrayMenu(TrayMenuItem.Standard("show", "Show"), TrayMenuItem.Separator, TrayMenuItem.Standard("exit", "Exit"))
        val two = TrayMenu(TrayMenuItem.Standard("show", "Show"), TrayMenuItem.Standard("exit", "Exit"))
        val stop = AtomicBoolean(false)
        val setter = thread {
            var flip = false
            while (!stop.get()) {
                tray.setMenu(if (flip) three else two)
                flip = !flip
            }
        }
        val mismatches = mutableListOf<Pair<Int, Int>>()
        try {
            val deadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadline) {
                val (revision, count) = host.menuRevisionAndRootChildCount(name)
                if ((revision % 2 == 0) != (count == 3)) mismatches += revision to count
            }
        } finally {
            stop.set(true)
            setter.join(2_000)
        }
        mismatches shouldBe emptyList()
    }

    @Test
    fun `a menu nested deeper than one D-Bus message allows is refused and the item stays on the bus`() {
        val name = "org.libtray.HostTest.DeepMenu"
        val tray = open(name)

        // Each submenu level nests three containers in a GetLayout reply, and
        // libdbus refuses a message nested past 64. Sent, the bus daemon
        // dropped the item while isOpen stayed true.
        tray.setMenu(nestedMenu(20)) shouldBe false
        host.menuRootChildCount(name) shouldBe 3
        host.getStringProperty(name, "Status") shouldBe "Active"

        tray.setMenu(nestedMenu(19)) shouldBe true
        host.menuRootChildCount(name) shouldBe 1
        host.getStringProperty(name, "Status") shouldBe "Active"
    }

    @Test
    fun `an initial menu nested too deep leaves the tray without a menu`() {
        val name = "org.libtray.HostTest.DeepInitialMenu"
        val tray = Tray.create(
            TrayBuilder(title = "deep menu", iconBytes = solidPng(32), menu = nestedMenu(20), linuxBusName = name),
        ) ?: error("Tray.create returned null on the private bus")
        trays += tray

        host.menuRootChildCount(name) shouldBe 0
        host.getStringProperty(name, "Status") shouldBe "Active"
    }

    @Test
    fun `a title in another script keeps its letters in the Id`() {
        val name = "org.libtray.HostTest.CyrillicId"
        open(name, title = "Мой Трей 2")

        host.getStringProperty(name, "Id") shouldBe "мойтрей2"
    }

    @Test
    fun `properties have their spec types, and unknown ones and other paths get errors`() {
        val name = "org.libtray.HostTest.Properties.Types"
        open(name)

        // The spec types these as a(iiay). An empty string in their place breaks
        // a host that reads them with a typed proxy.
        host.propertyType(name, "AttentionIconPixmap") shouldBe DBusBindings.DBUS_TYPE_ARRAY
        host.propertyType(name, "OverlayIconPixmap") shouldBe DBusBindings.DBUS_TYPE_ARRAY
        host.propertyType(name, "AttentionMovieName") shouldBe DBusBindings.DBUS_TYPE_STRING

        shouldThrow<IllegalStateException> { host.getStringProperty(name, "NoSuchProperty") }
            .message.shouldContain("UnknownProperty")
        shouldThrow<IllegalStateException> {
            host.callNoResult(name, "/Elsewhere", "org.freedesktop.DBus.Properties", "Get",
                listOf(Arg.Str(DBusTestClient.ITEM_IFACE), Arg.Str("Title")))
        }.message.shouldContain("UnknownObject")
    }

    @Test
    fun `introspection shows each object at its own path`() {
        val name = "org.libtray.HostTest.Introspection"
        open(name)

        // Hosts that look for items by walking the tree start at /. The item
        // interface there would point them at an object whose methods are
        // all UnknownMethod.
        val root = host.introspect(name, "/")
        root.shouldNotContain("org.kde.StatusNotifierItem")
        root.shouldContain("<node name=\"StatusNotifierItem\"/>")
        root.shouldContain("<node name=\"MenuBar\"/>")
        host.introspect(name, DBusTestClient.ITEM_PATH).shouldContain("org.kde.StatusNotifierItem")
        host.introspect(name, DBusTestClient.MENU_PATH).shouldContain("com.canonical.dbusmenu")
        shouldThrow<IllegalStateException> { host.introspect(name, "/Elsewhere") }
            .message.shouldContain("UnknownObject")
    }

    @Test
    fun `setters work from a thread with its interrupt flag set`() {
        val tray = open("org.libtray.HostTest.Interrupted")

        Thread.currentThread().interrupt()
        val result = tray.setTooltip("while interrupted")

        Thread.interrupted() shouldBe true
        result shouldBe true
    }

    @Test
    fun `setters racing close never throw`() {
        repeat(20) { round ->
            val tray = open("org.libtray.HostTest.CloseRace$round")
            val failure = AtomicReference<Throwable?>()
            val started = CountDownLatch(1)
            val setter = thread {
                try {
                    while (tray.isOpen) {
                        tray.setTooltip("racing")
                        tray.setMenu(null)
                        started.countDown()
                    }
                    tray.setTooltip("after close") shouldBe false
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }
            // close() has to land while the setter is looping, not before it starts.
            started.await(2, TimeUnit.SECONDS) shouldBe true
            tray.close()
            setter.join(2_000)
            setter.isAlive shouldBe false
            failure.get() shouldBe null
        }
    }

    @Test
    fun `menu clicks in an EventGroup come back by id`() {
        val name = "org.libtray.HostTest.EventGroup"
        val events = LinkedBlockingQueue<TrayEvent>()
        open(name).onEvent { events.add(it) }

        callEventGroup(name, listOf(Arg.MenuClicks(emptyList())))
        callEventGroup(name, listOf(Arg.MenuClicks(listOf(1, 2, 3))))

        // Item 2 is the separator, which must not surface.
        take(events) shouldBe TrayEvent.MenuItemSelected("show")
        take(events) shouldBe TrayEvent.MenuItemSelected("exit")
        events.poll(200, TimeUnit.MILLISECONDS) shouldBe null
    }

    @Test
    fun `a malformed EventGroup gets an error and the item keeps serving`() {
        val name = "org.libtray.HostTest.MalformedEventGroup"
        open(name)

        for (args in listOf(emptyList(), listOf(Arg.Int32(1)), listOf(Arg.Int32Array(listOf(1))))) {
            shouldThrow<IllegalStateException> { callEventGroup(name, args) }
                .message.shouldContain("InvalidArgs")
        }

        host.getStringProperty(name, "Status") shouldBe "Active"
    }

    @Test
    fun `property and menu calls with missing arguments get InvalidArgs`() {
        val name = "org.libtray.HostTest.MissingArguments"
        open(name)

        // An empty method return would carry the wrong signature for Get and GetProperty.
        val calls = listOf(
            Triple(DBusTestClient.ITEM_PATH, "org.freedesktop.DBus.Properties", "Get"),
            Triple(DBusTestClient.ITEM_PATH, "org.freedesktop.DBus.Properties", "GetAll"),
            Triple(DBusTestClient.MENU_PATH, "com.canonical.dbusmenu", "GetProperty"),
            Triple(DBusTestClient.MENU_PATH, "com.canonical.dbusmenu", "Event"),
            Triple(DBusTestClient.ITEM_PATH, DBusTestClient.ITEM_IFACE, "Scroll"),
        )
        for ((path, iface, member) in calls) {
            shouldThrow<IllegalStateException> { host.callNoResult(name, path, iface, member) }
                .message.shouldContain("InvalidArgs")
        }

        host.getStringProperty(name, "Status") shouldBe "Active"
    }

    @Test
    fun `method calls without an interface or on the bus interface get an error instead of no reply`() {
        val name = "org.libtray.HostTest.NoInterface"
        open(name)

        // D-Bus lets a method call leave the interface out, and the bus
        // interface is where the item only expects signals. Unanswered, the
        // caller would wait out its whole timeout.
        for (iface in listOf(null, "org.freedesktop.DBus")) {
            val start = System.nanoTime()
            shouldThrow<IllegalStateException> { host.callNoResult(name, DBusTestClient.ITEM_PATH, iface, "NameOwnerChanged") }
                .message.shouldContain("UnknownMethod")
            ((System.nanoTime() - start) / 1_000_000 < 1_000) shouldBe true
        }
    }

    @Test
    fun `a NameOwnerChanged that does not come from the bus is ignored`() {
        val name = "org.libtray.HostTest.ForgedOwnerChange"
        DBusTestClient.Watcher().use { watcher ->
            open(name)
            watcher.registrations.poll(2, TimeUnit.SECONDS) shouldBe name

            // Any client can address this signal to the item. Taken at face
            // value, each one costs a blocking re-registration on its I/O thread.
            host.sendSignal(
                name, "/org/freedesktop/DBus", "org.freedesktop.DBus", "NameOwnerChanged",
                listOf(Arg.Str(DBusTestClient.WATCHER_NAME), Arg.Str(""), Arg.Str(":1.9999")),
            )
            watcher.registrations.poll(1, TimeUnit.SECONDS) shouldBe null
            host.getStringProperty(name, "Status") shouldBe "Active"
        }
    }

    @Test
    fun `a click on an item removed while the menu was open still reaches the listener`() {
        val name = "org.libtray.HostTest.ReplacedMenu"
        val events = LinkedBlockingQueue<TrayEvent>()
        val tray = open(name)
        tray.onEvent { events.add(it) }

        tray.setMenu(TrayMenu(TrayMenuItem.Standard("a", "A"), TrayMenuItem.Standard("b", "B"), TrayMenuItem.Standard("c", "C")))

        // Id 3 was "exit" in the menu a host may still have on screen. The
        // user clicked it, so the app hears about it, as it does on Windows.
        clickMenu(name, 3)
        take(events) shouldBe TrayEvent.MenuItemSelected("exit")

        // The new items took ids no earlier menu used.
        clickMenu(name, 4)
        take(events) shouldBe TrayEvent.MenuItemSelected("a")
    }

    @Test
    fun `a relabelled item keeps its id and goes out as a property update`() {
        val name = "org.libtray.HostTest.Relabel"
        val events = LinkedBlockingQueue<TrayEvent>()
        val tray = open(name)
        tray.onEvent { events.add(it) }
        host.watchMenu()

        tray.setMenu(TrayMenu(
            TrayMenuItem.Standard("show", "Show window"),
            TrayMenuItem.Separator,
            TrayMenuItem.Standard("exit", "Exit"),
        ))

        // Same structure, so hosts keep the menu they built and only update
        // the label, instead of rebuilding it and closing an open submenu.
        val signals = host.menuSignals(500)
        signals shouldContainExactly listOf("ItemsPropertiesUpdated")
        host.menuItemLabel(name, 1) shouldBe "Show window"
        clickMenu(name, 3)
        take(events) shouldBe TrayEvent.MenuItemSelected("exit")
    }

    @Test
    fun `a structural change also sends the changed items that stayed`() {
        val name = "org.libtray.HostTest.ReenabledItem"
        val tray = open(name)
        tray.setMenu(TrayMenu(TrayMenuItem.Standard("on", "On"), TrayMenuItem.Standard("off", "Off", enabled = false)))
        host.watchMenu()
        host.menuSignals(300)  // what is left of the setMenu above

        // Plasma applies only the properties it is sent to an item it keeps,
        // so "off" stayed greyed out when it was enabled along with this.
        tray.setMenu(TrayMenu(
            TrayMenuItem.Standard("on", "On"), TrayMenuItem.Standard("off", "Off"), TrayMenuItem.Standard("new", "New"),
        ))
        host.menuSignals(500) shouldContainExactly listOf("ItemsPropertiesUpdated", "LayoutUpdated 0")
        // open() used ids 1 to 3, so these are 4 to 6.
        host.menuItemEnabled(name, 5) shouldBe true
    }

    @Test
    fun `a change inside a submenu names that submenu`() {
        val name = "org.libtray.HostTest.SubmenuUpdate"
        fun recent(vararg files: String) = TrayMenu(
            TrayMenuItem.Submenu("recent", "Recent", files.map { TrayMenuItem.Standard(it, it) }),
        )
        val tray = open(name)
        tray.setMenu(recent("a", "b"))
        host.watchMenu()
        host.menuSignals(300)  // what is left of the setMenu above

        // Plasma refetches only the level a LayoutUpdated names. The submenu
        // is 4, after the ids 1 to 3 open() used.
        tray.setMenu(recent("c", "b"))
        host.menuSignals(500) shouldContainExactly listOf("LayoutUpdated 4")
        tray.setMenu(recent("c", "b"))
        host.menuSignals(300) shouldBe emptyList()
    }

    @Test
    fun `GetGroupProperties without ids answers for every item`() {
        val name = "org.libtray.HostTest.AllGroupProperties"
        open(name)
        host.menuGroupIds(name, emptyList()) shouldContainExactly listOf(0, 1, 2, 3)
        host.menuGroupIds(name, listOf(3, 999)) shouldContainExactly listOf(3)
    }

    @Test
    fun `introspection declares every property with the type GetAll gives it`() {
        val name = "org.libtray.HostTest.DeclaredProperties"
        open(name)

        // qtile builds its proxy from this and drops an item without them.
        for ((path, iface) in listOf(
            DBusTestClient.ITEM_PATH to DBusTestClient.ITEM_IFACE, DBusTestClient.MENU_PATH to "com.canonical.dbusmenu",
        )) {
            val declared = Regex("<property name=\"(\\w+)\" type=\"([^\"]+)\"").findAll(host.introspect(name, path))
                .associate { it.groupValues[1] to it.groupValues[2].first() }
            val served = host.allPropertyTypes(name, path, iface)
                .mapValues { (_, type) -> if (type == DBusBindings.DBUS_TYPE_STRUCT) '(' else type.toInt().toChar() }
            withClue(iface) {
                declared.isEmpty() shouldBe false
                declared shouldBe served
            }
        }
    }

    @Test
    fun `a generated name somebody else owns is replaced by another one`() {
        // Apps in sandboxes with PID namespaces of their own can share a PID.
        val prefix = "org.kde.StatusNotifierItem-${ProcessHandle.current().pid()}-"
        val last = SniTrayImpl.busNameFor(TrayBuilder("probe", solidPng(32))).removePrefix(prefix).toInt()
        host.requestName("$prefix${last + 1}") shouldBe true

        DBusTestClient.Watcher().use { watcher ->
            open(linuxBusName = null)
            val registered = watcher.registrations.poll(2, TimeUnit.SECONDS).shouldNotBeNull()
            registered shouldStartWith prefix
            (registered == "$prefix${last + 1}") shouldBe false
            host.getStringProperty(registered, "Status") shouldBe "Active"
        }
    }

    @Test
    fun `a name the caller chose is not replaced when it is taken`() {
        val name = "org.libtray.HostTest.TakenName"
        host.requestName(name) shouldBe true
        Tray.create(TrayBuilder(title = "taken", iconBytes = solidPng(32), linuxBusName = name)) shouldBe null
    }

    @Test
    fun `a watcher that refuses at first is asked again`() {
        val name = "org.libtray.HostTest.RefusedAtFirst"
        // Once as the tray is created, and once for a watcher that comes later.
        DBusTestClient.Watcher(refusals = 2).use { watcher ->
            open(name)
            repeat(3) { watcher.registrations.poll(3, TimeUnit.SECONDS) shouldBe name }
            watcher.registrations.poll(2_500, TimeUnit.MILLISECONDS) shouldBe null
        }
        DBusTestClient.Watcher(refusals = 1).use { watcher ->
            repeat(2) { watcher.registrations.poll(3, TimeUnit.SECONDS) shouldBe name }
            watcher.registrations.poll(1_500, TimeUnit.MILLISECONDS) shouldBe null
        }
    }

    @Test
    fun `menu calls with an id that never existed get an error`() {
        val name = "org.libtray.HostTest.UnknownMenuId"
        open(name)

        val calls = listOf(
            "Event" to listOf(Arg.Int32(999), Arg.Str("clicked"), Arg.VariantInt32(0), Arg.UInt32(0)),
            "AboutToShow" to listOf(Arg.Int32(999)),
            "GetLayout" to listOf(Arg.Int32(999), Arg.Int32(-1), Arg.EmptyStringArray),
            "GetProperty" to listOf(Arg.Int32(999), Arg.Str("label")),
            "EventGroup" to listOf(Arg.MenuClicks(listOf(999))),
        )
        for ((member, args) in calls) {
            withClue(member) {
                shouldThrow<IllegalStateException> {
                    host.callNoResult(name, DBusTestClient.MENU_PATH, "com.canonical.dbusmenu", member, args)
                }.message.shouldContain("InvalidArgs")
            }
        }
    }

    @Test
    fun `registers with the watcher under its bus name`() {
        DBusTestClient.Watcher().use { watcher ->
            open(linuxBusName = null)
            val registered = watcher.registrations.poll(2, TimeUnit.SECONDS)
            registered.shouldNotBeNull() shouldStartWith "org.kde.StatusNotifierItem-"
        }
    }

    @Test
    fun `registers again when the watcher comes back`() {
        val name = "org.libtray.HostTest.Reregister"
        DBusTestClient.Watcher().use { first ->
            open(name)
            first.registrations.poll(2, TimeUnit.SECONDS) shouldBe name
        }
        // A tray host restart: the old watcher is gone, a fresh one starts empty.
        DBusTestClient.Watcher().use { second ->
            second.registrations.poll(3, TimeUnit.SECONDS) shouldBe name
        }
    }

    @Test
    fun `registers with a watcher that owns only the freedesktop name`() {
        val name = "org.libtray.HostTest.FdoWatcher"
        DBusTestClient.Watcher(DBusTestClient.FDO_WATCHER_NAME).use { first ->
            open(name)
            first.registrations.poll(2, TimeUnit.SECONDS) shouldBe name
        }
        DBusTestClient.Watcher(DBusTestClient.FDO_WATCHER_NAME).use { second ->
            second.registrations.poll(3, TimeUnit.SECONDS) shouldBe name
        }
    }

    @Test
    fun `hasHost follows the hosts the watcher has and HostChanged reports each change`() {
        val events = LinkedBlockingQueue<TrayEvent>()
        DBusTestClient.Watcher(hosts = 0).use { watcher ->
            val tray = open("org.libtray.HostTest.HasHost")
            tray.onEvent { events.add(it) }
            tray.hasHost shouldBe false

            watcher.addHost()
            take(events) shouldBe TrayEvent.HostChanged(true)
            tray.hasHost shouldBe true

            // One of two hosts leaving still leaves one, and a second one
            // coming changes nothing.
            watcher.addHost()
            watcher.removeHost()
            events.poll(300, TimeUnit.MILLISECONDS) shouldBe null
            tray.hasHost shouldBe true

            watcher.removeHost()
            take(events) shouldBe TrayEvent.HostChanged(false)
            tray.hasHost shouldBe false
        }
    }

    @Test
    fun `hasHost is known as soon as the tray is created and false once it is closed`() {
        DBusTestClient.Watcher().use {
            val tray = open("org.libtray.HostTest.HasHostAtOnce")
            tray.hasHost shouldBe true
            tray.close()
            tray.hasHost shouldBe false
        }
    }

    @Test
    fun `the watcher itself coming and going changes hasHost`() {
        val events = LinkedBlockingQueue<TrayEvent>()
        for (name in listOf(DBusTestClient.WATCHER_NAME, DBusTestClient.FDO_WATCHER_NAME)) {
            withClue(name) {
                val tray = open("org.libtray.HostTest.WatcherGone")
                tray.onEvent { events.add(it) }
                tray.hasHost shouldBe false
                DBusTestClient.Watcher(name).use {
                    take(events) shouldBe TrayEvent.HostChanged(true)
                }
                take(events) shouldBe TrayEvent.HostChanged(false)
                tray.close()
            }
        }
    }

    @Test
    fun `a watcher without the host property counts as having a host`() {
        DBusTestClient.Watcher(hosts = null).use {
            open("org.libtray.HostTest.NoHostProperty").hasHost shouldBe true
        }
    }

    @Test
    fun `a host signal alone does not change hasHost`() {
        val events = LinkedBlockingQueue<TrayEvent>()
        DBusTestClient.Watcher(hosts = 0).use { watcher ->
            val tray = open("org.libtray.HostTest.HostSignalOnly")
            tray.onEvent { events.add(it) }
            watcher.announceHostOnly()
            events.poll(500, TimeUnit.MILLISECONDS) shouldBe null
            tray.hasHost shouldBe false
        }
    }

    @Test
    fun `scrolling reaches the listener as steps in a direction`() {
        val name = "org.libtray.HostTest.Scroll"
        val events = LinkedBlockingQueue<TrayEvent>()
        open(name).onEvent { events.add(it) }

        // waybar, up by one notch. Then a Qt host's notch up and, as KDE
        // apps accept any case, one to the right.
        scroll(name, -1, "vertical")
        take(events) shouldBe TrayEvent.Scrolled(TrayEvent.ScrollDirection.UP, 1)
        scroll(name, 120, "vertical")
        take(events) shouldBe TrayEvent.Scrolled(TrayEvent.ScrollDirection.UP, 1)
        scroll(name, -240, "Horizontal")
        take(events) shouldBe TrayEvent.Scrolled(TrayEvent.ScrollDirection.RIGHT, 2)

        scroll(name, 0, "vertical")
        events.poll(200, TimeUnit.MILLISECONDS) shouldBe null
    }

    @Test
    fun `answers the host within the latency budget`() {
        val name = "org.libtray.HostTest.Latency"
        val delivered = LinkedBlockingQueue<Long>()
        open(name).onEvent { if (it == TrayEvent.Activated) delivered.add(System.nanoTime()) }

        val getAll = medianMillis {
            host.call(name, DBusTestClient.ITEM_PATH, "org.freedesktop.DBus.Properties", "GetAll",
                listOf(Arg.Str(DBusTestClient.ITEM_IFACE))) { _, _ -> }
        }
        val getLayout = medianMillis { host.menuRootChildCount(name) }
        val activate = medianMillis {
            val start = System.nanoTime()
            host.callNoResult(name, DBusTestClient.ITEM_PATH, DBusTestClient.ITEM_IFACE, "Activate", xy())
            val at = delivered.poll(2, TimeUnit.SECONDS) ?: error("Activated never arrived")
            (at - start) / 1_000_000.0
        }

        println("[sni-host] median latency: GetAll %.1f ms, GetLayout %.1f ms, Activate to listener %.1f ms"
            .format(getAll, getLayout, activate))
        (getAll < LATENCY_BUDGET_MS) shouldBe true
        (getLayout < LATENCY_BUDGET_MS) shouldBe true
        (activate < LATENCY_BUDGET_MS) shouldBe true
    }

    @Test
    fun `close stops the I O thread even while the bus is not reading`() {
        val tray = open("org.libtray.HostTest.Wedged")
        val pid = System.getenv("LIBTRAY_PRIVATE_BUS_PID") ?: error("no bus daemon pid")
        signal("STOP", pid)
        try {
            // Each call queues two signals. With the daemon stopped nothing
            // drains the socket, so its buffer fills well before this ends.
            repeat(20_000) { tray.setTooltip("state $it") }
            Thread.sleep(300)

            val start = System.nanoTime()
            tray.close()
            val tookMs = (System.nanoTime() - start) / 1_000_000
            val ioThread = SniTrayImpl::class.java.getDeclaredField("ioThread")
                .apply { isAccessible = true }.get(tray) as Thread
            println("[sni-host] close() with the bus stopped took $tookMs ms")
            ioThread.isAlive shouldBe false
        } finally {
            signal("CONT", pid)
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private fun open(linuxBusName: String?, title: String = "libtray host test"): Tray {
        val tray = Tray.create(
            TrayBuilder(
                title = title,
                iconBytes = solidPng(32),
                menu = TrayMenu(
                    TrayMenuItem.Standard("show", "Show"),
                    TrayMenuItem.Separator,
                    TrayMenuItem.Standard("exit", "Exit"),
                ),
                linuxBusName = linuxBusName,
            ),
        ) ?: error("Tray.create returned null on the private bus")
        trays += tray
        return tray
    }

    /** A menu whose one item is [levels] submenus deep, with a single entry at the bottom. */
    private fun nestedMenu(levels: Int): TrayMenu {
        var item: TrayMenuItem = TrayMenuItem.Standard("leaf", "Leaf")
        repeat(levels) { item = TrayMenuItem.Submenu("level$it", "Level $it", listOf(item)) }
        return TrayMenu(item)
    }

    private fun signal(name: String, pid: String) {
        val exit = ProcessBuilder("kill", "-$name", pid).inheritIO().start().waitFor()
        check(exit == 0) { "kill -$name $pid failed" }
    }

    private fun clickMenu(name: String, id: Int) =
        host.callNoResult(name, DBusTestClient.MENU_PATH, "com.canonical.dbusmenu", "Event",
            listOf(Arg.Int32(id), Arg.Str("clicked"), Arg.VariantInt32(0), Arg.UInt32(0)))

    private fun callEventGroup(name: String, args: List<Arg>) =
        host.callNoResult(name, DBusTestClient.MENU_PATH, "com.canonical.dbusmenu", "EventGroup", args)

    private fun scroll(name: String, delta: Int, orientation: String) =
        host.callNoResult(name, DBusTestClient.ITEM_PATH, DBusTestClient.ITEM_IFACE, "Scroll",
            listOf(Arg.Int32(delta), Arg.Str(orientation)))

    private fun xy() = listOf(Arg.Int32(0), Arg.Int32(0))

    private fun take(events: LinkedBlockingQueue<TrayEvent>): TrayEvent =
        events.poll(2, TimeUnit.SECONDS) ?: error("no event within 2 s")

    /** Median of a warmed-up run, in milliseconds. [block] may return its own measurement. */
    private fun medianMillis(block: () -> Any?): Double {
        repeat(3) { block() }
        val samples = (1..15).map {
            val start = System.nanoTime()
            val own = block()
            own as? Double ?: ((System.nanoTime() - start) / 1_000_000.0)
        }.sorted()
        return samples[samples.size / 2]
    }


    private companion object {
        const val LATENCY_BUDGET_MS = 250.0
    }
}
