package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class FiberTest {
    @Test
    fun `join returns the value of a forked fiber`() = withRuntime { runtime ->
        assertEquals(42, runtime.runValue(Effect.success(21).map { it * 2 }.fork().flatMap { it.join() }))
    }

    @Test
    fun `a forked fiber runs on its own virtual thread`() = withRuntime { runtime ->
        val caller = Thread.currentThread()
        val forkedOn = runtime.runValue(Effect.sync { Thread.currentThread() }.fork().flatMap { it.join() })
        assertNotSame(caller, forkedOn)
        assertTrue(forkedOn.isVirtual)
    }

    @Test
    fun `join re-raises the typed failure of the child`() = withRuntime { runtime ->
        val exit = runtime.runExit(Effect.fail("child failed").fork().flatMap { it.join() })
        assertEquals(Cause.fail("child failed"), exit.cause())
    }

    @Test
    fun `join re-raises the defect of the child as a defect`() = withRuntime { runtime ->
        val boom = IllegalStateException("boom")
        val exit = runtime.runExit(Effect.die(boom).fork().flatMap { it.join() })
        assertEquals(Cause.die(boom), exit.cause())
    }

    @Test
    fun `joining an interrupted child is an ordinary failure that catchCause recovers`() = withRuntime { runtime ->
        val program = effect<String, Nothing> {
            val child = Effect.never.fork().bind()
            child.interrupt().bind()
            val recovered = child.join()
                .map { "joined" }
                .catchCause { cause -> Effect.success(if (cause.hasInterruptsOnly()) "recovered" else "wrong cause") }
                .bind()
            Effect.sync { "$recovered and continued" }.bind()
        }
        assertEquals("recovered and continued", runtime.runValue(program))
    }

    @Test
    fun `await never fails and returns the exit of the child`() = withRuntime { runtime ->
        val boom = IllegalStateException("boom")
        assertEquals(Exit.Success(1), runtime.runValue(Effect.success(1).fork().flatMap { it.await() }))
        assertEquals(Exit.Failure(Cause.fail("e")), runtime.runValue(Effect.fail("e").fork().flatMap { it.await() }))
        assertEquals(Exit.Failure(Cause.die(boom)), runtime.runValue(Effect.die(boom).fork().flatMap { it.await() }))
        val interrupted = runtime.runValue(Effect.never.fork().flatMap { fiber -> fiber.interruptFork().andThen(fiber.await()) })
        assertTrue(interrupted.isInterruption())
    }

    @Test
    fun `interrupt waits until the finalizers of the child have finished`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val finalized = AtomicBoolean(false)
        val program = effect<Pair<Exit<Nothing, Nothing>, Boolean>, Nothing> {
            val fiber = inside.reach().andThen(Effect.never)
                .ensuring(Effect.sleep(30.milliseconds).andThen(Effect.sync { finalized.set(true) }))
                .fork()
                .bind()
            inside.awaitBlocked().bind()
            val exit = fiber.interrupt().bind()
            exit to Effect.sync { finalized.get() }.bind()
        }
        val (exit, finalizedWhenInterruptReturned) = runtime.runValue(program)
        assertTrue(exit.isInterruption())
        assertTrue(finalizedWhenInterruptReturned)
    }

    @Test
    fun `interrupt returns the exit and is idempotent`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val finalizations = AtomicInteger()
        val program = effect<List<Exit<Nothing, Nothing>>, Nothing> {
            val fiber = inside.reach().andThen(Effect.never).ensuring(Effect.sync { finalizations.incrementAndGet() }).fork().bind()
            inside.awaitReached().bind()
            listOf(fiber.interrupt().bind(), fiber.interrupt().bind(), fiber.await().bind())
        }
        val exits = runtime.runValue(program)
        assertTrue(exits.first().isInterruption())
        assertEquals(1, exits.toSet().size)
        assertEquals(1, finalizations.get())
    }

    @Test
    fun `interrupting a fiber that already succeeded returns its success`() = withRuntime { runtime ->
        val program = effect<Exit<Int, Nothing>, Nothing> {
            val fiber = Effect.success(7).fork().bind()
            fiber.await().bind()
            fiber.interrupt().bind()
        }
        assertEquals(Exit.Success(7), runtime.runValue(program))
    }

    @Test
    fun `interruptFork returns before the finalizers of the child have finished`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val finalizing = Checkpoint()
        val release = Gate()
        val program = effect<Pair<FiberStatus<Nothing, Nothing>, Exit<Nothing, Nothing>>, Nothing> {
            val fiber = inside.reach().andThen(Effect.never).ensuring(finalizing.reach().andThen(release.pass())).fork().bind()
            inside.awaitReached().bind()
            fiber.interruptFork().bind()
            finalizing.awaitReached().bind()
            val status = fiber.status().bind()
            release.open().bind()
            status to fiber.await().bind()
        }
        val (statusWhileFinalizing, exit) = runtime.runValue(program)
        assertEquals(FiberStatus.Running, statusWhileFinalizing)
        assertTrue(exit.isInterruption())
    }

    @Test
    fun `status is running until the fiber ends and then holds its exit`() = withRuntime { runtime ->
        val release = Gate()
        val program = effect<Pair<FiberStatus<String, Nothing>, FiberStatus<String, Nothing>>, Nothing> {
            val fiber = release.pass().map { "done" }.fork().bind()
            val before = fiber.status().bind()
            release.open().bind()
            fiber.await().bind()
            before to fiber.status().bind()
        }
        val (before, after) = runtime.runValue(program)
        assertEquals(FiberStatus.Running, before)
        assertEquals(FiberStatus.Done(Exit.Success("done")), after)
    }

    @Test
    fun `joinAll returns the values in the order of the fibers`() = withRuntime { runtime ->
        val program = Effect.forEach(listOf(3, 1, 2)) { n -> Effect.sleep(n.milliseconds).map { n * 10 }.fork() }
            .flatMap { fibers -> Fiber.joinAll(fibers) }
        assertEquals(listOf(30, 10, 20), runtime.runValue(program))
    }

    @Test
    fun `joinAll fails with the failure of a failing fiber`() = withRuntime { runtime ->
        val program = Effect.forEach(listOf(1, 2, 3)) { n -> (if (n == 2) Effect.fail("two failed") else Effect.success(n)).fork() }
            .flatMap { fibers -> Fiber.joinAll(fibers) }
        assertEquals(Cause.fail("two failed"), runtime.runExit(program).cause())
    }

    @Test
    fun `awaitAll returns every exit in order`() = withRuntime { runtime ->
        val boom = IllegalStateException("boom")
        val fibers: List<Effect<Int, String>> = listOf(Effect.success(1), Effect.fail("two"), Effect.die(boom))
        val program = Effect.forEach(fibers) { it.fork() }.flatMap { Fiber.awaitAll(it) }
        assertEquals(
            listOf(Exit.Success(1), Exit.Failure(Cause.fail("two")), Exit.Failure(Cause.die(boom))),
            runtime.runValue(program),
        )
    }

    @Test
    fun `interruptAll interrupts every fiber and waits for their finalizers`() = withRuntime { runtime ->
        val allInside = java.util.concurrent.CountDownLatch(3)
        val finalized = AtomicInteger()
        val program = effect<Pair<Int, List<Exit<Nothing, Nothing>>>, Nothing> {
            val fibers = Effect.forEach(1..3) {
                Effect.sync { allInside.countDown() }.andThen(Effect.never)
                    .ensuring(Effect.sleep(10.milliseconds).andThen(Effect.sync { finalized.incrementAndGet() }))
                    .fork()
            }.bind()
            Effect.sync { check(allInside.await(10, TimeUnit.SECONDS)) }.bind()
            Fiber.interruptAll(fibers).bind()
            Effect.sync { finalized.get() }.bind() to Fiber.awaitAll(fibers).bind()
        }
        val (finalizedWhenReturned, exits) = runtime.runValue(program)
        assertEquals(3, finalizedWhenReturned)
        assertTrue(exits.all { it.isInterruption() })
    }

    @Test
    fun `a daemon fiber outlives the fiber that forked it`() = withRuntime { runtime ->
        val proceed = Gate()
        val finished = Checkpoint()
        runtime.runValue(proceed.pass().andThen(finished.reach()).forkDaemon().asUnit())
        proceed.openNow()
        finished.awaitReachedNow()
    }

    @Test
    fun `closing the runtime interrupts a daemon fiber and waits for its finalizer`() {
        val runtime = EffectRuntime.create()
        val inside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        val daemon = inside.reach().andThen(Effect.never)
            .onInterrupt(Effect.sleep(20.milliseconds).andThen(Effect.sync { log.add("daemon interrupted") }))
        runtime.runValue(daemon.forkDaemon().andThen(inside.awaitBlocked()))
        assertEquals(emptyList(), log.toList())
        runtime.close()
        assertEquals(listOf("daemon interrupted"), log.toList())
    }

    @Test
    fun `closing the runtime interrupts a fiber started with runFork`() {
        val runtime = EffectRuntime.create()
        val inside = Checkpoint()
        val log = CopyOnWriteArrayList<String>()
        runtime.runFork(inside.reach().andThen(Effect.never).onInterrupt(Effect.sync { log.add("interrupted") }))
        inside.awaitBlockedNow()
        runtime.close()
        assertEquals(listOf("interrupted"), log.toList())
    }

    @Test
    fun `a child is interrupted and awaited when its parent succeeds`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val inside = Checkpoint()
        val child = inside.reach().andThen(Effect.never)
            .onInterrupt(Effect.sleep(20.milliseconds).andThen(Effect.sync { log.add("child interrupted") }))
        val exit = runtime.runExit(child.fork().andThen(inside.awaitBlocked()).andThen(Effect.sync { log.add("parent done"); 1 }))
        assertEquals(Exit.Success(1), exit)
        assertEquals(listOf("parent done", "child interrupted"), log.toList())
    }

    @Test
    fun `a child is interrupted and awaited when its parent fails`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val inside = Checkpoint()
        val child = inside.reach().andThen(Effect.never)
            .onInterrupt(Effect.sleep(20.milliseconds).andThen(Effect.sync { log.add("child interrupted") }))
        val exit = runtime.runExit(child.fork().andThen(inside.awaitBlocked()).andThen(Effect.fail("parent failed")))
        assertEquals(Cause.fail("parent failed"), exit.cause())
        assertEquals(listOf("child interrupted"), log.toList())
    }

    @Test
    fun `a child is interrupted and awaited when its parent is interrupted`() = withRuntime { runtime ->
        val log = CopyOnWriteArrayList<String>()
        val childInside = Checkpoint()
        val parentInside = Checkpoint()
        val child = childInside.reach().andThen(Effect.never)
            .onInterrupt(Effect.sleep(20.milliseconds).andThen(Effect.sync { log.add("child interrupted") }))
        val parent = child.fork().andThen(childInside.awaitBlocked()).andThen(parentInside.reach()).andThen(Effect.never)
        val program = effect<Pair<Exit<Nothing, Nothing>, List<String>>, Nothing> {
            val fiber = parent.fork().bind()
            parentInside.awaitBlocked().bind()
            val exit = fiber.interrupt().bind()
            exit to Effect.sync { log.toList() }.bind()
        }
        val (exit, logWhenInterruptReturned) = runtime.runValue(program)
        assertTrue(exit.isInterruption())
        assertEquals(listOf("child interrupted"), logWhenInterruptReturned)
    }

    @Test
    fun `the failure of an unjoined child does not change the exit of its parent`() = withRuntime { runtime ->
        val program = Effect.fail("child failed").fork().flatMap { it.await() }.map { "parent succeeded" }
        assertEquals("parent succeeded", runtime.runValue(program))
    }

    @Test
    fun `a fiber forked inside an uninterruptible region starts interruptible`() = withRuntime { runtime ->
        val inside = Checkpoint()
        val program = effect<Exit<Nothing, Nothing>, Nothing> {
            val fiber = inside.reach().andThen(Effect.never).fork().uninterruptible().bind()
            inside.awaitBlocked().bind()
            fiber.interrupt().bind()
        }
        assertTrue(runtime.runValue(program).isInterruption())
    }

    @Test
    fun `a forked child inherits FiberRef values and its own changes stay local`() = withRuntime { runtime ->
        val program = effect<Triple<String, String, String>, Nothing> {
            val ref = FiberRef.make("initial").bind()
            ref.set("parent").bind()
            val child = ref.get().flatMap { seen -> ref.set("child").andThen(ref.get()).map { seen to it } }.fork().bind()
            val (seenByChild, childAfterSet) = child.join().bind()
            Triple(seenByChild, childAfterSet, ref.get().bind())
        }
        assertEquals(Triple("parent", "child", "parent"), runtime.runValue(program))
    }

    @Test
    fun `locally sets a value for the inner effect and its forks and restores it afterwards`() = withRuntime { runtime ->
        val program = effect<List<String>, Nothing> {
            val ref = FiberRef.make("outer").bind()
            val inner = ref.locally("inner", ref.get()).bind()
            val forked = ref.locally("inner", ref.get().fork().flatMap { it.join() }).bind()
            val afterFailure = ref.locally("inner", Effect.fail("failed")).result().andThen(ref.get()).bind()
            listOf(inner, forked, afterFailure, ref.get().bind())
        }
        assertEquals(listOf("inner", "inner", "outer", "outer"), runtime.runValue(program))
    }

    @Test
    fun `a fiber whose child ends just before it does still publishes its exit`() {
        val runtime = EffectRuntime.create()
        val middle = Effect.unit.fork().flatMap { child -> child.await() }.map { "middle done" }
        repeat(3_000) { iteration ->
            val program = middle.forkDaemon().flatMap { fiber -> fiber.await().timeout(10.seconds) { "middle fiber never published its exit" } }
            assertEquals(Exit.Success(Exit.Success("middle done")), runtime.runExit(program), "iteration $iteration")
        }
        runtime.close()
    }

    @Test
    fun `closing the runtime while its fibers are ending never throws`() {
        repeat(3_000) { iteration ->
            val runtime = EffectRuntime.create()
            runtime.runFork(Effect.unit)
            val closed = runCatching { runtime.close() }
            assertTrue(closed.isSuccess, "iteration $iteration: close threw ${closed.exceptionOrNull()}")
        }
    }

    @Test
    fun `interrupting children at random points never loses a release and never hangs`() = withRuntime { runtime ->
        val random = Random.seeded(20261125L)
        repeat(1_000) { iteration ->
            val acquired = AtomicInteger()
            val released = AtomicInteger()
            val pause = random.nextBetween(0, 3)
            val delay = random.nextBetween(0, 3_000)
            val resource = Effect.acquireUseRelease(
                Effect.sync { acquired.incrementAndGet() },
                { Effect.sleep(pause.milliseconds).andThen(Effect.never) },
                { _ -> Effect.sync { released.incrementAndGet() } },
            )
            val program = effect<Exit<Nothing, Nothing>, Nothing> {
                val fiber = resource.fork().bind()
                Effect.sync { spin(delay) }.bind()
                fiber.interrupt().bind()
            }
            val exit = runtime.runValue(program)
            assertTrue(exit.isInterruption(), "iteration $iteration ended with $exit")
            assertEquals(acquired.get(), released.get(), "iteration $iteration lost a release")
            assertFalse(Thread.currentThread().isInterrupted, "iteration $iteration left the caller interrupted")
        }
    }

    @Test
    fun `a child forked by a fiber that is being interrupted is still awaited`() = withRuntime { runtime ->
        val random = Random.seeded(7L)
        repeat(300) { iteration ->
            val started = AtomicInteger()
            val finished = AtomicInteger()
            val grandchild = Effect.acquireUseRelease(
                Effect.sync { started.incrementAndGet() },
                { Effect.never },
                { _ -> Effect.sync { finished.incrementAndGet() } },
            )
            val parent = Effect.forEach(1..3) { grandchild.fork() }.andThen(Effect.never)
            val delay = random.nextBetween(0, 5_000)
            val program = parent.fork().flatMap { fiber -> Effect.sync { spin(delay) }.andThen(fiber.interrupt()) }
            assertIs<Exit.Failure<Nothing>>(runtime.runValue(program))
            assertEquals(started.get(), finished.get(), "iteration $iteration")
        }
    }
}
