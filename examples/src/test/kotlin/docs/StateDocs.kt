package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Cause
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.Ref
import io.effectivelabs.effect.SynchronizedRef
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.test.expectSuccess
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StateDocs {
    data class OutOfStock(val sku: String)

    data object Unreachable

    private val runtime = EffectRuntime.create()

    @Test
    fun `a ref is shared between fibers`() {
        val program: Effect<Int, Nothing> = effect {
            val sold = Ref.make(0).bind()
            Effect.forEach(1..100, Concurrency.Unbounded) { sold.update { it + 1 } }.bind()
            sold.get().bind()
        }

        assertEquals(Success(100), runtime.runSync(program))
    }

    @Test
    fun `set and the get and update variants`() {
        val program: Effect<List<Int>, Nothing> = effect {
            val stock = Ref.make(10).bind()
            stock.set(12).bind()
            val beforeDelivery = stock.getAndSet(20).bind()
            val afterSale = stock.updateAndGet { it - 1 }.bind()
            val beforeReturn = stock.getAndUpdate { it + 1 }.bind()
            listOf(beforeDelivery, afterSale, beforeReturn, stock.get().bind())
        }

        assertEquals(Success(listOf(12, 19, 19, 20)), runtime.runSync(program))
    }

    @Test
    fun `modify computes a result and a new value together`() {
        fun take(stock: Ref<Int>, quantity: Int): Effect<Boolean, Nothing> =
            stock.modify { left -> if (left >= quantity) true to left - quantity else false to left }

        val program: Effect<List<Any>, Nothing> = effect {
            val stock = Ref.make(5).bind()
            listOf(take(stock, 3).bind(), take(stock, 3).bind(), stock.get().bind())
        }

        assertEquals(Success(listOf<Any>(true, false, 2)), runtime.runSync(program))
    }

    @Test
    fun `updateIf changes the value only when the condition holds`() {
        val program: Effect<List<Any>, Nothing> = effect {
            val status = Ref.make("paid").bind()
            val shipped = status.updateIf({ it == "paid" }) { "shipped" }.bind()
            val shippedAgain = status.updateIf({ it == "paid" }) { "shipped" }.bind()
            listOf(shipped, shippedAgain, status.get().bind())
        }

        assertEquals(Success(listOf<Any>(true, false, "shipped")), runtime.runSync(program))
    }

    @Test
    fun `a synchronized ref has the methods of a ref`() {
        val program: Effect<List<Any>, Nothing> = effect {
            val basket = SynchronizedRef.make(listOf("kettle")).bind()
            basket.set(listOf("kettle", "toaster")).bind()
            val before = basket.getAndSet(listOf("toaster")).bind()
            basket.update { it + "mug" }.bind()
            val grown = basket.updateAndGet { it + "plate" }.bind()
            val beforeEmptying = basket.getAndUpdate { emptyList() }.bind()
            val count = basket.modify { items -> items.size to items + "spoon" }.bind()
            listOf(before, grown, beforeEmptying, count, basket.get().bind())
        }

        assertEquals(
            Success(
                listOf<Any>(
                    listOf("kettle", "toaster"),
                    listOf("toaster", "mug", "plate"),
                    listOf("toaster", "mug", "plate"),
                    0,
                    listOf("spoon"),
                ),
            ),
            runtime.runSync(program),
        )
    }

    @Test
    fun `effectful updates run one at a time`() {
        val nextNumber = AtomicInteger()
        val issue: Effect<Int, Nothing> = Effect.sync { nextNumber.incrementAndGet() }

        val program: Effect<List<Int>, Nothing> = effect {
            val orderNumbers = SynchronizedRef.make(emptyList<Int>()).bind()
            Effect.forEach(1..20, Concurrency.Unbounded) {
                orderNumbers.updateEffect { numbers -> issue.map { numbers + it } }
            }.bind()
            orderNumbers.get().bind()
        }

        assertEquals(Success((1..20).toList()), runtime.runSync(program))
        assertEquals(20, nextNumber.get())
    }

    @Test
    fun `a failed update leaves the value unchanged`() {
        fun reserve(sku: String, stock: Map<String, Int>): Effect<Map<String, Int>, OutOfStock> =
            Effect.defer {
                val left = stock[sku] ?: 0
                if (left > 0) Effect.success(stock + (sku to left - 1)) else Effect.fail(OutOfStock(sku))
            }

        val program: Effect<Map<String, Int>, Nothing> = effect {
            val stock = SynchronizedRef.make(mapOf("kettle" to 1)).bind()
            stock.updateEffect { reserve("toaster", it) }.result().bind()
            stock.get().bind()
        }

        assertEquals(Success(mapOf("kettle" to 1)), runtime.runSync(program))
    }

    @Test
    fun `the effectful variants return the old or the new value`() {
        val fetchRate: Effect<Int, Unreachable> = Effect.success(118)

        val program: Effect<List<Any>, Unreachable> = effect {
            val rate = SynchronizedRef.make(115).bind()
            val updated = rate.updateAndGetEffect { fetchRate }.bind()
            val previous = rate.getAndUpdateEffect { current -> Effect.success(current + 2) }.bind()
            val changed = rate.modifyEffect { current -> fetchRate.map { fresh -> (fresh != current) to fresh } }.bind()
            listOf(updated, previous, changed)
        }

        assertEquals(Success(listOf<Any>(118, 118, true)), runtime.runSync(program))
    }

    @Test
    fun `await waits until another fiber succeeds`() {
        val program: Effect<String, Nothing> = effect {
            val label = Deferred.make<String, Nothing>().bind()
            val packer = label.await().map { "packed with $it" }.fork().bind()
            label.succeed("label-42").bind()
            packer.join().bind()
        }

        assertEquals(Success("packed with label-42"), runtime.runSync(program))
    }

    @Test
    fun `the first completion wins`() {
        val program: Effect<List<Boolean>, Nothing> = effect {
            val payment = Deferred.make<String, String>().bind()
            val first = payment.succeed("captured").bind()
            val second = payment.fail("declined").bind()
            listOf(first, second)
        }

        assertEquals(Success(listOf(true, false)), runtime.runSync(program))
    }

    @Test
    fun `fail, failCause, die and interrupt complete with a failure`() {
        val program: Effect<List<Exit<String, OutOfStock>>, Nothing> = effect {
            val failed = Deferred.make<String, OutOfStock>().bind()
            val failedWithCause = Deferred.make<String, OutOfStock>().bind()
            val died = Deferred.make<String, OutOfStock>().bind()
            val interrupted = Deferred.make<String, OutOfStock>().bind()
            failed.fail(OutOfStock("kettle")).bind()
            failedWithCause.failCause(Cause.fail(OutOfStock("mug"))).bind()
            died.die(IllegalStateException("warehouse offline")).bind()
            interrupted.interrupt().bind()
            listOf(failed, failedWithCause, died, interrupted).map { it.await().exit().bind() }
        }

        val (failed, failedWithCause, died, interrupted) = expectSuccess(runtime.runSync(program))

        assertEquals(Exit.fail(OutOfStock("kettle")), failed)
        assertEquals(Exit.fail(OutOfStock("mug")), failedWithCause)
        assertTrue(assertIs<Exit.Failure<OutOfStock>>(died).cause.hasDies())
        assertTrue(assertIs<Exit.Failure<OutOfStock>>(interrupted).cause.hasInterrupts())
    }

    @Test
    fun `done completes with an exit and complete with an effect`() {
        val program: Effect<List<String>, Nothing> = effect {
            val fromExit = Deferred.make<String, Nothing>().bind()
            val fromEffect = Deferred.make<String, Nothing>().bind()
            fromExit.done(Exit.success("parcel-1")).bind()
            fromEffect.complete(Effect.sync { "parcel-2" }).bind()
            listOf(fromExit.await().bind(), fromEffect.await().bind())
        }

        assertEquals(Success(listOf("parcel-1", "parcel-2")), runtime.runSync(program))
    }

    @Test
    fun `isDone and poll look without waiting`() {
        val program: Effect<List<Any>, Nothing> = effect {
            val receipt = Deferred.make<String, Nothing>().bind()
            val doneBefore = receipt.isDone().bind()
            val pollBefore = receipt.poll().bind()
            receipt.succeed("receipt-9").bind()
            val pollAfter = receipt.poll().bind()
            val outcome = (pollAfter as Success).value.bind()
            listOf(doneBefore, pollBefore, receipt.isDone().bind(), outcome)
        }

        assertEquals(Success(listOf<Any>(false, Failure(Deferred.Pending), true, "receipt-9")), runtime.runSync(program))
    }
}
