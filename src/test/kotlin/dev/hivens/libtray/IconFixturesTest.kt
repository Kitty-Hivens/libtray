package dev.hivens.libtray

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class IconFixturesTest {

    @Test
    fun `every test icon is the kind it claims`() {
        // An icon re-saved as another kind would drop its coverage silently.
        for (icon in ICON_FIXTURES) {
            withClue(icon.name) { fileKind(icon.bytes()) shouldBe icon.kind }
        }
    }

    @Test
    fun `a match ignores alpha and allows a lossy format a few levels`() {
        val png = ICON_FIXTURES.first { it.kind.startsWith("png") }
        png.matches(listOf(png.corner, png.opposite)) shouldBe true
        png.matches(listOf(png.corner and 0xFFFFFF, png.opposite)) shouldBe true
        png.matches(listOf(png.corner + 1, png.opposite)) shouldBe false
        png.matches(listOf(png.opposite, png.corner)) shouldBe false

        val jpeg = ICON_FIXTURES.first { it.kind == "jpeg" }
        jpeg.matches(listOf(jpeg.corner + 0x030000, jpeg.opposite - 2)) shouldBe true
        jpeg.matches(listOf(jpeg.corner + 0x040000, jpeg.opposite)) shouldBe false
    }
}
