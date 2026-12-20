package dev.hivens.libtray

import kotlin.system.exitProcess

/**
 * Creates a tray, sets every test icon and closes it, for [ClassLoadTest] to
 * run in a JVM of its own with class loading logged. Nothing here may load AWT
 * or ImageIO itself, so it builds no image of its own. Exit code 2 means there
 * was no tray to create.
 */
fun main() {
    val tray = Tray.create(TrayBuilder("libtray-class-load-probe", solidPng(32))) ?: exitProcess(2)
    for (icon in ICON_FIXTURES) tray.setIcon(icon.bytes())
    tray.close()
    exitProcess(0)
}
