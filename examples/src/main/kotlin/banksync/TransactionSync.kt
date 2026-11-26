package banksync

import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Schedule
import io.effectivelabs.effect.all
import io.effectivelabs.effect.and
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.retryWhile
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

@JvmInline value class CompanyId(val value: String)
@JvmInline value class AccountId(val value: String)
@JvmInline value class TransactionId(val value: String)
@JvmInline value class Cursor(val value: String)
@JvmInline value class Money(val pence: Long)

enum class Direction { In, Out }
enum class Category { Infrastructure, Payroll, Transfer, Uncategorised }

data class BankTransaction(
    val id: TransactionId,
    val account: AccountId,
    val postedOn: LocalDate,
    val direction: Direction,
    val amount: Money,
    val description: String,
) {
    fun mirrors(other: BankTransaction): Boolean =
        account != other.account && direction != other.direction && amount == other.amount &&
            abs(ChronoUnit.DAYS.between(postedOn, other.postedOn)) <= 3
}

data class Rule(val keyword: String, val category: Category) {
    fun matches(transaction: BankTransaction): Boolean = keyword in transaction.description
}

class CategoryRules(private val rules: List<Rule>) {
    fun categoryOf(transaction: BankTransaction): Category = rules.firstOrNull { it.matches(transaction) }?.category ?: Category.Uncategorised
}

data class Delta(val account: AccountId, val added: List<BankTransaction>, val removed: List<TransactionId>, val next: Cursor)

data class LedgerEntry(val transaction: BankTransaction, val category: Category)
data class LedgerChange(val upserts: List<LedgerEntry>, val removals: List<TransactionId>, val cursors: Map<AccountId, Cursor>)

class SyncBatch(private val deltas: List<Delta>) {
    val transactions: List<BankTransaction> = deltas.flatMap { it.added }.associateBy { it.id }.values.toList()

    private val retired: List<TransactionId> = deltas.flatMap { it.removed }.distinct() - transactions.map { it.id }.toSet()

    private val cursors: Map<AccountId, Cursor> = deltas.associate { it.account to it.next }

    fun internalTransfers(): Set<TransactionId> =
        transactions.filter { it.direction == Direction.Out }
            .flatMap { out -> transactions.firstOrNull(out::mirrors)?.let { listOf(out.id, it.id) }.orEmpty() }
            .toSet()

    fun categories(rules: CategoryRules): Map<TransactionId, Category> = transactions.associate { it.id to rules.categoryOf(it) }

    fun change(transfers: Set<TransactionId>, categories: Map<TransactionId, Category>): LedgerChange = LedgerChange(
        transactions.map { LedgerEntry(it, if (it.id in transfers) Category.Transfer else categories.getValue(it.id)) },
        retired,
        cursors,
    )

    fun classifiedBy(rules: CategoryRules): LedgerChange = change(internalTransfers(), categories(rules))
}

sealed interface SyncError {
    data class FeedUnavailable(val account: AccountId) : SyncError
    data class LinkExpired(val account: AccountId) : SyncError
}

interface BankFeed { fun since(account: AccountId, cursor: Cursor): Effect<Delta, SyncError> }
interface Ledger {
    fun cursors(company: CompanyId): Effect<Map<AccountId, Cursor>, Nothing>
    fun apply(company: CompanyId, change: LedgerChange): Effect<Unit, Nothing>
}
interface RuleBook { fun of(company: CompanyId): Effect<CategoryRules, Nothing> }

class SyncTransactions(private val feed: BankFeed, private val ledger: Ledger, private val ruleBook: RuleBook) {
    private val backoff = Schedule.exponential(200.milliseconds) and Schedule.recurs(3)

    fun handle(company: CompanyId): Effect<LedgerChange, SyncError> = effect {
        val (cursors, rules) = Effect.all(ledger.cursors(company), ruleBook.of(company), Concurrency.Unbounded) { cursors, rules ->
            cursors to rules
        }.bind()
        val batch = Effect.forEach(cursors.toList(), Concurrency.bounded(4)) { (account, cursor) ->
            feed.since(account, cursor).retryWhile(backoff) { it is SyncError.FeedUnavailable }
        }.map(::SyncBatch).bind()

        val change = batch.classifiedBy(rules)

        ledger.apply(company, change).bind()
        change
    }
}
