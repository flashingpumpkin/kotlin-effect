package ledger

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.map
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.partition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class InMemoryLedger(private val opening: List<Account>) : Accounts, Journal {
    private val lock = ReentrantLock()
    private val stored = opening.associateBy { it.id }.toMutableMap()
    private val entries = mutableListOf<Transaction>()

    override fun find(ids: Set<AccountId>): Effect<Balances, Nothing> =
        Effect.sync { lock.withLock { Balances.of(ids.mapNotNull { stored[it] }) } }

    override fun commit(posted: Posted): Effect<Unit, LedgerError> = Effect.defer {
        lock.withLock {
            when {
                entries.any { it.id == posted.transaction.id } -> Effect.fail(LedgerError.AlreadyPosted(posted.transaction.id))
                posted.accounts.any { stored.getValue(it.id).version != it.version } -> Effect.fail(LedgerError.Conflict)
                else -> {
                    posted.accounts.forEach { stored[it.id] = it.copy(version = it.version + 1) }
                    entries += posted.transaction
                    Effect.unit
                }
            }
        }
    }

    fun holdings(): Map<AccountId, Holdings> = lock.withLock { stored.mapValues { it.value.holdings } }

    fun journalSize(): Int = lock.withLock { entries.size }

    fun replayed(): Map<AccountId, Holdings> = lock.withLock {
        val end = entries.fold(Balances.of(opening)) { balances, entry -> Balances.of((balances.post(entry) as Success).value.accounts) }
        opening.associate { it.id to end.holdingsOf(it.id) }
    }
}

class LedgerTest {
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")
    private val desk = AccountId("fx-desk")
    private val wallets = listOf(alice, bob, carol)
    private val opening = listOf(AccountId.WORLD, desk).map { Account(it, Holdings(), Overdraft.Unlimited, version = 0) } +
        wallets.map { Account(it, Holdings(), Overdraft.Forbidden, version = 0) }
    private val ledger = InMemoryLedger(opening)
    private val post = PostTransaction(ledger, ledger)
    private val runtime = EffectRuntime.create()
    private val poundsToDollars = ExchangeRate(Currency.GBP, Currency.USD, per10000 = 12_500)

    private fun id(value: String) = TransactionId(value)
    private fun gbp(pounds: Long) = Money(pounds * 100, Currency.GBP)
    private fun usd(dollars: Long) = Money(dollars * 100, Currency.USD)
    private fun holding(vararg money: Money) = money.fold(Holdings()) { holdings, amount -> holdings + amount }

    private fun posted(transaction: Result<Transaction, LedgerError>): Result<Posted, LedgerError> =
        runtime.runSync(effect { post.handle(Effect.fromResult(transaction).bind()).bind() })

    private fun totals(): Map<Currency, Long> = Currency.entries.associateWith { currency ->
        ledger.holdings().values.sumOf { it.of(currency).minor }
    }

    private fun dayOfTrading() {
        assertIs<Success<Posted>>(posted(Transaction.deposit(id("t1"), into = alice, amount = gbp(1_000))))
        assertIs<Success<Posted>>(posted(Transaction.exchange(id("t2"), alice, sell = gbp(400), rate = poundsToDollars, desk = desk)))
        assertIs<Success<Posted>>(posted(Transaction.transfer(id("t3"), from = alice, to = bob, amount = usd(120))))
        assertIs<Success<Posted>>(posted(Transaction.transfer(id("t4"), from = alice, to = bob, amount = gbp(100))))
        assertIs<Success<Posted>>(posted(Transaction.withdrawal(id("t5"), from = bob, amount = usd(100))))
    }

    @Test
    fun `the domain is tested with plain method calls`() {
        val account = Account(alice, holding(gbp(1_000)), Overdraft.Forbidden, version = 0)

        assertEquals(Failure(LedgerError.InsufficientFunds(alice, usd(0))), account.debit(usd(1)))
        assertEquals(holding(gbp(1_000), usd(5)), account.credit(usd(5)).holdings)
        assertEquals(setOf(Currency.GBP), (account.credit(usd(5)).debit(usd(5)) as Success).value.holdings.currencies)
        assertEquals(Success(usd(500)), poundsToDollars.quote(gbp(400)))
        assertEquals(
            Failure(LedgerError.RateDoesNotApply(poundsToDollars, Currency.USD)),
            Transaction.exchange(id("x"), alice, sell = usd(10), rate = poundsToDollars, desk = desk).map { it.id },
        )
    }

    @Test
    fun `one account holds pounds and dollars`() {
        dayOfTrading()

        assertEquals(
            mapOf(
                AccountId.WORLD to holding(usd(100)) - gbp(1_000),
                desk to holding(gbp(400)) - usd(500),
                alice to holding(gbp(500), usd(380)),
                bob to holding(gbp(100), usd(20)),
                carol to Holdings(),
            ),
            ledger.holdings(),
        )
        assertEquals(mapOf(Currency.GBP to 0L, Currency.USD to 0L, Currency.EUR to 0L), totals())
        assertEquals(ledger.holdings(), ledger.replayed())
    }

    @Test
    fun `pounds do not cover a dollar payment`() {
        dayOfTrading()
        val before = ledger.holdings()

        val result = posted(Transaction.transfer(id("t6"), from = alice, to = bob, amount = usd(381)))

        assertEquals(Failure(LedgerError.InsufficientFunds(alice, usd(380))), result)
        assertEquals(before, ledger.holdings())
        assertEquals(5, ledger.journalSize())
    }

    @Test
    fun `reversing an exchange restores both currencies`() {
        assertIs<Success<Posted>>(posted(Transaction.deposit(id("t1"), into = alice, amount = gbp(1_000))))
        val exchange = (Transaction.exchange(id("t2"), alice, sell = gbp(400), rate = poundsToDollars, desk = desk) as Success).value
        assertIs<Success<Posted>>(runtime.runSync(post.handle(exchange)))

        assertIs<Success<Posted>>(runtime.runSync(post.handle(exchange.reversal(id("t3")))))

        assertEquals(holding(gbp(1_000)), ledger.holdings().getValue(alice))
        assertEquals(Holdings(), ledger.holdings().getValue(desk))
    }

    @Test
    fun `an exchange cannot be reversed once the dollars are spent`() {
        dayOfTrading()
        val exchange = (Transaction.exchange(id("t2"), alice, sell = gbp(400), rate = poundsToDollars, desk = desk) as Success).value

        val result = runtime.runSync(post.handle(exchange.reversal(id("t6"))))

        assertEquals(Failure(LedgerError.InsufficientFunds(alice, usd(380))), result)
        assertEquals(5, ledger.journalSize())
    }

    @Test
    fun `four hundred mixed transactions at once conserve every currency`() {
        wallets.forEachIndexed { index, wallet ->
            assertIs<Success<Posted>>(posted(Transaction.deposit(id("gbp-$index"), into = wallet, amount = gbp(1_000))))
            assertIs<Success<Posted>>(posted(Transaction.deposit(id("usd-$index"), into = wallet, amount = usd(1_000))))
        }
        val random = Random(7)
        val transactions = List(400) { index ->
            val from = wallets.random(random)
            val amount = random.nextLong(1, 200)
            val built = when (random.nextInt(3)) {
                0 -> Transaction.transfer(id("c$index"), from, (wallets - from).random(random), gbp(amount))
                1 -> Transaction.transfer(id("c$index"), from, (wallets - from).random(random), usd(amount))
                else -> Transaction.exchange(id("c$index"), from, sell = gbp(amount), rate = poundsToDollars, desk = desk)
            }
            (built as Success).value
        }

        val outcome = (runtime.runSync(Effect.partition(transactions, Concurrency.bounded(16)) { post.handle(it) }) as Success).value

        val holdings = ledger.holdings()
        assertEquals(400, outcome.successes.size + outcome.failures.size)
        assertEquals(mapOf(Currency.GBP to 0L, Currency.USD to 0L, Currency.EUR to 0L), totals())
        assertTrue(wallets.all { wallet -> Currency.entries.all { holdings.getValue(wallet).of(it).minor >= 0 } })
        assertEquals(6 + outcome.successes.size, ledger.journalSize())
        assertEquals(holdings, ledger.replayed())
    }
}
