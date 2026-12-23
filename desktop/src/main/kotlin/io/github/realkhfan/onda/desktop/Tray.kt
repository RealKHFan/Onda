package io.github.realkhfan.onda.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.Struct
import org.freedesktop.dbus.Tuple
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.annotations.Position
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

@DBusInterfaceName("org.kde.StatusNotifierWatcher")
interface TrayWatcher : DBusInterface {
    fun RegisterStatusNotifierItem(service: String)
}

/** The tray icon as KDE, and GNOME with its AppIndicator extension, ask for it (works on Wayland, where Java's own tray doesn't). */
@DBusInterfaceName("org.kde.StatusNotifierItem")
interface TrayItem : DBusInterface {
    fun Activate(x: Int, y: Int)
    fun SecondaryActivate(x: Int, y: Int)
    fun ContextMenu(x: Int, y: Int)
    fun Scroll(delta: Int, orientation: String)

    class NewToolTip(path: String) : DBusSignal(path)
}

/** A menu's entry: its id, details and the entries in it. */
class TrayNode(@field:Position(0) val id: Int, @field:Position(1) val props: Map<String, Variant<*>>, @field:Position(2) val children: List<Variant<*>>) : Struct()
class TrayProps(@field:Position(0) val id: Int, @field:Position(1) val props: Map<String, Variant<*>>) : Struct()
class TrayEvent(@field:Position(0) val id: Int, @field:Position(1) val event: String, @field:Position(2) val data: Variant<*>, @field:Position(3) val time: UInt32) : Struct()
class TrayPixmap(@field:Position(0) val width: Int, @field:Position(1) val height: Int, @field:Position(2) val argb: ByteArray) : Struct()
class TrayTip(@field:Position(0) val icon: String, @field:Position(1) val pixmaps: List<TrayPixmap>, @field:Position(2) val title: String, @field:Position(3) val text: String) : Struct()
class TrayLayout<A, B>(@field:Position(0) val revision: A, @field:Position(1) val root: B) : Tuple()
class TrayShown<A, B>(@field:Position(0) val updates: A, @field:Position(1) val errors: B) : Tuple()

@DBusInterfaceName("com.canonical.dbusmenu")
interface TrayMenu : DBusInterface {
    fun GetLayout(parent: Int, depth: Int, names: List<String>): TrayLayout<UInt32, TrayNode>
    fun GetGroupProperties(ids: List<Int>, names: List<String>): List<TrayProps>
    fun GetProperty(id: Int, name: String): Variant<*>
    fun Event(id: Int, event: String, data: Variant<*>, time: UInt32)
    fun EventGroup(events: List<TrayEvent>): List<Int>
    fun AboutToShow(id: Int): Boolean
    fun AboutToShowGroup(ids: List<Int>): TrayShown<List<Int>, List<Int>>

    class LayoutUpdated(path: String, val revision: UInt32, val parent: Int) : DBusSignal(path, revision, parent)
}

/**
 * Onda's icon in the system tray: a click opens the window, a middle click plays or pauses, and its menu has play/pause, next, previous,
 * open and quit. Only this computer's desktop sees it. Calls arrive on D-Bus threads and run on the UI thread.
 */
class Tray(
    private val player: Player?,
    private val scope: CoroutineScope,
    private val ui: CoroutineDispatcher,
    private val onOpen: () -> Unit,
    private val onQuit: () -> Unit,
) {
    /** The desktop shows the icon (it has a tray and took it). */
    var shown by mutableStateOf(false); private set

    private var conn: DBusConnection? = null
    private var follow: Job? = null
    @Volatile private var revision = 1L
    private val name = "org.kde.StatusNotifierItem-${ProcessHandle.current().pid()}-1"

    /** Blocks: call it off the UI thread. */
    @Synchronized fun start() {
        if (conn != null) return
        try {
            val c = DBusConnectionBuilder.forSessionBus().withShared(false).build()
            conn = c
            c.requestBusName(name)
            c.exportObject(MENU, menu)
            c.exportObject(ITEM, item)
            // The tray may start after Onda (when you log in) or again (Plasma restarted): registered whenever it turns up.
            c.addSigHandler(DBus.NameOwnerChanged::class.java) { s -> if (s.name == WATCHER) { shown = false; if (s.newOwner.isNotEmpty()) scope.launch(kotlinx.coroutines.Dispatchers.IO) { register() } } }
            register()
        } catch (e: Exception) {
            System.err.println("Onda: tray icon unavailable ($e)"); close(); return
        } catch (e: LinkageError) {
            System.err.println("Onda: tray icon unavailable ($e)"); close(); return
        }
        // The menu and tooltip say what plays.
        follow = scope.launch(ui) {
            snapshotFlow { listOf(player?.shown?.title, player?.shown?.artist, player?.playing) }.distinctUntilChanged().collect {
                revision++
                runCatching { conn?.sendMessage(TrayMenu.LayoutUpdated(MENU, UInt32(revision), 0)); conn?.sendMessage(TrayItem.NewToolTip(ITEM)) }
            }
        }
    }

    private fun register() {
        shown = runCatching {
            val bus = conn!!.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
            if (!bus.NameHasOwner(WATCHER)) return@runCatching false
            conn!!.getRemoteObject(WATCHER, "/StatusNotifierWatcher", TrayWatcher::class.java).RegisterStatusNotifierItem(name)
            true
        }.onFailure { System.err.println("Onda: the tray didn't take the icon ($it)") }.getOrDefault(false)
    }

    @Synchronized fun close() {
        follow?.cancel(); follow = null
        runCatching { conn?.releaseBusName(name) }; runCatching { conn?.close() }
        conn = null; shown = false
    }

    private fun onUi(block: () -> Unit) { scope.launch(ui) { block() } }

    private val item = object : TrayItem, Properties {
        override fun getObjectPath() = ITEM
        override fun Activate(x: Int, y: Int) = onUi(onOpen)
        override fun SecondaryActivate(x: Int, y: Int) = onUi { player?.toggle() }
        override fun ContextMenu(x: Int, y: Int) {} // the desktop shows [menu]
        override fun Scroll(delta: Int, orientation: String) {}
        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(iface: String, prop: String): A = GetAll(iface)[prop] as A
        override fun <A : Any?> Set(iface: String, prop: String, value: A) {}
        override fun GetAll(iface: String): Map<String, Variant<*>> {
            val song = player?.shown
            return mapOf(
                "Category" to Variant("ApplicationStatus"), "Id" to Variant(ICON), "Title" to Variant("Onda"), "Status" to Variant("Active"),
                "WindowId" to Variant(0), "ItemIsMenu" to Variant(false), "Menu" to Variant(DBusPath(MENU)), "IconThemePath" to Variant(""),
                "IconName" to Variant(ICON), "IconPixmap" to Variant(pixmaps, "a(iiay)"),
                "OverlayIconName" to Variant(""), "OverlayIconPixmap" to Variant(emptyList<TrayPixmap>(), "a(iiay)"),
                "AttentionIconName" to Variant(""), "AttentionIconPixmap" to Variant(emptyList<TrayPixmap>(), "a(iiay)"), "AttentionMovieName" to Variant(""),
                "ToolTip" to Variant(TrayTip(ICON, emptyList(), song?.title ?: "Onda", song?.artist.orEmpty()), "(sa(iiay)ss)"),
            )
        }
    }

    private class Entry(val id: Int, val label: String, val on: Boolean = true, val act: () -> Unit = {})

    private fun entries(): List<Entry> {
        val song = player?.shown
        return listOfNotNull(
            song?.let { Entry(SONG, "${it.title} · ${it.artist}".let { s -> if (s.length > 60) s.take(59) + "…" else s }, on = false) },
            Entry(PLAY, if (player?.playing == true) "Pause" else "Play", song != null) { player?.toggle() },
            Entry(NEXT, "Next song", song != null) { player?.next() },
            Entry(PREVIOUS, "Previous song", song != null) { player?.previous() },
            Entry(LINE, ""),
            Entry(OPEN, "Open Onda", act = onOpen),
            Entry(QUIT, "Quit", act = onQuit),
        )
    }

    private fun props(e: Entry): Map<String, Variant<*>> =
        if (e.id == LINE) mapOf("type" to Variant("separator"))
        else mapOf("label" to Variant(e.label.replace("_", "__")), "enabled" to Variant(e.on), "visible" to Variant(true)) // one "_" would underline a letter

    private val rootProps = mapOf<String, Variant<*>>("children-display" to Variant("submenu"))

    private val menu = object : TrayMenu, Properties {
        override fun getObjectPath() = MENU
        override fun GetLayout(parent: Int, depth: Int, names: List<String>): TrayLayout<UInt32, TrayNode> {
            val all = entries()
            val node = if (parent == 0) TrayNode(0, rootProps, if (depth == 0) emptyList() else all.map { Variant(TrayNode(it.id, props(it), emptyList()), "(ia{sv}av)") })
                else TrayNode(parent, all.firstOrNull { it.id == parent }?.let(::props).orEmpty(), emptyList())
            return TrayLayout(UInt32(revision), node)
        }
        override fun GetGroupProperties(ids: List<Int>, names: List<String>): List<TrayProps> =
            entries().filter { ids.isEmpty() || it.id in ids }.map { TrayProps(it.id, props(it)) } + (if (ids.isEmpty() || 0 in ids) listOf(TrayProps(0, rootProps)) else emptyList())
        override fun GetProperty(id: Int, name: String): Variant<*> = (if (id == 0) rootProps else entries().firstOrNull { it.id == id }?.let(::props).orEmpty())[name] ?: Variant("")
        override fun Event(id: Int, event: String, data: Variant<*>, time: UInt32) {
            if (event == "clicked") onUi { entries().firstOrNull { it.id == id && it.on }?.act?.invoke() }
        }
        override fun EventGroup(events: List<TrayEvent>): List<Int> { events.forEach { Event(it.id, it.event, it.data, it.time) }; return emptyList() }
        override fun AboutToShow(id: Int) = false
        override fun AboutToShowGroup(ids: List<Int>) = TrayShown<List<Int>, List<Int>>(emptyList(), emptyList())
        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(iface: String, prop: String): A = GetAll(iface)[prop] as A
        override fun <A : Any?> Set(iface: String, prop: String, value: A) {}
        override fun GetAll(iface: String): Map<String, Variant<*>> = mapOf("Version" to Variant(UInt32(3)), "TextDirection" to Variant("ltr"),
            "Status" to Variant("normal"), "IconThemePath" to Variant(emptyList<String>(), "as"))
    }

    /** The icon itself, for a desktop that doesn't find it by name (Onda run without install.sh): ARGB bytes, two sizes. */
    private val pixmaps: List<TrayPixmap> by lazy {
        val icon = Thread.currentThread().contextClassLoader.getResourceAsStream("onda.png")?.use { javax.imageio.ImageIO.read(it) } ?: return@lazy emptyList()
        listOf(24, 48).map { size ->
            val small = java.awt.image.BufferedImage(size, size, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            small.createGraphics().apply {
                setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                drawImage(icon.getScaledInstance(size, size, java.awt.Image.SCALE_SMOOTH), 0, 0, null); dispose()
            }
            val b = java.nio.ByteBuffer.allocate(size * size * 4) // big-endian, as the tray wants it
            small.getRGB(0, 0, size, size, null, 0, size).forEach(b::putInt)
            TrayPixmap(size, size, b.array())
        }
    }

    companion object {
        const val WATCHER = "org.kde.StatusNotifierWatcher"
        const val ITEM = "/StatusNotifierItem"
        const val MENU = "/MenuBar"
        const val ICON = "io.github.realkhfan.Onda"
        const val SONG = 1; const val PLAY = 2; const val NEXT = 3; const val PREVIOUS = 4; const val LINE = 5; const val OPEN = 6; const val QUIT = 7
    }
}
