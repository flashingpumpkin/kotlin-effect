package io.effectivelabs.effect

import kotlin.test.Test
import kotlin.test.assertTrue

class ReviewInterruptFlagTest {
    private fun interruptMeFromAnotherThread(): Effect<Unit, Nothing> = Effect.sync {
        val caller = Thread.currentThread()
        Thread.ofPlatform().start { caller.interrupt() }
        while (!caller.isInterrupted) Thread.onSpinWait()
    }

    @Test
    fun `an external interrupt of the caller thread during a sync step is still set when runExit returns`() = withRuntime { runtime ->
        val exit = runtime.runExit(interruptMeFromAnotherThread())
        val flagAfter = Thread.interrupted()
        assertTrue(exit.isInterruption() || flagAfter, "the caller's interrupt was swallowed: exit $exit, flag $flagAfter")
    }

    @Test
    fun `an external interrupt of the caller thread that arrives before an uninterruptible region is not dropped`() = withRuntime { runtime ->
        val exit = runtime.runExit(
            interruptMeFromAnotherThread()
                .andThen(Effect.unit.uninterruptible())
                .andThen(Effect.sync { Thread.sleep(20) }),
        )
        val flagAfter = Thread.interrupted()
        assertTrue(exit.isInterruption() || flagAfter, "the caller's interrupt was swallowed: exit $exit, flag $flagAfter")
    }
}
