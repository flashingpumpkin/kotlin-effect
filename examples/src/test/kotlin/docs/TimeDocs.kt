package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.Schedule
import io.effectivelabs.effect.and
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.eventually
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.onInterrupt
import io.effectivelabs.effect.or
import io.effectivelabs.effect.passthrough
import io.effectivelabs.effect.repeat
import io.effectivelabs.effect.repeatOrElse
import io.effectivelabs.effect.repeatUntil
import io.effectivelabs.effect.repeatWhile
import io.effectivelabs.effect.replicate
import io.effectivelabs.effect.retry
import io.effectivelabs.effect.retryOrElse
import io.effectivelabs.effect.retryUntil
import io.effectivelabs.effect.retryWhile
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.timed
import io.effectivelabs.effect.timeout
import io.effectivelabs.effect.timeoutOrElse
import io.effectivelabs.effect.untilInput
import io.effectivelabs.effect.whileInput
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class TimeDocs {
    sealed interface PaymentError {
        data object Unavailable : PaymentError
        data object Declined : PaymentError
        data object TimedOut : PaymentError
    }

    private val runtime = TestRuntime.create()

    private fun startTimes(schedule: Schedule<Any?, *>, runTakes: Duration = Duration.ZERO): List<Duration> {
        val testRuntime = TestRuntime.create()
        val starts = CopyOnWriteArrayList<Duration>()
        val run = Effect.sync { starts.add(testRuntime.clock.elapsed()) }.andThen(Effect.sleep(runTakes))
        testRuntime.runSync(run.repeat(schedule))
        return starts.toList()
    }

    @Test
    fun `sleep and delay wait on the runtime clock`() {
        val reminder = Effect.sync { "reminder sent" }.delay(30.minutes)

        runtime.runSync(Effect.sleep(5.seconds))
        assertEquals(Success("reminder sent"), runtime.runSync(reminder))

        assertEquals(30.minutes + 5.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `timed measures an effect`() {
        val charge = Effect.sleep(800.milliseconds).map { "ch_1" }

        assertEquals(Success(800.milliseconds to "ch_1"), runtime.runSync(charge.timed()))
    }

    @Test
    fun `timeout fails with a typed error and interrupts the effect`() {
        val log = CopyOnWriteArrayList<String>()
        val charge: Effect<String, PaymentError> = Effect.never.onInterrupt(Effect.sync { log.add("charge interrupted") })

        val result = runtime.runSync(charge.timeout(10.seconds) { PaymentError.TimedOut })

        assertEquals(Failure(PaymentError.TimedOut), result)
        assertEquals(listOf("charge interrupted"), log.toList())
        assertEquals(10.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `timeout keeps the effect on the current thread`() {
        val program = Effect.sync { Thread.currentThread() }.flatMap { outer ->
            Effect.sync { Thread.currentThread() }.timeout(10.seconds) { PaymentError.TimedOut }.map { inner -> inner == outer }
        }

        assertEquals(Success(true), runtime.runSync(program))
    }

    @Test
    fun `timeoutOrElse continues with a fallback`() {
        val live: Effect<String, PaymentError> = Effect.sleep(1.minutes).map { "live rate" }

        val rate = live.timeoutOrElse(2.seconds) { Effect.success("cached rate") }

        assertEquals(Success("cached rate"), runtime.runSync(rate))
        assertEquals(2.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `recurs three times means four runs`() {
        val attempts = AtomicInteger()
        val charge: Effect<String, PaymentError> = Effect.defer {
            attempts.incrementAndGet()
            Effect.fail(PaymentError.Unavailable)
        }

        val result = runtime.runSync(charge.retry(Schedule.recurs(3)))

        assertEquals(Failure(PaymentError.Unavailable), result)
        assertEquals(4, attempts.get())
    }

    @Test
    fun `retry stops at the first success`() {
        val attempts = AtomicInteger()
        val charge: Effect<String, PaymentError> = Effect.defer {
            if (attempts.incrementAndGet() < 3) Effect.fail(PaymentError.Unavailable) else Effect.success("ch_1")
        }

        val result = runtime.runSync(charge.retry(Schedule.exponential(1.seconds) and Schedule.recurs(5)))

        assertEquals(Success("ch_1"), result)
        assertEquals(3, attempts.get())
        assertEquals(3.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `a defect or an interruption is never retried`() {
        val attempts = AtomicInteger()
        val broken: Effect<String, PaymentError> = Effect.defer {
            attempts.incrementAndGet()
            Effect.die(IllegalStateException("bad card number format"))
        }
        val interrupted: Effect<String, PaymentError> = Effect.sync { attempts.incrementAndGet() }.andThen(Effect.interrupt)

        val died = runtime.runExit(broken.retry(Schedule.recurs(3)))
        val stopped = runtime.runExit(interrupted.retry(Schedule.recurs(3)))

        assertTrue(assertIs<Exit.Failure<PaymentError>>(died).cause.hasDies())
        assertTrue(assertIs<Exit.Failure<PaymentError>>(stopped).cause.hasInterrupts())
        assertEquals(2, attempts.get())
    }

    @Test
    fun `recurs once and forever`() {
        assertEquals(List(4) { Duration.ZERO }, startTimes(Schedule.recurs(3)))
        assertEquals(List(2) { Duration.ZERO }, startTimes(Schedule.once))
        assertEquals(List(5) { it.seconds }, startTimes(Schedule.forever and Schedule.spaced(1.seconds) and Schedule.recurs(4)))
    }

    @Test
    fun `spaced and fixed`() {
        val spaced = startTimes(Schedule.spaced(5.seconds) and Schedule.recurs(3), runTakes = 1.seconds)
        val fixed = startTimes(Schedule.fixed(5.seconds) and Schedule.recurs(3), runTakes = 1.seconds)

        assertEquals(listOf(0, 6, 12, 18).map { it.seconds }, spaced)
        assertEquals(listOf(0, 6, 11, 16).map { it.seconds }, fixed)
    }

    @Test
    fun `exponential fibonacci and linear`() {
        val exponential = startTimes(Schedule.exponential(1.seconds) and Schedule.recurs(4))
        val tripling = startTimes(Schedule.exponential(1.seconds, factor = 3.0) and Schedule.recurs(3))
        val fibonacci = startTimes(Schedule.fibonacci(1.seconds) and Schedule.recurs(4))
        val linear = startTimes(Schedule.linear(1.seconds) and Schedule.recurs(4))

        assertEquals(listOf(0, 1, 3, 7, 15).map { it.seconds }, exponential)
        assertEquals(listOf(0, 1, 4, 13).map { it.seconds }, tripling)
        assertEquals(listOf(0, 1, 2, 4, 7).map { it.seconds }, fibonacci)
        assertEquals(listOf(0, 1, 3, 6, 10).map { it.seconds }, linear)
    }

    @Test
    fun `fromDelays waits each delay once`() {
        val starts = startTimes(Schedule.fromDelays(listOf(1.seconds, 5.seconds, 30.seconds)))

        assertEquals(listOf(0, 1, 6, 36).map { it.seconds }, starts)
    }

    @Test
    fun `jittered varies each delay`() {
        val starts = startTimes(Schedule.spaced(10.seconds).jittered() and Schedule.recurs(3))

        val gaps = starts.zipWithNext { earlier, later -> later - earlier }
        assertEquals(3, gaps.size)
        assertTrue(gaps.all { it in 8.seconds..12.seconds })
    }

    @Test
    fun `and waits the longer delay and stops with either`() {
        val starts = startTimes(Schedule.spaced(2.seconds) and Schedule.fromDelays(listOf(1.seconds, 5.seconds)))

        assertEquals(listOf(0, 2, 7).map { it.seconds }, starts)
    }

    @Test
    fun `or waits the shorter delay and stops with both`() {
        val starts = startTimes(Schedule.fromDelays(listOf(4.seconds, 4.seconds)) or Schedule.fromDelays(listOf(1.seconds)))

        assertEquals(listOf(0, 1, 5).map { it.seconds }, starts)
    }

    @Test
    fun `andThen runs one schedule after the other`() {
        val quick = Schedule.spaced(1.seconds) and Schedule.recurs(2)
        val patient = Schedule.spaced(1.minutes) and Schedule.recurs(1)

        val starts = startTimes(quick andThen patient)

        assertEquals(listOf(0.seconds, 1.seconds, 2.seconds, 62.seconds), starts)
    }

    @Test
    fun `upTo during and elapsed stop on time`() {
        val upTo = startTimes(Schedule.spaced(1.seconds).upTo(3.seconds))
        val during = startTimes(Schedule.spaced(1.seconds) and Schedule.during(3.seconds))
        val lastElapsed = runtime.runSync(Effect.unit.repeat((Schedule.elapsed and Schedule.spaced(2.seconds).upTo(5.seconds)).map { it.first }))

        assertEquals(listOf(0, 1, 2, 3).map { it.seconds }, upTo)
        assertEquals(upTo, during)
        assertEquals(Success(6.seconds), lastElapsed)
    }

    @Test
    fun `modifyDelay addDelay and delayed change the delays`() {
        val capped = startTimes((Schedule.exponential(1.seconds) and Schedule.recurs(3)).modifyDelay { _, delay -> minOf(delay, 3.seconds) })
        val growing = startTimes(Schedule.recurs(3).addDelay { attempt -> (attempt + 1).seconds })
        val doubled = startTimes((Schedule.spaced(1.seconds) and Schedule.recurs(2)).delayed { it * 2 })

        assertEquals(listOf(0, 1, 3, 6).map { it.seconds }, capped)
        assertEquals(listOf(0, 1, 3, 6).map { it.seconds }, growing)
        assertEquals(listOf(0, 2, 4).map { it.seconds }, doubled)
    }

    @Test
    fun `resetAfter starts the schedule again`() {
        val starts = startTimes(Schedule.exponential(1.seconds).resetAfter(5.seconds) and Schedule.recurs(5))

        assertEquals(listOf(0, 1, 3, 7, 8, 10).map { it.seconds }, starts)
    }

    @Test
    fun `map and collectAllOutputs shape the output`() {
        val delays = (Schedule.exponential(1.seconds) and Schedule.recurs(3)).map { it.first }.collectAllOutputs()

        val result = runtime.runSync(Effect.unit.repeat(delays))

        assertEquals(Success(listOf(1.seconds, 2.seconds, 4.seconds)), result)
    }

    @Test
    fun `whileOutput and untilOutput stop on the output`() {
        val belowFive = startTimes(Schedule.exponential(1.seconds).whileOutput { it < 5.seconds })
        val untilFour = startTimes(Schedule.exponential(1.seconds).untilOutput { it >= 4.seconds })

        assertEquals(listOf(0, 1, 3, 7).map { it.seconds }, belowFive)
        assertEquals(listOf(0, 1, 3).map { it.seconds }, untilFour)
    }

    @Test
    fun `identity recurWhile and recurUntil look at the input`() {
        val statuses = ArrayDeque(listOf("pending", "pending", "shipped", "delivered"))
        val poll = Effect.sync { statuses.removeFirst() }

        assertEquals(Success("shipped"), runtime.runSync(poll.repeat(Schedule.recurUntil<String> { it == "shipped" })))
        assertEquals(Success("delivered"), runtime.runSync(poll.repeat(Schedule.recurWhile<String> { it != "delivered" })))
        assertEquals(Success("last"), runtime.runSync(Effect.success("last").repeat(Schedule.identity<String>() and Schedule.recurs(2)).map { it.first }))
    }

    @Test
    fun `whileInput untilInput and passthrough`() {
        val levels = ArrayDeque(listOf(5, 3, 0, 2, 4, 9))
        val level = Effect.sync { levels.removeFirst() }

        val untilEmpty = Schedule.spaced(1.seconds).untilInput<Int, Int> { it == 0 }.passthrough()
        val whileLow = Schedule.recurs(10).whileInput { count: Int -> count < 5 }

        assertEquals(Success(0), runtime.runSync(level.repeat(untilEmpty)))
        assertEquals(2.seconds, runtime.clock.elapsed())
        assertEquals(Success(2), runtime.runSync(level.repeat(whileLow)))
    }

    @Test
    fun `mapInput adapts the input`() {
        val batches = ArrayDeque(listOf(listOf("a", "b"), listOf("c"), emptyList()))
        val fetch = Effect.sync { batches.removeFirst() }

        val whileFull = Schedule.recurWhile<Int> { it > 0 }.mapInput { batch: List<String> -> batch.size }

        assertEquals(Success(0), runtime.runSync(fetch.repeat(whileFull)))
    }

    @Test
    fun `unfold carries a state`() {
        val countdown = (Schedule.unfold(30) { it - 10 } and Schedule.recurs(3)).map { it.first }

        assertEquals(Success(0), runtime.runSync(Effect.unit.repeat(countdown)))
    }

    @Test
    fun `retryWhile and retryUntil look at the error`() {
        val attempts = AtomicInteger()
        val charge: Effect<String, PaymentError> = Effect.defer {
            if (attempts.incrementAndGet() < 3) Effect.fail(PaymentError.Unavailable) else Effect.fail(PaymentError.Declined)
        }

        val whileUnavailable = runtime.runSync(charge.retryWhile { it == PaymentError.Unavailable })
        attempts.set(0)
        val untilDeclined = runtime.runSync(charge.retryUntil(Schedule.spaced(1.seconds)) { it == PaymentError.Declined })

        assertEquals(Failure(PaymentError.Declined), whileUnavailable)
        assertEquals(Failure(PaymentError.Declined), untilDeclined)
        assertEquals(2.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `retryOrElse continues when the schedule stops`() {
        val charge: Effect<String, PaymentError> = Effect.fail(PaymentError.Unavailable)

        val queued = charge.retryOrElse(Schedule.recurs(2)) { error, retries -> Effect.success("queued after $retries retries: $error") }

        assertEquals(Success("queued after 2 retries: Unavailable"), runtime.runSync(queued))
    }

    @Test
    fun `repeat succeeds with the last output of the schedule`() {
        val pings = AtomicInteger()
        val ping = Effect.sync { pings.incrementAndGet() }

        val result = runtime.runSync(ping.repeat(Schedule.spaced(2.seconds) and Schedule.recurs(4)))

        assertEquals(Success(4 to 4), result)
        assertEquals(5, pings.get())
        assertEquals(8.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `repeatWhile and repeatUntil look at the value`() {
        val stock = AtomicInteger(0)
        val restock = Effect.sync { stock.addAndGet(4) }

        assertEquals(Success(12), runtime.runSync(restock.repeatWhile { it < 10 }))
        assertEquals(Success(20), runtime.runSync(restock.repeatUntil(Schedule.spaced(1.hours)) { it >= 20 }))
        assertEquals(1.hours, runtime.clock.elapsed())
    }

    @Test
    fun `repeatOrElse recovers from a failure`() {
        val polls = AtomicInteger()
        val poll: Effect<Int, PaymentError> = Effect.defer {
            if (polls.incrementAndGet() < 3) Effect.success(polls.get()) else Effect.fail(PaymentError.Unavailable)
        }

        val schedule = Schedule.recurs(5).map { "repeated $it times" }
        val result = poll.repeatOrElse(schedule) { error -> Effect.success("stopped by $error") }

        assertEquals(Success("stopped by Unavailable"), runtime.runSync(result))
        assertEquals(3, polls.get())
    }

    @Test
    fun `eventually retries until it succeeds`() {
        val attempts = AtomicInteger()
        val charge: Effect<String, PaymentError> = Effect.defer {
            if (attempts.incrementAndGet() < 4) Effect.fail(PaymentError.Unavailable) else Effect.success("ch_1")
        }

        val settled: Effect<String, Nothing> = charge.eventually()

        assertEquals(Success("ch_1"), runtime.runSync(settled))
        assertEquals(4, attempts.get())
    }

    @Test
    fun `forever runs until the first failure`() {
        val ticks = AtomicInteger()
        val tick: Effect<Unit, PaymentError> = Effect.sleep(1.seconds).andThen(
            Effect.defer { if (ticks.incrementAndGet() < 3) Effect.unit else Effect.fail(PaymentError.Unavailable) },
        )

        assertEquals(Failure(PaymentError.Unavailable), runtime.runSync(tick.forever()))
        assertEquals(3.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `replicate runs an effect several times`() {
        val ids = AtomicInteger()

        val batch = Effect.sync { "order-${ids.incrementAndGet()}" }.replicate(3)

        assertEquals(Success(listOf("order-1", "order-2", "order-3")), runtime.runSync(batch))
    }
}
