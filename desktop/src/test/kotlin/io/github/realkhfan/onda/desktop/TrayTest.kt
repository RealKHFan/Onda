package io.github.realkhfan.onda.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Item 59: Onda started at login has an icon in the tray. A stand-in for KDE's tray, and gdbus asking what Plasma asks. */
class TrayTest {
    private fun waitFor(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!check()) { assertTrue(System.currentTimeMillis() < until, what); Thread.sleep(50) }
    }
    private fun gdbus(vararg args: String): String {
        val p = ProcessBuilder("gdbus", *args).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
    }

    private class Watcher(val items: MutableList<String>) : TrayWatcher {
        override fun RegisterStatusNotifierItem(service: String) { items += service }
        override fun getObjectPath() = "/StatusNotifierWatcher"
    }

    @Test fun theIconRegistersAndItsMenuWorks() {
        if (System.getenv("DBUS_SESSION_BUS_ADDRESS").isNullOrBlank() || runCatching { gdbus("--version") }.isFailure) return println("no session bus here")
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
        val opened = AtomicInteger(); val quit = AtomicInteger()
        val player = onUi { Player(CoroutineScope(ui), audioSink = "fakesink") }
        val items = Collections.synchronizedList(ArrayList<String>())
        val tray = Tray(player, CoroutineScope(ui), ui, onOpen = { opened.incrementAndGet() }, onQuit = { quit.incrementAndGet() })
        try {
            tray.start() // before the tray itself is there, as it can be at login
            assertEquals(false, tray.shown)
            val desk = DBusConnectionBuilder.forSessionBus().withShared(false).build()
            desk.exportObject("/StatusNotifierWatcher", Watcher(items))
            desk.requestBusName(Tray.WATCHER)
            waitFor("registered once the tray turned up") { tray.shown && items.size == 1 }
            val name = items.single()
            assertTrue(name.startsWith("org.kde.StatusNotifierItem-"))
            fun get(prop: String, path: String = Tray.ITEM, iface: String = "org.kde.StatusNotifierItem") =
                gdbus("call", "--session", "--dest", name, "--object-path", path, "--method", "org.freedesktop.DBus.Properties.Get", iface, prop)
            assertEquals("(<'${Tray.ICON}'>,)", get("IconName"))
            assertEquals("(<objectpath '/MenuBar'>,)", get("Menu"))
            assertTrue(get("ToolTip").startsWith("(<('${Tray.ICON}', @a(iiay) [], 'Onda', '')>"), get("ToolTip"))
            assertTrue(get("IconPixmap").startsWith("(<[(24, 24, ["), get("IconPixmap").take(80))
            assertEquals("(<uint32 3>,)", get("Version", Tray.MENU, "com.canonical.dbusmenu"))
            val all = gdbus("call", "--session", "--dest", name, "--object-path", Tray.ITEM, "--method", "org.freedesktop.DBus.Properties.GetAll", "org.kde.StatusNotifierItem")
            for (p in listOf("'Category': <'ApplicationStatus'>", "'Status': <'Active'>", "'ItemIsMenu': <false>")) assertTrue(p in all, p)

            fun menu(method: String, vararg a: String) = gdbus("call", "--session", "--dest", name, "--object-path", Tray.MENU, "--method", "com.canonical.dbusmenu.$method", "--", *a)
            var layout = menu("GetLayout", "0", "-1", "[]")
            assertTrue(Regex("""^\(uint32 \d+, \(0, \{'children-display': <'submenu'>\}, \[""").containsMatchIn(layout), layout)
            assertTrue("'label': <'Play'>" in layout && "'enabled': <false>" in layout && "'label': <'Open Onda'>" in layout && "'label': <'Quit'>" in layout && "'type': <'separator'>" in layout, layout)
            assertEquals("(false,)", menu("AboutToShow", "0"))
            assertTrue(menu("GetGroupProperties", "[6]", "[]").startsWith("([(6, {"), menu("GetGroupProperties", "[6]", "[]"))

            // A click on the icon, and on the menu's entries.
            gdbus("call", "--session", "--dest", name, "--object-path", Tray.ITEM, "--method", "org.kde.StatusNotifierItem.Activate", "10", "10")
            waitFor("opened") { opened.get() == 1 }
            menu("Event", "${Tray.OPEN}", "clicked", "<0>", "0"); waitFor("opened from the menu") { opened.get() == 2 }
            menu("Event", "${Tray.PLAY}", "clicked", "<0>", "0") // nothing to play: greyed out, does nothing
            onUi { player.restore(listOf(Player.Item("1", "Low_Tide", "Velvet Hours", "Tides", null, "file:/tmp/none.wav")), 0, 0, false, 0, null); }
            waitFor("the menu names the song") { layout = menu("GetLayout", "0", "-1", "[]"); "Low__Tide" in layout }
            assertTrue(Regex("'label': <'Play'>").containsMatchIn(layout) && Regex("\\(2, \\{[^}]*'enabled': <true>").containsMatchIn(layout), layout)

            // Plasma starts again: registered again by itself.
            desk.releaseBusName(Tray.WATCHER)
            waitFor("gone") { !tray.shown }
            desk.requestBusName(Tray.WATCHER)
            waitFor("back") { tray.shown && items.size == 2 }
            menu("Event", "${Tray.QUIT}", "clicked", "<0>", "0"); waitFor("quit") { quit.get() == 1 }
            desk.close()
        } finally { tray.close(); onUi { player.close() } }
    }
}
