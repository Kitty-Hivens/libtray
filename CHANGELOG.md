# Changelog

All notable changes to libtray will be documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

## [0.5.0]

libtray no longer decodes icons. Each platform does it with its own decoder,
so a tray no longer loads AWT or `libawt` into the process. `TrayBuilder` lost
the two settings that steered the Java decoder. The README's migration section
has the details.

### Changed
- Linux: the icon goes to the tray host as a file it reads and decodes itself.
  The item publishes its absolute path as `IconName` and its directory as
  `IconThemePath`, and leaves `IconPixmap` empty. The host's image loader
  decides the formats: Qt on Plasma and Quickshell, gdk-pixbuf on GNOME, which
  read PNG, JPEG, GIF and BMP, and WebP and SVG with their plugins installed.
  A file no tray shows any more is deleted at the first icon change at least
  30 seconds later, and one is written under another name and renamed, so a
  host never reads one half written. The files live in a
  directory of the process's own under `XDG_RUNTIME_DIR`, readable by the user
  alone, named by the SHA-256 of their contents and deleted on exit. A process
  that is killed leaves them behind, and the next one removes them, telling
  from a file lock that their owner is gone. Inside Flatpak they go to
  `$XDG_RUNTIME_DIR/app/$FLATPAK_ID`, which the host sees.
  A host that reads only `IconPixmap` shows no icon, and neither does a host
  outside a container that does not share the runtime directory. A container
  that sets no `XDG_RUNTIME_DIR` at all is logged as a warning.
- Linux: `setIcon` returns true for any bytes once the file is written, since
  the host decodes them later. Bytes it cannot read show its missing icon image.
- Windows: icons are decoded and scaled by WIC, which also reads ICO and TIFF
  and takes the largest image of an ICO. An embedded ICC profile is not
  applied, where the JDK's JPEG reader applied it. An icon past 4096x4096
  pixels is still refused before it is decoded.
- macOS: the bytes go to `NSImage` as they are, and the status button scales an
  image larger than the menu bar down to fit.
- Linux and macOS: an icon past 4096x4096 pixels is no longer refused, since
  libtray no longer decodes it there. The host's loader or `NSImage` decides.
  Windows, where WIC decodes in this process, still refuses one.
- Linux and Windows: a grayscale PNG shows the gray levels it stores. The JDK
  reads gray as linear and lightened it on the way to sRGB, so mid grays were
  shown too light, 0x40 as 0x89.

### Fixed
- Linux: a plain jar or a jlinked runtime on NixOS, or any JDK from nixpkgs,
  found no libdbus and got no tray, as the dynamic linker there knows no
  system library by name. libdbus is now loaded through `dev.hivens:solibfinder`
  0.1.2, a new dependency that arrives with libtray, which
  also looks at `-Ddev.hivens.libdbus`, `java.library.path`,
  `NIX_LD_LIBRARY_PATH` and the copy other processes of the same user have
  open, when nobody else can write to it.

### Removed
- `TrayBuilder.maxIconSize` and `TrayBuilder.subsampleOversizedIcons`, with
  their `Builder` setters. They only steered the Java decoder.
- The AWT and ImageIO entries in the native-image metadata. A native image no
  longer needs `libawt` and its companion libraries next to the executable.

## [0.4.0]

`TrayEvent` has two new kinds and `Tray` a new property, and Kotlin consumers
need Kotlin 2.4 or later. The README's migration section has the details.

### Added
- `Tray.hasHost` and `TrayEvent.HostChanged`: whether there is a tray to show
  the icon in, so an application can tell before it hides its last window
  there. On Linux it is the watcher's `IsStatusNotifierHostRegistered`, asked
  again whenever a host or the watcher comes or goes, and false without a
  watcher or a session bus. On Windows it is whether the notification area has
  taken the icon. macOS always has a place for it, so there it is true while
  the tray is open and the event never fires.
- `TrayEvent.Scrolled`: scrolling over the icon, as a direction and a number of
  wheel notches. On Linux it comes from the SNI `Scroll` call, which was
  answered and dropped before. Plasma passes Qt's 120 per notch, positive up,
  while waybar, swaybar and the GNOME extension pass 1, positive down, and both
  are brought to the same steps. On macOS touchpad movement is added up and its
  momentum left out. Windows does not report the wheel to notification icons.

### Changed
- Windows: `Tray.create` returns a tray when the shell has not taken the icon
  yet, where it returned null. `hasHost` is false until it has, and `setTooltip`
  and `setIcon` return false but keep the change for when the icon is shown.
- Linux: with `maxIconSize = null`, an icon is refused from 64 KiB of pixels
  below 4096x4096 instead of from exactly that size, see below. With
  `subsampleOversizedIcons` it is subsampled instead.
- macOS: `setTooltip`, `setIcon` and `setMenu` return false when the change,
  made on the main thread, failed. They logged nothing and returned true.
- The Kotlin standard library dependency is 2.5.0, and the library is compiled
  with Kotlin 2.5, whose metadata compilers before 2.4 do not read.

### Fixed
- Windows: an application started at login ahead of Explorer, or while it
  hangs, got no tray, as `Tray.create` gave up when the shell did not take the
  icon or did not answer within five seconds. The tray now offers the icon
  again every second for a minute, and on every `TaskbarCreated` after that.
- macOS: creating a tray on the main thread of an application whose toolkit
  pumps events itself, such as SWT or GLFW, made it a menu bar agent without a
  Dock icon. An application that is already set up is now left as it is.
- macOS: bytes that are no icon put the text placeholder beside the old icon
  instead of in its place.
- macOS: a setter called on the main thread overtook changes other threads had
  queued before it, and the older one stayed.
- macOS: a press on the icon released somewhere else still fired `Activated`.
- Linux: on Plasma and GNOME, a menu item enabled by the same `setMenu` call
  that added, removed or moved another item stayed greyed out and could not be
  clicked. libtray sent only a layout update and left `enabled` out when true,
  and those hosts keep what they last heard about an item. Changed items now
  go out with every layout change, and `enabled` is always stated.
- Linux: on Plasma, a submenu that had been opened once kept its old items
  when `setMenu` changed them. The layout update always named the root menu,
  and Plasma refetches only the level it names. It now names each menu whose
  items changed.
- Linux: the icon never appeared in qtile. Introspection declared none of the
  item's properties, and a host that builds its proxy from it could not read
  any. It now declares every property of the item and the menu, and `NewTitle`.
- Linux: two sandboxed applications with the same PID in their own namespaces
  asked for the same generated bus name, and the second got no tray. Another
  name is now tried. One set through `linuxBusName` is still used as it is.
- Linux: a watcher that answered the registration with an error, as one that
  owns its name before it is ready does, was never asked again. It is now
  retried for about 30 seconds. Registering again also no longer blocks the
  D-Bus thread, where a watcher that hung delayed replies to the tray host by
  up to a second.
- Linux: with `maxIconSize = null`, an icon just small enough for the
  `IconPixmap` property still made the bus daemon disconnect the item at the
  first `GetAll`, whose reply holds every property in one array.
- Linux: with `maxIconSize = null` and `subsampleOversizedIcons`, an icon too
  large for one D-Bus array but within the decode budget, such as 4096x4096,
  was refused while a larger one was shown. It is now subsampled as well.
- Linux: an initial icon that does not decode left the tray without one and
  logged nothing. It now logs a warning.
- Linux: dbusmenu's `GetGroupProperties` without ids answers for every item,
  `GetProperty` gives the spec's default for a property an item does not set,
  and the menu object serves `Version`, `TextDirection`, `Status` and
  `IconThemePath`.
- Linux: a watcher that appeared while the tray was being created, after the
  registration failed and before the item subscribed to `NameOwnerChanged`, was
  missed, and the icon stayed away until the watcher restarted. The item now
  subscribes first.

## [0.3.0]

`TrayBuilder` gained a property, so a jar compiled against 0.2.0 has to be
recompiled. That and the behaviour that changed are in the README's
migration section.

### Added
- GraalVM native-image metadata in the jar, under
  `META-INF/native-image/dev.hivens/libtray/reachability-metadata.json`:
  every downcall and upcall shape the Linux, Windows and macOS backends
  bind, the static methods they turn into upcall stubs, and the AWT and
  ImageIO entries icon handling needs, the latter only once a tray is
  created. Consumers no longer maintain their own copy. A test regenerates
  the file from the backends' descriptor lists and fails when the
  committed one drifts, and CI builds and runs a native check program on
  each platform against the jar. On Linux and Windows that check decodes
  palette PNGs at 1, 4 and 8 bits, gray at 1, 8 and 16, gray with alpha at
  8, RGB and RGBA at 8 and 16, and GIF, JPEG and BMP, a PNG and a JPEG
  among them with an embedded ICC profile, and compares the pixels with
  the JVM's.
- The jar's `native-image.properties` enables `SharedArenaSupport`,
  unlocking experimental options for that option alone. A native image
  only supports closing a shared arena with it, and `close()` releases the
  arenas the backends bind their native calls in, which otherwise failed
  quietly and leaked.
- `TrayBuilder.subsampleOversizedIcons`: an icon past 4096x4096 pixels is
  decoded subsampled to fit that budget, with a warning, instead of refused.
  Off by default.

### Changed
- An icon that would decode to more than 4096x4096 pixels (64 MiB as ARGB) is
  refused before it is decoded, with a warning, and `setIcon` returns false. A
  tray created with such an icon has none, and on macOS it shows the text
  placeholder. The size comes from the image header, so a small file that
  declares huge dimensions can no longer make libtray allocate a raster for
  them. Scaling also reads only the header for an icon that already fits
  instead of decoding it in full. With `maxIconSize = null`, macOS hands the
  bytes to `NSImage` untouched as before.
- **Binary-incompatible:** `TrayBuilder` gained `subsampleOversizedIcons`,
  so its constructor and generated `copy` changed shape. Kotlin source is
  unaffected, recompile against this version. Java callers of the
  seven-argument constructor stop compiling and should move to
  `TrayBuilder.of`, whose callers are unaffected.
- Oversized icons are scaled by area averaging on the pixel array instead
  of through `Image.getScaledInstance(SCALE_SMOOTH)` and a `Graphics2D`
  draw. The old path went through the AWT Toolkit image pipeline and
  Java2D, which start the platform toolkit (X11 on Linux) and need a large
  per-platform set of native-image metadata, and it fell back to a
  bilinear draw when the asynchronous image producer had not finished.
  Colour is averaged premultiplied by alpha. Against the previous output,
  alpha matches exactly and colour within one level.
- Icons decode and encode through in-memory streams. `ImageIO` used to create
  a temporary file on every call, which a read-only temp directory turned into
  a lost icon. Scaling also reads the source one row at a time instead of
  copying the whole frame.
- The Kotlin standard library dependency is 2.4.21.
- A failed `Tray.create` is logged at WARN with its stack trace instead of
  at INFO with the message only.
- Menu items keep their identity across `setMenu`: an item at the same place
  among items of its kind and id stays the same native item. On Linux it keeps
  its dbusmenu id, and a change of labels or enabled flags alone goes out as
  `ItemsPropertiesUpdated` instead of `LayoutUpdated`, so tray hosts update
  the menu they built rather than rebuild it, and an open submenu stays open.
  A `setMenu` that changes nothing sends no signal at all. On macOS the
  `NSMenu` and its items are updated in place, so an open menu shows the
  change. A click on an item `setMenu` removed while the menu was open is now
  delivered on every platform, as Windows already did. Linux and macOS dropped
  it.
- `setIcon` with an empty array logs a warning, keeps the current icon and
  returns false instead of throwing `IllegalArgumentException`, as it does
  for bytes that do not decode. On macOS it no longer gets that far either,
  so it does not show the text placeholder. `TrayBuilder` still rejects an
  empty initial icon.
- Linux: the StatusNotifierItem `Id` keeps the letters and digits of any
  script. It used to keep only `a-z` and `0-9`, so every title in another
  script became `tray`. A title in plain Latin letters keeps its `Id`. Where
  a title mixes scripts or has accented letters, the `Id` changes, and a host
  that stores settings per `Id` sees a new item.
- Windows: the tray menu is owned by the hidden top-level window instead of a
  message-only one, and a `WM_NULL` is posted after it closes, as the
  `TrackPopupMenu` documentation asks for a notification icon's menu.
  Windows only dismisses such a menu on an outside click when its owner is
  the foreground window, which a message-only window cannot become. Windows
  11 dismissed it either way.

### Fixed
- macOS: `Tray.create` returned null unless called on the Cocoa main thread,
  so AWT, Swing and Compose apps, whose code never runs there, got no tray.
  Its log suggested `-XstartOnFirstThread`, which makes AWT hang. It now
  builds the status item on the main queue and waits for it, so it can be
  called from any thread of such an app once its UI is up. Called before
  that, it still returns null, since creating the tray then would take the
  Cocoa application from AWT.
- Linux: a dbusmenu `EventGroup` call with missing or wrongly typed
  arguments crashed the process inside libdbus. It now gets an `InvalidArgs`
  error. Any client on the session bus could trigger this.
- Linux: `setIcon` with bytes that do not decode replaced the visible icon
  with nothing and returned true. It now keeps the current icon and returns
  false, as the Windows backend does.
- Linux: a click on an open menu that `setMenu` had just replaced could
  fire the new menu's item with the same position. Menu ids are no longer
  reused for another item within a tray, so such a click reaches the item
  that was clicked.
- Linux: dbusmenu calls with an id the menu never had (`Event`, `EventGroup`,
  `AboutToShow`, `AboutToShowGroup`, `GetLayout`, `GetProperty`) succeeded
  with an empty answer. They now reply `InvalidArgs`, or list the id in
  `idErrors` where the method has one, as the dbusmenu spec asks, and
  `GetGroupProperties` leaves such ids out instead of answering with no
  properties.
- Linux: `Get`, `GetAll`, `GetProperty` and `Event` calls with missing
  arguments got an empty reply, which for `Get` and `GetProperty` carried the
  wrong signature. They now get `InvalidArgs`. A dbusmenu reply is also built
  from one menu even when `setMenu` replaces it meanwhile.
- Linux: a method call without an interface, or on the `org.freedesktop.DBus`
  interface, got no reply, so the caller waited out its whole timeout. It now
  gets `UnknownMethod`.
- Linux: with `maxIconSize = null`, an icon of 4096x4096 pixels made the bus
  daemon disconnect the item at the tray host's first `IconPixmap` query, and
  a larger one made libdbus abort the whole process, since the pixels and the
  entry around them exceed the 64 MiB a D-Bus array may hold. Such an icon is
  now refused like one that does not decode.
- Linux: a menu nested 20 submenus deep made the bus daemon disconnect the
  item at the host's first `GetLayout`, while `isOpen` stayed true, since
  libdbus refuses messages nested that deep. `setMenu` now refuses a menu
  deeper than 19 submenus with a warning and returns false, and a tray
  created with one has no menu.
- Linux: the item only registered with `org.kde.StatusNotifierWatcher`, so a
  watcher that owns just `org.freedesktop.StatusNotifierWatcher` never showed
  it. That name is now tried when nobody owns the KDE one.
- Linux: `Introspect` answered with the item interface on every path,
  including `/`, and listed no child objects. A host that walks the object
  tree from `/` to find items would take `/` for the item, where every method
  is `UnknownMethod`. Each object is now introspected at its own path, `/`
  lists both, and other paths get `UnknownObject`.
- Linux: `Properties.Get` answered an empty string for any property it did
  not know, on any object path, including `AttentionIconPixmap` and
  `OverlayIconPixmap`, which the StatusNotifierItem spec types as `a(iiay)`.
  Those two and `AttentionMovieName` now have their spec types, an unknown
  property gets `UnknownProperty`, and a path other than the item's two
  objects gets `UnknownObject`.
- Linux: the item took a `NameOwnerChanged` signal from any sender. A client
  could address one to it directly and make it register with the watcher
  again, blocking its D-Bus thread for up to a second each time. Only the bus
  daemon's own signal counts now.
- A thread with its interrupt flag set got `InterruptedException` from the
  setters on Linux, from `close()` on all three platforms and from
  `Tray.create` on Windows, and `close()` then skipped its teardown. An
  interrupt arriving during `close()` now no longer cuts its wait short
  either. On macOS the same flag on the main thread could end the JVM from a
  menu click.
- Linux: a setter racing `close()` could throw instead of returning false.
- Linux and Windows: menu labels show `_` and `&` as written. The tray host
  read a single `_` as an access key marker and hid it, so `my_server`
  showed as `myserver`, and a Windows menu did the same with `&`. A label
  that used them to set an access key now shows them literally, as macOS
  always did.
- Windows: an idle tray woke its thread about 60 times a second. The pump
  now sleeps in `GetMessageW`. It also processes the `WM_CLOSE` that `close()`
  posts, which it used to exit before seeing, so the window is destroyed
  before its class is unregistered.
- Windows: setters from different threads could interleave on the shared
  `NOTIFYICONDATA`, and a setter racing `close()` could throw. `close()` also
  released native handles a pump thread that had not stopped was still using,
  and a window message arriving then could end the JVM.
- Windows: when the pump thread was slow to start, `Tray.create` could close
  the native bindings it was still using, and an icon added after `close()`
  removed the entry could stay in the notification area.
- Windows: the icon disappeared for good when Explorer restarted. The tray
  window was message-only, and such a window never gets the `TaskbarCreated`
  broadcast a restarted Explorer sends. It is now a hidden top-level window
  that adds the icon again on that broadcast, also when the application
  runs elevated.
- Windows: the error code logged for a failed call could be wrong. It came
  from a separate `GetLastError` call, and the JVM can reset the code in
  between. It is now captured as the failed call returns.
- Windows: a tooltip longer than 127 UTF-16 units was cut without regard to
  surrogate pairs, so an emoji or another character outside the Basic
  Multilingual Plane at the cut left half of itself behind as a stray glyph.
  The cut now drops the whole character.
- Windows: when the shell refused `NOTIFYICON_VERSION_4`, the menu opened at
  the top left of the screen, since the legacy callback carries the icon id
  where version 4 carries the cursor position. It now opens at the cursor.
  Windows 10 and later accept version 4, so this path should not be reached.
- A menu passed to `setMenu`, or to `TrayBuilder`, kept the caller's lists.
  Windows reads them at every right click on its message pump thread and
  macOS builds the `NSMenu` later on the main queue, so changing a list
  afterwards changed the menu shown, raced those threads, and could leave a
  menu with no items despite the check in its constructor. libtray now copies
  the lists when it takes the menu, and `setMenu` with a menu whose list was
  emptied after it was built returns false. On macOS the icon bytes are
  copied the same way before the main queue reads them.
- macOS: when the Cocoa main thread did not get to the teardown within two
  seconds, `close()` ran it on the calling thread, where AppKit raises an
  exception that can end the process. The teardown now stays queued, `close()`
  returns after the two seconds, and the icon goes away once the main thread
  is free.
- macOS: with more than one tray, a menu click could be delivered to the
  wrong tray, because menu item tags were only unique within a tray.
- macOS: each `Tray.create` kept another set of native bindings alive for the
  life of the process. All trays now share one.

## [0.2.0]

This release reworks the public API for Java callers and the threading
of event delivery. It breaks source and binary compatibility in the
places listed under Changed, and the README has a migration section.

### Added
- `TrayBuilder.linuxBusName`: the well-known D-Bus name the Linux
  backend requests for its StatusNotifierItem. Null keeps the generated
  `org.kde.StatusNotifierItem-PID-N`. A Flatpak app can set a name under
  its own app ID, which the sandbox lets it own by default, and then
  needs only `--talk-name=org.kde.StatusNotifierWatcher` instead of
  `--own-name=org.kde.*`. The name must be free on the session bus, so a
  second instance asking for the same one gets no tray.
- `Tray.onEvent(executor, listener)`: each event is handed to the
  executor instead of run on the event thread, so a consumer can receive
  events straight on its UI thread (`Platform::runLater`,
  `SwingUtilities::invokeLater`, `Dispatchers.Main.asExecutor()`).
- `TrayBuilder.of(title, iconBytes)` returns a fluent `TrayBuilder.Builder`
  for Java, with one setter per optional field and the constructor's
  defaults. A field added later becomes another setter, so Java call
  sites stop breaking whenever `TrayBuilder` grows.
- Java conveniences that change nothing for Kotlin: `Tray.create` is
  `@JvmStatic`, `TrayMenuItem.Standard` and `Submenu` have
  `@JvmOverloads`, and `TrayMenu` has a varargs constructor.
- Windows fires `TrayEvent.MenuRequested` when the user asks for the
  menu.
- macOS delivers clicks on the status item. A transparent view over the
  status button receives the mouse events with the event itself, so a
  middle click fires `MiddleActivated` and a right click or Control-click
  opens the menu and fires `MenuRequested`. It does not rely on
  `[NSApp currentEvent]`, which a control's action can no longer trust on
  macOS 27. `TrayBuilder.macosMenuOnPrimaryClick` decides the primary
  click: true, the default, keeps opening the menu as Mac users expect,
  and false fires `Activated` instead. The menu is attached to the status
  item only while it is shown and still opens on press.

### Changed
- **Breaking:** events are delivered on one libtray-owned event thread
  per tray, in firing order, instead of on the thread the backend
  received them on (the D-Bus I/O thread, the Win32 message pump, the
  Cocoa main thread). A listener that blocks now delays later events for
  its tray and nothing else: it can no longer hold up replies to the tray
  host or keep `close()` from releasing the D-Bus connection. A macOS
  listener that touched AppKit relying on being on the main thread has
  to register with an executor now.
- **Breaking:** `Tray.onEvent` takes a `TrayEventListener` (a
  `fun interface`) and returns a `TraySubscription` instead of a
  `() -> Unit`. Kotlin lambdas and function-typed values still convert,
  so only code that stores or invokes the returned handle changes:
  `unsubscribe()` becomes `subscription.close()`. Java no longer returns
  `Unit.INSTANCE` from the listener, and `TraySubscription.close()`
  declares no checked exception. A class that implements `Tray` itself,
  such as a test double, has to implement both `onEvent` overloads.
- **Breaking:** `TrayMenuItem.Submenu` takes `items` before `enabled`,
  matching `Standard`, where `enabled` is the trailing default.
  Positional calls that passed `enabled` third have to move it.
- **Binary-incompatible:** `TrayBuilder` gained two properties,
  `linuxBusName` and `macosMenuOnPrimaryClick`, so its constructor and
  generated `copy` changed shape. Kotlin source is unaffected, but a jar
  compiled against 0.1.3 that relies on the default arguments or calls
  `copy` hits `NoSuchMethodError`, and Java callers of the five-argument
  constructor stop compiling. Java should move to `TrayBuilder.of`.
- `TrayEvent.MenuRequested` means that the user asked for the menu, with
  timing explicitly best effort, instead of being a Linux-only echo of
  the SNI `ContextMenu` call. On Linux it stays host-dependent: a host
  that renders the dbusmenu itself may never call `ContextMenu`.
- `TrayBuilder.title` no longer claims to be the Linux bus name suffix.
  It never was: the backend derives only the SNI `Id` from it.

### Fixed
- Linux: the I/O thread no longer flushes after each send.
  `dbus_connection_flush` blocks until the socket takes the whole
  message, so against a bus daemon that stopped reading it never
  returned, and `close()` gave up after two seconds and leaked the
  connection. `dbus_connection_send` only queues, and the poll at the
  end of the same iteration writes what the socket accepts, so no call
  on that thread outlasts the poll interval and `close()` joins it in
  tens of milliseconds even then. Reply latency is unchanged.
- macOS: `close()` runs its teardown on the Cocoa main queue and waits up
  to two seconds for it, then falls back to the calling thread.
  `NSStatusItem` is main-thread-only and `close()` is usually called from
  a listener, which now runs on the event thread. Queued behind the main
  queue, the teardown also no longer races a `setIcon` or `setMenu` that
  is already executing there.
- Windows opens the context menu on `WM_CONTEXTMENU` when the shell
  accepted `NOTIFYICON_VERSION_4`, and on `WM_RBUTTONUP` only otherwise.
  A version 4 shell sends both for one right click, and both were routed
  to the popup.
- Linux: the `DBusMessageIter` scratch is declared as ten longs instead
  of eighty bytes. A byte sequence carries alignment 1 while libdbus
  stores pointers in the struct, and it only worked because malloc hands
  back 16-aligned blocks.

## [0.1.3]

### Added
- `TrayBuilder.maxIconSize`: icons longer than this on either edge are
  scaled to fit (aspect ratio preserved, re-encoded as PNG, logged at
  WARN with the before/after sizes) before any backend sees them, on the
  initial icon and on every `setIcon`. Defaults to 256, which is the
  largest size the Win32 backend accepts and past which no tray host
  renders more detail. Set it to null to send the original bytes. A
  1024x1024 icon on Linux was 4 MiB re-marshalled into the `IconPixmap`
  property on every host query; scaled, that is 256 KiB and
  `Properties.GetAll` answers in 40-46 ms instead of 744-1816 ms.

### Changed
- **Binary-incompatible:** `TrayBuilder` gained a fifth property, so its
  constructor and generated `copy` changed shape. Kotlin code recompiled
  against 0.1.3 is unaffected, but a jar compiled against 0.1.2 that
  relies on the default arguments hits `NoSuchMethodError`, and Java
  callers of the four-argument constructor stop compiling. Recompile
  downstream consumers. (Pre-1.0: the API can still shift.)
- `TrayEvent` documents per-backend coverage instead of promising that
  every backend fires at least `Activated`. It does not: macOS routes the
  primary button into the `NSStatusItem` menu and libtray installs no
  target-action on the status button, so no click reaches the consumer
  there. `MenuRequested` is Linux-only, and its description no longer
  claims it can be used to rebuild a menu lazily -- the host renders from
  the layout it already fetched, so the event arrives alongside the menu,
  not before it. `MenuItemSelected` is the only event all three deliver.
- Linux: clicking a submenu parent no longer fires `MenuItemSelected`.
  Windows returns the submenu rather than a command from
  `TrackPopupMenu`, and an AppKit submenu parent carries no action, so
  the event only ever existed on Linux.

### Fixed
- Linux: replies to the tray host went out up to a full second late. The
  backend drained its outgoing queue on a thread separate from the one
  polling the socket, but libdbus serialises all socket work behind a
  per-connection io-path lock that `dbus_connection_read_write` holds for
  the whole of its blocking poll. Every `dbus_connection_flush` from the
  sender thread therefore waited that poll out, so a property query took
  ~1 s to answer and a right-click -- which costs the host an
  `AboutToShow` plus a `GetLayout` -- took ~2 s to open the menu. Polling
  and sending now share one thread that drains the queue between poll
  iterations; measured against an isolated session bus, `GetLayout` and
  `Properties.GetAll` drop from 1003-1017 ms to the 2-16 ms bus
  round-trip. State changes pushed by the caller (`setTooltip`,
  `setIcon`, `setMenu`) are sent within the poll interval, now 100 ms.
- Linux: the `IconPixmap` property is marshalled with
  `dbus_message_iter_append_fixed_array` instead of one
  `append_basic` per byte. The old path cost one FFM downcall per
  channel byte -- 16 thousand for a 64x64 icon, 4.2 million for a
  1024x1024 one -- on every property query the host makes. A 1024x1024
  icon's `Properties.GetAll` drops from 744-1816 ms to 549-594 ms; the
  remainder is the 4 MiB itself crossing the bus, which is a reason to
  hand the tray a small icon rather than a full-resolution one.
- Linux: `Event(id, "clicked")` for a separator or a disabled entry no
  longer reaches the consumer. Node ids are public over the bus and a
  host can send any of them, and neither shape is selectable on Windows
  or macOS. A separator previously arrived as `MenuItemSelected("---")`.
- Linux: the `DBusError` used for the `NameOwnerChanged` match rule is
  freed, and the bindings arena is released when `create()` fails after
  loading libdbus (no session bus, or the well-known name is refused) --
  each failed attempt previously leaked the library lookup plus a
  downcall handle per bound symbol. The connection is also closed, not
  just unrefed, on the name-request failure path.
- macOS: `TrayMenuItem.enabled = false` now actually greys the item out.
  `NSMenu.autoenablesItems` defaults to YES, which makes AppKit
  recompute enablement from the responder chain at display time and
  overwrite `setEnabled:NO` for every item whose action the menu target
  implements -- so disabled entries rendered as normal clickable ones,
  unlike on Linux and Windows.
- macOS: an AppKit call marshalled onto the main queue re-checks the open
  flag before running, so a queued `setIcon` / `setMenu` that has not
  started by the time `close()` releases the `NSStatusItem` no longer
  messages a deallocated object. It does not close the window entirely:
  `close()` still runs on the caller's thread, so an action already
  executing when it lands can still race. Calling `close()` from the same
  thread that drives the tray avoids that.
- macOS: the Objective-C class and selector caches are concurrent maps.
  `close()` resolves both from the caller's thread while queued actions
  resolve them on the main queue; two threads growing a plain `HashMap`
  can drop entries or spin inside a resize.
- macOS: the per-call `applyIcon` diagnostics log at debug rather than
  info -- a consumer animating the tray glyph got three info lines per
  frame.
- Windows: middle-click fires `TrayEvent.MiddleActivated`, which the
  event's own documentation already promised. `WM_MBUTTONUP` was never
  routed.
- Windows: `close()` no longer posts `WM_CANCELMODE` / `WM_CLOSE` when
  the message-only window was never created. `PostMessageW` with a NULL
  `hWnd` posts to the *calling* thread's queue, so tearing down a
  half-built instance pushed two stray window messages into whatever
  thread called `close()` -- the EDT, for a UI consumer.
- Windows: the bindings arena is released when `create()` fails, matching
  the Linux fix above. The pre-instance `DefWindowProcW` used by the
  WndProc fallback is bound onto the process-lifetime arena rather than a
  per-Tray one, so a failed or closed instance cannot leave it pointing
  into freed memory -- which would have made a later `Tray.create` return
  a window that was never created.
- Windows: the message pump backs off after a failed iteration instead of
  spinning. A permanently-failing `PeekMessageW` -- against a closed
  arena, say -- pinned a core for the life of the process.
- Linux: `close()` leaves the D-Bus connection allocated instead of
  freeing it when the I/O thread has not stopped in time, and the
  watcher re-registration's reply timeout is bounded below that budget.
  Freeing the connection while the thread is still inside a libdbus call
  -- reachable through a blocking `onEvent` handler, or a tray host
  restarting during shutdown -- crashed in libdbus rather than in
  anything a consumer could see.

## [0.1.2]

### Fixed
- Linux: the SNI backend opens a private D-Bus connection
  (`dbus_bus_get_private`) instead of the process-shared `dbus_bus_get`
  one. A shared connection has a single incoming-message queue; when
  another libdbus user in the same process runs its own
  `dbus_connection_pop_message` loop (for instance a sibling
  notification library), it could pop -- and discard -- the tray host's
  property queries before this backend's pump saw them, so the icon
  never rendered on startup and only appeared after the tray host was
  restarted. A private connection is drained solely by our own pump.
- Linux: `exit_on_disconnect` is turned off on the connection. libdbus
  defaults it on, which `_exit()`s the whole process if the session bus
  drops; the pump loop now idles on a dead connection instead of taking
  the host application down with it.
- Linux: `close()` closes the private connection before the final unref,
  as the private-connection contract requires.

## [0.1.1]

### Fixed
- Linux: the `DBusMessageIter` scratch buffer was 64 bytes, but the
  struct is 72 on x86_64 / aarch64 -- libdbus wrote its trailing pointer
  8 bytes past the allocation on every `dbus_message_iter_*` call,
  silently corrupting adjacent arena memory. Reserved 80.
- Linux: unhandled D-Bus method calls now receive an
  `org.freedesktop.DBus.Error.UnknownMethod` reply instead of silence.
  A caller that probes an object before subscribing otherwise blocked to
  its own ~25 s timeout. `Properties.Get` / `GetAll` for a foreign
  interface returns `UnknownInterface` rather than a mistyped empty
  reply, and method dispatch is filtered by object path (SNI on
  `/StatusNotifierItem`, dbusmenu on `/MenuBar`).
- Linux: `DBusError` is freed on the `dbus_bus_get` /
  `dbus_bus_request_name` failure paths and after `registerWithWatcher`
  -- libdbus heap-allocates the error's `name` / `message`, which the
  confined arena does not own. `readBasicString` now also accepts
  OBJECT_PATH and SIGNATURE, not only STRING.
- Linux: `close()` drains the outgoing queue after both worker threads
  join. The pump thread (joined second) could enqueue a reply after the
  sender thread's final drain, leaking that libdbus message.
- Linux / Windows: the per-instance Panama arena (library lookup +
  downcall handles, and the Win32 reusable `NOTIFYICONDATA`) is closed
  on `close()`, so repeated create/close cycles no longer leak native
  memory. macOS keeps its arena for the process lifetime -- the new
  main-queue path (below) can hold deferred references to it.
- macOS: NSMenu, NSMenuItem, child NSMenu and NSImage objects no longer
  leak one reference each on every `setMenu` / `setIcon`. Alloc-owned
  objects are released after the call that retains them (the menu had an
  extra `objc_retain` on top of the alloc +1 with only one release; the
  items and the image were never released at all).
- macOS: the text bullet fallback is cleared once a real icon installs.
  Ventura+ `NSStatusBarButton` renders both an image and a title, which
  left a stray dot beside the icon.
- Windows: closing while a context menu is open no longer hangs for the
  menu's lifetime. `close()` posts `WM_CANCELMODE` to the owner window
  so the tracking `TrackPopupMenu` returns and the pump thread can then
  process `WM_CLOSE`.

### Added
- macOS: mutating calls (`setIcon` / `setTooltip` / `setMenu`) marshal
  onto the Cocoa main queue via libdispatch (`dispatch_async_f`); a call
  already on the main thread runs inline. AppKit now always runs on the
  main thread regardless of which thread the consumer calls from (#3).
- Linux: the item re-registers with the StatusNotifierWatcher when the
  tray host restarts (subscribes to `NameOwnerChanged`). Previously the
  icon vanished permanently on a shell / tray-widget restart, and an
  item created before any watcher existed never recovered (#10).

### Changed
- `SmokeMain` moved into the test source set so it no longer ships in
  the published library jar.

## [0.1.0]

### Fixed
- macOS backend: no longer crashes a host UI toolkit on tray creation
  (#5). When a host (JavaFX/Glass, Compose/Skiko, AWT) already owned
  NSApplication and was running its event loop, libtray re-ran
  `[NSApp finishLaunching]` and flipped the activation policy to
  Accessory; on JavaFX/Intel this destabilised Glass's CVDisplayLink
  pulse timer and crashed the JVM with a SIGSEGV in `objc_msgSend`.
  The NSApp bootstrap is now gated on `[NSApp isRunning]`: host-owned
  apps get just the status item, while libtray still bootstraps NSApp
  when it owns it (headless / smoke).
- Windows backend: tray icon no longer renders upside down (#4). The
  PNG-to-HICON path was flipping the color rows into bottom-up order
  before `CreateIcon`. `CreateIcon` builds DDBs (via `CreateBitmap`),
  whose scanlines run top-to-bottom; bottom-up is the DIB convention,
  not the DDB one. Rows are now fed top-down, matching what the shell
  expects. The bug stayed invisible on vertically near-symmetric
  glyphs and only showed on asymmetric icons.
- Linux backend: `dbus_connection_flush` no longer runs on the caller
  thread. Public mutators (`setTooltip`, `setMenu`, `setIcon`) enqueue
  the outgoing message on a `LinkedBlockingQueue<MemorySegment>`; a
  dedicated `libtray-sni-sender-<pid>` daemon thread drains the queue
  and performs the blocking `send` + `flush` + `unref` triplet there.
  A multi-signal burst (e.g. `setMenu` emits `LayoutUpdated`, a
  following `setTooltip` emits `NewTitle` + `NewToolTip`) previously
  stalled the caller for over a second on a busy session bus -- in
  UI-toolkit consumers (AWT/EDT, Compose Desktop's Swing dispatcher,
  JavaFX) this manifested as full-window freezes.

### Added
- Repository scaffold: Apache 2.0 license, Gradle/Kotlin build,
  Java 22 toolchain (Project Panama floor — `java.lang.foreign`
  finalized as JEP 454), gradle wrapper.
- Public API surface in `dev.hivens.libtray`:
  `Tray` interface (open/close lifecycle, icon + tooltip + menu
  setters, event subscription), `TrayBuilder` (immutable construction
  parameters), `TrayEvent` sealed hierarchy
  (`Activated` / `MiddleActivated` / `MenuRequested` /
  `MenuItemSelected`), `TrayMenu` + `TrayMenuItem` sealed model
  (`Standard` / `Submenu` / `Separator`).
- `Tray.create(builder)` factory that detects the host OS and dispatches
  to the matching backend; returns null when no backend is available
  rather than throwing, so callers degrade gracefully to a no-tray UX
  instead of guarding every construction with a try/catch.
- Linux backend: StatusNotifierItem over D-Bus
  (`org.kde.StatusNotifierItem`) + DBusMenu (`com.canonical.dbusmenu`)
  for the right-click menu. Pure Panama bindings to libdbus; no GTK,
  no GLib runtime dependency. Works under KDE Plasma, GNOME with the
  SNI extension, Hyprland (via waybar / similar), Cinnamon, Budgie.
- Stub backends for Windows and macOS that report `isAvailable=false`
  until the real implementations land — the factory's dispatch
  mechanism is in place from day one so the eventual swap is
  implementation-only.
- Basic CI workflow: build + test on Linux runners. Windows / macOS
  CI matrices add when the platform backends land.
