package io.effectivelabs.effect.test

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.durable.DeadMessage
import io.effectivelabs.effect.durable.DurableQueue
import io.effectivelabs.effect.durable.InMemoryQueueStore
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DurableQueueTest {
    private data object Declined

    private val store = InMemoryQueueStore()
    private val runtime = TestRuntime.create()
    private val clock = runtime.clock
    private val handled = CopyOnWriteArrayList<String>()
    private val settings = DurableQueue.Settings(lease = 30.seconds, maxAttempts = 3, backoff = { attempts -> 10.seconds * attempts })
    private val queue = DurableQueue("emails", store, encode = { it: String -> it.reversed() }, decode = { it.reversed() }, settings)

    private fun <A> run(effect: Effect<A, Nothing>): A = (runtime.runSync(effect) as Success).value

    private val recording = { email: String -> Effect.sync { handled += email } }

    @Test
    fun `an offered message is handled once and removed`() {
        run(queue.offer("welcome"))

        assertEquals(1, run(queue.process(recording)))
        assertEquals(0, run(queue.process(recording)))
        assertEquals(listOf("welcome"), handled)
        assertEquals(0, run(queue.size()))
    }

    @Test
    fun `messages are handled in the order they were offered`() {
        listOf("first", "second", "third").forEach { run(queue.offer(it)) }

        run(queue.process(recording))

        assertEquals(listOf("first", "second", "third"), handled)
    }

    @Test
    fun `an offer with an id that was used before adds nothing`() {
        assertEquals(true, run(queue.offer("welcome", id = "welcome-42")))
        assertEquals(false, run(queue.offer("welcome again", id = "welcome-42")))

        run(queue.process(recording))

        assertEquals(listOf("welcome"), handled)
    }

    @Test
    fun `offers without an id are distinct messages`() {
        run(queue.offer("same"))
        run(queue.offer("same"))

        assertEquals(2, run(queue.size()))
    }

    @Test
    fun `a delayed message is not handled before its time`() {
        run(queue.offer("later", delay = 5.minutes))

        assertEquals(0, run(queue.process(recording)))
        clock.adjust(5.minutes)
        assertEquals(1, run(queue.process(recording)))
        assertEquals(listOf("later"), handled)
    }

    @Test
    fun `a failed message comes back after the backoff and is buried after the last attempt`() {
        var attempts = 0
        val failing = { _: String ->
            attempts++
            Effect.fail(Declined)
        }
        run(queue.offer("bounces", id = "m1"))

        assertEquals(1, run(queue.process(failing)))
        assertEquals(0, run(queue.process(failing)))
        clock.adjust(10.seconds)
        assertEquals(1, run(queue.process(failing)))
        clock.adjust(19.seconds)
        assertEquals(0, run(queue.process(failing)))
        clock.adjust(1.seconds)
        assertEquals(1, run(queue.process(failing)))

        assertEquals(3, attempts)
        assertEquals(0, run(queue.size()))
        assertEquals(listOf(DeadMessage("m1", "secnuob", 3, "Declined")), run(queue.dead()))
    }

    @Test
    fun `a message that fails and then succeeds is removed`() {
        var attempts = 0
        val flaky = { email: String -> if (++attempts == 1) Effect.fail(Declined) else recording(email) }
        run(queue.offer("flaky"))

        run(queue.process(flaky))
        clock.adjust(10.seconds)
        run(queue.process(flaky))

        assertEquals(listOf("flaky"), handled)
        assertEquals(0, run(queue.size()))
        assertEquals(emptyList(), run(queue.dead()))
    }

    @Test
    fun `a handler that dies and a payload that cannot be decoded count as failed attempts`() {
        val broken = DurableQueue<String>("broken", store, encode = { it }, decode = { error("unreadable $it") }, settings.copy(maxAttempts = 1))
        run(broken.offer("x", id = "bad"))
        run(queue.offer("y", id = "dies"))

        run(broken.process(recording))
        run(queue.process { _ -> Effect.die(IllegalStateException("bug")) })

        assertTrue(run(broken.dead()).single().failure.contains("unreadable x"))
        assertEquals(1, run(queue.size()))
        assertEquals(emptyList(), handled)
    }

    @Test
    fun `a handler that runs past the lease is cut off and the message returns`() {
        run(queue.offer("slow", id = "slow"))

        assertEquals(1, run(queue.process { _ -> Effect.never }))
        clock.adjust(10.seconds)
        assertEquals(1, run(queue.process(recording)))

        assertEquals(listOf("slow"), handled)
    }

    @Test
    fun `a message under lease is not given to a second worker`() {
        run(queue.offer("only once"))
        val both = effect<List<Int>, Nothing> {
            val started = Deferred.make<Unit, Nothing>().bind()
            val gate = Deferred.make<Unit, Nothing>().bind()
            val first = queue.process { email -> started.succeed(Unit).andThen(gate.await()).andThen(recording(email)) }.fork().bind()
            started.await().bind()
            val second = queue.process(recording).bind()
            gate.succeed(Unit).bind()
            listOf(first.join().bind(), second)
        }

        assertEquals(listOf(1, 0), run(both))
        assertEquals(listOf("only once"), handled)
    }

    @Test
    fun `run keeps handling and sleeps for the poll interval when the queue is empty`() {
        run(queue.offer("a"))
        run(queue.offer("b"))
        val worker = effect<Unit, Nothing> {
            val done = Deferred.make<Unit, Nothing>().bind()
            val fiber = queue.run { email -> recording(email).andThen(if (email == "b") done.succeed(Unit) else Effect.unit) }.fork().bind()
            done.await().bind()
            fiber.interrupt().bind()
        }

        run(worker)

        assertEquals(listOf("a", "b"), handled)
    }
}
