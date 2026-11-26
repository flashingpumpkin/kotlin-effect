package cards

import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Schedule
import io.effectivelabs.effect.all
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.retry

@JvmInline value class CardId(val value: String)

@JvmInline value class Money(val pence: Long) : Comparable<Money> {
    operator fun plus(other: Money) = Money(pence + other.pence)
    operator fun minus(other: Money) = Money(pence - other.pence)
    override fun compareTo(other: Money) = pence.compareTo(other.pence)
}

enum class CardStatus { Active, Frozen }
enum class MerchantCategory { Software, Travel, Gambling }

data class Purchase(val card: CardId, val amount: Money, val category: MerchantCategory)

sealed interface DeclineReason {
    data object CardFrozen : DeclineReason
    data class CategoryBlocked(val category: MerchantCategory) : DeclineReason
    data class OverTransactionLimit(val limit: Money) : DeclineReason
    data class OverMonthlyBudget(val remaining: Money) : DeclineReason
}

data class MonthlyBudget(val limit: Money, val spent: Money) {
    val remaining: Money get() = limit - spent

    fun covers(amount: Money): Boolean = amount <= remaining

    fun spend(amount: Money): MonthlyBudget = copy(spent = spent + amount)
}

data class SpendPolicy(val blocked: Set<MerchantCategory>, val receiptRequiredFrom: Money) {
    fun permits(category: MerchantCategory): Boolean = category !in blocked

    fun requiresReceipt(amount: Money): Boolean = amount >= receiptRequiredFrom
}

sealed interface Authorisation {
    data class Approved(val card: Card, val receiptRequired: Boolean) : Authorisation
    data class Declined(val reasons: List<DeclineReason>) : Authorisation
}

data class Card(val id: CardId, val version: Int, val status: CardStatus, val transactionLimit: Money, val budget: MonthlyBudget) {
    fun authorise(purchase: Purchase, policy: SpendPolicy): Authorisation {
        val reasons = buildList {
            if (status == CardStatus.Frozen) add(DeclineReason.CardFrozen)
            if (!policy.permits(purchase.category)) add(DeclineReason.CategoryBlocked(purchase.category))
            if (purchase.amount > transactionLimit) add(DeclineReason.OverTransactionLimit(transactionLimit))
            if (!budget.covers(purchase.amount)) add(DeclineReason.OverMonthlyBudget(budget.remaining))
        }
        return if (reasons.isEmpty()) Authorisation.Approved(spend(purchase.amount), policy.requiresReceipt(purchase.amount))
        else Authorisation.Declined(reasons)
    }

    private fun spend(amount: Money): Card = copy(budget = budget.spend(amount))
}

data object StaleCard

interface Cards {
    fun find(id: CardId): Effect<Card, Nothing>
    fun save(card: Card): Effect<Unit, StaleCard>
}
interface Policies { fun current(): Effect<SpendPolicy, Nothing> }
interface Declines { fun record(purchase: Purchase, reasons: List<DeclineReason>): Effect<Unit, Nothing> }

class AuthorisePurchase(private val cards: Cards, private val policies: Policies, private val declines: Declines) {
    fun handle(purchase: Purchase): Effect<Authorisation, StaleCard> = attempt(purchase).retry(Schedule.recurs(5))

    private fun attempt(purchase: Purchase): Effect<Authorisation, StaleCard> = effect {
        val (card, policy) = Effect.all(cards.find(purchase.card), policies.current(), Concurrency.Unbounded) { card, policy ->
            card to policy
        }.bind()

        val authorisation = card.authorise(purchase, policy)

        when (authorisation) {
            is Authorisation.Approved -> cards.save(authorisation.card).bind()
            is Authorisation.Declined -> declines.record(purchase, authorisation.reasons).bind()
        }
        authorisation
    }
}
