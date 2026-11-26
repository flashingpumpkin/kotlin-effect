package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.Fiber
import io.effectivelabs.effect.FiberRef
import io.effectivelabs.effect.FiberStatus
import io.effectivelabs.effect.Restore
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.awaitAllChildren
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.ensuring
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.onInterrupt
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.test.expectSuccess
import io.effectivelabs.effect.timed
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class FibersDocs {
    sealed interface MailError {
        data class Bounced(val to: String) : MailError
    }

    private val runtime = EffectRuntime.create()

    @Test
    fun `fork starts a fiber and join waits for it`() {
        val program = effect {
            val sending = Effect.sync { "sent to ada@example.com" }.fork().bind()
            sending.join().bind()
        }

        assertEquals(Success("sent to ada@example.com"), runtime.runSync(program))
    }

    @Test
    fun `join fails the way the fiber failed`() {
        val bounce: Effect<String, MailError> = Effect.fail(MailError.Bounced("ada@example.com"))

        val joined = effect { bounce.fork().bind().join().bind() }
        val awaited = effect { bounce.fork().bind().await().bind() }

        assertEquals(Failure(MailError.Bounced("ada@example.com")), runtime.runSync(joined))
        assertEquals(Success(Exit.fail(MailError.Bounced("ada@example.com"))), runtime.runSync(awaited))
    }

    @Test
    fun `a fiber has an id`() {
        val program = effect {
            val fiber = Effect.fiberId.fork().bind()
            fiber.join().bind() == fiber.id
        }

        assertEquals(Success(true), runtime.runSync(program))
    }

    @Test
    fun `status reports whether a fiber is running`() {
        val program = effect {
            val fiber = Effect.never.fork().bind()
            val before = fiber.status().bind()
            fiber.interrupt().bind()
            before to fiber.status().bind()
        }

        val (before, after) = expectSuccess(runtime.runSync(program))
        assertEquals(FiberStatus.Running, before)
        assertTrue(assertIs<Exit.Failure<Nothing>>(assertIs<FiberStatus.Done<Nothing, Nothing>>(after).exit).cause.hasInterrupts())
    }

    @Test
    fun `interrupt waits for the finalizers and interruptFork does not`() {
        val testRuntime = TestRuntime.create()
        val program = effect {
            val started = Deferred.make<Unit, Nothing>().bind()
            val fiber = started.succeed(Unit).andThen(Effect.never).ensuring(Effect.sleep(5.seconds)).fork().bind()
            started.await().bind()
            val (requested, _) = fiber.interruptFork().timed().bind()
            val (waited, _) = fiber.interrupt().timed().bind()
            requested to waited
        }

        assertEquals(Success(Duration.ZERO to 5.seconds), testRuntime.runSync(program))
    }

    @Test
    fun `operators over several fibers`() {
        val program = effect {
            val sending = listOf("ada", "alan").map { Effect.success("sent to $it").fork().bind() }
            val waiting = listOf(Effect.never.fork().bind(), Effect.never.fork().bind())
            Fiber.interruptAll(waiting).bind()
            Fiber.awaitAll(waiting).bind().all { it is Exit.Failure } to Fiber.joinAll(sending).bind()
        }

        assertEquals(Success(true to listOf("sent to ada", "sent to alan")), runtime.runSync(program))
    }

    @Test
    fun `a child is interrupted when its parent ends`() {
        val log = CopyOnWriteArrayList<String>()
        val parent = effect {
            val started = Deferred.make<Unit, Nothing>().bind()
            started.succeed(Unit).andThen(Effect.never).onInterrupt(Effect.sync { log.add("child interrupted") }).fork().bind()
            started.await().bind()
            log.add("parent done")
        }

        runtime.runSync(parent)

        assertEquals(listOf("parent done", "child interrupted"), log.toList())
    }

    @Test
    fun `awaitAllChildren waits for the children instead`() {
        val testRuntime = TestRuntime.create()
        val sent = CopyOnWriteArrayList<String>()
        val sendAll = Effect.forEach(listOf("ada", "alan")) { to ->
            Effect.sleep(1.seconds).andThen(Effect.sync { sent.add(to) }).fork()
        }

        testRuntime.runSync(sendAll)
        assertEquals(emptyList(), sent.toList())

        testRuntime.runSync(sendAll.awaitAllChildren())
        assertEquals(listOf("ada", "alan"), sent.sorted())
    }

    @Test
    fun `forkDaemon outlives its parent`() {
        val gate = expectSuccess(runtime.runSync(Deferred.make<Unit, Nothing>()))

        val daemon = expectSuccess(runtime.runSync(gate.await().map { "digest sent" }.forkDaemon()))

        assertEquals(Success(FiberStatus.Running), runtime.runSync(daemon.status()))
        runtime.runSync(gate.succeed(Unit))
        assertEquals(Success("digest sent"), runtime.runSync(daemon.join()))
    }

    @Test
    fun `Effect interrupt interrupts the current fiber`() {
        val log = CopyOnWriteArrayList<String>()
        val program = Effect.interrupt.onInterrupt(Effect.sync { log.add("cleaned up") })

        val exit = runtime.runExit(program)

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.hasInterrupts())
        assertEquals(listOf("cleaned up"), log.toList())
    }

    @Test
    fun `onInterrupt runs only on interruption`() {
        val log = CopyOnWriteArrayList<String>()
        val program = effect {
            val started = Deferred.make<Unit, Nothing>().bind()
            val sent = Effect.sync { log.add("sent") }.onInterrupt(Effect.sync { log.add("never") })
            sent.bind()
            val waiting = started.succeed(Unit).andThen(Effect.never).onInterrupt(Effect.sync { log.add("stopped waiting") })
            val fiber = waiting.fork().bind()
            started.await().bind()
            fiber.interrupt().bind()
        }

        runtime.runSync(program)

        assertEquals(listOf("sent", "stopped waiting"), log.toList())
    }

    @Test
    fun `uninterruptible finishes the region first`() {
        val testRuntime = TestRuntime.create()
        val log = CopyOnWriteArrayList<String>()
        val program = effect {
            val started = Deferred.make<Unit, Nothing>().bind()
            val charge = started.succeed(Unit).andThen(Effect.sleep(1.seconds)).andThen(Effect.sync { log.add("charged") })
            val fiber = charge.uninterruptible().andThen(Effect.sync { log.add("receipt sent") }).fork().bind()
            started.await().bind()
            fiber.interrupt().bind()
        }

        val exit = expectSuccess(testRuntime.runSync(program))

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.hasInterrupts())
        assertEquals(listOf("charged"), log.toList())
        assertEquals(1.seconds, testRuntime.clock.elapsed())
    }

    @Test
    fun `interruptible opens a hole in an uninterruptible region`() {
        val program = effect {
            val started = Deferred.make<Unit, Nothing>().bind()
            val waiting = started.succeed(Unit).andThen(Effect.never.interruptible())
            val fiber = waiting.uninterruptible().fork().bind()
            started.await().bind()
            fiber.interrupt().bind()
        }

        val exit = expectSuccess(runtime.runSync(program))

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.hasInterrupts())
    }

    @Test
    fun `uninterruptibleMask protects acquire and release`() {
        val reserved = CopyOnWriteArrayList<String>()
        val program = effect {
            val started = Deferred.make<Unit, Nothing>().bind()
            val hold = Effect.uninterruptibleMask { restore: Restore ->
                Effect.sync { reserved.add("kettle") }
                    .andThen(restore(started.succeed(Unit).andThen(Effect.never)))
                    .onInterrupt(Effect.sync { reserved.remove("kettle") })
            }
            val fiber = hold.fork().bind()
            started.await().bind()
            fiber.interrupt().bind()
        }

        runtime.runSync(program)

        assertEquals(emptyList(), reserved.toList())
    }

    @Test
    fun `interruptibleMask restores the interruptibility of the caller`() {
        val testRuntime = TestRuntime.create()
        val log = CopyOnWriteArrayList<String>()
        val program = effect {
            val started = Deferred.make<Unit, Nothing>().bind()
            val flush = Effect.interruptibleMask { restore ->
                val write = started.succeed(Unit).andThen(Effect.sleep(1.seconds)).andThen(Effect.sync { log.add("flushed") })
                restore(write).andThen(Effect.never)
            }
            val fiber = flush.uninterruptible().fork().bind()
            started.await().bind()
            fiber.interrupt().bind()
        }

        testRuntime.runSync(program)

        assertEquals(listOf("flushed"), log.toList())
        assertEquals(1.seconds, testRuntime.clock.elapsed())
    }

    @Test
    fun `a fiber ref holds a value per fiber`() {
        val program = effect {
            val requestId = FiberRef.make("none").bind()
            requestId.set("req-1").bind()
            val inChild = requestId.get().fork().bind().join().bind()
            requestId.set("req-2").fork().bind().join().bind()
            val inside = requestId.locally("req-3", requestId.get()).bind()
            listOf(inChild, inside, requestId.get().bind())
        }

        assertEquals(Success(listOf("req-1", "req-3", "req-1")), runtime.runSync(program))
    }

    @Test
    fun `a fiber is a thread`() {
        val program = effect {
            val caller = Thread.currentThread()
            val child = Effect.sync { Thread.currentThread() }.fork().bind().join().bind()
            child.isVirtual && child != caller
        }

        assertEquals(Success(true), runtime.runSync(program))
    }

    @Test
    fun `blocking code that honours Thread interrupt can be interrupted`() {
        val orders = LinkedBlockingQueue<String>()
        val program = effect {
            val fiber = Effect.sync { orders.take() }.fork().bind()
            fiber.interrupt().bind()
        }

        val exit = expectSuccess(runtime.runSync(program))

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.hasInterrupts())
    }
}
