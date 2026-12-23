package dev.hivens.libtray

import org.slf4j.LoggerFactory
import java.util.concurrent.Executor

/**
 * A live system-tray icon owned by this process.
 *
 * Created via [Tray.create]; closed via [close] (or auto-closed if the
 * caller uses `use { }`). All other methods are valid only between
 * creation and close. On a closed Tray the setters do nothing and return
 * false, so a call that races close() can't crash the application.
 *
 * Threading: implementations don't pin the caller to a specific thread.
 * Events are delivered on one event thread per tray that libtray owns, in
 * the order they happened, never on the thread that talks to the platform.
 * A listener that blocks delays later events for that tray but cannot stall
 * the tray host or [close]. To land on a UI thread, register with
 * `onEvent(executor, listener)` and pass the toolkit's executor
 * (`Platform::runLater`, `SwingUtilities::invokeLater`,
 * `Dispatchers.Main.asExecutor()`).
 *
 * No-throw philosophy: the tray is a non-essential UX surface. Every
 * mutating call (`setTooltip` / `setIcon` / `setMenu`) returns boolean
 * success rather than throwing, so a transient backend failure
 * (D-Bus daemon restart, AppIndicator service unregister) degrades the
 * tray to "stale visual" instead of taking down the host application.
 *
 * What a true return means differs by platform. On Windows the icon and
 * tooltip setters report the result of the shell call, and `setMenu` only
 * stores the menu for the next right click. Linux reports that the signal was
 * queued for the tray host. macOS applies the change directly on the Cocoa main
 * thread and queues it from any other, so there it can also mean only that it
 * was queued.
 */
public interface Tray : AutoCloseable {

    /** True between successful construction and [close]. */
    public val isOpen: Boolean

    /**
     * Whether there is a tray to show the icon in. Check it before hiding the
     * last window to the tray: while it is false, nobody draws the icon and
     * the user has no way back.
     *
     * On Linux this is what the StatusNotifierWatcher says about registered
     * tray hosts, and false while there is no watcher or no session bus. It
     * does not promise that the icon is in sight, as a host may keep it in an
     * overflow list. A watcher that answers without saying counts as having a
     * host. On Windows it is whether the notification area took the icon,
     * which it does not before Explorer is up at login. Until then [setTooltip]
     * and [setIcon] return false, but what they set is shown once it is. An
     * Explorer that crashes is only noticed when it comes back. On macOS it is
     * true for as long as the tray is open.
     *
     * [TrayEvent.HostChanged] reports changes. Subscribe first and read this
     * afterwards, so a change in between is not missed.
     */
    public val hasHost: Boolean

    /**
     * Replace the tooltip shown when the user hovers over the icon. An empty
     * string removes it on Windows and macOS. On Linux the tray host falls
     * back to the title given to [TrayBuilder].
     * @return false when the tray is closed or the change failed. See the
     *   class KDoc for what true means on each platform.
     */
    public fun setTooltip(text: String): Boolean

    /**
     * Replace the icon. libtray decodes nothing itself, the platform does, so
     * the formats are the platform's. PNG works on every platform.
     *
     * - Linux: the tray host reads the bytes from a file and decodes them
     *   with its own image loader, Qt on Plasma and Quickshell, gdk-pixbuf
     *   on GNOME. Those read PNG, JPEG, GIF and BMP, and WebP and SVG where
     *   the host has the plugins installed: qt6-imageformats and qt6-svg for
     *   Qt, webp-pixbuf-loader and librsvg for gdk-pixbuf.
     * - Windows: WIC decodes PNG, JPEG, GIF, BMP, ICO and TIFF, and scales
     *   an icon larger than 256 pixels down to fit. An icon that would
     *   decode to more than 4096x4096 pixels is refused before it is
     *   decoded.
     * - macOS: `NSImage` decodes, which also takes ICNS, HEIC and PDF, and
     *   the status bar shrinks a large icon to fit.
     *
     * Only Windows refuses an icon for its size, since only there is the
     * decoder in this process and under libtray's control. On Linux and macOS
     * the host's loader or `NSImage` decides what it takes, so bytes from an
     * untrusted source, such as somebody's avatar, are worth a size check
     * before they get here.
     *
     * Bytes that do not decode leave the current icon in place on Windows,
     * which returns false. macOS decodes on the main thread, shows a text
     * placeholder instead, and can still return true. A Linux host decodes on
     * its own schedule and shows its missing icon image, while this returns
     * true once the file is written and the host told. An empty array keeps
     * the current icon and returns false on every platform.
     * @return false when the tray is closed or the change failed. See the
     *   class KDoc for what true means on each platform.
     */
    public fun setIcon(iconBytes: ByteArray): Boolean

    /**
     * Replace the right-click menu. `null` removes the menu (the icon
     * becomes click-only). Items that stay in the menu keep their identity,
     * so an open menu updates rather than closes on Linux hosts and macOS.
     * Linux refuses a menu nested more than 19 submenus deep, which is as far
     * as one D-Bus message goes, and a tray created with one has no menu.
     * A click on an item this call removed while the menu was open still
     * arrives as [TrayEvent.MenuItemSelected] with that item's id, and events
     * reach listeners asynchronously anyway, so a listener should expect ids
     * the current menu no longer has.
     * @return false when the tray is closed or the change failed. See the
     *   class KDoc for what true means on each platform.
     */
    public fun setMenu(menu: TrayMenu?): Boolean

    /**
     * Subscribe to tray events. [listener] runs on this tray's event thread
     * (see class KDoc). Closing the returned [TraySubscription] stops
     * delivery to it.
     */
    public fun onEvent(listener: TrayEventListener): TraySubscription

    /**
     * Subscribe to tray events, each one handed to [executor] instead of run
     * on the event thread. Use it to receive events straight on a UI thread.
     * An executor that rejects a task drops that event with a warning.
     */
    public fun onEvent(executor: Executor, listener: TrayEventListener): TraySubscription

    /**
     * Hide the icon and release backend resources. Idempotent — calling
     * close on an already-closed Tray is safe.
     */
    public override fun close()

    public companion object {
        private val log = LoggerFactory.getLogger(Tray::class.java)

        /**
         * Detect the host OS, instantiate the matching backend, and return
         * a live [Tray]. Returns null when no backend is available — either
         * the OS isn't recognised, Linux has no session bus, or the
         * backend's native libraries can't be resolved. A desktop that has no
         * tray yet is not such a case, see [Tray.hasHost].
         * Callers should treat null as "tray UX not available, degrade
         * gracefully" (hide the menu item, don't crash).
         *
         * Can be called from any thread. On macOS, off the Cocoa main thread,
         * it builds the status item on the main queue and waits for it, up
         * to five seconds. That needs a UI toolkit that already runs the Cocoa
         * application, as an AWT, Swing, Compose or JavaFX app does once its
         * UI is up. Before that, and when the main thread does not get to it
         * in time, it returns null rather than take the application over from
         * the toolkit that is about to start.
         */
        @JvmStatic
        public fun create(builder: TrayBuilder): Tray? {
            val osName = System.getProperty("os.name", "").lowercase()
            val backend: Tray? = runCatching {
                when {
                    osName.contains("linux") || osName.contains("bsd") ->
                        dev.hivens.libtray.linux.SniTrayImpl.create(builder)
                    osName.contains("windows") ->
                        dev.hivens.libtray.windows.Win32TrayImpl.create(builder)
                    osName.contains("mac") || osName.contains("darwin") ->
                        dev.hivens.libtray.macos.AppKitTrayImpl.create(builder)
                    else -> null
                }
            }.onFailure {
                log.warn("Tray backend construction failed", it)
            }.getOrNull()
            return backend.also {
                if (it == null) log.info("Tray unavailable for os.name={}", osName)
            }
        }
    }
}
