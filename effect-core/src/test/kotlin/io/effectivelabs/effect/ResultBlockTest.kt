package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

class ResultBlockTest {
    private sealed interface QuoteError {
        data object EmptyOrder : QuoteError
        data class NoRate(val currency: String) : QuoteError
        data class TooLarge(val limit: Int) : QuoteError
    }

    private fun rate(currency: String): Result<Int, QuoteError.NoRate> =
        if (currency == "USD") Success(125) else Failure(QuoteError.NoRate(currency))

    context(_: Raise<QuoteError>)
    private fun withinLimit(amount: Int): Int {
        ensure(amount <= 1_000) { QuoteError.TooLarge(1_000) }
        return amount
    }

    @Test
    fun `a block that binds only successes returns its value`() {
        val quote: Result<Int, QuoteError> = result { rate("USD").bind() * 4 }

        assertEquals(Success(500), quote)
    }

    @Test
    fun `a failed bind ends the block with that failure and runs nothing after it`() {
        var reached = false

        val quote: Result<Int, QuoteError> = result {
            val euros = rate("EUR").bind()
            reached = true
            euros
        }

        assertEquals(Failure(QuoteError.NoRate("EUR")), quote)
        assertEquals(false, reached)
    }

    @Test
    fun `raise ends the block with its error`() {
        val quote: Result<Int, QuoteError> = result { raise(QuoteError.EmptyOrder) }

        assertEquals(Failure(QuoteError.EmptyOrder), quote)
    }

    @Test
    fun `ensure passes a true condition and raises on a false one`() {
        val passed: Result<Int, QuoteError> = result {
            ensure(true) { QuoteError.EmptyOrder }
            1
        }
        val refused: Result<Int, QuoteError> = result {
            ensure(false) { QuoteError.EmptyOrder }
            1
        }

        assertEquals(Success(1), passed)
        assertEquals(Failure(QuoteError.EmptyOrder), refused)
    }

    @Test
    fun `ensure does not build the error when the condition holds`() {
        var built = 0

        val passed: Result<Int, QuoteError> = result {
            ensure(true) {
                built++
                QuoteError.EmptyOrder
            }
            1
        }

        assertEquals(Success(1), passed)
        assertEquals(0, built)
    }

    @Test
    fun `ensure lets the compiler use what it checked`() {
        val name: String? = "kettle".takeIf { it.isNotEmpty() }

        val length: Result<Int, QuoteError> = result {
            ensure(name != null) { QuoteError.EmptyOrder }
            name.length
        }

        assertEquals(Success(6), length)
    }

    @Test
    fun `ensureNotNull returns the value or raises`() {
        val rates = mapOf("USD" to 125)

        val found: Result<Int, QuoteError> = result { ensureNotNull(rates["USD"]) { QuoteError.NoRate("USD") } }
        val missing: Result<Int, QuoteError> = result { ensureNotNull(rates["EUR"]) { QuoteError.NoRate("EUR") } }

        assertEquals(Success(125), found)
        assertEquals(Failure(QuoteError.NoRate("EUR")), missing)
    }

    @Test
    fun `a helper that declares the capability fails into its caller's block`() {
        val small: Result<Int, QuoteError> = result { withinLimit(900) }
        val large: Result<Int, QuoteError> = result { withinLimit(1_001) }

        assertEquals(Success(900), small)
        assertEquals(Failure(QuoteError.TooLarge(1_000)), large)
    }

    @Test
    fun `a throw inside the block reaches the caller`() {
        val thrown = assertFailsWith<IllegalArgumentException> {
            result<Int, QuoteError> { throw IllegalArgumentException("bug") }
        }

        assertEquals("bug", thrown.message)
    }

    @Test
    fun `catching Exception around a bind does not swallow the failure`() {
        val quote: Result<Int, QuoteError> = result {
            try {
                rate("EUR").bind()
            } catch (ignored: Exception) {
                -1
            }
        }

        assertEquals(Failure(QuoteError.NoRate("EUR")), quote)
    }

    @Test
    fun `a failure in an inner block stays in the inner block`() {
        val outer: Result<Result<Int, QuoteError>, QuoteError> = result {
            val inner: Result<Int, QuoteError> = result { rate("EUR").bind() }
            inner
        }

        assertEquals(Success(Failure(QuoteError.NoRate("EUR"))), outer)
    }

    @Test
    fun `raising on the outer block from inside an inner block ends the outer block`() {
        var afterInner = false

        val outer: Result<Int, QuoteError> = result {
            val outerRaise = contextOf<Raise<QuoteError>>()
            val inner: Result<Int, String> = result { outerRaise.raise(QuoteError.EmptyOrder) }
            afterInner = true
            inner.hashCode()
        }

        assertEquals(Failure(QuoteError.EmptyOrder), outer)
        assertEquals(false, afterInner)
    }

    @Test
    fun `a capability that escapes its block refuses to raise`() {
        var escaped: Raise<QuoteError>? = null
        result<Int, QuoteError> {
            escaped = contextOf<Raise<QuoteError>>()
            1
        }

        val thrown = assertFailsWith<IllegalStateException> { checkNotNull(escaped).raise(QuoteError.EmptyOrder) }

        assertEquals(true, thrown.message.orEmpty().contains("after its result block finished"))
    }

    @Test
    fun `a result binds inside an effect block and its failure becomes the effect's failure`() {
        val runtime = EffectRuntime.create()

        val priced: Effect<Int, QuoteError> = effect { rate("USD").bind() + Effect.success(1).bind() }
        val unpriced: Effect<Int, QuoteError> = effect { rate("EUR").bind() + Effect.success(1).bind() }

        assertEquals(Success(126), runtime.runSync(priced))
        assertEquals(Failure(QuoteError.NoRate("EUR")), runtime.runSync(unpriced))
    }

    @Test
    fun `raise and ensure work inside an effect block`() {
        val runtime = EffectRuntime.create()

        val refused: Effect<Int, QuoteError> = effect {
            ensure(Effect.success(0).bind() > 0) { QuoteError.EmptyOrder }
            1
        }
        val raised: Effect<Int, QuoteError> = effect { raise(QuoteError.TooLarge(5)) }

        assertEquals(Failure(QuoteError.EmptyOrder), runtime.runSync(refused))
        assertEquals(Failure(QuoteError.TooLarge(5)), runtime.runSync(raised))
    }

    @Test
    fun `a raise inside an effect block is a typed failure that recovery sees`() {
        val runtime = EffectRuntime.create()

        val recovered = effect<Int, QuoteError> { raise(QuoteError.EmptyOrder) }.catch { Effect.success(-1) }

        assertEquals(Success(-1), runtime.runSync(recovered))
    }

    @Test
    fun `a raise inside an effect block runs the finalizer with a failure`() {
        val runtime = EffectRuntime.create()
        var seen: Exit<Int, QuoteError>? = null

        runtime.runSync(effect<Int, QuoteError> { raise(QuoteError.EmptyOrder) }.onExit { exit -> Effect.sync { seen = exit } })

        assertSame(QuoteError.EmptyOrder, assertIs<Exit.Failure<QuoteError>>(seen).cause.failures.single())
    }
}
