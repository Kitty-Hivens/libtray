package dev.hivens.libtray.linux

import dev.hivens.libtray.TrayMenu
import dev.hivens.libtray.TrayMenuItem
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The string-id [TrayMenu] to int-id dbusmenu mapping. Everything the
 * `com.canonical.dbusmenu` server answers with -- GetLayout's tree,
 * GetGroupProperties' dicts, and the reverse lookup that turns an
 * `Event(id, "clicked")` back into a caller-visible id -- is read out of
 * this class, so a misshape here is invisible until a real tray host
 * renders the wrong menu.
 */
class DBusMenuLayoutTest {

    private val menu = TrayMenu(
        listOf(
            TrayMenuItem.Standard(id = "show", label = "Show"),
            TrayMenuItem.Separator,
            TrayMenuItem.Standard(id = "busy", label = "Busy", enabled = false),
            TrayMenuItem.Submenu(
                id = "servers", label = "Servers",
                items = listOf(
                    TrayMenuItem.Standard(id = "eu", label = "EU"),
                    TrayMenuItem.Standard(id = "us", label = "US"),
                ),
            ),
        ),
    )

    @Test
    fun `root is id 0 and holds the top-level items as children`() {
        val layout = DBusMenuLayout(menu)

        layout.nodeOf(0)!!.originalId shouldBe "<root>"
        // Ids are assigned depth-first from 1: show=1, sep=2, busy=3,
        // servers=4, then its children 5 and 6 -- so the root's own
        // children are the four top-level entries, not the leaves.
        layout.childrenOf(0) shouldContainExactly listOf(1, 2, 3, 4)
        layout.childrenOf(4) shouldContainExactly listOf(5, 6)
        layout.nodeOf(5)!!.originalId shouldBe "eu"
        layout.nodeOf(6)!!.originalId shouldBe "us"
    }

    @Test
    fun `unknown ids resolve to nothing rather than throwing`() {
        val layout = DBusMenuLayout(menu)
        // A host can send any int over the bus, including ids from a
        // layout we already replaced.
        layout.nodeOf(999).shouldBeNull()
        layout.childrenOf(999) shouldContainExactly emptyList()
        layout.propertiesOf(999) shouldContainExactly emptyMap()
    }

    @Test
    fun `node kind and enabled flag survive the mapping`() {
        // These two fields are what SniTrayImpl.fireMenuClick filters on
        // before surfacing MenuItemSelected, so they have to be faithful.
        val layout = DBusMenuLayout(menu)

        layout.nodeOf(1)!!.kind shouldBe DBusMenuLayout.NodeKind.Standard
        layout.nodeOf(1)!!.enabled shouldBe true
        layout.nodeOf(2)!!.kind shouldBe DBusMenuLayout.NodeKind.Separator
        layout.nodeOf(3)!!.kind shouldBe DBusMenuLayout.NodeKind.Standard
        layout.nodeOf(3)!!.enabled shouldBe false
        layout.nodeOf(4)!!.kind shouldBe DBusMenuLayout.NodeKind.Submenu
        // The root is never a click target; it reads as disabled, which is
        // the same guard that drops separators and greyed-out entries.
        layout.nodeOf(0)!!.enabled shouldBe false
    }

    @Test
    fun `properties omit spec defaults and mark the non-default shapes`() {
        val layout = DBusMenuLayout(menu)

        // enabled=true is the dbusmenu default, and sent all the same: a host
        // keeps the false it once got for an item until it is told otherwise.
        layout.propertiesOf(1) shouldContainExactly mapOf(
            "label" to DBusMenuLayout.PropertyValue.Str("Show"),
            "enabled" to DBusMenuLayout.PropertyValue.Bool(true),
        )
        layout.propertiesOf(2) shouldContainExactly mapOf(
            "type" to DBusMenuLayout.PropertyValue.Str("separator"),
        )
        layout.propertiesOf(3) shouldContainExactly mapOf(
            "label" to DBusMenuLayout.PropertyValue.Str("Busy"),
            "enabled" to DBusMenuLayout.PropertyValue.Bool(false),
        )
        layout.propertiesOf(4) shouldContainExactly mapOf(
            "label" to DBusMenuLayout.PropertyValue.Str("Servers"),
            "enabled" to DBusMenuLayout.PropertyValue.Bool(true),
            "children-display" to DBusMenuLayout.PropertyValue.Str("submenu"),
        )
        // The root carries children-display but no label -- a host that
        // rendered the root's label would show it as a menu entry.
        layout.propertiesOf(0) shouldContainExactly mapOf(
            "children-display" to DBusMenuLayout.PropertyValue.Str("submenu"),
        )
    }

    @Test
    fun `underscores in labels are sent escaped so the host shows them`() {
        // dbusmenu reads a single underscore as the access key marker and
        // hides it, so my_server would render as myserver. A doubled one is
        // shown as one underscore.
        val layout = DBusMenuLayout(
            TrayMenu(
                TrayMenuItem.Standard(id = "a", label = "my_server"),
                TrayMenuItem.Submenu(id = "b", label = "_dev__", items = listOf(TrayMenuItem.Standard("c", "c"))),
            ),
        )
        layout.propertiesOf(1)["label"] shouldBe DBusMenuLayout.PropertyValue.Str("my__server")
        layout.propertiesOf(2)["label"] shouldBe DBusMenuLayout.PropertyValue.Str("__dev____")
        // The node keeps the caller's text, only the wire form is escaped.
        layout.nodeOf(1)!!.label shouldBe "my_server"
    }

    @Test
    fun `duplicate caller ids stay distinct nodes`() {
        // TrayMenu deliberately does not enforce unique ids (see its init
        // comment), so two items can share one -- they must still be two
        // separate dbusmenu nodes rather than collapse into one.
        val layout = DBusMenuLayout(
            TrayMenu(
                listOf(
                    TrayMenuItem.Standard(id = "same", label = "First"),
                    TrayMenuItem.Standard(id = "same", label = "Second"),
                ),
            ),
        )
        layout.childrenOf(0) shouldContainExactly listOf(1, 2)
        layout.nodeOf(1)!!.label shouldBe "First"
        layout.nodeOf(2)!!.label shouldBe "Second"
        layout.nodeOf(1)!!.originalId shouldBe layout.nodeOf(2)!!.originalId
    }

    @Test
    fun `an item keeps its id in the next layout`() {
        // Hosts match menu items by id, so an item that is still there after
        // setMenu, relabelled or not, has to keep the id the host already has.
        val ids = AtomicInteger(0)
        val first = DBusMenuLayout(menu, ids)
        val relabelled = TrayMenu(
            TrayMenuItem.Standard(id = "show", label = "Show window"),
            TrayMenuItem.Separator,
            TrayMenuItem.Standard(id = "busy", label = "Busy", enabled = false),
            TrayMenuItem.Submenu(id = "servers", label = "Servers", items = listOf(
                TrayMenuItem.Standard(id = "eu", label = "EU"),
                TrayMenuItem.Standard(id = "us", label = "US"),
            )),
        )
        val second = DBusMenuLayout(relabelled, ids, first)

        second.childrenOf(0) shouldContainExactly listOf(1, 2, 3, 4)
        second.childrenOf(4) shouldContainExactly listOf(5, 6)
        second.nodeOf(1)!!.label shouldBe "Show window"
        second.menusChangedSince(first) shouldBe emptyList()
        second.propertyChangesSince(first).first.keys shouldBe setOf(1)
    }

    @Test
    fun `an item new to the menu takes an id no earlier layout used`() {
        val ids = AtomicInteger(0)
        val first = DBusMenuLayout(menu, ids)
        // "busy" (3) goes away and "idle" arrives in its place.
        val changed = TrayMenu(
            TrayMenuItem.Standard(id = "show", label = "Show"),
            TrayMenuItem.Separator,
            TrayMenuItem.Standard(id = "idle", label = "Idle"),
            TrayMenuItem.Submenu(id = "servers", label = "Servers", items = listOf(
                TrayMenuItem.Standard(id = "eu", label = "EU"),
                TrayMenuItem.Standard(id = "us", label = "US"),
            )),
        )
        val second = DBusMenuLayout(changed, ids, first)

        second.childrenOf(0) shouldContainExactly listOf(1, 2, 7, 4)
        second.nodeOf(3).shouldBeNull()
        second.menusChangedSince(first) shouldBe listOf(0)
        // The host gets the new item with the layout, not as a changed one.
        second.propertyChangesSince(first).first shouldBe emptyMap()
        // A click on "busy" from a menu still on screen resolves to it.
        second.clickTarget(3)!!.originalId shouldBe "busy"
        second.clickTarget(7)!!.originalId shouldBe "idle"
        second.clickTarget(999).shouldBeNull()
    }

    @Test
    fun `only the menus whose own items changed are listed`() {
        fun menu(vararg recent: String, extra: Boolean = false) = TrayMenu(listOfNotNull(
            TrayMenuItem.Submenu("recent", "Recent", recent.map { TrayMenuItem.Standard(it, it) }),
            TrayMenuItem.Submenu("new", "New", listOf(TrayMenuItem.Standard("n", "n"))).takeIf { extra },
        ))
        val ids = AtomicInteger(0)
        val first = DBusMenuLayout(menu("a", "b"), ids)

        DBusMenuLayout(menu("a", "c"), ids, first).menusChangedSince(first) shouldBe listOf(1)
        // A submenu that is new itself comes with the menu it appears in.
        DBusMenuLayout(menu("a", "b", extra = true), ids, first).menusChangedSince(first) shouldBe listOf(0)
        DBusMenuLayout(menu("b", "a", extra = true), ids, first).menusChangedSince(first) shouldBe listOf(0, 1)
    }

    @Test
    fun `items sharing an id and separators keep their ids by position among their kind`() {
        val ids = AtomicInteger(0)
        val twice = TrayMenu(
            TrayMenuItem.Standard(id = "same", label = "First"),
            TrayMenuItem.Separator,
            TrayMenuItem.Standard(id = "same", label = "Second"),
            TrayMenuItem.Separator,
        )
        val first = DBusMenuLayout(twice, ids)
        val second = DBusMenuLayout(twice, ids, first)
        second.childrenOf(0) shouldContainExactly first.childrenOf(0)
        second.nodeOf(3)!!.label shouldBe "Second"
    }
}
