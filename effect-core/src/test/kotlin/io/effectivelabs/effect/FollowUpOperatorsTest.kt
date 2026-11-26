package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class FollowUpOperatorsTest {
    private data object Declined

    private data class Tier(val upTo: Int, val price: Int)

    private val log = CopyOnWriteArrayList<String>()
    private val runtime = EffectRuntime.create()

    private fun <A> run(effect: Effect<A, Nothing>): A = (runtime.runSync(effect) as Success).value

    private fun positive(name: String, value: Int): Result<Int, String> = if (value > 0) Success(value) else Failure("$name must be positive")

    private fun tier(upTo: Int, price: Int): Result<Tier, NonEmptyList<Issue<String>>> =
        validateAll(positive("upTo", upTo).at("upTo"), positive("price", price).at("price"), ::Tier)

    @Test
    fun `at places an error on a path and leaves a success alone`() {
        assertEquals(Failure(NonEmptyList.of(Issue(listOf("price"), "price must be positive"))), positive("price", 0).at("price"))
        assertEquals(Success(5), positive("price", 5).at("price"))
    }

    @Test
    fun `validateAll joins the issues of every part in order`() {
        assertEquals(Success(Tier(10, 2)), tier(10, 2))
        assertEquals(
            Failure(NonEmptyList.of(Issue(listOf("upTo"), "upTo must be positive"), Issue(listOf("price"), "price must be positive"))),
            tier(0, 0),
        )
    }

    @Test
    fun `within puts the outer path in front and items are located by index`() {
        val tiers = listOf(10 to 2, 0 to 3, 30 to -1)

        val plan = validateAll(tiers.withIndex()) { (index, raw) -> tier(raw.first, raw.second).within("tiers", "$index") }

        val issues = (plan as Failure).reason
        assertEquals(listOf("tiers.1.upTo", "tiers.2.price"), issues.map { it.location })
        assertEquals(listOf("upTo must be positive", "price must be positive"), issues.map { it.error })
    }

    @Test
    fun `updateIf changes the value only when the condition holds`() {
        val changed = run(effect { Ref.make(10).bind().let { ref -> ref.updateIf({ it >= 10 }) { it - 10 }.bind() to ref.get().bind() } })
        val refused = run(effect { Ref.make(5).bind().let { ref -> ref.updateIf({ it >= 10 }) { it - 10 }.bind() to ref.get().bind() } })

        assertEquals(true to 0, changed)
        assertEquals(false to 5, refused)
    }

    @Test
    fun `tryTake takes a free permit and never waits for a missing one`() {
        val taken = run(
            effect {
                val semaphore = Semaphore.make(1).bind()
                listOf(semaphore.tryTake().bind(), semaphore.tryTake().bind(), semaphore.available().bind() == 0)
            },
        )

        assertEquals(listOf(true, false, true), taken)
    }

    @Test
    fun `withPermitsOrElse runs the effect with a permit or the alternative without one`() {
        val outcomes = run(
            effect {
                val semaphore = Semaphore.make(1).bind()
                val first = semaphore.withPermitsOrElse(1, semaphore.available().map { "ran with $it free" }, Effect.success("busy")).bind()
                semaphore.take().bind()
                val second = semaphore.withPermitsOrElse(1, Effect.success("ran"), Effect.success("busy")).bind()
                listOf(first, second, "free now: ${semaphore.available().bind()}")
            },
        )

        assertEquals(listOf("ran with 0 free", "busy", "free now: 0"), outcomes)
    }

    @Test
    fun `withPermitsOrElse returns the permit when the effect fails`() {
        val free = run(
            effect {
                val semaphore = Semaphore.make(2).bind()
                semaphore.withPermitsOrElse(2, Effect.fail(Declined), Effect.fail(Declined)).result().bind()
                semaphore.available().bind()
            },
        )

        assertEquals(2, free)
    }

    @Test
    fun `acquireCloseable closes the resource when the scope ends, also after a failure`() {
        fun resource(name: String) = AutoCloseable { log += "closed $name" }

        runtime.runSync(Effect.scoped<Unit, Nothing> { Effect.acquireCloseable(Effect.sync { resource("first") }).bind() })
        runtime.runSync(
            Effect.scoped<Unit, Declined> {
                Effect.acquireCloseable(Effect.sync { resource("second") }).bind()
                raise(Declined)
            },
        )

        assertEquals(listOf("closed first", "closed second"), log)
    }

    @Test
    fun `interruptibleMask makes an effect interruptible inside an uninterruptible region`() {
        val exit = run(
            effect {
                val started = Deferred.make<Unit, Nothing>().bind()
                val fiber = Effect.interruptibleMask { started.succeed(Unit).andThen(Effect.never) }.uninterruptible().fork().bind()
                started.await().bind()
                fiber.interrupt().bind()
            },
        )

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.hasInterrupts())
    }

    @Test
    fun `restore inside interruptibleMask keeps the caller's protection`() {
        val exit = run(
            effect {
                val started = Deferred.make<Unit, Nothing>().bind()
                val gate = Deferred.make<String, Nothing>().bind()
                val protectedPart = started.succeed(Unit).andThen(gate.await()).tap { value -> Effect.sync { log += "finished with $value" } }
                val fiber = Effect.interruptibleMask { restore -> restore(protectedPart) }.uninterruptible().fork().bind()
                started.await().bind()
                fiber.interruptFork().bind()
                gate.succeed("the value").bind()
                fiber.await().bind()
            },
        )

        assertEquals(listOf("finished with the value"), log)
        assertIs<Exit<String, Nothing>>(exit)
    }

    @Test
    fun `awaitAllChildren waits for the fibers the effect forked`() {
        val forking = effect<String, Nothing> {
            Effect.sleep(5.seconds).andThen(Effect.sync { log += "child finished" }).fork().bind()
            "parent returned"
        }

        val result = runWith(FakeClock(), forking.awaitAllChildren().tap { Effect.sync { log += it } })

        assertEquals(Success("parent returned"), result)
        assertEquals(listOf("child finished", "parent returned"), log)
    }

    @Test
    fun `awaitAllChildren does not wait for fibers forked before it`() {
        val earlier = effect<String, Nothing> {
            val never = Effect.never.fork().bind()
            val value = Effect.success("done").awaitAllChildren().bind()
            never.interrupt().bind()
            value
        }

        assertEquals(Success("done"), runtime.runSync(earlier))
    }
}
