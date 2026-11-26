@file:OptIn(InternalEffectApi::class)

package io.effectivelabs.effect

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.RejectedExecutionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

class FiberObserverEventsTest {
    private class Recorder : FiberObserver {
        private val events = CopyOnWriteArrayList<Pair<FiberId, String>>()
        private val threads = ConcurrentHashMap<FiberId, Thread>()

        override fun onStart(fiber: FiberId, origin: FiberOrigin) {
            events.add(fiber to "start $origin")
        }

        override fun onSuspend(fiber: FiberId) {
            threads[fiber] = Thread.currentThread()
            events.add(fiber to "suspend")
        }

        override fun onResume(fiber: FiberId) {
            events.add(fiber to "resume")
        }

        override fun onEnd(fiber: FiberId, origin: FiberOrigin) {
            events.add(fiber to "end $origin")
        }

        override fun onBlocked(fiber: FiberId, thread: Thread) {
            events.add(fiber to "blocked")
        }

        override fun onUnblocked(fiber: FiberId) {
            events.add(fiber to "unblocked")
        }

        fun of(fiber: FiberId): List<String> = events.filter { it.first == fiber }.map { it.second }

        fun all(): List<String> = events.map { it.second }

        fun idOf(event: String): FiberId = events.first { it.second == event }.first

        fun idOfLast(event: String): FiberId = events.last { it.second == event }.first

        fun awaitParked(fiber: FiberId) {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (of(fiber).lastOrNull() != "suspend" || threads[fiber]?.state != Thread.State.WAITING) {
                if (System.nanoTime() > deadline) fail("fiber $fiber never parked, events ${of(fiber)}")
                Thread.onSpinWait()
            }
        }

        fun awaitEvents(fiber: FiberId, expected: List<String>, keep: (String) -> Boolean = { true }) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (of(fiber).filter(keep) != expected && System.nanoTime() < deadline) Thread.onSpinWait()
            assertEquals(expected, of(fiber).filter(keep))
        }
    }

    private fun runtimeFor(recorder: Recorder, executor: FiberExecutor = FiberExecutor.virtualThreads()): EffectRuntime =
        EffectRuntime.create(Clock.system(), Random.seeded(1), executor, recorder)

    private val lifecycle: (String) -> Boolean = { it.startsWith("start") || it.startsWith("end") }

    @Test
    fun `the observer sees the start and end of a root fiber, a forked fiber and a runFork fiber with their origins`() {
        val recorder = Recorder()
        runtimeFor(recorder).use { runtime ->
            val (root, child) = runtime.runValue(
                effect {
                    val root = Effect.fiberId.bind()
                    root to Effect.fiberId.fork().bind().join().bind()
                },
            )
            val forked = runtime.runFork(Effect.unit)
            runtime.runValue(forked.await())
            assertEquals(listOf("start RunSync", "end RunSync"), recorder.of(root).filter(lifecycle))
            recorder.awaitEvents(child, listOf("start Fork", "end Fork"), lifecycle)
            recorder.awaitEvents(forked.id, listOf("start RunFork", "end RunFork"), lifecycle)
        }
    }

    @Test
    fun `the observer sees the start and end of a fork that the executor rejects`() {
        val recorder = Recorder()
        runtimeFor(recorder, FiberExecutor { throw RejectedExecutionException("full") }).use { runtime ->
            assertIs<Exit.Failure<*>>(runtime.runExit(Effect.unit.fork()))
            assertEquals(listOf("start Fork", "end Fork"), recorder.all().filter { it == "start Fork" || it == "end Fork" })
        }
    }

    @Test
    fun `a fiber parked on a deferred is reported resumed when another fiber completes it`() {
        val recorder = Recorder()
        runtimeFor(recorder).use { runtime ->
            val deferred = runtime.runValue(Deferred.make<Int, Nothing>())
            val fiber = runtime.runFork(deferred.await())
            recorder.awaitParked(fiber.id)
            runtime.runValue(deferred.succeed(1))
            runtime.runValue(fiber.await())
            recorder.awaitEvents(fiber.id, listOf("start RunFork", "suspend", "resume", "end RunFork"))
        }
    }

    @Test
    fun `a parked fiber is reported resumed when it is interrupted`() {
        val recorder = Recorder()
        runtimeFor(recorder).use { runtime ->
            val fiber = runtime.runFork(Effect.never)
            recorder.awaitParked(fiber.id)
            runtime.runValue(fiber.interrupt())
            recorder.awaitEvents(fiber.id, listOf("start RunFork", "suspend", "resume", "end RunFork"))
        }
    }

    @Test
    fun `a parked root fiber is reported resumed when its thread is interrupted`() {
        val recorder = Recorder()
        runtimeFor(recorder).use { runtime ->
            val caller = Thread.ofPlatform().start { runtime.runExit(Effect.never) }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (recorder.all().none { it == "start RunSync" }) {
                if (System.nanoTime() > deadline) fail("the root fiber never started")
                Thread.onSpinWait()
            }
            val root = recorder.idOf("start RunSync")
            recorder.awaitParked(root)
            caller.interrupt()
            caller.join()
            assertEquals(listOf("start RunSync", "suspend", "resume", "end RunSync"), recorder.of(root))
        }
    }

    @Test
    fun `a root fiber blocked in a semaphore is reported resumed and unblocked when its thread is interrupted`() {
        val recorder = Recorder()
        runtimeFor(recorder).use { runtime ->
            val semaphore = runtime.runValue(Semaphore.make(0))
            val caller = Thread.ofPlatform().start { runtime.runExit(semaphore.take()) }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (recorder.all().count { it == "start RunSync" } < 2) {
                if (System.nanoTime() > deadline) fail("the root fiber never started")
                Thread.onSpinWait()
            }
            val root = recorder.idOfLast("start RunSync")
            recorder.awaitParked(root)
            caller.interrupt()
            caller.join()
            assertEquals(listOf("start RunSync", "blocked", "suspend", "resume", "unblocked", "end RunSync"), recorder.of(root))
        }
    }

    @Test
    fun `a fiber blocked in a semaphore is reported blocked, suspended, resumed and unblocked in that order`() {
        val recorder = Recorder()
        runtimeFor(recorder).use { runtime ->
            val semaphore = runtime.runValue(Semaphore.make(0))
            val fiber = runtime.runFork(semaphore.take())
            recorder.awaitParked(fiber.id)
            runtime.runValue(semaphore.release())
            runtime.runValue(fiber.await())
            recorder.awaitEvents(fiber.id, listOf("start RunFork", "blocked", "suspend", "resume", "unblocked", "end RunFork"))
        }
    }
}
