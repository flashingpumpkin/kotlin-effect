package io.effectivelabs.effect

import kotlin.test.Test
import kotlin.test.assertEquals

class DataRenderingTest {
    @Test
    fun `interruptors lists the interrupting fibers in order and skips other reasons`() {
        val cause = Cause.interrupt(FiberId("#2"))
            .combine(Cause.fail("typed"))
            .combine(Cause.die(IllegalStateException("bug")))
            .combine(Cause.interrupt(FiberId("#1")))
        assertEquals(listOf(FiberId("#2"), FiberId("#1")), cause.interruptors)
        assertEquals(emptyList(), Cause.fail("typed").interruptors)
    }

    @Test
    fun `a cause renders as its list of reasons`() {
        val cause = Cause.fail("typed").combine(Cause.interrupt(FiberId("#3")))
        assertEquals("Cause([Fail(error=typed), Interrupt(by=#3)])", cause.toString())
    }

    @Test
    fun `a fiber id exposes and renders its value`() {
        val id = FiberId("#42")
        assertEquals("#42", id.value)
        assertEquals("#42", id.toString())
    }

    @Test
    fun `a bounded concurrency renders its permits`() {
        assertEquals("Bounded(4)", Concurrency.bounded(4).toString())
    }

    @Test
    fun `the interruptors of a fiber interrupted by its parent name the parent`() = withRuntime { runtime ->
        val exit = runtime.runValue(
            effect {
                val parent = Effect.fiberId.bind()
                val child = Effect.never.fork().bind()
                parent to child.interrupt().bind()
            },
        )
        assertEquals(listOf(exit.first), exit.second.cause().interruptors)
    }
}
