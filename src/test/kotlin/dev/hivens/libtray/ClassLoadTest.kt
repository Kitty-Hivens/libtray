package dev.hivens.libtray

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The platform decodes icons, so libtray must never pull AWT into a process
 * that keeps it out: `BufferedImage` alone loads `libawt`. [NoAwtProbe] runs in
 * a JVM of its own, as this test JVM may have loaded AWT for something else,
 * and the class loading log of that JVM is searched. macOS runs the same
 * search over macSmokeCheck, since a tray there needs the main thread.
 */
@EnabledOnOs(OS.LINUX, OS.WINDOWS)
class ClassLoadTest {

    @Test
    fun `creating a tray and setting icons loads nothing from AWT or ImageIO`() {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(
            java, "--enable-native-access=ALL-UNNAMED", "-Xlog:class+load=info",
            "-cp", System.getProperty("java.class.path"), "dev.hivens.libtray.NoAwtProbeKt",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readLines()
        process.waitFor(60, TimeUnit.SECONDS) shouldBe true
        assumeTrue(process.exitValue() != 2, "no tray backend in this session")
        process.exitValue() shouldBe 0

        // A log that never came would pass the search below.
        output.any { "[class,load] dev.hivens.libtray.Tray " in it } shouldBe true
        output.filter { FORBIDDEN.containsMatchIn(it) } shouldBe emptyList()
    }

    private companion object {
        /** A class load log line naming a class of AWT, Java2D or ImageIO. */
        val FORBIDDEN = Regex("""\[class,load] (java\.awt\.|javax\.imageio\.|sun\.awt\.|sun\.java2d\.)""")
    }
}
