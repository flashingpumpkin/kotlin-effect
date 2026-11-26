package ledger

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.flatMap
import dev.forkhandles.result4k.map
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Schedule
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.retryWhile

@JvmInline value class AccountId(val value: String) {
    companion object {
        val WORLD = AccountId("world")
    }
}

@JvmInline value class TransactionId(val value: String)

enum class Currency { GBP, USD, EUR }

data class Money(val minor: Long, val currency: Currency) {
    val isPositive: Boolean get() = minor > 0
}

data class ExchangeRate(val from: Currency, val to: Currency, val per10000: Long) {
    fun quote(sell: Money): Result<Money, LedgerError> =
        if (sell.currency != from) Failure(LedgerError.RateDoesNotApply(this, sell.currency))
        else Success(Money(sell.minor * per10000 / 10_000, to))
}

sealed interface LedgerError {
    data class NothingToMove(val transaction: TransactionId) : LedgerError
    data class InvalidMovement(val movement: Movement) : LedgerError
    data class RateDoesNotApply(val rate: ExchangeRate, val currency: Currency) : LedgerError
    data class UnknownAccount(val account: AccountId) : LedgerError
    data class InsufficientFunds(val account: AccountId, val available: Money) : LedgerError
    data class AlreadyPosted(val transaction: TransactionId) : LedgerError
    data object Conflict : LedgerError
}

data class Movement(val from: AccountId, val to: AccountId, val amount: Money) {
    val isValid: Boolean get() = from != to && amount.isPositive

    fun reversed(): Movement = Movement(to, from, amount)
}

class Transaction private constructor(val id: TransactionId, val movements: List<Movement>) {
    val accounts: Set<AccountId> get() = movements.flatMap { listOf(it.from, it.to) }.toSet()

    fun reversal(id: TransactionId): Transaction = Transaction(id, movements.reversed().map { it.reversed() })

    companion object {
        fun of(id: TransactionId, movements: List<Movement>): Result<Transaction, LedgerError> =
            if (movements.isEmpty()) Failure(LedgerError.NothingToMove(id))
            else movements.firstOrNull { !it.isValid }?.let { Failure(LedgerError.InvalidMovement(it)) } ?: Success(Transaction(id, movements))

        fun deposit(id: TransactionId, into: AccountId, amount: Money) = of(id, listOf(Movement(AccountId.WORLD, into, amount)))

        fun withdrawal(id: TransactionId, from: AccountId, amount: Money) = of(id, listOf(Movement(from, AccountId.WORLD, amount)))

        fun transfer(id: TransactionId, from: AccountId, to: AccountId, amount: Money) = of(id, listOf(Movement(from, to, amount)))

        fun exchange(id: TransactionId, account: AccountId, sell: Money, rate: ExchangeRate, desk: AccountId): Result<Transaction, LedgerError> =
            rate.quote(sell).flatMap { buy -> of(id, listOf(Movement(account, desk, sell), Movement(desk, account, buy))) }
    }
}

enum class Overdraft { Forbidden, Unlimited }

data class Holdings(private val minorByCurrency: Map<Currency, Long> = emptyMap()) {
    val currencies: Set<Currency> get() = minorByCurrency.keys

    fun of(currency: Currency): Money = Money(minorByCurrency[currency] ?: 0, currency)

    fun covers(amount: Money): Boolean = amount.minor <= of(amount.currency).minor

    operator fun plus(amount: Money): Holdings = with(of(amount.currency).minor + amount.minor, amount.currency)

    operator fun minus(amount: Money): Holdings = with(of(amount.currency).minor - amount.minor, amount.currency)

    private fun with(minor: Long, currency: Currency): Holdings =
        Holdings(if (minor == 0L) minorByCurrency - currency else minorByCurrency + (currency to minor))
}

data class Account(val id: AccountId, val holdings: Holdings, val overdraft: Overdraft, val version: Int) {
    fun debit(amount: Money): Result<Account, LedgerError> =
        if (overdraft == Overdraft.Forbidden && !holdings.covers(amount)) Failure(LedgerError.InsufficientFunds(id, holdings.of(amount.currency)))
        else Success(copy(holdings = holdings - amount))

    fun credit(amount: Money): Account = copy(holdings = holdings + amount)
}

data class Posted(val transaction: Transaction, val accounts: List<Account>)

data class Balances(private val accounts: Map<AccountId, Account>) {
    fun post(transaction: Transaction): Result<Posted, LedgerError> {
        val start: Result<Balances, LedgerError> = Success(this)
        return transaction.movements.fold(start) { balances, movement -> balances.flatMap { it.move(movement) } }
            .map { Posted(transaction, it.accounts.values.toList()) }
    }

    fun holdingsOf(id: AccountId): Holdings = accounts.getValue(id).holdings

    private fun move(movement: Movement): Result<Balances, LedgerError> {
        val from = accounts[movement.from] ?: return Failure(LedgerError.UnknownAccount(movement.from))
        val to = accounts[movement.to] ?: return Failure(LedgerError.UnknownAccount(movement.to))
        return from.debit(movement.amount).map { debited -> Balances(accounts + (debited.id to debited) + (to.id to to.credit(movement.amount))) }
    }

    companion object {
        fun of(accounts: List<Account>): Balances = Balances(accounts.associateBy { it.id })
    }
}

interface Accounts { fun find(ids: Set<AccountId>): Effect<Balances, Nothing> }
interface Journal { fun commit(posted: Posted): Effect<Unit, LedgerError> }

class PostTransaction(private val accounts: Accounts, private val journal: Journal) {
    fun handle(transaction: Transaction): Effect<Posted, LedgerError> =
        attempt(transaction).retryWhile(Schedule.recurs(10)) { it is LedgerError.Conflict }

    private fun attempt(transaction: Transaction): Effect<Posted, LedgerError> = effect {
        val balances = accounts.find(transaction.accounts).bind()

        val posted = Effect.fromResult(balances.post(transaction)).bind()

        journal.commit(posted).bind()
        posted
    }
}
