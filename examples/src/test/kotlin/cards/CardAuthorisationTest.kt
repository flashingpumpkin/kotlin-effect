package cards

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.forEach
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals

class CardAuthorisationTest {
    private val id = CardId("card-1")
    private val policy = SpendPolicy(blocked = setOf(MerchantCategory.Gambling), receiptRequiredFrom = Money(7_500))
    private val declined = CopyOnWriteArrayList<List<DeclineReason>>()

    private fun card(spent: Long) = Card(id, version = 1, CardStatus.Active, transactionLimit = Money(50_000), MonthlyBudget(Money(200_000), Money(spent)))

    private fun useCase(stored: AtomicReference<Card>) = AuthorisePurchase(
        object : Cards {
            override fun find(id: CardId) = Effect.sync { stored.get() }
            override fun save(card: Card): Effect<Unit, StaleCard> = Effect.defer {
                val current = stored.get()
                if (current.version == card.version && stored.compareAndSet(current, card.copy(version = card.version + 1))) Effect.unit
                else Effect.fail(StaleCard)
            }
        },
        object : Policies { override fun current() = Effect.success(policy) },
        object : Declines { override fun record(purchase: Purchase, reasons: List<DeclineReason>) = Effect.sync { declined += reasons; Unit } },
    )

    @Test
    fun `the card decides with a plain method call`() {
        val approved = card(spent = 180_000).authorise(Purchase(id, Money(12_000), MerchantCategory.Software), policy)
        assertEquals(Authorisation.Approved(card(spent = 192_000), receiptRequired = true), approved)

        val refused = card(spent = 180_000).authorise(Purchase(id, Money(60_000), MerchantCategory.Gambling), policy)
        assertEquals(
            Authorisation.Declined(
                listOf(
                    DeclineReason.CategoryBlocked(MerchantCategory.Gambling),
                    DeclineReason.OverTransactionLimit(Money(50_000)),
                    DeclineReason.OverMonthlyBudget(Money(20_000)),
                ),
            ),
            refused,
        )
    }

    @Test
    fun `an approval saves the card with the money spent`() {
        val stored = AtomicReference(card(spent = 180_000))

        val result = EffectRuntime.create().runSync(useCase(stored).handle(Purchase(id, Money(12_000), MerchantCategory.Software)))

        assertEquals(Success(Authorisation.Approved(card(spent = 192_000), receiptRequired = true)), result)
        assertEquals(card(spent = 192_000).copy(version = 2), stored.get())
    }

    @Test
    fun `ten purchases at once never overspend the budget`() {
        val runtime = EffectRuntime.create()
        repeat(200) {
            declined.clear()
            val stored = AtomicReference(card(spent = 0))
            val purchases = List(10) { Purchase(id, Money(50_000), MerchantCategory.Travel) }

            val result = runtime.runSync(Effect.forEach(purchases, Concurrency.Unbounded) { useCase(stored).handle(it) })

            val outcomes = (result as Success).value
            assertEquals(4, outcomes.count { it is Authorisation.Approved })
            assertEquals(6, declined.size)
            assertEquals(Money(200_000), stored.get().budget.spent)
        }
    }
}
