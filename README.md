<div align="center">
  <h1>libtray</h1>
</div>

<div align="center">

[![License](https://img.shields.io/badge/license-Apache_2.0-86dbd7?style=for-the-badge&logoColor=D9E0EE&labelColor=1E202B)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-22+-BB86FC?style=for-the-badge&logo=openjdk&logoColor=D9E0EE&labelColor=1E202B)](#)
[![Platform](https://img.shields.io/badge/Linux%20%7C%20Windows%20%7C%20macOS-supported-86dbce?style=for-the-badge&logoColor=D9E0EE&labelColor=1E202B)](#)

</div>

<div align="center">
  <h3>Cross-platform system tray for JVM 22+ via Project Panama.</h3>
</div>

---

A small, focused replacement for [`dorkbox/SystemTray`](https://github.com/dorkbox/SystemTray)
(unmaintained since 2023). Designed for modern JVM desktop apps that already
draw their own UI (Compose Desktop, Skiko, Swing, JavaFX) and need only a
tray icon + right-click menu — not a full UI toolkit.

<details>
  <summary>Why another tray library</summary>

dorkbox/SystemTray hardcodes a JNA version check that conflicts with JBR
25's bundled JNA, requires `-Djna.nosys=true` to work around an AWT loader
clash, and uses runtime bytecode patching (javassist) that fails the
stricter stackmap verifier in modern JVMs. None of that is fixable with a
patch — the architecture predates Project Panama (`java.lang.foreign`,
JEP 454 finalized in JDK 22) and would need to be rewritten anyway.

libtray is the rewrite. Pure Panama bindings, no JNA, no AWT patching,
no transitive GTK/GLib pull-in on Linux. The library is small enough to
read end-to-end in one sitting.
</details>

<details>
  <summary>Platform backends</summary>

| Platform | Backend                                                                         | Notes                                                                                                                                                                                   |
|----------|---------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Linux    | `org.kde.StatusNotifierItem` over D-Bus + `com.canonical.dbusmenu` for the menu | Talks to the desktop's tray host directly via libdbus. No GTK / GLib runtime dependency. Works on KDE, GNOME with the SNI extension, Hyprland (via waybar / similar), Cinnamon, Budgie. |
| Windows  | `Shell_NotifyIcon` via `shell32`                                                | Win32 message-pump driven. The classic "balloon notification" surface.                                                                                                                  |
| macOS    | `NSStatusBar` / `NSStatusItem` via AppKit + `objc_msgSend`                      | Menu-bar item top-right. `Tray.create` works from any thread once the app's UI toolkit (AWT, Swing, Compose, JavaFX) is up. Called earlier, it returns `null`.                          |

Each backend lives in its own package so consumers can audit / patch the
one that affects them without grokking the others.

Event coverage is not uniform, because how much of the interaction the
platform keeps to itself differs. Put anything essential in the menu:

| Event                       | Linux                    | Windows | macOS                                                                                         |
|-----------------------------|--------------------------|---------|-----------------------------------------------------------------------------------------------|
| `MenuItemSelected`          | yes                      | yes     | yes                                                                                           |
| `Activated` (primary click) | yes                      | yes     | when `macosMenuOnPrimaryClick` is false or no menu is set, otherwise the click opens the menu |
| `MiddleActivated`           | yes                      | yes     | yes                                                                                           |
| `MenuRequested`             | depends on the tray host | yes     | yes                                                                                           |
| `Scrolled`                  | depends on the tray host | no      | yes                                                                                           |
| `HostChanged`               | yes                      | yes     | no                                                                                            |
</details>

<details>
  <summary>Install</summary>

Available on Maven Central:

```kotlin
dependencies {
    implementation("dev.hivens:libtray:0.5.0")
}
```

Requires JDK 22+ (Project Panama). Caller must pass
`--enable-native-access=ALL-UNNAMED` (or grant the library's module
specifically) to permit the native calls.

**NixOS.** On Linux libtray loads libdbus through
[solibfinder](https://github.com/Kitty-Hivens/solibfinder), which also finds
it where the dynamic linker does not by name: on NixOS, or under a JDK from
nixpkgs, it takes the copy the desktop already has open. When that finds
nothing, `Tray.create` returns null and the log says so. Then pass the path,
`-Ddev.hivens.libdbus=/nix/store/...-dbus-<version>-lib/lib/libdbus-1.so.3`,
or the directory in `java.library.path`. On the module path, grant native
access to `solibfinder` too, the module name its jar declares.

**GraalVM native image.** The jar ships its reachability metadata in
`META-INF/native-image/dev.hivens/libtray/`, which `native-image` picks up
from the classpath: every foreign call shape and upcall the three backends
use. Pass `--enable-native-access=ALL-UNNAMED` to `native-image` as well.
libtray decodes no images and uses no AWT, so nothing ships next to the
executable. CI builds and runs a native check program on Linux, Windows and
macOS against the jar and its metadata, using GraalVM for JDK 25. Older
versions are untested, and the `SharedArenaSupport` option the jar enables
may not exist on them.

On Windows the check decodes icons of every kind it knows of through WIC
and reads each back from the icon the shell gets: palette PNGs at 1, 4 and
8 bits (as `pngquant` and `optipng` write them), gray PNGs at 1, 8 and 16
bits, gray with alpha at 8 bits, RGB and RGBA PNGs at 8 and 16 bits, GIF,
JPEG, BMP and a multi-size ICO. On Linux it checks that each reaches the
tray host as a file with its bytes untouched.
</details>

<details>
  <summary>Icons</summary>

libtray decodes no icons itself. Each platform does, with its own decoder,
so the formats are the platform's and a tray never loads AWT into the
process. PNG works everywhere.

| Platform | Decoded by    | Notes                                                                                                                                                                                                                                                                                                                                                                                                             |
|----------|---------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Linux    | the tray host | The icon is written to a file under `XDG_RUNTIME_DIR`, readable by the user alone, and its absolute path published as `IconName`. Plasma, the GNOME AppIndicator extension and Quickshell read PNG, JPEG, GIF and BMP, and WebP and SVG with the host's plugins for them (qt6-imageformats and qt6-svg for Qt, webp-pixbuf-loader and librsvg for gdk-pixbuf). A host that reads only `IconPixmap` shows no icon. |
| Windows  | WIC           | PNG, JPEG, GIF, BMP, ICO and TIFF. Larger than 256 pixels is scaled down to fit, past 4096x4096 is refused before it is decoded. An embedded ICC profile is not applied.                                                                                                                                                                                                                                          |
| macOS    | `NSImage`     | Also ICNS, HEIC and PDF. The status button scales a large icon down to the menu bar.                                                                                                                                                                                                                                                                                                                              |

Only Windows refuses an icon for its size, past 4096x4096 pixels, since only
there the decoder runs in this process. On Linux and macOS the tray host's
loader or `NSImage` decides what it takes, so check the size of icons from an
untrusted source, such as avatars, before handing them over.

In a container, share the host's runtime directory and set the variable, for
example `podman run -v "$XDG_RUNTIME_DIR:$XDG_RUNTIME_DIR" -e XDG_RUNTIME_DIR`.
Without it the tray host gets paths to files only the container sees and
shows no icon. libtray logs a warning when a container sets no
`XDG_RUNTIME_DIR` at all, and cannot tell when the variable is set but the
directory is not shared. Distrobox and toolbox share it already, and Flatpak
and Snap are handled.

On Linux the icon files are named by the SHA-256 of their contents. One no
tray shows any more is deleted at the first icon change at least 30 seconds
later, and the rest when the process exits. A process that is killed leaves
them behind, and the next libtray process removes them. Inside Flatpak they
go to `$XDG_RUNTIME_DIR/app/$FLATPAK_ID`, the part of the runtime directory
the host can see.
</details>

<details>
  <summary>Use</summary>

```kotlin
import dev.hivens.libtray.*

val tray = Tray.create(
    TrayBuilder(
        title = "MyApp",
        iconBytes = Files.readAllBytes(Path.of("icon.png")),
        tooltip = "MyApp — running",
        menu = TrayMenu(listOf(
            TrayMenuItem.Standard(id = "show", label = "Show window"),
            TrayMenuItem.Separator,
            TrayMenuItem.Standard(id = "exit", label = "Exit"),
        )),
    ),
) ?: error("Tray not supported on this platform")

tray.onEvent { event ->
    when (event) {
        is TrayEvent.Activated -> showMainWindow()
        is TrayEvent.MenuItemSelected -> when (event.id) {
            "show" -> showMainWindow()
            "exit" -> exitProcess(0)
        }
        else -> Unit
    }
}

// On app shutdown
tray.close()
```

`onEvent` returns a `TraySubscription`, close it to stop listening.
Listeners run on an event thread libtray keeps per tray, in the order
things happened, so a slow listener never stalls the tray itself. To
receive events on your UI thread instead, pass its executor:

```kotlin
tray.onEvent(Dispatchers.Main.asExecutor()) { event -> /* on the UI thread */ }
```

From Java, `TrayBuilder.of` builds the same thing without the
all-arguments constructor:

```java
Tray tray = Tray.create(TrayBuilder.of("MyApp", iconBytes)
    .tooltip("MyApp")
    .menu(new TrayMenu(
        new TrayMenuItem.Standard("show", "Show window"),
        TrayMenuItem.Separator.INSTANCE,
        new TrayMenuItem.Standard("exit", "Exit")))
    .build());

if (tray != null) {
    tray.onEvent(Platform::runLater, event -> {
        switch (event) {
            case TrayEvent.Activated a -> showMainWindow();
            case TrayEvent.MenuItemSelected s when s.getId().equals("exit") -> Platform.exit();
            default -> { }
        }
    });
}
```

Before hiding the last window to the tray, check that there is a tray to
show the icon. On Linux there may be none, or it may go away later, and on
Windows an application started at login can be ahead of Explorer:

```kotlin
tray.onEvent { event ->
    if (event is TrayEvent.HostChanged) scheduleTrayCheck()
}
if (tray.hasHost) hideMainWindow()
```

A desktop shell that restarts is gone for a few seconds, so give it that
long and look at `hasHost` again before bringing a window back. `hasHost` is
the StatusNotifierWatcher's answer on Linux, and as right as the watcher is.
On macOS it is true while the tray is open.

For Flatpak on Linux, set `linuxBusName` to a unique name within your
application ID's D-Bus namespace:

```kotlin
TrayBuilder(
    title = "MyApp",
    iconBytes = iconBytes,
    linuxBusName = "com.example.MyApp.StatusNotifierItem",
)
```

The Flatpak manifest still needs permission to talk to the tray watcher:

```yaml
finish-args:
  - --talk-name=org.kde.StatusNotifierWatcher
```

No `--own-name=org.kde.*` permission is needed for this setup. Outside
Flatpak, omitting `linuxBusName` preserves the generated
`org.kde.StatusNotifierItem-PID-N` name.

The name is held for the whole session bus, so a second running instance
of the app that asks for the same one gets no icon (`Tray.create` returns
null). Single-instance apps can use a fixed name as shown.
</details>

<details>
  <summary>Migrating</summary>

### From 0.4.0

`TrayBuilder.maxIconSize` and `TrayBuilder.subsampleOversizedIcons` are gone,
with their `Builder` setters. They steered the Java decoder libtray no longer
has. Remove them from the call: the platform scales the icon to the size it
draws. A jar built against 0.4.0 throws `NoSuchMethodError` until it is
recompiled.

Behaviour that changed under existing calls:

- On Linux the tray host decodes the icon, so `setIcon` returns true for any
  bytes once they are written, and a host that cannot read them shows its own
  missing icon image. A host that reads only the `IconPixmap` property shows no
  icon.
- On Linux, JPEG, GIF and BMP keep working through the host's decoder, and
  SVG and WebP now work as well where the host has their plugins.
- On Linux and Windows, a grayscale PNG shows the gray levels it stores, where
  it used to be shown lighter.
- On Windows, ICO and TIFF now work, and a JPEG with an embedded ICC profile
  shows its colours as stored, without the profile applied.
- On macOS a large icon reaches `NSImage` as it is, where libtray scaled it to
  256 pixels first, and the status button scales it to the menu bar.
- On Linux and macOS an icon past 4096x4096 pixels is no longer refused. The
  tray host or `NSImage` decodes whatever it is given.

libtray now depends on `dev.hivens:solibfinder`, which arrives with it. On the
module path, grant native access to `solibfinder` as well as to libtray.

### From 0.3.0

`TrayEvent` gained `Scrolled` and `HostChanged`. A Kotlin `when` or a Java
`switch` that lists every event without an `else` or `default` stops
compiling until it handles them. In a jar built against 0.3.0, such a `switch`,
or a `when` used as an expression, throws when one of them arrives. libtray
logs that and goes on, but recompile to handle them. `Tray` gained `hasHost`,
which a class implementing `Tray`, such as a test double, has to provide.

The library is compiled with Kotlin 2.5, so Kotlin callers need Kotlin 2.4 or
later. Java callers are unaffected.

Behaviour that changed under existing calls:

- On Windows, `Tray.create` returns a tray when Explorer is not up yet or does
  not answer, where it used to return null. Its `hasHost` is false until the
  icon is shown, and until then `setTooltip` and `setIcon` return false but keep
  the change. Code that only checks for null should look at `hasHost` as well.
- On Linux with `maxIconSize = null`, an icon just below 4096x4096 pixels is
  refused, unless `subsampleOversizedIcons` is set.
- On macOS, a setter called on the main thread returns false when the change
  failed, instead of true.

### From 0.2.0

`TrayBuilder` gained `subsampleOversizedIcons`, so a jar built against
0.2.0 throws `NoSuchMethodError` until it is recompiled. Kotlin source is
unaffected. Java callers of the seven-argument constructor stop compiling
and should move to `TrayBuilder.of(title, icon)...build()`, which keeps
compiling as fields are added.

Behaviour that changed under existing calls:

- An icon that would decode to more than 4096x4096 pixels is refused with a
  warning and `setIcon` returns false. A tray created with one has no icon.
  Set `subsampleOversizedIcons` to decode it at lower quality instead.
- `setIcon` with an empty array returns false instead of throwing.
- A click on a menu item that `setMenu` removed while the menu was open is
  delivered on every platform. A listener that treats every
  `MenuItemSelected` id as one of the current menu's should check it.
- `_` and `&` in menu labels are shown as written. A label that used them to
  set an access key on Linux or Windows shows the character instead.
- On Linux, a title with letters outside `a-z` gets a different SNI `Id`, so a
  tray host that stores settings per `Id` sees a new item.
- On Linux, `setMenu` refuses a menu nested more than 19 submenus deep.

### From 0.1.3

The event API, the threading of events and `TrayBuilder` all changed.
Recompile against the new version in any case: a jar built against
0.1.3 throws `NoSuchMethodError`.

| Change                                                            | Kotlin                                                                                                                            | Java                                                                                |
|-------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------|
| `onEvent` returns a `TraySubscription`                            | Lambdas compile as before. Where the handle is stored as `() -> Unit`, change the type and call `close()` instead of invoking it. | Drop `return Unit.INSTANCE` and call `close()` on the subscription.                 |
| Events arrive on a libtray event thread                           | Code that touches UI from a listener registers with `onEvent(executor) { }`. On macOS this replaces relying on the main thread.   | Same, with `tray.onEvent(Platform::runLater, listener)` or your toolkit's executor. |
| `TrayBuilder` gained `linuxBusName` and `macosMenuOnPrimaryClick` | Nothing in the source.                                                                                                            | Replace the constructor with `TrayBuilder.of(title, icon)...build()`.               |
| `Submenu` takes `items` before `enabled`                          | Only positional calls that passed `enabled` third change.                                                                         | Pass `items` third and `enabled` last, or leave `enabled` out.                      |
| `Tray` has two `onEvent` overloads                                | A class implementing `Tray`, such as a test double, implements both.                                                              | Same.                                                                               |
| `Tray.create` is static                                           | Nothing.                                                                                                                          | `Tray.Companion.create` becomes `Tray.create`.                                      |
| Flatpak can avoid `org.kde.*`                                     | Set `linuxBusName` to a name under your app ID and drop `--own-name=org.kde.*` from `finish-args`.                                | Same, via `.linuxBusName(...)`.                                                     |

```kotlin
// 0.1.3
val unsubscribe: () -> Unit = tray.onEvent { event -> handle(event) }
unsubscribe()
// now
val subscription: TraySubscription = tray.onEvent { event -> handle(event) }
subscription.close()
```

```java
// 0.1.3
Tray tray = Tray.Companion.create(new TrayBuilder("MyApp", iconBytes, null, menu, 256));
Function0<Unit> unsubscribe = tray.onEvent(e -> { handle(e); return Unit.INSTANCE; });
unsubscribe.invoke();
// now
Tray tray = Tray.create(TrayBuilder.of("MyApp", iconBytes).menu(menu).build());
TraySubscription subscription = tray.onEvent(e -> handle(e));
subscription.close();
```

### From 0.1.2

`TrayBuilder` gained `maxIconSize`. Recompile Kotlin callers. Java
callers of the four-argument constructor pass the size (`256` keeps the
default, `null` turns scaling off) as the fifth argument.
</details>

<details>
  <summary>Status</summary>

**Pre-1.0.** API may still shift before 1.0. All three backends shipped
(Linux SNI, Windows Shell_NotifyIcon, macOS NSStatusItem).

Built and validated against:

- Nexira (`Kitty-Hivens/Nexira`), the primary downstream
- Linux: Hyprland, KDE Plasma — verified
- Windows: Shell_NotifyIcon + popup menu — verified on Win10 / Win11
- macOS: NSStatusItem + menu — verified on a macOS VM and a community
  JavaFX consumer (both JVM and GraalVM native-image)
</details>

---

> ※ Apache License 2.0 — fork it, ship it, sell it. Patches welcome but not required.
