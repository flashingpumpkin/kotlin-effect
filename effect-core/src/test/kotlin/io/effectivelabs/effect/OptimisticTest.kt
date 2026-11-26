package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class OptimisticTest {
    private sealed interface AccountError {
        data object Stale : AccountError
        data object StoreDown : AccountError
        data class Insufficient(val balance: Int) : AccountError
    }

    private data class Account(val balance: Int, val version: Int) {
        fun withdraw(amount: Int): Result<Account, AccountError> =
            if (amount > balance) Failure(AccountError.Insufficient(balance)) else Success(copy(balance = balance - amount))
    }

    private class Store(initial: Account) {
        val stored = AtomicReference(initial)
        val reads = AtomicInteger()
        val writes = AtomicInteger()
        var interference = 0
        var down = false

        val find: Effect<Account, AccountError> = Effect.sync {
            reads.incrementAndGet()
            stored.get()
        }

        fun save(account: Account): Effect<Account, AccountError> = Effect.defer {
            writes.incrementAndGet()
            if (interference > 0) {
                interference--
                stored.updateAndGet { it.copy(version = it.version + 1) }
            }
            val current = stored.get()
            val next = account.copy(version = account.version + 1)
            when {
                down -> Effect.fail(AccountError.StoreDown)
                current.version == account.version && stored.compareAndSet(current, next) -> Effect.success(next)
                else -> Effect.fail(AccountError.Stale)
            }
        }
    }

    private fun withdraw(store: Store, amount: Int, schedule: Schedule<AccountError, *>? = null): Effect<Account, AccountError> {
        val decide = { account: Account -> account.withdraw(amount) }
        val write = { _: Account, withdrawn: Account -> store.save(withdrawn) }
        return if (schedule == null) Effect.optimistic(store.find, decide, write) { it is AccountError.Stale }
        else Effect.optimistic(store.find, decide, write, schedule) { it is AccountError.Stale }
    }

    @Test
    fun `an uncontended change reads, decides and writes once`() {
        val store = Store(Account(balance = 100, version = 1))

        val result = runWith(FakeClock(), withdraw(store, 30))

        assertEquals(Success(Account(balance = 70, version = 2)), result)
        assertEquals(1, store.reads.get())
        assertEquals(1, store.writes.get())
    }

    @Test
    fun `a stale write reads again and decides on the newer state`() {
        val store = Store(Account(balance = 100, version = 1)).apply { interference = 2 }
        val clock = FakeClock()

        val result = runWith(clock, withdraw(store, 30))

        assertEquals(Success(Account(balance = 70, version = 4)), result)
        assertEquals(3, store.reads.get())
        assertEquals(3, store.writes.get())
        assertEquals(2, clock.delays.size)
    }

    @Test
    fun `an error that is not stale is not retried`() {
        val store = Store(Account(balance = 100, version = 1)).apply { down = true }

        val result = runWith(FakeClock(), withdraw(store, 30))

        assertEquals(Failure(AccountError.StoreDown), result)
        assertEquals(1, store.reads.get())
    }

    @Test
    fun `a refused decision writes nothing`() {
        val store = Store(Account(balance = 10, version = 1))

        val result = runWith(FakeClock(), withdraw(store, 30))

        assertEquals(Failure(AccountError.Insufficient(10)), result)
        assertEquals(0, store.writes.get())
    }

    @Test
    fun `it gives up with the stale error when the schedule ends`() {
        val store = Store(Account(balance = 100, version = 1)).apply { interference = 100 }

        val result = runWith(FakeClock(), withdraw(store, 30, Schedule.recurs(3)))

        assertEquals(Failure(AccountError.Stale), result)
        assertEquals(4, store.reads.get())
        assertEquals(4, store.writes.get())
    }

    @Test
    fun `the default schedule retries five times with growing delays`() {
        val store = Store(Account(balance = 100, version = 1)).apply { interference = 100 }
        val clock = FakeClock()

        val result = runWith(clock, withdraw(store, 30))

        assertEquals(Failure(AccountError.Stale), result)
        assertEquals(6, store.writes.get())
        assertEquals(5, clock.delays.size)
        assertTrue(clock.delays.all { it > 0.milliseconds && it <= 160.milliseconds }, "delays were ${clock.delays}")
    }

    @Test
    fun `fifty fibers changing one record lose no update`() {
        val store = Store(Account(balance = 1_000, version = 1))
        val all = Effect.forEach((1..50).toList(), Concurrency.Unbounded) { withdraw(store, 10, Schedule.forever) }

        val result = EffectRuntime.create().use { it.runSync(all) }

        assertTrue(result is Success)
        assertEquals(Account(balance = 500, version = 51), store.stored.get())
        assertTrue(store.writes.get() >= 50)
    }
}
