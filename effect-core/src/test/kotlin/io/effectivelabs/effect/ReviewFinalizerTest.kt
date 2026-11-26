package io.effectivelabs.effect

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReviewFinalizerTest {
    @Test
    fun `a release that throws while it is built keeps the failure of use in the cause`() = withRuntime { runtime ->
        val exit = runtime.runExit(
            Effect.acquireUseRelease<String, String, Int>(
                Effect.success("connection"),
                { Effect.fail("query failed") },
                { _, _ -> throw IllegalStateException("close failed") },
            ),
        )
        val cause = exit.cause()
        assertEquals(listOf("query failed"), cause.failures)
        assertIs<IllegalStateException>(cause.defects.single())
    }

    @Test
    fun `an onExit cleanup that throws while it is built keeps the interruption in the cause`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val fiber = runtime.runFork(inside.reach().andThen(Effect.never).onExit { throw IllegalStateException("cleanup failed") })
        inside.awaitBlockedNow()
        val exit = runtime.runValue(fiber.interrupt())
        assertTrue(exit.cause().hasInterrupts(), "the interruption was lost: ${exit.cause()}")
    }

    @Test
    fun `a finalizer added to a closed scope runs to the end even when the adding fiber is interrupted`() = withRuntime { runtime ->
        val scope = runtime.runValue(ResourceScope.make())
        runtime.runValue(scope.close(Exit.success(Unit)))
        val inside = Checkpoint()
        val gate = Gate()
        val released = AtomicBoolean(false)
        val fiber = runtime.runFork(scope.addFinalizer { inside.reach().andThen(gate.pass()).andThen(Effect.sync { released.set(true) }) })
        inside.awaitBlockedNow()
        runtime.runValue(fiber.interruptFork())
        gate.openNow()
        assertNotNull(runtime.exitWithin(fiber))
        assertTrue(released.get(), "the finalizer was interrupted part way")
    }

    @Test
    fun `a canceller that dies on interruption is reported in the cause`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val fiber = runtime.runFork(
            inside.reach().andThen(Effect.callback<Int, Nothing> { Effect.die(IllegalStateException("cancel failed")) }),
        )
        inside.awaitBlockedNow()
        val exit = runtime.runValue(fiber.interrupt())
        assertTrue(exit.cause().hasDies(), "the canceller's defect was dropped: ${exit.cause()}")
    }
}
