package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Admission
import io.effectivelabs.effect.CircuitBreaker
import io.effectivelabs.effect.CircuitStore
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.InMemoryCircuitStore
import io.effectivelabs.effect.InMemoryRateLimitStore
import io.effectivelabs.effect.RateLimitStore
import io.effectivelabs.effect.RateLimiter
import io.effectivelabs.effect.Schedule
import io.effectivelabs.effect.optimistic
import io.effectivelabs.effect.tap
import io.effectivelabs.effect.test.TestRuntime
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ResilienceDocs {
    sealed interface PaymentError {
        data object Unavailable : PaymentError
        data object CardDeclined : PaymentError
        data class CircuitOpen(val until: Instant) : PaymentError
    }

    class PaymentProvider {
        val calls = AtomicInteger()
        var answer: Effect<String, PaymentError> = Effect.success("charged")

        fun charge(): Effect<String, PaymentError> = Effect.defer {
            calls.incrementAndGet()
            answer
        }
    }

    class WatchedCircuitStore(private val inner: CircuitStore = InMemoryCircuitStore()) : CircuitStore {
        val admissions = CopyOnWriteArrayList<Admission>()

        override fun admit(key: String, now: Instant, openFor: Duration): Effect<Admission, Nothing> =
            inner.admit(key, now, openFor).tap { admission -> Effect.sync { admissions += admission } }

        override fun record(key: String, now: Instant, succeeded: Boolean, threshold: Int, openFor: Duration): Effect<Unit, Nothing> =
            inner.record(key, now, succeeded, threshold, openFor)
    }

    class WatchedRateLimitStore(private val inner: RateLimitStore = InMemoryRateLimitStore()) : RateLimitStore {
        val waits = CopyOnWriteArrayList<Duration>()

        override fun take(key: String, now: Instant, capacity: Int, interval: Duration): Effect<Duration, Nothing> =
            inner.take(key, now, capacity, interval).tap { wait -> Effect.sync { waits += wait } }
    }

    sealed interface AccountError {
        data object Stale : AccountError
        data object InsufficientFunds : AccountError
    }

    data class Account(val balance: Int, val version: Int) {
        fun withdraw(pence: Int): Result<Account, AccountError> =
            if (pence <= balance) Success(copy(balance = balance - pence)) else Failure(AccountError.InsufficientFunds)
    }

    class AccountStore(initial: Account) {
        private val row = AtomicReference(initial)
        val reads = AtomicInteger()
        var rivalDeposits = emptyList<Int>()

        fun find(): Effect<Account, AccountError> = Effect.sync {
            reads.incrementAndGet()
            val read = row.get()
            rivalDeposits.firstOrNull()?.let { pence -> row.set(read.copy(balance = read.balance + pence, version = read.version + 1)) }
            rivalDeposits = rivalDeposits.drop(1)
            read
        }

        fun save(read: Account, next: Account): Effect<Account, AccountError> = Effect.defer {
            val saved = next.copy(version = read.version + 1)
            if (row.compareAndSet(read, saved)) Effect.success(saved) else Effect.fail(AccountError.Stale)
        }
    }

    private val runtime = TestRuntime.create()

    @Test
    fun `limit waits on the clock for a token`() {
        val exchange = RateLimiter(limit = 2, per = 1.seconds)
        val quote: Effect<String, Nothing> = Effect.success("GBP/USD 1.27")

        repeat(3) { runtime.runSync(exchange.limit("quotes", quote)) }

        assertEquals(500.milliseconds, runtime.clock.elapsed())
    }

    @Test
    fun `limitOrElse runs the alternative instead of waiting`() {
        val exchange = RateLimiter(limit = 2, per = 1.seconds)
        val quote: Effect<String, Nothing> = Effect.success("GBP/USD 1.27")
        fun quoteOrRetryLater() = exchange.limitOrElse("quotes", quote) { wait -> Effect.success("try again in $wait") }

        val answers = List(3) { runtime.runSync(quoteOrRetryLater()) }

        assertEquals(listOf(Success("GBP/USD 1.27"), Success("GBP/USD 1.27"), Success("try again in 500ms")), answers)
        assertEquals(Duration.ZERO, runtime.clock.elapsed())
    }

    @Test
    fun `each key has a bucket of its own`() {
        val perAccount = RateLimiter(limit = 1, per = 1.seconds)
        fun export(account: String) = perAccount.limitOrElse(account, Effect.success("exported $account")) { Effect.success("limited $account") }

        val answers = listOf(export("acc-1"), export("acc-1"), export("acc-2")).map { runtime.runSync(it) }

        assertEquals(listOf(Success("exported acc-1"), Success("limited acc-1"), Success("exported acc-2")), answers)
    }

    @Test
    fun `burst lets a full bucket run several at once`() {
        val emails = RateLimiter(limit = 1, per = 1.seconds, burst = 3)
        val send: Effect<String, Nothing> = Effect.success("sent")

        repeat(3) { runtime.runSync(emails.limit("smtp", send)) }
        val afterBurst = runtime.clock.elapsed()
        runtime.runSync(emails.limit("smtp", send))

        assertEquals(Duration.ZERO, afterBurst)
        assertEquals(1.seconds, runtime.clock.elapsed())
    }

    @Test
    fun `a rate limit store is a port`() {
        val store = WatchedRateLimitStore()
        val exchange = RateLimiter(limit = 2, per = 1.seconds, store = store)

        repeat(3) { runtime.runSync(exchange.limit("quotes", Effect.success("GBP/USD 1.27"))) }

        assertEquals(listOf(Duration.ZERO, Duration.ZERO, 500.milliseconds, Duration.ZERO), store.waits)
    }

    @Test
    fun `the circuit opens after failures in a row`() {
        val provider = PaymentProvider()
        val breaker = CircuitBreaker(failureThreshold = 3, openFor = 30.seconds)
        val charge = breaker.protect("payments", provider.charge(), refused = { PaymentError.CircuitOpen(it) })

        provider.answer = Effect.fail(PaymentError.Unavailable)
        repeat(3) { runtime.runSync(charge) }
        val refused = runtime.runSync(charge)

        assertEquals(Failure(PaymentError.CircuitOpen(Instant.EPOCH.plusSeconds(30))), refused)
        assertEquals(3, provider.calls.get())
    }

    @Test
    fun `a business error leaves the circuit closed`() {
        val provider = PaymentProvider()
        val breaker = CircuitBreaker(failureThreshold = 3, openFor = 30.seconds)
        val charge = breaker.protect("payments", provider.charge(), refused = { PaymentError.CircuitOpen(it) }) { error ->
            error is PaymentError.Unavailable
        }

        provider.answer = Effect.fail(PaymentError.CardDeclined)
        repeat(5) { runtime.runSync(charge) }

        assertEquals(Failure(PaymentError.CardDeclined), runtime.runSync(charge))
        assertEquals(6, provider.calls.get())
    }

    @Test
    fun `one trial goes through after the open time`() {
        val provider = PaymentProvider()
        val breaker = CircuitBreaker(failureThreshold = 1, openFor = 30.seconds)
        val charge = breaker.protect("payments", provider.charge(), refused = { PaymentError.CircuitOpen(it) })
        provider.answer = Effect.fail(PaymentError.Unavailable)
        runtime.runSync(charge)

        runtime.clock.adjust(30.seconds)
        provider.answer = Effect.success("charged")
        val trial = runtime.runSync(charge)
        val afterTrial = runtime.runSync(charge)

        assertEquals(Success("charged"), trial)
        assertEquals(Success("charged"), afterTrial)
    }

    @Test
    fun `each key has a circuit of its own`() {
        val cards = PaymentProvider()
        val wallets = PaymentProvider()
        val breaker = CircuitBreaker(failureThreshold = 1, openFor = 30.seconds)
        cards.answer = Effect.fail(PaymentError.Unavailable)

        runtime.runSync(breaker.protect("cards", cards.charge(), refused = { PaymentError.CircuitOpen(it) }))
        val cardsAgain = runtime.runSync(breaker.protect("cards", cards.charge(), refused = { PaymentError.CircuitOpen(it) }))
        val wallet = runtime.runSync(breaker.protect("wallets", wallets.charge(), refused = { PaymentError.CircuitOpen(it) }))

        assertEquals(Failure(PaymentError.CircuitOpen(Instant.EPOCH.plusSeconds(30))), cardsAgain)
        assertEquals(Success("charged"), wallet)
    }

    @Test
    fun `a circuit store answers with an admission`() {
        val provider = PaymentProvider()
        val store = WatchedCircuitStore()
        val breaker = CircuitBreaker(failureThreshold = 1, openFor = 30.seconds, store = store)
        val charge = breaker.protect("payments", provider.charge(), refused = { PaymentError.CircuitOpen(it) })

        provider.answer = Effect.fail(PaymentError.Unavailable)
        runtime.runSync(charge)
        runtime.runSync(charge)
        runtime.clock.adjust(30.seconds)
        runtime.runSync(charge)

        assertEquals(
            listOf(Admission.Allowed, Admission.Refused(Instant.EPOCH.plusSeconds(30)), Admission.Trial),
            store.admissions,
        )
    }

    @Test
    fun `optimistic runs read, decide and write again when the write is stale`() {
        val accounts = AccountStore(Account(balance = 1_000, version = 1))
        accounts.rivalDeposits = listOf(500)

        val withdrawal: Effect<Account, AccountError> = Effect.optimistic(
            read = accounts.find(),
            decide = { account -> account.withdraw(300) },
            write = { read, withdrawn -> accounts.save(read, withdrawn) },
        ) { error -> error is AccountError.Stale }

        assertEquals(Success(Account(balance = 1_200, version = 3)), runtime.runSync(withdrawal))
        assertEquals(2, accounts.reads.get())
    }

    @Test
    fun `optimistic fails at once on any other error`() {
        val accounts = AccountStore(Account(balance = 100, version = 1))

        val withdrawal: Effect<Account, AccountError> = Effect.optimistic(
            read = accounts.find(),
            decide = { account -> account.withdraw(300) },
            write = { read, withdrawn -> accounts.save(read, withdrawn) },
        ) { error -> error is AccountError.Stale }

        assertEquals(Failure(AccountError.InsufficientFunds), runtime.runSync(withdrawal))
        assertEquals(1, accounts.reads.get())
    }

    @Test
    fun `optimistic gives up when the schedule ends`() {
        val accounts = AccountStore(Account(balance = 1_000, version = 1))
        accounts.rivalDeposits = List(10) { 10 }

        val withdrawal: Effect<Account, AccountError> = Effect.optimistic(
            read = accounts.find(),
            decide = { account -> account.withdraw(300) },
            write = { read, withdrawn -> accounts.save(read, withdrawn) },
            schedule = Schedule.recurs(2),
        ) { error -> error is AccountError.Stale }

        assertEquals(Failure(AccountError.Stale), runtime.runSync(withdrawal))
        assertEquals(3, accounts.reads.get())
    }

    @Test
    fun `the default schedule retries five times with backoff`() {
        val accounts = AccountStore(Account(balance = 1_000, version = 1))
        accounts.rivalDeposits = List(10) { 10 }

        val withdrawal: Effect<Account, AccountError> = Effect.optimistic(
            read = accounts.find(),
            decide = { account -> account.withdraw(300) },
            write = { read, withdrawn -> accounts.save(read, withdrawn) },
        ) { error -> error is AccountError.Stale }

        assertEquals(Failure(AccountError.Stale), runtime.runSync(withdrawal))
        assertEquals(6, accounts.reads.get())
        assertTrue(runtime.clock.elapsed() > Duration.ZERO)
    }
}
