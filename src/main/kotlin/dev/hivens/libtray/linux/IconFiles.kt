package dev.hivens.libtray.linux

import org.slf4j.Logger
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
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
 *
 * A process that is killed, or crashes, never gets to delete them. So each
 * process holds a lock on a file in its directory for as long as it runs, and
 * removes the directories of the others whose lock it can take, since the
 * kernel releases a lock when its owner dies. A PID in the name would not do:
 * two instances of a Flatpak app share the directory they live in, but each has
 * a PID namespace of its own.
 */
internal class IconFiles(
    private val log: Logger,
    private val containerMarkers: List<Path> = CONTAINER_MARKERS,
    private val environment: (String) -> String? = System::getenv,
) {

    /** Content hash to the file holding those bytes. */
    private val written = ConcurrentHashMap<String, Path>()

    @Volatile private var directory: Path? = null
    @Volatile private var unusable = false

    /** Holds the lock on [directory]'s [LOCK_FILE] while this process runs. Never closed. */
    @Volatile private var lockChannel: FileChannel? = null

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
     * Whether this process runs in a container without the host's runtime
     * directory. The host then gets paths to files only the container sees,
     * and shows no icon. Distrobox and toolbox share the directory and set the
     * variable, so they do not count.
     */
    internal fun containerWithoutRuntimeDir(): Boolean =
        environment("XDG_RUNTIME_DIR").isNullOrBlank() && containerMarkers.any { Files.exists(it) }

    /**
     * Where this process's directory goes. Missing `XDG_RUNTIME_DIR` is worth a
     * line in the log: a session is required to set it, and without it icons
     * reach the disk where they otherwise would not. In a container it means
     * the tray host cannot read them at all.
     */
    private fun parent(): Path {
        val runtimeDir = environment("XDG_RUNTIME_DIR")
        if (runtimeDir.isNullOrBlank()) {
            val tmp = System.getProperty("java.io.tmpdir")
            if (containerWithoutRuntimeDir()) {
                log.warn(
                    "XDG_RUNTIME_DIR is unset in this container, so tray icons are written under {}, where the " +
                        "tray host cannot read them and shows none. Share the host's XDG_RUNTIME_DIR with the " +
                        "container and set the variable.",
                    tmp,
                )
            } else {
                log.info(
                    "XDG_RUNTIME_DIR is unset, so tray icons are written under {} instead of the session's tmpfs. " +
                        "They are deleted when this process exits.",
                    tmp,
                )
            }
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
        // Without the lock the icons still work. Where the filesystem refuses
        // locks, the others cannot take this one either and leave it alone.
        runCatching {
            val lockFile = created.resolve(LOCK_FILE)
            val channel = FileChannel.open(lockFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            lockFile.toFile().deleteOnExit()
            channel.lock()
            lockChannel?.let { old -> runCatching { old.close() } }
            lockChannel = channel
            lockedHere.add(created)
            removeAbandoned(parent, created)
        }.onFailure { log.debug("Could not lock {}, icons left by dead processes stay", created, it) }
        return created
    }

    /**
     * Delete the directories under [parent] whose process is gone. Best effort:
     * one that cannot be read or deleted is left as it is.
     */
    private fun removeAbandoned(parent: Path, own: Path) {
        val owner = runCatching { Files.getOwner(own) }.getOrNull() ?: return
        val candidates = runCatching {
            Files.newDirectoryStream(parent, "$PREFIX*").use { stream -> stream.toList() }
        }.getOrDefault(emptyList())
        for (dir in candidates) {
            if (dir == own || dir in lockedHere) continue
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue
            if (runCatching { Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS) }.getOrNull() != owner) continue
            if (isAbandoned(dir)) {
                deleteTree(dir)
                log.debug("Removed tray icons left by a process that is gone: {}", dir)
            }
        }
    }

    /**
     * Whether nobody holds the lock in [dir]. One without a lock file may be
     * a moment old, made by a process that has not locked it yet, so it only
     * counts once it is older than [UNLOCKED_GRACE].
     */
    private fun isAbandoned(dir: Path): Boolean {
        val lockFile = dir.resolve(LOCK_FILE)
        if (!Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
            val modified = runCatching { Files.getLastModifiedTime(dir).toInstant() }.getOrNull() ?: return false
            return Duration.between(modified, Instant.now()) > UNLOCKED_GRACE
        }
        return runCatching {
            FileChannel.open(lockFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                lock?.release()
                lock != null
            }
        }.getOrDefault(false)
    }

    private fun deleteTree(dir: Path) {
        runCatching {
            Files.newDirectoryStream(dir).use { stream -> stream.forEach { runCatching { Files.delete(it) } } }
            Files.delete(dir)
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    internal companion object {
        private const val PREFIX = "libtray-icons-"

        /** What podman and docker put in every container they start. */
        private val CONTAINER_MARKERS = listOf(Path.of("/run/.containerenv"), Path.of("/.dockerenv"))

        /** The file whose lock tells that the process owning a directory still runs. */
        internal const val LOCK_FILE = ".lock"

        /** How old a directory without a lock file has to be before it counts as abandoned. */
        private val UNLOCKED_GRACE: Duration = Duration.ofMinutes(1)

        /**
         * Directories this process has locked. Closing any channel to a file
         * drops every lock the process holds on it, so this process never
         * opens a lock file of its own to test it.
         */
        private val lockedHere: MutableSet<Path> = ConcurrentHashMap.newKeySet()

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
