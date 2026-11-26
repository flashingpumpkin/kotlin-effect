package shop

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.map
import io.effectivelabs.effect.*
import io.effectivelabs.effect.test.TestRuntime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

class FixedCatalogue(private val prices: Map<Sku, Money>) : Catalogue {
    override fun price(line: Line): Effect<PricedLine, UnknownSku> =
        Effect.fromNullable(prices[line.sku]) { UnknownSku(line.sku) }.map { PricedLine(line.sku, line.quantity, it) }
}

class InMemoryInventory(stock: Map<Sku, Int>) : Inventory {
    private val available = stock.toMutableMap()
    fun availableOf(sku: Sku): Int = available.getValue(sku)

    override fun reserve(line: PricedLine): Effect<Reservation, CheckoutError.OutOfStock> =
        Effect.sync { available.getValue(line.sku) }.flatMap { inStock ->
            if (inStock < line.quantity.value) Effect.fail(CheckoutError.OutOfStock(line.sku))
            else Effect.sync { available[line.sku] = inStock - line.quantity.value; Reservation(line.sku, line.quantity) }
        }

    override fun release(reservation: Reservation): Effect<Unit, Nothing> =
        Effect.sync { available[reservation.sku] = available.getValue(reservation.sku) + reservation.quantity.value }
}

class TrustingFraudScreen : FraudScreen {
    override fun clear(customer: CustomerId, amount: Money): Effect<Unit, CheckoutError.FraudSuspected> = Effect.unit
}

class ScriptedProvider(private val charges: (attempt: Int) -> Effect<Charge, CheckoutError>) : PaymentProvider {
    var chargeAttempts = 0
        private set

    override fun charge(order: OrderId, customer: CustomerId, amount: Money): Effect<Charge, CheckoutError> =
        Effect.sync { ++chargeAttempts }.flatMap(charges)
    override fun refund(order: OrderId, charge: Charge): Effect<Refund, CheckoutError.ProviderUnavailable> =
        Effect.success(Refund(charge.payment, charge.amount))
    override fun status(payment: PaymentId): Effect<PaymentStatus, CheckoutError.ProviderUnavailable> =
        Effect.success(PaymentStatus.Settled)
}

class SilentWebhooks : PaymentWebhooks {
    override fun settled(payment: PaymentId): Effect<PaymentStatus, Nothing> = Effect.never
}

class InMemoryOrders : Orders {
    private val byId = mutableMapOf<OrderId, Order>()
    override fun find(id: OrderId): Effect<Order, CheckoutError.OrderNotFound> =
        Effect.sync { byId[id] }.flatMap { Effect.fromNullable(it) { CheckoutError.OrderNotFound(id) } }
    override fun <T : Order> save(order: T): Effect<T, Nothing> = Effect.sync { byId[order.id] = order; order }
    override fun awaitingRefund(): Effect<List<OrderId>, Nothing> = Effect.sync { byId.keys.toList() }
}

class PlaceOrderTest {
    private val tea = Sku("tea")
    private val charge = Charge(PaymentId("pay_1"), Money(1_500))
    private val command = PlaceOrderCommand(OrderId("ord_1"), CustomerId("cus_1"), listOf(Line(tea, Quantity(3))))
    private val outage = CheckoutError.ProviderUnavailable(IllegalStateException("503"))

    private fun placeOrder(inventory: Inventory, provider: PaymentProvider) = PlaceOrder(
        FixedCatalogue(mapOf(tea to Money(500))),
        inventory,
        TrustingFraudScreen(),
        Payments(provider, SilentWebhooks()),
        InMemoryOrders(),
    )

    @Test
    fun `rides out two provider outages and takes the payment once`() {
        val provider = ScriptedProvider { attempt -> if (attempt <= 2) Effect.fail(outage) else Effect.success(charge) }
        val runtime = TestRuntime.create()

        val result = runtime.runSync(placeOrder(InMemoryInventory(mapOf(tea to 10)), provider).handle(command))

        assertEquals(Success(charge), result.map { it.charge })
        assertEquals(3, provider.chargeAttempts)
    }

    @Test
    fun `returns held stock when the card is declined`() {
        val declined = CheckoutError.CardDeclined(DeclineReason.InsufficientFunds)
        val inventory = InMemoryInventory(mapOf(tea to 10))
        val runtime = TestRuntime.create()

        val result = runtime.runSync(placeOrder(inventory, ScriptedProvider { Effect.fail(declined) }).handle(command))

        assertEquals(Failure(declined), result)
        assertEquals(10, inventory.availableOf(tea))
    }

    @Test
    fun `gives up after ten seconds when the provider hangs`() {
        val inventory = InMemoryInventory(mapOf(tea to 10))
        val runtime = TestRuntime.create()

        val result = runtime.runSync(placeOrder(inventory, ScriptedProvider { Effect.never }).handle(command))

        assertEquals(Failure(CheckoutError.ProviderTimedOut), result)
        assertEquals(10.seconds, runtime.clock.elapsed())
        assertEquals(10, inventory.availableOf(tea))
    }
}
