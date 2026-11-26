@file:OptIn(InternalEffectApi::class)

package io.effectivelabs.effect

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.toJavaDuration

class Probe(clock: Clock = Clock.system()) : FiberObserver {
    private val suspended = ConcurrentHashMap<FiberId, Thread>()

    val runtime: EffectRuntime = EffectRuntime.create(clock, Random.system(), FiberExecutor.virtualThreads(), this)

    override fun onStart(fiber: FiberId, origin: FiberOrigin) {}

    override fun onSuspend(fiber: FiberId) {
        suspended[fiber] = Thread.currentThread()
    }

    override fun onResume(fiber: FiberId) {
        suspended.remove(fiber)
    }

    override fun onEnd(fiber: FiberId, origin: FiberOrigin) {}

    fun awaitSuspended(vararg fibers: Fiber<*, *>) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!fibers.all { parked(suspended[it.id]) }) {
            if (System.nanoTime() > deadline) fail("fibers ${fibers.map { it.id }} did not suspend")
            Thread.sleep(1)
        }
    }

    private fun parked(thread: Thread?): Boolean =
        thread != null && thread.state.let { it == Thread.State.WAITING || it == Thread.State.TIMED_WAITING }

    fun <A, E> fork(effect: Effect<A, E>): Fiber<A, E> = runtime.runFork(effect)

    fun <A, E> exitOf(fiber: Fiber<A, E>): Exit<A, E> = value(fiber.await())

    fun <A> value(effect: Effect<A, Nothing>): A = assertIs<Exit.Success<A>>(runtime.runExit(effect)).value

    fun isRunning(fiber: Fiber<*, *>): Boolean = value(fiber.status()) is FiberStatus.Running

    fun interrupt(fiber: Fiber<*, *>): Exit<*, *> = value(fiber.interrupt())
}

fun raceOnThreads(first: () -> Unit, second: () -> Unit) {
    val start = java.util.concurrent.CountDownLatch(1)
    val threads = listOf(first, second).map { action -> Thread.ofPlatform().start { start.await(); action() } }
    start.countDown()
    threads.forEach { it.join() }
}

fun assertInterrupted(exit: Exit<*, *>) {
    val failure = assertIs<Exit.Failure<*>>(exit)
    assertTrue(failure.cause.hasInterruptsOnly(), "expected interruption, got ${failure.cause}")
}

fun assertDefect(exit: Exit<*, *>, type: Class<out Throwable>) {
    val failure = assertIs<Exit.Failure<*>>(exit)
    assertEquals(type, failure.cause.defects.single().javaClass)
}

fun <A> succeeded(exit: Exit<A, *>): A = assertIs<Exit.Success<A>>(exit).value
