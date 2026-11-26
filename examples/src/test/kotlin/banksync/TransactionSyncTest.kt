package banksync

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.all
import io.effectivelabs.effect.and
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class TransactionSyncTest {
    private val company = CompanyId("acme")
    private val current = AccountId("northbank-current")
    private val savings = AccountId("harbour-savings")
    private val rules = CategoryRules(listOf(Rule("AWS", Category.Infrastructure), Rule("PAYROLL", Category.Payroll)))

    private fun out(id: String, day: Int, pence: Long, description: String) =
        BankTransaction(TransactionId(id), current, LocalDate.of(2026, 11, day), Direction.Out, Money(pence), description)

    private val hosting = out("t1", 20, 420_000, "AWS EMEA")
    private val toSavings = out("t2", 21, 2_000_000, "TRANSFER TO SAVINGS")
    private val payroll = out("t3", 22, 9_000_000, "PAYROLL NOV")
    private val coffee = out("t4", 23, 3_500, "COFFEE HOUSE")
    private val fromCurrent =
        BankTransaction(TransactionId("s1"), savings, LocalDate.of(2026, 11, 22), Direction.In, Money(2_000_000), "FROM CURRENT")
    private val deltas = mapOf(
        current to Delta(current, listOf(hosting, toSavings, payroll, coffee, hosting), listOf(TransactionId("p9")), Cursor("c2")),
        savings to Delta(savings, listOf(fromCurrent), emptyList(), Cursor("c7")),
    )
    private val expected = LedgerChange(
        upserts = listOf(
            LedgerEntry(hosting, Category.Infrastructure),
            LedgerEntry(toSavings, Category.Transfer),
            LedgerEntry(payroll, Category.Payroll),
            LedgerEntry(coffee, Category.Uncategorised),
            LedgerEntry(fromCurrent, Category.Transfer),
        ),
        removals = listOf(TransactionId("p9")),
        cursors = mapOf(current to Cursor("c2"), savings to Cursor("c7")),
    )
    private val applied = mutableListOf<LedgerChange>()
    private val calls = ConcurrentHashMap<AccountId, Int>()

    private fun useCase(answer: (AccountId, Int) -> Effect<Delta, SyncError>, together: CountDownLatch = CountDownLatch(0)) = SyncTransactions(
        object : BankFeed {
            override fun since(account: AccountId, cursor: Cursor): Effect<Delta, SyncError> = Effect.defer {
                together.countDown()
                check(together.await(5, TimeUnit.SECONDS)) { "the feeds were not called together" }
                answer(account, calls.merge(account, 1, Int::plus) ?: 1)
            }
        },
        object : Ledger {
            override fun cursors(company: CompanyId) = Effect.success(mapOf(current to Cursor("c1"), savings to Cursor("c6")))
            override fun apply(company: CompanyId, change: LedgerChange) = Effect.sync { applied += change; Unit }
        },
        object : RuleBook { override fun of(company: CompanyId) = Effect.success(rules) },
    )

    @Test
    fun `the domain is tested with plain method calls`() {
        assertTrue(toSavings.mirrors(fromCurrent))
        assertFalse(toSavings.mirrors(fromCurrent.copy(account = current)))
        assertEquals(Category.Infrastructure, rules.categoryOf(hosting))
        assertEquals(expected, SyncBatch(deltas.values.toList()).classifiedBy(rules))
    }

    @Test
    fun `feeds are read together, a flaky feed is retried and the change is applied once`() {
        val runtime = TestRuntime.create()
        val flakyOnce = { account: AccountId, call: Int ->
            if (account == savings && call == 1) Effect.fail(SyncError.FeedUnavailable(account)) else Effect.success(deltas.getValue(account))
        }

        val result = runtime.runSync(useCase(flakyOnce, together = CountDownLatch(2)).handle(company))

        assertEquals(Success(expected), result)
        assertEquals(listOf(expected), applied)
        assertEquals(mapOf(current to 1, savings to 2), calls.toMap())
        assertEquals(200.milliseconds, runtime.clock.elapsed())
    }

    @Test
    fun `an expired link is not retried and nothing is applied`() {
        val expired = { account: AccountId, _: Int ->
            if (account == savings) Effect.fail(SyncError.LinkExpired(account)) else Effect.success(deltas.getValue(account))
        }

        val result = TestRuntime.create().runSync(useCase(expired).handle(company))

        assertEquals(Failure(SyncError.LinkExpired(savings)), result)
        assertEquals(emptyList(), applied)
        assertEquals(1, calls[savings])
    }

    @Test
    fun `two heavy methods can run on two fibers`() {
        val batch = SyncBatch(deltas.values.toList())
        val both = CountDownLatch(2)
        fun <A> overlapping(block: () -> A): Effect<A, Nothing> = Effect.sync {
            both.countDown()
            check(both.await(5, TimeUnit.SECONDS)) { "the methods did not overlap" }
            block()
        }

        val result = EffectRuntime.create().runSync(
            Effect.all(overlapping { batch.internalTransfers() }, overlapping { batch.categories(rules) }, Concurrency.Unbounded, batch::change),
        )

        assertEquals(Success(expected), result)
    }
}
