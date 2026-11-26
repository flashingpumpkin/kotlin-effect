package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import kotlin.test.Test
import kotlin.test.assertEquals

class ResultValidateAndRuleTest {
    private data class Order(val total: Int, val limit: Int, val country: String, val lines: List<Int>)

    private sealed interface OrderError {
        data class OverLimit(val limit: Int) : OrderError
        data class Embargoed(val country: String) : OrderError
        data object Empty : OrderError
        data class BadLine(val line: Int) : OrderError
    }

    private val order = Order(total = 120, limit = 100, country = "XX", lines = emptyList())
    private val withinLimit = Rule.of<Order, OrderError>({ it.total <= it.limit }) { OrderError.OverLimit(it.limit) }
    private val shippable = Rule.of<Order, OrderError>({ it.country != "XX" }) { OrderError.Embargoed(it.country) }
    private val hasLines = Rule.of<Order, OrderError>({ it.lines.isNotEmpty() }) { OrderError.Empty }

    private fun positive(line: Int): Result<Int, OrderError> = if (line > 0) Success(line) else Failure(OrderError.BadLine(line))

    @Test
    fun `validate combines results that all succeed`() {
        assertEquals(Success("1-a-true"), validate(Success(1), Success("a"), Success(true)) { n, s, b -> "$n-$s-$b" })
    }

    @Test
    fun `validate reports every failure in argument order`() {
        val first: Result<Int, String> = Failure("first")
        val third: Result<Int, String> = Failure("third")

        val combined = validate(first, Success(2), third) { a, b, c -> a + b + c }

        assertEquals(Failure(NonEmptyList.of("first", "third")), combined)
    }

    @Test
    fun `validate does not call combine when anything failed`() {
        var combined = 0
        val failed: Result<Int, String> = Failure("no")

        validate(Success(1), failed) { a, b ->
            combined++
            a + b
        }

        assertEquals(0, combined)
    }

    @Test
    fun `validate over nine results keeps each value in its place`() {
        val joined = validate(
            Success(1), Success(2), Success(3), Success(4), Success(5), Success(6), Success(7), Success(8), Success(9),
        ) { a, b, c, d, e, f, g, h, i -> listOf(a, b, c, d, e, f, g, h, i) }

        assertEquals(Success((1..9).toList()), joined)
    }

    @Test
    fun `validate over items keeps order and reports every bad item`() {
        assertEquals(Success(listOf(3, 1, 2)), validate(listOf(3, 1, 2), ::positive))
        assertEquals(Failure(NonEmptyList.of(OrderError.BadLine(0), OrderError.BadLine(-4))), validate(listOf(3, 0, 2, -4), ::positive))
        assertEquals(Success(emptyList()), validate(emptyList<Int>(), ::positive))
    }

    @Test
    fun `a rule passes or reports`() {
        assertEquals(Failure(OrderError.OverLimit(100)), withinLimit.check(order))
        assertEquals(Success(Unit), withinLimit.check(order.copy(total = 100)))
    }

    @Test
    fun `allOf reports every broken rule in the order given`() {
        val rules = allOf(withinLimit, shippable, hasLines)

        assertEquals(Failure(NonEmptyList.of(OrderError.OverLimit(100), OrderError.Embargoed("XX"), OrderError.Empty)), rules.check(order))
        assertEquals(Success(Unit), rules.check(Order(1, 100, "GB", listOf(1))))
    }

    @Test
    fun `firstOf reports the first broken rule and checks no further`() {
        var checked = 0
        val counting = Rule<Order, OrderError> {
            checked++
            Success(Unit)
        }

        val reported = firstOf(counting, withinLimit, counting, shippable).check(order)

        assertEquals(Failure(OrderError.OverLimit(100)), reported)
        assertEquals(1, checked)
    }

    @Test
    fun `anyOf passes when one rule passes and otherwise reports them all`() {
        assertEquals(Success(Unit), anyOf(withinLimit, hasLines).check(order.copy(lines = listOf(1))))
        assertEquals(Failure(listOf(OrderError.OverLimit(100), OrderError.Empty)), anyOf(withinLimit, hasLines).check(order))
        assertEquals(Success(Unit), anyOf<Order, OrderError>().check(order))
    }

    @Test
    fun `on applies a rule to part of a larger subject`() {
        val positiveLine = Rule.of<Int, OrderError>({ it > 0 }) { OrderError.BadLine(it) }
        val firstLinePositive = positiveLine.on { order: Order -> order.lines.first() }

        assertEquals(Failure(OrderError.BadLine(-1)), firstLinePositive.check(order.copy(lines = listOf(-1, 5))))
        assertEquals(Success(Unit), firstLinePositive.check(order.copy(lines = listOf(5))))
    }

    @Test
    fun `whenever switches a rule off for the subjects it does not apply to`() {
        val limitAbroad = withinLimit.whenever { it.country != "GB" }

        assertEquals(Success(Unit), limitAbroad.check(order.copy(country = "GB")))
        assertEquals(Failure(OrderError.OverLimit(100)), limitAbroad.check(order.copy(country = "FR")))
    }

    @Test
    fun `satisfying returns the subject or the report`() {
        val accepted = Order(1, 100, "GB", listOf(1))

        assertEquals(Success(accepted), accepted.satisfying(allOf(withinLimit, shippable)))
        assertEquals(Failure(OrderError.Embargoed("XX")), order.copy(total = 1).satisfying(firstOf(withinLimit, shippable)))
    }

    @Test
    fun `rules and a result block compose`() {
        fun accept(order: Order): Result<Int, NonEmptyList<OrderError>> = result {
            val checked = order.satisfying(allOf(withinLimit, shippable)).bind()
            checked.total
        }

        assertEquals(Success(50), accept(Order(50, 100, "GB", emptyList())))
        assertEquals(Failure(NonEmptyList.of(OrderError.OverLimit(100), OrderError.Embargoed("XX"))), accept(order))
    }
}
