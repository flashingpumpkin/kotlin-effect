package io.effectivelabs.effect

import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReviewFatalErrorTest {
    @Test
    fun `a forked fiber whose sync step overflows the stack still publishes an exit to its joiners`() {
        val runtime = EffectRuntime.create()
        val fiber = runtime.runFork(Effect.sync { overflowTheStack(0) })
        val exit = runtime.exitWithin(fiber)
        assertNotNull(exit, "the fiber never published an exit")
        assertIs<StackOverflowError>(exit.cause().defects.single())
        runtime.close()
    }

    @Test
    fun `runExit returns an exit and interrupts the children when the root fiber overflows the stack`() = withRuntime { runtime ->
        val child = AtomicReference<Fiber<Nothing, Nothing>>()
        val outcome = runCatching {
            runtime.runExit(
                Effect.never.fork().flatMap { fiber ->
                    child.set(fiber)
                    Effect.sync { overflowTheStack(0) }
                },
            )
        }
        val childStatus = runtime.runValue(child.get().status())
        runtime.runValue(child.get().interruptFork())
        assertTrue(outcome.isSuccess, "runExit threw ${outcome.exceptionOrNull()}")
        assertIs<FiberStatus.Done<*, *>>(childStatus, "the child outlived its parent")
    }
}
