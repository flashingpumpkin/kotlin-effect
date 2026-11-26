package cashposition

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.allValues
import dev.forkhandles.result4k.map
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.all
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.forEachDiscard
import io.effectivelabs.effect.partition

@JvmInline value class CompanyId(val value: String)
@JvmInline value class Institution(val value: String)

@JvmInline value class Sterling(val pence: Long) {
    operator fun plus(other: Sterling) = Sterling(pence + other.pence)
    operator fun minus(other: Sterling) = Sterling(pence - other.pence)
}

fun Iterable<Sterling>.total(): Sterling = fold(Sterling(0), Sterling::plus)

enum class Currency { GBP, USD, EUR }
enum class AccountKind { Current, Savings, CreditLine }

data class Money(val minor: Long, val currency: Currency)
data class LinkExpired(val institution: Institution)

sealed interface PositionError {
    data object NothingReachable : PositionError
    data class NoRate(val currency: Currency) : PositionError
}

class ExchangeRates(private val penceFor100: Map<Currency, Long>) {
    fun sterling(money: Money): Result<Sterling, PositionError> =
        penceFor100[money.currency]?.let { Success(Sterling(money.minor * it / 100)) } ?: Failure(PositionError.NoRate(money.currency))
}

data class BankAccount(val institution: Institution, val kind: AccountKind, val balance: Money) {
    fun valued(rates: ExchangeRates): Result<ValuedAccount, PositionError> = rates.sterling(balance).map { ValuedAccount(institution, kind, it) }
}

data class ValuedAccount(val institution: Institution, val kind: AccountKind, val value: Sterling) {
    val isCredit: Boolean get() = kind == AccountKind.CreditLine
}

data class Holdings(val linked: List<Institution>, val accounts: List<BankAccount>, val unreachable: List<Institution>) {
    fun valued(rates: ExchangeRates): Result<CashPosition, PositionError> =
        if (unreachable.size == linked.size) Failure(PositionError.NothingReachable)
        else accounts.map { it.valued(rates) }.allValues().map { CashPosition.of(it, unreachable) }
}

data class CashPosition(val cash: Sterling, val drawn: Sterling, val cashByInstitution: Map<Institution, Sterling>, val stale: List<Institution>) {
    val net: Sterling get() = cash - drawn

    companion object {
        fun of(accounts: List<ValuedAccount>, stale: List<Institution>): CashPosition {
            val (credit, deposits) = accounts.partition { it.isCredit }
            return CashPosition(
                cash = deposits.map { it.value }.total(),
                drawn = credit.map { it.value }.total(),
                cashByInstitution = deposits.groupBy { it.institution }.mapValues { (_, held) -> held.map { it.value }.total() },
                stale = stale,
            )
        }
    }
}

interface BankFeeds {
    fun linked(company: CompanyId): Effect<List<Institution>, Nothing>
    fun accounts(institution: Institution): Effect<List<BankAccount>, LinkExpired>
    fun requestReconnect(company: CompanyId, institution: Institution): Effect<Unit, Nothing>
}
interface RateSource { fun today(): Effect<ExchangeRates, Nothing> }
interface Positions { fun save(company: CompanyId, position: CashPosition): Effect<Unit, Nothing> }

class RefreshCashPosition(private val feeds: BankFeeds, private val rates: RateSource, private val positions: Positions) {
    fun handle(company: CompanyId): Effect<CashPosition, PositionError> = effect {
        val linked = feeds.linked(company).bind()
        val (holdings, rates) = Effect.all(
            Effect.partition(linked, Concurrency.bounded(4)) { feeds.accounts(it) },
            rates.today(),
            Concurrency.Unbounded,
        ) { answers, rates -> Holdings(linked, answers.successes.flatten(), answers.failures.map { it.institution }) to rates }.bind()

        val position = Effect.fromResult(holdings.valued(rates)).bind()

        positions.save(company, position).bind()
        Effect.forEachDiscard(position.stale) { feeds.requestReconnect(company, it) }.bind()
        position
    }
}
