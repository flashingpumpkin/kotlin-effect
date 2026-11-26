package shop.exposed

import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.partition
import io.effectivelabs.effect.test.expectSuccess
import org.junit.jupiter.api.Test
import shop.CheckoutError
import shop.CustomerId
import shop.Line
import shop.Money
import shop.OrderId
import shop.Payments
import shop.PlaceOrder
import shop.PlaceOrderCommand
import shop.Quantity
import shop.Sku
import shop.gateway.GatewayPaymentProvider
import shop.gateway.PaymentSettlements
import shop.gateway.SandboxCardGateway
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConcurrentPlacementTest {
    @Test
    fun `concurrent orders for one sku never take more stock than there is`() {
        EffectRuntime.create().use { runtime ->
            val database = ShopDatabase(runtime)
            val tea = Sku("tea")
            val catalogue = ExposedCatalogue(database.exposed, database.tables).also { runtime.runSync(it.list(mapOf(tea to Money(450)))) }
            val inventory = ExposedInventory(database.exposed, database.tables).also { runtime.runSync(it.restock(mapOf(tea to Quantity(100)))) }
            val placeOrder = PlaceOrder(
                catalogue,
                inventory,
                ExposedFraudScreen(database.exposed, database.tables, Money(1_000_000)),
                Payments(GatewayPaymentProvider(SandboxCardGateway()), PaymentSettlements()),
                ExposedOrders(database.exposed, database.tables),
            )
            val commands = (1..60).map { n ->
                PlaceOrderCommand(OrderId("ord_$n"), CustomerId("cus_$n"), List(4) { Line(tea, Quantity(1)) })
            }

            val outcome = expectSuccess(runtime.runSync(Effect.partition(commands, Concurrency.Unbounded) { placeOrder.handle(it) }))

            val left = expectSuccess(runtime.runSync(inventory.available(tea))).value
            val taken = outcome.successes.sumOf { paid -> paid.reservations.sumOf { it.quantity.value } }
            assertTrue(left >= 0)
            assertEquals(100 - left, taken)
            assertTrue(outcome.failures.all { it == CheckoutError.OutOfStock(tea) })
        }
    }
}
