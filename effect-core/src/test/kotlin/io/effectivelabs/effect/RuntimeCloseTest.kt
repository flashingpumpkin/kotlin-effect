package io.effectivelabs.effect

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RuntimeCloseTest {
    @Test
    fun `a closed runtime refuses runFork`() {
        val runtime = EffectRuntime.create()
        runtime.close()
        assertFailsWith<IllegalStateException> { runtime.runFork(Effect.unit) }
    }

    @Test
    fun `close called from a fiber of the same runtime interrupts that fiber`() {
        EffectRuntime.create().use { runtime ->
            val fiber = runtime.runFork(Effect.sync { runtime.close() }.andThen(Effect.never))
            val exit = runtime.exitWithin(fiber, 5)
            assertTrue(exit != null && exit.isInterruption(), "expected interruption, got $exit")
        }
    }
}
