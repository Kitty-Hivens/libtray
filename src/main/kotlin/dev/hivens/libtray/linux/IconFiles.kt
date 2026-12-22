package dev.hivens.libtray.linux

import org.slf4j.Logger
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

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
 * by that name, which is safe because a name never changes its contents: a
 * file is written under another name and renamed into place, so a host never
 * reads one half written.
 *
 * The tmpfs is memory, and the session's sockets live there too, so a file
 * goes once no tray shows it any more. Not at once: a host reads the file on
 * its own schedule and may still hold the previous name after a setIcon, so a
 * file no tray uses stays for at least [RETIRED_GRACE], and goes at the next
 * icon change after that. What is left goes when the process exits.
 *
 * A process that is killed, or crashes, never gets to delete them. So each
 * process holds a lock on a file in its directory for as long as it runs, and
 * removes the directories of the others whose lock it can take, since the
 * kernel releases a lock when its owner dies. Two instances of a Flatpak app
 * share the directory their files live in, but each has a PID namespace of its
 * own, so the lock tells whether a directory's process runs. The process's
 * [identity] in a directory's name only keeps this process away from its own
 * directories, whichever copy of this class made them: closing any channel to
 * a lock file drops every lock the process holds on it.
 */
internal class IconFiles(
    private val log: Logger,
    private val containerMarkers: List<Path> = CONTAINER_MARKERS,
    private val clock: () -> Instant = Instant::now,
    private val environment: (String) -> String? = System::getenv,
) {

    /** A file holding one icon, with how many trays show it and since when it is unused. */
    private class Entry(val path: Path) {
        var users = 0
        var unusedSince: Instant? = null
    }

    /** Content hash to its file. Guarded by this object. */
    private val entries = HashMap<String, Entry>()

    private var directory: Path? = null

    /** Until when no directory is tried again, after one could not be made. */
    private var unusableUntil: Instant? = null

    /** Holds the lock on [directory]'s [LOCK_FILE] while this process runs. Never closed. */
    private var lockChannel: FileChannel? = null

    /**
     * A file holding [bytes] for a tray to show, or null when it could not be
     * written, in which case the caller keeps the icon it has. The file stays
     * until every caller that got it has passed it to [release]. Safe to call
     * from any thread.
     */
    @Synchronized
    fun acquire(bytes: ByteArray): Path? {
        removeRetired()
        val digest = sha256(bytes)
        var entry = entries[digest]
        // Something like systemd-tmpfiles may have cleaned it up since.
        if (entry == null || !Files.exists(entry.path)) {
            val path = write(digest, bytes) ?: return null
            // Written again where it was, the entry keeps counting the trays
            // that show it. A new directory starts the count afresh.
            if (entry == null || entries[digest] !== entry || entry.path != path) {
                entry = Entry(path).also { entries[digest] = it }
            }
        }
        entry.users++
        entry.unusedSince = null
        return entry.path
    }

    /** A tray no longer shows [file], which [acquire] gave it. */
    @Synchronized
    fun release(file: Path) {
        val entry = entries.values.firstOrNull { it.path == file } ?: return
        if (entry.users > 0) entry.users--
        if (entry.users == 0) entry.unusedSince = clock()
        removeRetired()
    }

    /** Write [bytes] to the file for [digest], or null after logging why not. */
    private fun write(digest: String, bytes: ByteArray): Path? {
        val directory = directoryOrNull() ?: return null
        val file = directory.resolve("icon-$digest${extensionOf(bytes)}")
        var partial: Path? = null
        return try {
            partial = Files.createTempFile(directory, ".icon-", ".partial")
            Files.write(partial, bytes)
            runCatching { Files.setPosixFilePermissions(partial, PosixFilePermissions.fromString("rw-------")) }
            Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            file
        } catch (e: Exception) {
            partial?.let { runCatching { Files.deleteIfExists(it) } }
            log.warn("Could not write the tray icon file: {}", e.message)
            null
        }
    }

    /** Delete the files no tray has used for [RETIRED_GRACE]. */
    private fun removeRetired() {
        val now = clock()
        val retired = entries.entries.filter { (_, entry) ->
            val since = entry.unusedSince
            entry.users == 0 && since != null && Duration.between(since, now) >= RETIRED_GRACE
        }
        for ((digest, entry) in retired) {
            runCatching { Files.deleteIfExists(entry.path) }
            entries.remove(digest)
        }
    }

    private fun directoryOrNull(): Path? {
        directory?.let { if (Files.isDirectory(it)) return it }
        unusableUntil?.let { if (clock() < it) return null }
        val parent = parent()
        return runCatching { createDirectory(parent) }
            .getOrElse {
                log.warn("Could not make a directory for tray icons under {}: {}", parent, it.message)
                // Tried again later, as a full tmpfs empties again.
                unusableUntil = clock().plus(RETRY_DIRECTORY)
                null
            }
            ?.also {
                directory = it
                entries.clear()
            }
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
        val prefix = "$PREFIX$identity-"
        // Some filesystems refuse the attribute instead of ignoring it.
        val created = runCatching { Files.createTempDirectory(parent, prefix, ownerOnlyDirectory) }
            .getOrElse { Files.createTempDirectory(parent, prefix) }
        // One hook for the directory and whatever is in it at exit, where a
        // deleteOnExit per file would keep every icon's path until then. It
        // fails only when the JVM is already shutting down.
        runCatching { Runtime.getRuntime().addShutdownHook(Thread({ deleteTree(created) }, "libtray-icon-files")) }
        // Without the lock the icons still work. Where the filesystem refuses
        // locks, the others cannot take this one either and leave it alone.
        runCatching {
            val channel = FileChannel.open(created.resolve(LOCK_FILE), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            // tryLock, as lock() on a thread with its interrupt flag set
            // closes the channel and takes no lock. Nobody else knows this
            // file yet, so there is nothing to wait for.
            if (channel.tryLock() == null) {
                channel.close()
                error("the lock is held already")
            }
            lockChannel?.let { old -> runCatching { old.close() } }
            lockChannel = channel
            removeAbandoned(parent, created)
        }.onFailure {
            log.warn(
                "Could not lock {}: {}. Another process may take its icons for abandoned and remove them.",
                created, it.message,
            )
        }
        return created
    }

    /**
     * Delete the directories under [parent] whose process is gone. Best effort:
     * one that cannot be read or deleted is left as it is.
     */
    private fun removeAbandoned(parent: Path, own: Path) {
        val owner = runCatching { Files.getOwner(own) }.getOrNull() ?: return
        val ownPrefix = "$PREFIX$identity-"
        val candidates = runCatching {
            Files.newDirectoryStream(parent, "$PREFIX*").use { stream -> stream.toList() }
        }.getOrDefault(emptyList())
        for (dir in candidates) {
            // This process's own, from this copy of the class or another one.
            if (dir.fileName.toString().startsWith(ownPrefix)) continue
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue
            if (runCatching { Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS) }.getOrNull() != owner) continue
            if (isAbandoned(dir)) {
                deleteTree(dir)
                log.debug("Removed tray icons left by a process that is gone: {}", dir)
            }
        }
    }

    /**
     * Whether nobody holds the lock in [dir]. A directory younger than
     * [UNLOCKED_GRACE] never counts, as its process may have made the lock
     * file and not locked it yet.
     */
    private fun isAbandoned(dir: Path): Boolean {
        val lockFile = dir.resolve(LOCK_FILE)
        val made = runCatching { Files.getLastModifiedTime(dir, LinkOption.NOFOLLOW_LINKS).toInstant() }.getOrNull()
            ?: return false
        val lockMade = runCatching { Files.getLastModifiedTime(lockFile, LinkOption.NOFOLLOW_LINKS).toInstant() }.getOrNull()
        val newest = if (lockMade != null && lockMade > made) lockMade else made
        if (Duration.between(newest, clock()) < UNLOCKED_GRACE) return false
        if (lockMade == null) return true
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

        /**
         * What tells this process's directories from every other's: its PID
         * and when it started. The PID alone does not, as every instance of a
         * Flatpak app runs as the same small PID in a namespace of its own.
         */
        internal val identity: String = ProcessHandle.current().let { process ->
            val started = process.info().startInstant().map { it.toEpochMilli().toString() }.orElse("0")
            "${process.pid()}-$started"
        }

        /** How long to wait before trying again for a directory that could not be made. */
        private val RETRY_DIRECTORY: Duration = Duration.ofMinutes(1)

        /** What podman and docker put in every container they start. */
        private val CONTAINER_MARKERS = listOf(Path.of("/run/.containerenv"), Path.of("/.dockerenv"))

        /** The file whose lock tells that the process owning a directory still runs. */
        internal const val LOCK_FILE = ".lock"

        /** How old a directory has to be before another process may take it for abandoned. */
        private val UNLOCKED_GRACE: Duration = Duration.ofMinutes(1)

        /** How long a file no tray shows stays for a host that still has its name. */
        internal val RETIRED_GRACE: Duration = Duration.ofSeconds(30)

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
