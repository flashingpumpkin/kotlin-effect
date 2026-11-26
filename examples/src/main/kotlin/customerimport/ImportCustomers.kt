package customerimport

import dev.forkhandles.result4k.map
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Schedule
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.retryWhile
import java.time.Instant

sealed interface ImportError {
    data object ProviderUnavailable : ImportError
    data class ProviderRefused(val status: Int) : ImportError
    data object UnreadableResponse : ImportError
    data object Conflict : ImportError
}

interface CustomerProvider {
    fun pageCount(since: Instant): Effect<Int, ImportError>
    fun page(since: Instant, number: Int): Effect<List<ProviderRecord>, ImportError>
}

interface Customers {
    fun matching(externalIds: Set<ExternalId>, emails: Set<Email>): Effect<List<Customer>, Nothing>
    fun apply(plan: ImportPlan): Effect<Unit, ImportError>
}

interface ImportCursor {
    fun read(): Effect<Instant, Nothing>
    fun advance(to: Instant): Effect<Unit, Nothing>
}

interface Transactions { fun <A, E> inTransaction(effect: Effect<A, E>): Effect<A, E> }

class ImportCustomers(
    private val provider: CustomerProvider,
    private val customers: Customers,
    private val cursor: ImportCursor,
    private val transactions: Transactions,
) {
    fun handle(): Effect<ImportPlan, ImportError> = effect {
        val since = cursor.read().bind()
        val batch = fetch(since).bind()
        transactions.inTransaction(reconcile(batch, since)).retryWhile(Schedule.recurs(5)) { it is ImportError.Conflict }.bind()
    }

    private fun fetch(since: Instant): Effect<ImportBatch, ImportError> = effect {
        val pages = provider.pageCount(since).bind()
        Effect.forEach((1..pages).toList(), Concurrency.bounded(4)) { provider.page(since, it) }.map { ImportBatch(it.flatten()) }.bind()
    }

    private fun reconcile(batch: ImportBatch, since: Instant): Effect<ImportPlan, ImportError> = effect {
        val existing = customers.matching(batch.externalIds, batch.emails).bind()

        val plan = batch.plannedAgainst(Directory(existing))

        customers.apply(plan).bind()
        cursor.advance(batch.cursorAfter(since)).bind()
        plan
    }
}
