package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RunFutureEndTest {
    private data object Declined

    @Test
    fun `closing the runtime completes a pending future with the interruption`() {
        val runtime = EffectRuntime.create()
        val future = runtime.runFuture(Effect.never)

        runtime.close()

        val thrown = assertFailsWith<ExecutionException> { future.get(5, TimeUnit.SECONDS) }
        assertTrue(assertIs<FiberFailure>(thrown.cause).failure.hasInterrupts())
    }

    @Test
    fun `every future is completed when the runtime closes, also one whose fiber had not started its effect`() {
        repeat(200) {
            val runtime = EffectRuntime.create()
            val futures = List(20) { runtime.runFuture(Effect.never) }

            runtime.close()

            futures.forEach { future -> assertFailsWith<ExecutionException> { future.get(5, TimeUnit.SECONDS) } }
        }
    }

    @Test
    fun `a future still carries a success, a typed failure and a defect`() {
        val runtime = EffectRuntime.create()

        assertEquals(Success(1), runtime.runFuture(Effect.success(1)).get(5, TimeUnit.SECONDS))
        assertEquals(Failure(Declined), runtime.runFuture(Effect.fail(Declined)).get(5, TimeUnit.SECONDS))
        val thrown = assertFailsWith<ExecutionException> { runtime.runFuture(Effect.die(IllegalStateException("bug"))).get(5, TimeUnit.SECONDS) }
        assertEquals("bug", assertIs<FiberFailure>(thrown.cause).failure.defects.single().message)
    }

    @Test
    fun `cancelling a future interrupts its fiber, also after the runtime has closed`() {
        val runtime = EffectRuntime.create()
        var cleaned = false
        val started = java.util.concurrent.CountDownLatch(1)
        val future = runtime.runFuture(Effect.sync { started.countDown() }.andThen(Effect.never).onInterrupt(Effect.sync { cleaned = true }))
        started.await(5, TimeUnit.SECONDS)

        future.cancel(true)
        runtime.close()
        val late = EffectRuntime.create().also { it.close() }

        assertTrue(future.isCancelled)
        assertTrue(cleaned)
        assertFailsWith<IllegalStateException> { late.runFuture(Effect.unit) }
    }
}
