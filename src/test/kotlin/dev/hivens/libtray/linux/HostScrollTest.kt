package dev.hivens.libtray.linux

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** Positive steps are up or left, whatever sign the host's convention uses. */
class HostScrollTest {

    @Test
    fun `a GTK host's notch is one step with its sign turned round`() {
        val scroll = HostScroll()
        scroll.steps(-1, isHorizontal = false) shouldBe 1
        scroll.steps(3, isHorizontal = false) shouldBe -3
        scroll.steps(1, isHorizontal = true) shouldBe -1
        scroll.steps(0, isHorizontal = false) shouldBe 0
    }

    @Test
    fun `a Qt host's notch of 120 is one step`() {
        val scroll = HostScroll()
        scroll.steps(120, isHorizontal = false) shouldBe 1
        scroll.steps(-240, isHorizontal = false) shouldBe -2
        scroll.steps(120, isHorizontal = true) shouldBe 1
    }

    @Test
    fun `partial Qt deltas add up per axis and a reversal starts over`() {
        val scroll = HostScroll()
        List(8) { scroll.steps(15, isHorizontal = false) } shouldContainExactly listOf(0, 0, 0, 0, 0, 0, 0, 1)

        scroll.steps(100, isHorizontal = false) shouldBe 0
        scroll.steps(100, isHorizontal = true) shouldBe 0
        scroll.steps(-120, isHorizontal = false) shouldBe -1
        scroll.steps(20, isHorizontal = true) shouldBe 1
    }

    @Test
    fun `small deltas are Qt ones once the host has sent a large one, until it is reset`() {
        val scroll = HostScroll()
        scroll.steps(120, isHorizontal = false) shouldBe 1
        scroll.steps(1, isHorizontal = false) shouldBe 0

        scroll.reset()
        scroll.steps(1, isHorizontal = false) shouldBe -1
    }

    @Test
    fun `the extreme deltas do not overflow`() {
        val scroll = HostScroll()
        scroll.steps(Int.MIN_VALUE, isHorizontal = false) shouldBe Int.MIN_VALUE / 120
        scroll.steps(Int.MAX_VALUE, isHorizontal = false) shouldBe Int.MAX_VALUE / 120
    }
}
