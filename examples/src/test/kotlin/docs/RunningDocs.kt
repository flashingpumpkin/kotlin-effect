package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Cause
import io.effectivelabs.effect.Clock
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.Fiber
import io.effectivelabs.effect.FiberExecutor
import io.effectivelabs.effect.FiberFailure
import io.effectivelabs.effect.FiberId
import io.effectivelabs.effect.FiberObserver
import io.effectivelabs.effect.FiberOrigin
import io.effectivelabs.effect.InternalEffectApi
import io.effectivelabs.effect.NonEmptyList
import io.effectivelabs.effect.Random
import io.effectivelabs.effect.combine
import io.effectivelabs.effect.toResult
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

class RunningDocs {
    data class OutOfStock(val sku: String)

    class FixedClock(private val at: Instant) : Clock {
        override fun instant(): Instant = at

        override fun nanoTime(): Long = 0

        override fun sleep(duration: Duration): Effect<Unit, Nothing> = Effect.unit
    }

    private val runtime = EffectRuntime.create()

    @Test
    fun `create a runtime with its ports`() {
        val shop = EffectRuntime.create(
            clock = Clock.system(),
            random = Random.system(),
            executor = FiberExecutor.virtualThreads(),
        )

        shop.use { runtime ->
            assertEquals(Success("kettle"), runtime.runSync(Effect.success("kettle")))
        }
    }

    @Test
    fun `a clock of your own`() {
        val opening = Instant.parse("2026-11-26T09:00:00Z")
        val runtime = EffectRuntime.create(clock = FixedClock(opening))

        val stamped = runtime.runSync(Effect.now())

        assertEquals(Success(opening), stamped)
    }

    @Test
    fun `a seeded random repeats its draws`() {
        val first = Random.seeded(42)
        val second = Random.seeded(42)

        assertEquals(first.nextInt(), second.nextInt())
        assertEquals(first.nextLong(), second.nextLong())
        assertEquals(first.nextDouble(), second.nextDouble())
        assertEquals(first.nextBoolean(), second.nextBoolean())
        assertEquals(first.nextBetween(1, 7), second.nextBetween(1, 7))
    }

    @Test
    fun `fiber executors`() {
        val onPlatformThreads = EffectRuntime.create(executor = FiberExecutor.platformThreads())
        val onNamedThreads = EffectRuntime.create(executor = FiberExecutor.of(Thread.ofVirtual().name("orders-", 0).factory()))
        val onAPool = EffectRuntime.create(executor = FiberExecutor.of(Executors.newCachedThreadPool()))
        val threadName = Effect.sync { Thread.currentThread().name }

        val name = onNamedThreads.runFuture(threadName).get()

        assertTrue((name as Success).value.startsWith("orders-"))
        assertEquals(Success(false), onPlatformThreads.runFuture(Effect.sync { Thread.currentThread().isVirtual }).get())
        assertTrue((onAPool.runFuture(threadName).get() as Success).value.startsWith("pool-"))
        listOf(onPlatformThreads, onNamedThreads, onAPool).forEach { it.close() }
    }

    @Test
    fun `an executor of your own`() {
        val started = AtomicInteger()
        val counting = FiberExecutor { fiber ->
            started.incrementAndGet()
            FiberExecutor.virtualThreads().start(fiber)
        }

        EffectRuntime.create(executor = counting).use { runtime ->
            runtime.runFuture(Effect.success("kettle")).get()
        }

        assertEquals(1, started.get())
    }

    @Test
    fun `runSync runs on the calling thread`() {
        val caller = Thread.currentThread()

        val thread = runtime.runSync(Effect.sync { Thread.currentThread() })

        assertEquals(Success(caller), thread)
    }

    @Test
    fun `runSync returns a result`() {
        val reserve: Effect<String, OutOfStock> = Effect.fail(OutOfStock("kettle"))

        val result: Result<String, OutOfStock> = runtime.runSync(reserve)

        assertEquals(Failure(OutOfStock("kettle")), result)
    }

    @Test
    fun `runSync throws FiberFailure on a defect`() {
        val broken: Effect<String, OutOfStock> = Effect.die(IllegalStateException("stock table is missing"))

        val thrown = assertFailsWith<FiberFailure> { runtime.runSync(broken) }

        assertEquals("stock table is missing", thrown.cause?.message)
        assertTrue(thrown.failure.hasDies())
    }

    @Test
    fun `runExit returns the exit`() {
        val broken: Effect<String, OutOfStock> = Effect.die(IllegalStateException("stock table is missing"))

        val exit: Exit<String, OutOfStock> = runtime.runExit(broken)

        val cause = assertIs<Exit.Failure<OutOfStock>>(exit).cause
        assertEquals("stock table is missing", cause.defects.single().message)
    }

    @Test
    fun `runFork starts a fiber`() {
        val fiber: Fiber<Int, Nothing> = runtime.runFork(Effect.sync { 2 + 2 })

        val joined = runtime.runSync(fiber.join())

        assertEquals(Success(4), joined)
    }

    @Test
    fun `runFuture returns a future`() {
        val reserve: Effect<String, OutOfStock> = Effect.fail(OutOfStock("kettle"))
        val broken: Effect<String, OutOfStock> = Effect.die(IllegalStateException("stock table is missing"))

        val typed: CompletableFuture<Result<String, OutOfStock>> = runtime.runFuture(reserve)
        val defect = runtime.runFuture(broken)

        assertEquals(Failure(OutOfStock("kettle")), typed.get())
        assertIs<FiberFailure>(assertFailsWith<ExecutionException> { defect.get() }.cause)
    }

    @Test
    fun `close interrupts what is still running`() {
        val shop = EffectRuntime.create()
        val listener = shop.runFork(Effect.never)

        shop.close()

        val exit = runtime.runSync(listener.await())
        assertTrue(assertIs<Exit.Failure<Nothing>>((exit as Success).value).cause.hasInterrupts())
    }

    @Test
    fun `exits`() {
        val outcomes: List<Exit<String, OutOfStock>> = listOf(
            Exit.success("kettle"),
            Exit.fail(OutOfStock("kettle")),
            Exit.die(IllegalStateException("stock table is missing")),
            Exit.interrupt(FiberId("#7")),
            Exit.failCause(Cause.fail(OutOfStock("toaster"))),
        )

        val described = outcomes.map { exit ->
            when (exit) {
                is Exit.Success -> "sold ${exit.value}"
                is Exit.Failure -> "failed"
            }
        }

        assertEquals(listOf("sold kettle", "failed", "failed", "failed", "failed"), described)
    }

    @Test
    fun `a cause holds reasons`() {
        val cause: Cause<OutOfStock> = Cause.fail(OutOfStock("kettle"))
            .combine(Cause.die(IllegalStateException("stock table is missing")))
            .combine(Cause.interrupt(FiberId("#7")))

        val kinds = cause.reasons.map { reason: Cause.Reason<OutOfStock> ->
            when (reason) {
                is Cause.Fail -> "fail ${reason.error.sku}"
                is Cause.Die -> "die ${reason.defect.message}"
                is Cause.Interrupt -> "interrupt by ${reason.by}"
            }
        }

        assertEquals(listOf("fail kettle", "die stock table is missing", "interrupt by #7"), kinds)
    }

    @Test
    fun `reading a cause`() {
        val cause: Cause<OutOfStock> = Cause.fail(OutOfStock("kettle"))
            .combine(Cause.fail(OutOfStock("toaster")))
            .combine(Cause.interrupt(FiberId("#7")))

        assertEquals(listOf(OutOfStock("kettle"), OutOfStock("toaster")), cause.failures)
        assertEquals(emptyList(), cause.defects)
        assertEquals(listOf(FiberId("#7")), cause.interruptors)
        assertTrue(cause.hasFails())
        assertFalse(cause.hasDies())
        assertTrue(cause.hasInterrupts())
        assertFalse(cause.hasInterruptsOnly())
    }

    @Test
    fun `mapping and finding the error`() {
        val cause: Cause<OutOfStock> = Cause.fail(OutOfStock("kettle"))

        val skus: Cause<String> = cause.map { it.sku }

        assertEquals(Success("kettle"), skus.findError())
        assertIs<Failure<Cause<Nothing>>>(skus.combine(Cause.die(IllegalStateException("bug"))).findError())
        assertEquals("Fail: kettle", skus.pretty())
    }

    @Test
    fun `an exit as a result`() {
        val sold: Exit<String, OutOfStock> = runtime.runExit(Effect.success("kettle"))
        val refused: Exit<String, OutOfStock> = runtime.runExit(Effect.fail(OutOfStock("toaster")))

        assertEquals(Success("kettle"), sold.toResult())
        assertEquals(Failure(Cause.fail(OutOfStock("toaster"))), refused.toResult())
    }

    @Test
    fun `fiber ids name the interrupter`() {
        val fiber = runtime.runFork(Effect.never)

        val exit = runtime.runSync(fiber.interrupt())
        val interruptedBy = assertIs<Exit.Failure<Nothing>>((exit as Success).value).cause.interruptors.single()

        assertTrue(interruptedBy.value.startsWith("#"))
        assertTrue(fiber.id != interruptedBy)
    }

    @Test
    fun `non-empty lists`() {
        val skus: NonEmptyList<String> = NonEmptyList.of("kettle", "toaster")

        assertEquals("kettle", skus.head)
        assertEquals(listOf("toaster"), skus.tail)
        assertEquals(Success(NonEmptyList.of("kettle")), NonEmptyList.from(listOf("kettle")))
        assertEquals(Failure(NonEmptyList.EmptyList), NonEmptyList.from(emptyList<String>()))
    }

    @OptIn(InternalEffectApi::class)
    @Test
    fun `observing fibers`() {
        val events = CopyOnWriteArrayList<String>()
        val recorder = object : FiberObserver by FiberObserver.None {
            override fun onStart(fiber: FiberId, origin: FiberOrigin) { events.add("start $origin") }
            override fun onSuspend(fiber: FiberId) { events.add("suspend") }
            override fun onResume(fiber: FiberId) { events.add("resume") }
            override fun onBlocked(fiber: FiberId, thread: Thread) { events.add("blocked") }
            override fun onUnblocked(fiber: FiberId) { events.add("unblocked") }
            override fun onEnd(fiber: FiberId, origin: FiberOrigin) { events.add("end $origin") }
        }
        val observed = EffectRuntime.create(Clock.system(), Random.system(), FiberExecutor.virtualThreads(), recorder)

        observed.runSync(Effect.success("kettle"))

        assertEquals(listOf("start RunSync", "end RunSync"), events)
    }
}
