package dev.hivens.libtray.linux

import dev.hivens.libtray.ICON_FIXTURES
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldEndWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.TimeUnit

/** The file an icon becomes, which the tray host reads and decodes itself. */
@EnabledOnOs(OS.LINUX)
class IconFilesTest {

    @TempDir
    lateinit var runtimeDir: Path

    private val log = LoggerFactory.getLogger("libtray.test")

    /** What the clock of [icons] reads, moved forward by the tests that wait. */
    private var now: Instant = Instant.now()

    private fun icons(vararg environment: Pair<String, String>): IconFiles {
        val values = mapOf("XDG_RUNTIME_DIR" to runtimeDir.toString()) + environment
        return IconFiles(log, clock = { now }) { values[it] }
    }

    private fun IconFiles.file(bytes: ByteArray): Path = acquire(bytes) ?: error("no file was written")

    /** The icon files in [dir], without the lock file. */
    private fun iconsIn(dir: Path): List<String> =
        Files.list(dir).use { files -> files.map { it.fileName.toString() }.filter { it != IconFiles.LOCK_FILE }.toList() }

    /** A directory another process left, with a lock file nobody holds, made [ageSeconds] ago. */
    private fun leftBehind(name: String, ageSeconds: Long): Path {
        val dir = Files.createDirectory(runtimeDir.resolve(name))
        Files.write(dir.resolve("icon-x.png"), png)
        val made = FileTime.from(Instant.now().minusSeconds(ageSeconds))
        Files.setLastModifiedTime(Files.createFile(dir.resolve(IconFiles.LOCK_FILE)), made)
        Files.setLastModifiedTime(dir, made)
        return dir
    }

    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 7, 7, 7)

    @Test
    fun `the file holds the bytes it was given, untouched, in the session's runtime directory`() {
        val file = icons().file(png)
        Files.readAllBytes(file).toList() shouldBe png.toList()
        file.isAbsolute shouldBe true
        file.parent.parent shouldBe runtimeDir
    }

    @Test
    fun `the same bytes are written once and the name says what they are`() {
        val icons = icons()
        val first = icons.file(png)
        icons.file(png) shouldBe first
        first.fileName.toString() shouldEndWith ".png"
        // Written under another name and renamed, and nothing of that is left.
        iconsIn(first.parent) shouldBe listOf(first.fileName.toString())
    }

    @Test
    fun `different bytes never share a file`() {
        // A content hash, not a Java hashCode: these two collide on hashCode.
        val a = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 0)
        val b = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), -1, 31)
        a.contentHashCode() shouldBe b.contentHashCode()
        val icons = icons()
        icons.file(a) shouldNotBe icons.file(b)
    }

    @Test
    fun `a file cleaned up behind its back is written again`() {
        val icons = icons()
        val file = icons.file(png)
        Files.delete(file)
        icons.file(png) shouldBe file
        Files.exists(file) shouldBe true
    }

    @Test
    fun `a file written again still counts the tray that showed it`() {
        val icons = icons()
        val file = icons.file(png)
        Files.delete(file)
        // setIcon with the same bytes: the new file, then the one it replaces released.
        icons.file(png) shouldBe file
        icons.release(file)
        now = now.plus(IconFiles.RETIRED_GRACE).plusSeconds(1)
        icons.file(byteArrayOf(8))
        Files.exists(file) shouldBe true
    }

    @Test
    fun `the directory is locked even when the first icon comes from an interrupted thread`() {
        Thread.currentThread().interrupt()
        val dir = try {
            icons().file(png).parent
        } finally {
            Thread.interrupted()
        }
        // This process holds it, so a second lock from the same JVM overlaps.
        FileChannel.open(dir.resolve(IconFiles.LOCK_FILE), StandardOpenOption.WRITE).use { channel ->
            shouldThrow<OverlappingFileLockException> { channel.tryLock() }
        }
    }

    @Test
    fun `the extension follows the bytes, so a loader that goes by name reads them`() {
        val icons = icons()
        fun extensionOf(bytes: ByteArray): String = icons.file(bytes).fileName.toString().substringAfterLast('.', "")

        for (icon in ICON_FIXTURES) {
            val expected = when {
                icon.kind.startsWith("png") -> "png"
                icon.kind == "jpeg" -> "jpg"
                else -> icon.kind
            }
            withClue(icon.name) { extensionOf(icon.bytes()) shouldBe expected }
        }
        extensionOf("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray()) shouldBe "webp"
        extensionOf("/* XPM */\nstatic char *icon[] = {};".toByteArray()) shouldBe "xpm"
        extensionOf("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()) shouldBe "svg"
        extensionOf("<?xml version=\"1.0\"?><svg/>".toByteArray()) shouldBe "svg"
        // A RIFF that is no WebP, a WAV for one, is not given its extension.
        icons.file("RIFF\u0000\u0000\u0000\u0000WAVEfmt ".toByteArray()).fileName.toString().contains('.') shouldBe false
        // Nothing recognisable keeps no extension at all, leaving the host to sniff.
        icons.file(byteArrayOf(4, 2, 4, 2)).fileName.toString().contains('.') shouldBe false
    }

    @Test
    fun `nobody but the user can read an icon`() {
        val file = icons().file(png)
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file)) shouldBe "rw-------"
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parent)) shouldBe "rwx------"
    }

    @Test
    fun `inside Flatpak the files go where the host can see them`() {
        val shared = Files.createDirectories(runtimeDir.resolve("app/com.example.App"))
        icons("FLATPAK_ID" to "com.example.App").file(png).parent.parent shouldBe shared
    }

    @Test
    fun `a directory left by a process that is gone is removed, one whose process runs is not`() {
        // A process killed with SIGKILL never runs its shutdown hooks.
        val holder = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), "dev.hivens.libtray.linux.IconFilesHolderKt", runtimeDir.toString(),
        ).redirectErrorStream(true).start()
        try {
            val leftBehind = Path.of(holder.inputStream.bufferedReader().readLine() ?: error("the holder printed nothing")).parent
            // Past the grace a young directory gets, so only the lock decides.
            now = Instant.now().plusSeconds(120)

            // Running: its lock is held, so another process leaves the directory alone.
            icons().file(png)
            Files.exists(leftBehind) shouldBe true

            holder.destroyForcibly()
            holder.waitFor(10, TimeUnit.SECONDS) shouldBe true
            Files.exists(leftBehind) shouldBe true

            icons().file(png)
            Files.exists(leftBehind) shouldBe false
        } finally {
            holder.destroyForcibly()
        }
    }

    @Test
    fun `a directory is only taken for abandoned once it is older than a moment`() {
        // A process between making its lock file and locking it looks like a dead one.
        val starting = leftBehind("libtray-icons-1-starting", ageSeconds = 0)
        val withoutLock = Files.createDirectory(runtimeDir.resolve("libtray-icons-2-nolock"))
        val old = leftBehind("libtray-icons-3-old", ageSeconds = 3_600)

        icons().file(png)

        Files.exists(starting) shouldBe true
        Files.exists(withoutLock) shouldBe true
        Files.exists(old) shouldBe false

        now = Instant.now().plusSeconds(120)
        icons().file(png)
        Files.exists(starting) shouldBe false
        Files.exists(withoutLock) shouldBe false
    }

    @Test
    fun `this process's own directories are never taken for abandoned`() {
        // As another copy of this class, loaded by another class loader, made it.
        // Testing its lock would close a channel to it and drop this process's lock.
        val own = leftBehind("libtray-icons-${IconFiles.identity}-other", ageSeconds = 3_600)
        now = Instant.now().plusSeconds(120)
        icons().file(png)
        Files.exists(own) shouldBe true
    }

    @Test
    fun `another process with the same PID is not taken for this one`() {
        // Every instance of a Flatpak app runs as the same PID in a namespace of its own.
        val same = leftBehind("libtray-icons-${ProcessHandle.current().pid()}-1-other", ageSeconds = 3_600)
        now = Instant.now().plusSeconds(120)
        icons().file(png)
        Files.exists(same) shouldBe false
    }

    @Test
    fun `a file no tray shows any more goes after a grace, one still shown stays`() {
        val icons = icons()
        val shared = icons.file(png)
        icons.file(png) shouldBe shared  // two trays with the same icon
        val other = icons.file(byteArrayOf(1, 2, 3))

        icons.release(other)
        icons.release(shared)
        // Within the grace a host that still has the name can read it.
        now = now.plus(IconFiles.RETIRED_GRACE).minusSeconds(1)
        icons.file(byteArrayOf(4))
        Files.exists(other) shouldBe true

        now = now.plusSeconds(2)
        icons.file(byteArrayOf(5))
        Files.exists(other) shouldBe false
        // The second tray still shows it.
        Files.exists(shared) shouldBe true

        icons.release(shared)
        now = now.plus(IconFiles.RETIRED_GRACE).plusSeconds(1)
        icons.file(byteArrayOf(6))
        Files.exists(shared) shouldBe false
    }

    @Test
    fun `an icon set again before its grace runs out is kept`() {
        val icons = icons()
        val file = icons.file(png)
        icons.release(file)
        icons.file(png) shouldBe file
        now = now.plus(IconFiles.RETIRED_GRACE).plusSeconds(1)
        icons.file(byteArrayOf(7))
        Files.exists(file) shouldBe true
    }

    @Test
    fun `two trays in one process keep each other's directory`() {
        val first = icons().file(png).parent
        icons().file(png)
        Files.exists(first) shouldBe true
    }

    @Test
    fun `a container without the host's runtime directory is recognised, one that shares it is not`() {
        val marker = Files.createFile(runtimeDir.resolve(".containerenv"))
        val absent = runtimeDir.resolve("no-such-marker")

        IconFiles(log, listOf(marker)) { null }.containerWithoutRuntimeDir() shouldBe true
        // As distrobox and toolbox run: a container, but with the host's directory.
        IconFiles(log, listOf(marker)) { if (it == "XDG_RUNTIME_DIR") runtimeDir.toString() else null }
            .containerWithoutRuntimeDir() shouldBe false
        IconFiles(log, listOf(absent)) { null }.containerWithoutRuntimeDir() shouldBe false
    }

    @Test
    fun `without a runtime directory the temporary one stands in`() {
        val file = IconFiles(log) { null }.file(png)
        file.parent.parent shouldBe Path.of(System.getProperty("java.io.tmpdir"))
    }
}
