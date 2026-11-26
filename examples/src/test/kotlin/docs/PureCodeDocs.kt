package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Issue
import io.effectivelabs.effect.NonEmptyList
import io.effectivelabs.effect.Raise
import io.effectivelabs.effect.Rule
import io.effectivelabs.effect.allOf
import io.effectivelabs.effect.anyOf
import io.effectivelabs.effect.at
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.ensure
import io.effectivelabs.effect.ensureNotNull
import io.effectivelabs.effect.firstOf
import io.effectivelabs.effect.on
import io.effectivelabs.effect.raise
import io.effectivelabs.effect.result
import io.effectivelabs.effect.satisfying
import io.effectivelabs.effect.validate
import io.effectivelabs.effect.validateAll
import io.effectivelabs.effect.whenever
import io.effectivelabs.effect.within
import kotlin.test.Test
import kotlin.test.assertEquals

class PureCodeDocs {
    sealed interface OrderError {
        data object NoLines : OrderError
        data object NoAddress : OrderError
        data class UnknownSku(val sku: String) : OrderError
        data class OutOfStock(val sku: String) : OrderError
        data class BadQuantity(val quantity: Int) : OrderError
        data class TooHeavy(val grams: Int) : OrderError
        data class NoDelivery(val country: String) : OrderError
    }

    data class Line(val sku: String, val quantity: Int)

    data class Order(val lines: List<Line>, val country: String, val express: Boolean, val grams: Int)

    private val runtime = EffectRuntime.create()

    private val stock = mapOf("kettle" to 4, "toaster" to 0)

    private val order = Order(listOf(Line("kettle", 2)), country = "GB", express = false, grams = 1_800)

    private fun onHand(sku: String): Result<Int, OrderError> =
        stock[sku]?.let { Success(it) } ?: Failure(OrderError.UnknownSku(sku))

    private fun parseSku(text: String): Result<String, OrderError> =
        if (text in stock) Success(text) else Failure(OrderError.UnknownSku(text))

    private fun parseQuantity(quantity: Int): Result<Int, OrderError> =
        if (quantity in 1..10) Success(quantity) else Failure(OrderError.BadQuantity(quantity))

    context(_: Raise<OrderError>) fun reserve(line: Line): Line {
        val available = onHand(line.sku).bind()
        ensure(line.quantity <= available) { OrderError.OutOfStock(line.sku) }
        return line
    }

    @Test
    fun `a rule is a pure function that returns a result`() {
        fun quantity(requested: Int): Result<Int, OrderError> =
            if (requested in 1..10) Success(requested) else Failure(OrderError.BadQuantity(requested))

        assertEquals(Success(3), quantity(3))
        assertEquals(Failure(OrderError.BadQuantity(0)), quantity(0))

        val lifted: Effect<Int, OrderError> = Effect.fromResult(quantity(3))
        assertEquals(Success(3), runtime.runSync(lifted))
    }

    @Test
    fun `result binds results and ensures conditions`() {
        val left: Result<Int, OrderError> = result {
            val available = onHand("kettle").bind()
            ensure(available >= 2) { OrderError.OutOfStock("kettle") }
            available - 2
        }
        val unknown: Result<Int, OrderError> = result { onHand("grill").bind() }

        assertEquals(Success(2), left)
        assertEquals(Failure(OrderError.UnknownSku("grill")), unknown)
    }

    @Test
    fun `raise ends the block with an error`() {
        fun accept(order: Order): Result<Order, OrderError> = result {
            if (order.lines.isEmpty()) raise(OrderError.NoLines)
            order
        }

        assertEquals(Success(order), accept(order))
        assertEquals(Failure(OrderError.NoLines), accept(order.copy(lines = emptyList())))
    }

    @Test
    fun `ensureNotNull turns null into an error`() {
        val addresses = mapOf("c-1" to "1 High Street")

        fun label(customer: String): Result<String, OrderError> = result {
            val address = ensureNotNull(addresses[customer]) { OrderError.NoAddress }
            address.uppercase()
        }

        assertEquals(Success("1 HIGH STREET"), label("c-1"))
        assertEquals(Failure(OrderError.NoAddress), label("c-2"))
    }

    @Test
    fun `a helper fails into the block that calls it`() {
        val accepted: Result<List<Line>, OrderError> = result {
            listOf(Line("kettle", 2)).map { reserve(it) }
        }
        val refused: Result<List<Line>, OrderError> = result {
            listOf(Line("kettle", 2), Line("toaster", 1)).map { reserve(it) }
        }
        val inEffect: Effect<Line, OrderError> = effect { reserve(Line("kettle", 9)) }

        assertEquals(Success(listOf(Line("kettle", 2))), accepted)
        assertEquals(Failure(OrderError.OutOfStock("toaster")), refused)
        assertEquals(Failure(OrderError.OutOfStock("kettle")), runtime.runSync(inEffect))
    }

    @Test
    fun `validate reports every failure`() {
        val good = validate(parseSku("kettle"), parseQuantity(2)) { sku, quantity -> Line(sku, quantity) }
        val bad = validate(parseSku("grill"), parseQuantity(0)) { sku, quantity -> Line(sku, quantity) }

        assertEquals(Success(Line("kettle", 2)), good)
        assertEquals(Failure(NonEmptyList.of(OrderError.UnknownSku("grill"), OrderError.BadQuantity(0))), bad)
    }

    @Test
    fun `validate over items`() {
        val good = validate(listOf(1, 2, 3)) { parseQuantity(it) }
        val bad = validate(listOf(1, 0, 3, 12)) { parseQuantity(it) }

        assertEquals(Success(listOf(1, 2, 3)), good)
        assertEquals(Failure(NonEmptyList.of(OrderError.BadQuantity(0), OrderError.BadQuantity(12))), bad)
    }

    @Test
    fun `a rule checks a subject`() {
        val hasLines = Rule.of<Order, OrderError>({ it.lines.isNotEmpty() }) { OrderError.NoLines }
        val delivered = Rule<Order, OrderError> { subject ->
            if (subject.country in setOf("GB", "IE")) Success(Unit) else Failure(OrderError.NoDelivery(subject.country))
        }

        assertEquals(Success(Unit), hasLines.check(order))
        assertEquals(Failure(OrderError.NoDelivery("US")), delivered.check(order.copy(country = "US")))
        assertEquals(Success(order), order.satisfying(delivered))
    }

    @Test
    fun `on narrows a rule to part of the subject`() {
        val sensibleQuantity = Rule.of<Int, OrderError>({ it in 1..10 }) { OrderError.BadQuantity(it) }

        val sensibleLine: Rule<Line, OrderError> = sensibleQuantity.on { line: Line -> line.quantity }

        assertEquals(Success(Unit), sensibleLine.check(Line("kettle", 2)))
        assertEquals(Failure(OrderError.BadQuantity(40)), sensibleLine.check(Line("kettle", 40)))
    }

    @Test
    fun `whenever applies a rule to some subjects only`() {
        val light = Rule.of<Order, OrderError>({ it.grams <= 1_000 }) { OrderError.TooHeavy(it.grams) }

        val lightWhenExpress = light.whenever { it.express }

        assertEquals(Success(Unit), lightWhenExpress.check(order))
        assertEquals(Failure(OrderError.TooHeavy(1_800)), lightWhenExpress.check(order.copy(express = true)))
    }

    @Test
    fun `allOf reports every broken rule`() {
        val hasLines = Rule.of<Order, OrderError>({ it.lines.isNotEmpty() }) { OrderError.NoLines }
        val light = Rule.of<Order, OrderError>({ it.grams <= 1_000 }) { OrderError.TooHeavy(it.grams) }
        val delivered = Rule.of<Order, OrderError>({ it.country == "GB" }) { OrderError.NoDelivery(it.country) }

        val shippable = allOf(hasLines, light, delivered)

        assertEquals(
            Failure(NonEmptyList.of(OrderError.TooHeavy(1_800), OrderError.NoDelivery("FR"))),
            order.copy(country = "FR").satisfying(shippable),
        )
    }

    @Test
    fun `firstOf reports the first broken rule`() {
        val hasLines = Rule.of<Order, OrderError>({ it.lines.isNotEmpty() }) { OrderError.NoLines }
        val light = Rule.of<Order, OrderError>({ it.grams <= 1_000 }) { OrderError.TooHeavy(it.grams) }

        val shippable = firstOf(hasLines, light)

        assertEquals(Failure(OrderError.NoLines), shippable.check(order.copy(lines = emptyList())))
        assertEquals(Failure(OrderError.TooHeavy(1_800)), shippable.check(order))
    }

    @Test
    fun `anyOf passes when one rule passes`() {
        val domestic = Rule.of<Order, OrderError>({ it.country == "GB" }) { OrderError.NoDelivery(it.country) }
        val light = Rule.of<Order, OrderError>({ it.grams <= 1_000 }) { OrderError.TooHeavy(it.grams) }

        val postable = anyOf(domestic, light)

        assertEquals(Success(Unit), postable.check(order))
        assertEquals(
            Failure(listOf(OrderError.NoDelivery("FR"), OrderError.TooHeavy(1_800))),
            postable.check(order.copy(country = "FR")),
        )
    }

    @Test
    fun `at puts an error at a path`() {
        val checked: Result<Int, NonEmptyList<Issue<OrderError>>> = parseQuantity(0).at("lines", "0", "quantity")

        val issue = (checked as Failure).reason.head

        assertEquals(Issue(listOf("lines", "0", "quantity"), OrderError.BadQuantity(0)), issue)
        assertEquals("lines.0.quantity", issue.location)
    }

    @Test
    fun `within and validateAll collect issues from the parts`() {
        fun checkLine(line: Line): Result<Line, NonEmptyList<Issue<OrderError>>> =
            validateAll(parseSku(line.sku).at("sku"), parseQuantity(line.quantity).at("quantity")) { sku, quantity ->
                Line(sku, quantity)
            }

        val lines = listOf(Line("kettle", 1), Line("grill", 0), Line("toaster", 11))
        val checked = validateAll(lines.withIndex()) { (index, line) -> checkLine(line).within("lines", "$index") }

        val locations = (checked as Failure).reason.map { it.location }
        assertEquals(listOf("lines.1.sku", "lines.1.quantity", "lines.2.quantity"), locations)
    }
}
