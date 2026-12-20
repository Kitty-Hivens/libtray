package dev.hivens.libtray.linux

import org.slf4j.Logger
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Hands icon bytes to the tray host as a file, which it reads and decodes
 * itself. The item publishes the file's absolute path as `IconName` and its
 * directory as `IconThemePath`, and libtray decodes nothing, so whatever the
 * host's image loader reads goes through untouched.
 *
 * Where the file goes matters, since an icon can be somebody's avatar.
 * `XDG_RUNTIME_DIR` is a tmpfs the session owns, so the bytes stay in memory
 * and never reach persistent storage. Inside Flatpak only
 * `$XDG_RUNTIME_DIR/app/$FLATPAK_ID` is shared with the host, at the same path,
 * so the files go there. A session that failed to set the variable gets the
 * temporary directory instead. Either way the files live in a directory of this
 * process's own, readable by nobody else.
 *
 * Files are named after the SHA-256 of their contents, so setting the same
 * icon again writes nothing, two trays with the same icon share one file, and
 * two different icons never collide on one name. A host caches what it loaded
 * by that name, which is safe because a name never changes its contents. They
 * live until the process exits: a host reads the file whenever it redraws, on
 * its own schedule, and may still hold the previous name after a setIcon.
 */
internal class IconFiles(
    private val log: Logger,
    private val environment: (String) -> String? = System::getenv,
) {

    /** Content hash to the file holding those bytes. */
    private val written = ConcurrentHashMap<String, Path>()

    @Volatile private var directory: Path? = null
    @Volatile private var unusable = false

    /** The directory the files go to, or null when it could not be made. */
    fun directory(): Path? = directoryOrNull()

    /**
     * A file holding [bytes], or null when it could not be written, in which
     * case the caller keeps the icon it has. Safe to call from any thread.
     */
    fun fileFor(bytes: ByteArray): Path? {
        val digest = sha256(bytes)
        // Something like systemd-tmpfiles may have cleaned it up since.
        written[digest]?.let { if (Files.exists(it)) return it }
        val directory = directoryOrNull() ?: return null
        return runCatching {
            val file = directory.resolve("icon-$digest${extensionOf(bytes)}")
            try {
                Files.write(file, bytes, StandardOpenOption.CREATE_NEW)
                runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
                file.toFile().deleteOnExit()
            } catch (_: FileAlreadyExistsException) {
                // Another thread or tray wrote this icon already, and the name is its content hash.
            }
            file.also { written[digest] = it }
        }.getOrElse {
            log.warn("Could not write the tray icon file: {}", it.message)
            null
        }
    }

    @Synchronized
    private fun directoryOrNull(): Path? {
        directory?.let { if (Files.isDirectory(it)) return it }
        if (unusable) return null
        val parent = parent()
        return runCatching { createDirectory(parent) }
            .getOrElse {
                log.warn("Could not make a directory for tray icons under {}: {}", parent, it.message)
                unusable = true
                null
            }
            ?.also { directory = it }
    }

    /**
     * Where this process's directory goes. Missing `XDG_RUNTIME_DIR` is worth a
     * line in the log: a session is required to set it, and without it icons
     * reach the disk where they otherwise would not.
     */
    private fun parent(): Path {
        val runtimeDir = environment("XDG_RUNTIME_DIR")
        if (runtimeDir.isNullOrBlank()) {
            val tmp = System.getProperty("java.io.tmpdir")
            log.info(
                "XDG_RUNTIME_DIR is unset, so tray icons are written under {} instead of the session's tmpfs. " +
                    "They are deleted when this process exits.",
                tmp,
            )
            return Path.of(tmp)
        }
        val flatpakId = environment("FLATPAK_ID")
        if (!flatpakId.isNullOrBlank()) {
            // Flatpak creates it for the app, and the host sees it at the same path.
            val shared = Path.of(runtimeDir, "app", flatpakId)
            if (Files.isDirectory(shared)) return shared
            log.warn("{} does not exist, so the tray host may not see the icon files", shared)
        }
        return Path.of(runtimeDir)
    }

    private fun createDirectory(parent: Path): Path {
        // Some filesystems refuse the attribute instead of ignoring it.
        val created = runCatching { Files.createTempDirectory(parent, PREFIX, ownerOnlyDirectory) }
            .getOrElse { Files.createTempDirectory(parent, PREFIX) }
        created.toFile().deleteOnExit()
        return created
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    internal companion object {
        private const val PREFIX = "libtray-icons-"

        private val ownerOnlyDirectory =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

        /**
         * The file extension for what [bytes] look like. Reading the first few
         * bytes is not decoding: some loaders pick a reader by extension before
         * they look at the contents. An unrecognised shape gets no extension,
         * which leaves the host to sniff the contents as it would anyway.
         */
        fun extensionOf(bytes: ByteArray): String = when {
            bytes.startsWith(0x89, 'P'.code, 'N'.code, 'G'.code) -> ".png"
            bytes.startsWith(0xFF, 0xD8, 0xFF) -> ".jpg"
            bytes.startsWith('G'.code, 'I'.code, 'F'.code, '8'.code) -> ".gif"
            bytes.startsWith('B'.code, 'M'.code) -> ".bmp"
            bytes.startsWith('R'.code, 'I'.code, 'F'.code, 'F'.code) &&
                bytes.hasAt(8, 'W'.code, 'E'.code, 'B'.code, 'P'.code) -> ".webp"
            bytes.startsWith(0x00, 0x00, 0x01, 0x00) -> ".ico"
            looksLike(bytes, "/* XPM */") -> ".xpm"
            looksLikeSvg(bytes) -> ".svg"
            else -> ""
        }

        private fun ByteArray.startsWith(vararg prefix: Int): Boolean = hasAt(0, *prefix)

        private fun ByteArray.hasAt(offset: Int, vararg bytes: Int): Boolean =
            size >= offset + bytes.size && bytes.withIndex().all { (i, b) -> this[offset + i] == b.toByte() }

        private fun looksLike(bytes: ByteArray, start: String): Boolean =
            String(bytes, 0, minOf(bytes.size, start.length), Charsets.US_ASCII) == start

        /** An XML declaration or an `<svg` element at the start. */
        private fun looksLikeSvg(bytes: ByteArray): Boolean {
            val head = String(bytes, 0, minOf(bytes.size, 256), Charsets.US_ASCII).trimStart()
            return head.startsWith("<?xml") || head.startsWith("<svg")
        }
    }
}
