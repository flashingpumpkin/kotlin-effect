package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.filterOrDie
import io.effectivelabs.effect.filterOrElse
import io.effectivelabs.effect.filterOrFail
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.flatten
import io.effectivelabs.effect.merge
import io.effectivelabs.effect.tap
import io.effectivelabs.effect.zip
import io.effectivelabs.effect.zipWith
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PipelinesDocs {
    sealed interface CheckoutError {
        data class UnknownOrder(val id: String) : CheckoutError
        data class Declined(val reason: String) : CheckoutError
    }

    data class Order(val id: String, val pence: Int)

    data class Receipt(val orderId: String, val pence: Int)

    private fun findOrder(id: String): Effect<Order, CheckoutError.UnknownOrder> =
        if (id == "o-1") Effect.success(Order("o-1", 2_500)) else Effect.fail(CheckoutError.UnknownOrder(id))

    private fun charge(order: Order): Effect<Receipt, CheckoutError.Declined> =
        if (order.pence < 10_000) Effect.success(Receipt(order.id, order.pence)) else Effect.fail(CheckoutError.Declined("limit"))

    private val runtime = EffectRuntime.create()

    @Test
    fun `map transforms the value`() {
        val pounds: Effect<Double, CheckoutError.UnknownOrder> = findOrder("o-1").map { it.pence / 100.0 }

        assertEquals(Success(25.0), runtime.runSync(pounds))
        assertEquals(Failure(CheckoutError.UnknownOrder("o-9")), runtime.runSync(findOrder("o-9").map { it.pence / 100.0 }))
    }

    @Test
    fun `mapError transforms the error`() {
        val message: Effect<Order, String> = findOrder("o-9").mapError { "no order ${it.id}" }

        assertEquals(Failure("no order o-9"), runtime.runSync(message))
    }

    @Test
    fun `mapBoth transforms both sides`() {
        fun summary(id: String): Effect<String, String> =
            findOrder(id).mapBoth(onFailure = { "missing ${it.id}" }, onSuccess = { "order ${it.id}" })

        assertEquals(Success("order o-1"), runtime.runSync(summary("o-1")))
        assertEquals(Failure("missing o-9"), runtime.runSync(summary("o-9")))
    }

    @Test
    fun `asUnit discards the value`() {
        val checked: Effect<Unit, CheckoutError.UnknownOrder> = findOrder("o-1").asUnit()

        assertEquals(Success(Unit), runtime.runSync(checked))
    }

    @Test
    fun `flip swaps value and error`() {
        val absent: Effect<CheckoutError.UnknownOrder, Order> = findOrder("o-9").flip()

        assertEquals(Success(CheckoutError.UnknownOrder("o-9")), runtime.runSync(absent))
        assertEquals(Failure(Order("o-1", 2_500)), runtime.runSync(findOrder("o-1").flip()))
    }

    @Test
    fun `flatMap runs the next effect with the value`() {
        val paid: Effect<Receipt, CheckoutError> = findOrder("o-1").flatMap { order -> charge(order) }
        val unknown: Effect<Receipt, CheckoutError> = findOrder("o-9").flatMap { order -> charge(order) }

        assertEquals(Success(Receipt("o-1", 2_500)), runtime.runSync(paid))
        assertEquals(Failure(CheckoutError.UnknownOrder("o-9")), runtime.runSync(unknown))
    }

    @Test
    fun `andThen runs the next effect and keeps its value`() {
        val log = CopyOnWriteArrayList<String>()
        val audit: Effect<Unit, Nothing> = Effect.sync { log.add("charged o-1") }

        val receipt = audit.andThen(charge(Order("o-1", 2_500)))

        assertEquals(Success(Receipt("o-1", 2_500)), runtime.runSync(receipt))
        assertEquals(listOf("charged o-1"), log)
    }

    @Test
    fun `flatten runs the effect inside`() {
        val chooser: Effect<Effect<Order, CheckoutError.UnknownOrder>, CheckoutError.UnknownOrder> =
            Effect.success(findOrder("o-1"))

        assertEquals(Success(Order("o-1", 2_500)), runtime.runSync(chooser.flatten()))
    }

    @Test
    fun `tap runs a side effect and keeps the value`() {
        val log = CopyOnWriteArrayList<String>()

        val order = findOrder("o-1").tap { found -> Effect.sync { log.add("found ${found.id}") } }

        assertEquals(Success(Order("o-1", 2_500)), runtime.runSync(order))
        assertEquals(listOf("found o-1"), log)
    }

    @Test
    fun `zip pairs two values`() {
        val both: Effect<Pair<Order, Receipt>, CheckoutError> =
            findOrder("o-1").zip(charge(Order("o-2", 400)))

        assertEquals(Success(Order("o-1", 2_500) to Receipt("o-2", 400)), runtime.runSync(both))
    }

    @Test
    fun `zipWith combines two values`() {
        val total: Effect<Int, CheckoutError> =
            findOrder("o-1").zipWith(charge(Order("o-2", 400))) { order, receipt -> order.pence + receipt.pence }

        assertEquals(Success(2_900), runtime.runSync(total))
    }

    @Test
    fun `merge moves the error into the value`() {
        val cached: Effect<String, String> = Effect.fail("cached receipt r-7")

        val receipt: Effect<String, Nothing> = cached.merge()

        assertEquals(Success("cached receipt r-7"), runtime.runSync(receipt))
    }

    @Test
    fun `filterOrFail rejects a value with a typed error`() {
        val large: Effect<Order, CheckoutError> =
            findOrder("o-1").filterOrFail({ it.pence < 1_000 }) { CheckoutError.Declined("over ${it.pence}") }

        assertEquals(Failure(CheckoutError.Declined("over 2500")), runtime.runSync(large))
    }

    @Test
    fun `filterOrElse replaces a rejected value`() {
        val small: Effect<Order, CheckoutError> =
            findOrder("o-1").filterOrElse({ it.pence < 1_000 }) { Effect.success(it.copy(pence = 1_000)) }

        assertEquals(Success(Order("o-1", 1_000)), runtime.runSync(small))
    }

    @Test
    fun `filterOrDie rejects a value with a defect`() {
        val positive = Effect.success(Order("o-3", -5)).filterOrDie({ it.pence >= 0 }) { IllegalStateException("negative total on ${it.id}") }

        val exit = runtime.runExit(positive)

        val cause = assertIs<Exit.Failure<Nothing>>(exit).cause
        assertTrue(cause.hasDies())
    }
}
