package cashposition

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.all
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class CashPositionTest {
    private val company = CompanyId("acme")
    private val northbank = Institution("Northbank")
    private val harbour = Institution("Harbour")
    private val atlantic = Institution("Atlantic")
    private val midshires = Institution("Midshires")
    private val held = mapOf(
        northbank to listOf(
            BankAccount(northbank, AccountKind.Current, Money(12_000_000, Currency.GBP)),
            BankAccount(northbank, AccountKind.CreditLine, Money(2_500_000, Currency.GBP)),
        ),
        harbour to listOf(BankAccount(harbour, AccountKind.Savings, Money(4_000_000, Currency.GBP))),
        atlantic to listOf(BankAccount(atlantic, AccountKind.Current, Money(5_000_000, Currency.USD))),
    )
    private val rates = ExchangeRates(mapOf(Currency.GBP to 100L, Currency.USD to 80L))
    private val expected = CashPosition(
        cash = Sterling(20_000_000),
        drawn = Sterling(2_500_000),
        cashByInstitution = mapOf(northbank to Sterling(12_000_000), harbour to Sterling(4_000_000), atlantic to Sterling(4_000_000)),
        stale = listOf(midshires),
    )
    private val saved = mutableListOf<CashPosition>()
    private val reconnects = mutableListOf<Institution>()

    private fun useCase(linked: List<Institution>, together: CountDownLatch = CountDownLatch(0)) = RefreshCashPosition(
        object : BankFeeds {
            override fun linked(company: CompanyId) = Effect.success(linked)
            override fun accounts(institution: Institution): Effect<List<BankAccount>, LinkExpired> = Effect.defer {
                together.countDown()
                check(together.await(5, TimeUnit.SECONDS)) { "the feeds were not called together" }
                held[institution]?.let { Effect.success(it) } ?: Effect.fail(LinkExpired(institution))
            }
            override fun requestReconnect(company: CompanyId, institution: Institution) = Effect.sync { reconnects += institution; Unit }
        },
        object : RateSource { override fun today() = Effect.success(rates) },
        object : Positions { override fun save(company: CompanyId, position: CashPosition) = Effect.sync { saved += position; Unit } },
    )

    @Test
    fun `the domain is tested with plain method calls`() {
        val all = listOf(northbank, harbour, atlantic, midshires)
        val holdings = Holdings(all, held.values.flatten(), unreachable = listOf(midshires))

        assertEquals(Success(expected), holdings.valued(rates))
        assertEquals(Sterling(17_500_000), expected.net)
        assertEquals(Failure(PositionError.NoRate(Currency.USD)), holdings.valued(ExchangeRates(mapOf(Currency.GBP to 100L))))
        assertEquals(Failure(PositionError.NothingReachable), Holdings(listOf(midshires), emptyList(), listOf(midshires)).valued(rates))
    }

    @Test
    fun `one expired link does not stop the others`() {
        val linked = listOf(northbank, harbour, atlantic, midshires)

        val result = EffectRuntime.create().runSync(useCase(linked, together = CountDownLatch(4)).handle(company))

        assertEquals(Success(expected), result)
        assertEquals(listOf(expected), saved)
        assertEquals(listOf(midshires), reconnects)
    }

    @Test
    fun `nothing is saved when no link answers`() {
        val result = EffectRuntime.create().runSync(useCase(listOf(midshires)).handle(company))

        assertEquals(Failure(PositionError.NothingReachable), result)
        assertEquals(emptyList(), saved)
        assertEquals(emptyList(), reconnects)
    }
}
