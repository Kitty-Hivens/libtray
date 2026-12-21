package dev.hivens.libtray.linux

import org.slf4j.LoggerFactory

/**
 * Writes one icon under the runtime directory given as the argument, prints
 * the file's path and waits to be killed, for [IconFilesTest] to see what a
 * process that never exits normally leaves behind.
 */
fun main(args: Array<String>) {
    val runtimeDir = args.single()
    val icons = IconFiles(LoggerFactory.getLogger("libtray.test.holder")) { if (it == "XDG_RUNTIME_DIR") runtimeDir else null }
    val file = icons.fileFor(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 9))
        ?: error("no file was written")
    println(file)
    System.out.flush()
    Thread.sleep(Long.MAX_VALUE)
}
