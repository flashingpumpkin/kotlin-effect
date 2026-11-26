package shop

import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.exposed.ExposedEffects
import org.jetbrains.exposed.v1.jdbc.Database
import shop.exposed.ExposedCatalogue
import shop.exposed.ExposedFraudScreen
import shop.exposed.ExposedInventory
import shop.exposed.ExposedOrders
import shop.exposed.ShopTables
import shop.gateway.Attempts
import shop.gateway.CardScript
import shop.gateway.GatewayPaymentProvider
import shop.gateway.PaymentSettlements
import shop.gateway.SandboxCardGateway

fun main() {
    val exposed = ExposedEffects(Database.connect("jdbc:h2:mem:standalone-checkout;DB_CLOSE_DELAY=-1", "org.h2.Driver"))
    val tables = ShopTables()
    val catalogue = ExposedCatalogue(exposed, tables)
    val inventory = ExposedInventory(exposed, tables)
    val fraud = ExposedFraudScreen(exposed, tables, StarterRange.fraudCeiling)
    val orders = ExposedOrders(exposed, tables)
    val gateway = SandboxCardGateway()
    val payments = Payments(GatewayPaymentProvider(gateway), PaymentSettlements())
    val placeOrder = PlaceOrder(catalogue, inventory, fraud, payments, orders)
    val refundOrder = RefundOrder(orders, payments)
    val refundBacklog = RefundBacklog(orders, refundOrder)

    val ada = CustomerId("cus_ada")
    val grace = CustomerId("cus_grace")
    val tea = Line(StarterRange.Tea.sku, Quantity(2))
    val teapot = Line(StarterRange.Teapot.sku, Quantity(1))

    EffectRuntime.create().use { runtime ->
        runtime.runSync(tables.create(exposed))
        runtime.runSync(catalogue.list(StarterRange.prices()))
        runtime.runSync(inventory.restock(StarterRange.stock()))
        println("Placed:   ${runtime.runSync(placeOrder.handle(PlaceOrderCommand(OrderId("ord_1"), ada, listOf(tea))))}")
        println("Refunded: ${runtime.runSync(refundOrder.handle(OrderId("ord_1")))}")
        println("Placed:   ${runtime.runSync(placeOrder.handle(PlaceOrderCommand(OrderId("ord_2"), ada, listOf(tea, teapot))))}")
        println("Placed:   ${runtime.runSync(placeOrder.handle(PlaceOrderCommand(OrderId("ord_3"), grace, listOf(teapot))))}")
        gateway.script(grace, CardScript.Unavailable(Attempts(10)))
        println("Backlog:  ${runtime.runSync(refundBacklog.drain())}")
        println("Teapots:  ${runtime.runSync(inventory.available(StarterRange.Teapot.sku))}")
    }
}
