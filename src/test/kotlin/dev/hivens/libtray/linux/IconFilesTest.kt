package dev.hivens.libtray.linux

import dev.hivens.libtray.ICON_FIXTURES
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldEndWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** The file an icon becomes, which the tray host reads and decodes itself. */
@EnabledOnOs(OS.LINUX)
class IconFilesTest {

    @TempDir
    lateinit var runtimeDir: Path

    private val log = LoggerFactory.getLogger("libtray.test")

    private fun icons(vararg environment: Pair<String, String>): IconFiles {
        val values = mapOf("XDG_RUNTIME_DIR" to runtimeDir.toString()) + environment
        return IconFiles(log) { values[it] }
    }

    private fun IconFiles.file(bytes: ByteArray): Path = fileFor(bytes) ?: error("no file was written")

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
        Files.list(first.parent).use { it.toList() }.size shouldBe 1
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
    fun `without a runtime directory the temporary one stands in`() {
        val file = IconFiles(log) { null }.file(png)
        file.parent.parent shouldBe Path.of(System.getProperty("java.io.tmpdir"))
    }
}
