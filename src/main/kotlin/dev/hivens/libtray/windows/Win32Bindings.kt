package dev.hivens.libtray.windows

import dev.hivens.libtray.functionDescriptor
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.StructLayout
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

/**
 * Panama bindings to the Win32 system DLLs the tray backend needs. Each tray
 * loads its own through [Win32Bindings.load] and closes them with itself. The
 * object holds method handles for the subset of `user32`/`shell32`/`gdi32`/
 * `kernel32` the [Win32TrayImpl] uses.
 *
 * Wire-level approach: a hidden top-level window receives `Shell_NotifyIcon`
 * callbacks (`WM_USER+1` and friends) and the shell's `TaskbarCreated`
 * broadcast, with a `GetMessageW`/`DispatchMessageW` pump on a daemon thread
 * we own.
 * Unlike the Linux SNI design, Win32 unavoidably needs ONE Panama upcall
 * stub — the WndProc — because Windows calls into the WndProc
 * synchronously to dispatch each message. The single stub routes by
 * `uMsg` value to internal handlers; everything else stays Java-side.
 *
 * Reference for constants and shapes: Microsoft `winuser.h`/`shellapi.h`
 * (https://learn.microsoft.com/en-us/windows/win32/api). Where this file
 * says `WS_EX_FOO` or `WM_USER` the value matches the C macro.
 */
internal class Win32Bindings private constructor(
    val arena: Arena,
    val handles: Map<String, MethodHandle>,
) {
    /**
     * Look up a previously-resolved handle. Throws if the symbol wasn't
     * in the load-time set — programmer error, not a runtime fallback.
     */
    fun handle(name: String): MethodHandle =
        handles[name] ?: error("Win32 handle not loaded: $name. Add to LOAD_SET in Win32Bindings.load.")

    companion object {

        // ── Window message constants from winuser.h ─────────────────────────
        // We only declare the ones the tray dispatch actually keys on.

        // Does nothing. Posted after TrackPopupMenu so the menu's next
        // dismissal works, as the TrackPopupMenu documentation asks.
        const val WM_NULL:       Int = 0x0000
        const val WM_DESTROY:    Int = 0x0002
        const val WM_CLOSE:      Int = 0x0010
        // Posted to the menu's owner window to cancel a tracking popup from
        // another thread -- the cross-thread way out of TrackPopupMenu.
        const val WM_CANCELMODE: Int = 0x001F
        const val WM_COMMAND:  Int = 0x0111
        const val WM_TIMER:    Int = 0x0113
        const val WM_USER:     Int = 0x0400  // Shell_NotifyIcon callback base; we use WM_USER + 1

        // Mouse messages forwarded by Shell_NotifyIcon as the lParam of WM_USER+1.
        const val WM_LBUTTONUP: Int = 0x0202
        const val WM_MBUTTONUP: Int = 0x0208
        const val WM_RBUTTONUP: Int = 0x0205
        const val WM_CONTEXTMENU: Int = 0x007B

        // ── Window-creation constants ───────────────────────────────────────

        // Keeps the hidden window out of the taskbar and Alt+Tab even if
        // something were to show it.
        const val WS_EX_TOOLWINDOW: Int = 0x00000080

        // Every top-level window, as the target of a broadcast post.
        val HWND_BROADCAST: MemorySegment = MemorySegment.ofAddress(0xFFFFL)

        // ChangeWindowMessageFilterEx action that lets a message through.
        const val MSGFLT_ALLOW: Int = 1

        /**
         * Library names — Win32 system DLLs. JDK's `SymbolLookup.libraryLookup`
         * is given the un-suffixed name; the loader appends `.dll` and walks
         * `KnownDLLs`.
         */
        private val WIN32_DLLS = listOf("kernel32", "user32", "shell32", "gdi32")

        /**
         * Symbols this binding loads. Each entry: name → (return layout or
         * null for void, arg layouts...). Covers the whole backend:
         * hidden window + pump, Shell_NotifyIcon, icon construction
         * and the popup menu. Append here, not at the call site, when
         * reaching for a new Win32 call.
         *
         * `LRESULT`/`WPARAM`/`LPARAM`/`UINT_PTR`/`LONG_PTR` are all 64-bit
         * on x86_64 Windows — JAVA_LONG. `BOOL`/`UINT`/`int` are 32-bit —
         * JAVA_INT. `HWND`/`HMODULE`/`HINSTANCE` are pointer types — ADDRESS.
         * Wide strings (`LPCWSTR`) are pointers to UTF-16 — ADDRESS.
         */
        private val LOAD_SET: List<Triple<String, MemoryLayout?, List<MemoryLayout>>> = listOf(
            // ── kernel32 ───────────────────────────────────────────────────
            Triple("GetModuleHandleW",
                ValueLayout.ADDRESS,                                        // HMODULE
                listOf(ValueLayout.ADDRESS),                                // LPCWSTR (NULL = current)
            ),

            // ── user32: window class + window ──────────────────────────────
            Triple("RegisterClassExW",
                ValueLayout.JAVA_SHORT,                                     // ATOM (returned as USHORT)
                listOf(ValueLayout.ADDRESS),                                // const WNDCLASSEXW*
            ),
            Triple("UnregisterClassW",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(ValueLayout.ADDRESS, ValueLayout.ADDRESS),           // LPCWSTR, HINSTANCE
            ),
            Triple("CreateWindowExW",
                ValueLayout.ADDRESS,                                        // HWND
                listOf(
                    ValueLayout.JAVA_INT,    // dwExStyle
                    ValueLayout.ADDRESS,     // LPCWSTR lpClassName
                    ValueLayout.ADDRESS,     // LPCWSTR lpWindowName
                    ValueLayout.JAVA_INT,    // DWORD dwStyle
                    ValueLayout.JAVA_INT,    // int x
                    ValueLayout.JAVA_INT,    // int y
                    ValueLayout.JAVA_INT,    // int nWidth
                    ValueLayout.JAVA_INT,    // int nHeight
                    ValueLayout.ADDRESS,     // HWND hWndParent
                    ValueLayout.ADDRESS,     // HMENU hMenu
                    ValueLayout.ADDRESS,     // HINSTANCE hInstance
                    ValueLayout.ADDRESS,     // LPVOID lpParam
                ),
            ),
            Triple("DestroyWindow",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(ValueLayout.ADDRESS),                                // HWND
            ),
            Triple("DefWindowProcW",
                ValueLayout.JAVA_LONG,                                      // LRESULT
                listOf(ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                       ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),       // HWND, UINT, WPARAM, LPARAM
            ),

            // ── user32: message pump ───────────────────────────────────────
            Triple("GetMessageW",
                ValueLayout.JAVA_INT,                                       // BOOL: 0 for WM_QUIT, -1 on error
                listOf(
                    ValueLayout.ADDRESS,     // LPMSG
                    ValueLayout.ADDRESS,     // HWND filter (NULL = all)
                    ValueLayout.JAVA_INT,    // UINT wMsgFilterMin
                    ValueLayout.JAVA_INT,    // UINT wMsgFilterMax
                ),
            ),
            Triple("TranslateMessage",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(ValueLayout.ADDRESS),                                // const MSG*
            ),
            Triple("DispatchMessageW",
                ValueLayout.JAVA_LONG,                                      // LRESULT
                listOf(ValueLayout.ADDRESS),                                // const MSG*
            ),
            Triple("PostMessageW",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
                       ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),       // HWND, UINT, WPARAM, LPARAM
            ),
            Triple("GetMessagePos",
                ValueLayout.JAVA_INT,                                       // DWORD: LOWORD x, HIWORD y
                emptyList(),
            ),
            Triple("PostQuitMessage",
                null,                                                       // void
                listOf(ValueLayout.JAVA_INT),                               // int nExitCode
            ),
            Triple("RegisterWindowMessageW",
                ValueLayout.JAVA_INT,                                       // UINT, 0 on failure
                listOf(ValueLayout.ADDRESS),                                // LPCWSTR
            ),
            Triple("ChangeWindowMessageFilterEx",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(
                    ValueLayout.ADDRESS,    // HWND
                    ValueLayout.JAVA_INT,   // UINT message
                    ValueLayout.JAVA_INT,   // DWORD action
                    ValueLayout.ADDRESS,    // PCHANGEFILTERSTRUCT (NULL)
                ),
            ),

            Triple("SetTimer",
                ValueLayout.JAVA_LONG,                                      // UINT_PTR, 0 on failure
                listOf(
                    ValueLayout.ADDRESS,    // HWND
                    ValueLayout.JAVA_LONG,  // UINT_PTR nIDEvent
                    ValueLayout.JAVA_INT,   // UINT uElapse, milliseconds
                    ValueLayout.ADDRESS,    // TIMERPROC (NULL = post WM_TIMER)
                ),
            ),
            Triple("KillTimer",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG),         // HWND, UINT_PTR
            ),

            // ── shell32: tray icon ─────────────────────────────────────────
            Triple("Shell_NotifyIconW",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),          // DWORD dwMessage, PNOTIFYICONDATAW
            ),

            // ── user32: icon construction / teardown ───────────────────────
            Triple("CreateIcon",
                ValueLayout.ADDRESS,                                        // HICON
                listOf(
                    ValueLayout.ADDRESS,    // HINSTANCE hInstance
                    ValueLayout.JAVA_INT,   // int nWidth
                    ValueLayout.JAVA_INT,   // int nHeight
                    ValueLayout.JAVA_BYTE,  // BYTE cPlanes
                    ValueLayout.JAVA_BYTE,  // BYTE cBitsPixel
                    ValueLayout.ADDRESS,    // const BYTE* lpbANDbits
                    ValueLayout.ADDRESS,    // const BYTE* lpbXORbits
                ),
            ),
            Triple("DestroyIcon",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(ValueLayout.ADDRESS),                                // HICON
            ),

            // ── user32: popup menu ─────────────────────────────────────────
            Triple("CreatePopupMenu",
                ValueLayout.ADDRESS,                                        // HMENU
                emptyList(),
            ),
            Triple("DestroyMenu",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(ValueLayout.ADDRESS),                                // HMENU
            ),
            Triple("AppendMenuW",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(
                    ValueLayout.ADDRESS,    // HMENU
                    ValueLayout.JAVA_INT,   // UINT uFlags
                    ValueLayout.JAVA_LONG,  // UINT_PTR uIDNewItem (or HMENU when MF_POPUP)
                    ValueLayout.ADDRESS,    // LPCWSTR lpNewItem
                ),
            ),
            Triple("TrackPopupMenu",
                ValueLayout.JAVA_INT,                                       // BOOL or int (with TPM_RETURNCMD)
                listOf(
                    ValueLayout.ADDRESS,    // HMENU
                    ValueLayout.JAVA_INT,   // UINT uFlags
                    ValueLayout.JAVA_INT,   // int x
                    ValueLayout.JAVA_INT,   // int y
                    ValueLayout.JAVA_INT,   // int nReserved (0)
                    ValueLayout.ADDRESS,    // HWND
                    ValueLayout.ADDRESS,    // const RECT* (NULL)
                ),
            ),
            Triple("SetForegroundWindow",
                ValueLayout.JAVA_INT,                                       // BOOL
                listOf(ValueLayout.ADDRESS),                                // HWND
            ),
        )

        // ── AppendMenuW / TrackPopupMenu flags from winuser.h ──────────────

        const val MF_STRING:    Int = 0x00000000
        const val MF_POPUP:     Int = 0x00000010
        const val MF_SEPARATOR: Int = 0x00000800
        const val MF_GRAYED:    Int = 0x00000001

        const val TPM_RIGHTBUTTON: Int = 0x0002
        const val TPM_RETURNCMD:   Int = 0x0100

        // ── Shell_NotifyIcon constants from shellapi.h ─────────────────────

        const val NIM_ADD:    Int = 0x00000000
        const val NIM_MODIFY: Int = 0x00000001
        const val NIM_DELETE: Int = 0x00000002
        const val NIM_SETVERSION: Int = 0x00000004

        const val NIF_MESSAGE: Int = 0x00000001
        const val NIF_ICON:    Int = 0x00000002
        const val NIF_TIP:     Int = 0x00000004

        /**
         * `NIF_SHOWTIP` (Vista+): show the standard tooltip even when the
         * icon was registered with `NOTIFYICON_VERSION_4`. v4 mode
         * silently suppresses the standard tooltip on the assumption that
         * the app draws its own popup UI; without this flag, the szTip
         * we set is stored but never rendered. Required combo for
         * libtray's "v4 mouse events + standard hover tooltip" usage.
         */
        const val NIF_SHOWTIP: Int = 0x00000080

        /**
         * `NOTIFYICON_VERSION_4` — opt into "modern" mouse-message
         * delivery. Without this, Shell_NotifyIcon packs button events
         * into the lParam of WM_USER+1 in the legacy way; with it, we
         * get message ids in lParam directly + cursor position in wParam.
         */
        const val NOTIFYICON_VERSION_4: Int = 4

        /**
         * Icon id we use for the single tray icon Win32TrayImpl manages.
         * Spec allows multiple ids per HWND; we don't need them.
         */
        const val TRAY_ICON_UID: Int = 1

        /** `ERROR_TIMEOUT` from winerror.h, left by a Shell_NotifyIcon the shell did not answer in time. */
        const val ERROR_TIMEOUT: Int = 1460

        /** Custom message id Shell_NotifyIcon dispatches to our WndProc. */
        const val WM_TRAY_CALLBACK: Int = WM_USER + 1

        /**
         * `LRESULT CALLBACK WndProc(HWND, UINT, WPARAM, LPARAM)`, which is
         * also the shape of `DefWindowProcW`.
         */
        internal val WNDPROC_DESCRIPTOR: FunctionDescriptor = FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,                                  // LRESULT
            ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,           // HWND, UINT, WPARAM, LPARAM
        )

        /**
         * The calls whose failure libtray logs with its error code. They are
         * bound with `captureCallState("GetLastError")`, so their handles take
         * a [CALL_STATE_LAYOUT] segment first and the code is saved the moment
         * the call returns. A separate GetLastError downcall would run after
         * whatever the JVM does on the thread in between, which may reset it.
         */
        private val CAPTURES_LAST_ERROR = setOf(
            "RegisterClassExW", "CreateWindowExW", "GetMessageW", "ChangeWindowMessageFilterEx",
            "Shell_NotifyIconW", "CreateIcon",
        )

        // This and the offset below are lazy: only Windows has a GetLastError
        // state, and the metadata test loads this class on every platform.
        private val CAPTURE_LAST_ERROR: Linker.Option by lazy { Linker.Option.captureCallState("GetLastError") }

        /** The segment a [CAPTURES_LAST_ERROR] handle takes first. Read it with [lastError]. */
        val CALL_STATE_LAYOUT: StructLayout = Linker.Option.captureStateLayout()

        private val LAST_ERROR_OFFSET: Long by lazy {
            CALL_STATE_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("GetLastError"))
        }

        /** The GetLastError value [state] captured from the last call it was passed to. */
        fun lastError(state: MemorySegment): Int = state.get(ValueLayout.JAVA_INT, LAST_ERROR_OFFSET)

        /**
         * Every downcall shape this backend binds without options. With
         * [CAPTURING_DOWNCALL_DESCRIPTORS], the source for the GraalVM
         * native-image metadata shipped in the jar.
         */
        internal val DOWNCALL_DESCRIPTORS: List<FunctionDescriptor> =
            LOAD_SET.filter { it.first !in CAPTURES_LAST_ERROR }.map { (_, ret, args) -> functionDescriptor(ret, args) }

        /** The shapes bound with `captureCallState`, which a native image registers separately. */
        internal val CAPTURING_DOWNCALL_DESCRIPTORS: List<FunctionDescriptor> =
            LOAD_SET.filter { it.first in CAPTURES_LAST_ERROR }.map { (_, ret, args) -> functionDescriptor(ret, args) }

        /**
         * Load the Win32 DLLs into a fresh shared arena and bind every
         * symbol in [LOAD_SET]. Returns null when:
         *   * we're not on Windows (DLLs won't load)
         *   * any required symbol is missing — fail-fast, no partial backend
         *
         * Caller treats null as "no Win32 tray", same null-as-degrade path
         * the Linux SNI backend uses.
         */
        fun load(): Win32Bindings? {
            val arena = Arena.ofShared()
            val combined = WIN32_DLLS.mapNotNull { name ->
                runCatching { SymbolLookup.libraryLookup(name, arena) }.getOrNull()
            }
            if (combined.isEmpty()) {
                arena.close()
                return null
            }
            val linker = Linker.nativeLinker()
            val handles = HashMap<String, MethodHandle>(LOAD_SET.size * 2)
            for ((name, ret, args) in LOAD_SET) {
                val descriptor = functionDescriptor(ret, args)
                // Walk the loaded DLL list — symbol could be in any of them
                // (kernel32 has GetModuleHandle, user32 has the rest, etc).
                val symbol = combined.firstNotNullOfOrNull { it.find(name).orElse(null) }
                    ?: run {
                        arena.close()
                        return null
                    }
                handles[name] = if (name in CAPTURES_LAST_ERROR) {
                    linker.downcallHandle(symbol, descriptor, CAPTURE_LAST_ERROR)
                } else {
                    linker.downcallHandle(symbol, descriptor)
                }
            }
            return Win32Bindings(arena, handles)
        }
    }

    // ── Struct layouts ──────────────────────────────────────────────────────
    //
    // WNDCLASSEXW from winuser.h. cbSize MUST equal the struct size or
    // RegisterClassExW returns 0 with ERROR_INVALID_PARAMETER as its last error.

    val wndClassExWLayout: MemoryLayout = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("cbSize"),
        ValueLayout.JAVA_INT.withName("style"),
        ValueLayout.ADDRESS.withName("lpfnWndProc"),
        ValueLayout.JAVA_INT.withName("cbClsExtra"),
        ValueLayout.JAVA_INT.withName("cbWndExtra"),
        ValueLayout.ADDRESS.withName("hInstance"),
        ValueLayout.ADDRESS.withName("hIcon"),
        ValueLayout.ADDRESS.withName("hCursor"),
        ValueLayout.ADDRESS.withName("hbrBackground"),
        ValueLayout.ADDRESS.withName("lpszMenuName"),
        ValueLayout.ADDRESS.withName("lpszClassName"),
        ValueLayout.ADDRESS.withName("hIconSm"),
    )

    /**
     * MSG from winuser.h, populated by GetMessageW. POINT
     * is two LONGs; lPrivate is undocumented padding the kernel reserves.
     *
     * ```c
     * typedef struct tagMSG {
     *   HWND   hwnd;     // 8
     *   UINT   message;  // 4
     *   WPARAM wParam;   // 8 (after 4-byte pad)
     *   LPARAM lParam;   // 8
     *   DWORD  time;     // 4
     *   POINT  pt;       // 8 (LONG x, LONG y)
     *   DWORD  lPrivate; // 4 (padding to alignment)
     * } MSG;
     * ```
     */
    val msgLayout: MemoryLayout = MemoryLayout.structLayout(
        ValueLayout.ADDRESS.withName("hwnd"),
        ValueLayout.JAVA_INT.withName("message"),
        MemoryLayout.paddingLayout(4),
        ValueLayout.JAVA_LONG.withName("wParam"),
        ValueLayout.JAVA_LONG.withName("lParam"),
        ValueLayout.JAVA_INT.withName("time"),
        ValueLayout.JAVA_INT.withName("pt_x"),
        ValueLayout.JAVA_INT.withName("pt_y"),
        ValueLayout.JAVA_INT.withName("lPrivate"),
    )

    /**
     * `NOTIFYICONDATAW` from shellapi.h — the parameter to
     * `Shell_NotifyIconW`. Modern (Win7+) variant, total size 976 bytes
     * on x86_64. The kernel checks `cbSize` against its own struct
     * version and rejects outdated values, so set it to
     * `MemoryLayout.byteSize().toInt()` and we get version negotiation
     * for free.
     *
     * ```c
     * typedef struct _NOTIFYICONDATAW {
     *   DWORD cbSize;             // 4   + 4 pad → 8
     *   HWND  hWnd;               // 8       → 16
     *   UINT  uID;                // 4       → 20
     *   UINT  uFlags;             // 4       → 24
     *   UINT  uCallbackMessage;   // 4   + 4 pad → 32
     *   HICON hIcon;              // 8       → 40
     *   WCHAR szTip[128];         // 256     → 296
     *   DWORD dwState;            // 4       → 300
     *   DWORD dwStateMask;        // 4       → 304
     *   WCHAR szInfo[256];        // 512     → 816
     *   union { UINT uTimeout; UINT uVersion; }; // 4 → 820
     *   WCHAR szInfoTitle[64];    // 128     → 948
     *   DWORD dwInfoFlags;        // 4       → 952
     *   GUID  guidItem;           // 16      → 968
     *   HICON hBalloonIcon;       // 8       → 976
     * } NOTIFYICONDATAW;
     * ```
     */
    val notifyIconDataLayout: MemoryLayout = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("cbSize"),
        MemoryLayout.paddingLayout(4),
        ValueLayout.ADDRESS.withName("hWnd"),
        ValueLayout.JAVA_INT.withName("uID"),
        ValueLayout.JAVA_INT.withName("uFlags"),
        ValueLayout.JAVA_INT.withName("uCallbackMessage"),
        MemoryLayout.paddingLayout(4),
        ValueLayout.ADDRESS.withName("hIcon"),
        MemoryLayout.sequenceLayout(128, ValueLayout.JAVA_SHORT).withName("szTip"),
        ValueLayout.JAVA_INT.withName("dwState"),
        ValueLayout.JAVA_INT.withName("dwStateMask"),
        MemoryLayout.sequenceLayout(256, ValueLayout.JAVA_SHORT).withName("szInfo"),
        ValueLayout.JAVA_INT.withName("uTimeoutOrVersion"),
        MemoryLayout.sequenceLayout(64, ValueLayout.JAVA_SHORT).withName("szInfoTitle"),
        ValueLayout.JAVA_INT.withName("dwInfoFlags"),
        MemoryLayout.sequenceLayout(16, ValueLayout.JAVA_BYTE).withName("guidItem"),
        ValueLayout.ADDRESS.withName("hBalloonIcon"),
    )
}
