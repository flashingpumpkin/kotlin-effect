package shop

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.map
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.test.expectSuccess
import io.effectivelabs.effect.timeout
import org.junit.jupiter.api.Test
import shop.exposed.ExposedCatalogue
import shop.exposed.ExposedFraudScreen
import shop.exposed.ExposedInventory
import shop.exposed.ExposedOrders
import shop.exposed.ShopDatabase
import shop.gateway.GatewayPaymentProvider
import shop.gateway.PaymentSettlements
import shop.gateway.SandboxCardGateway
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

abstract class CatalogueContract {
    abstract fun catalogue(runtime: EffectRuntime, prices: Map<Sku, Money>): Catalogue

    private val tea = Sku("tea")

    @Test
    fun `prices a line of a listed product`() {
        val runtime = TestRuntime.create()
        val catalogue = catalogue(runtime, mapOf(tea to Money(450)))

        assertEquals(Success(PricedLine(tea, Quantity(2), Money(450))), runtime.runSync(catalogue.price(Line(tea, Quantity(2)))))
    }

    @Test
    fun `refuses a product it does not list`() {
        val runtime = TestRuntime.create()
        val catalogue = catalogue(runtime, mapOf(tea to Money(450)))

        assertEquals(Failure(UnknownSku(Sku("samovar"))), runtime.runSync(catalogue.price(Line(Sku("samovar"), Quantity(1)))))
    }
}

class FixedCatalogueContractTest : CatalogueContract() {
    override fun catalogue(runtime: EffectRuntime, prices: Map<Sku, Money>): Catalogue = FixedCatalogue(prices)
}

class ExposedCatalogueContractTest : CatalogueContract() {
    override fun catalogue(runtime: EffectRuntime, prices: Map<Sku, Money>): Catalogue {
        val database = ShopDatabase(runtime)
        return ExposedCatalogue(database.exposed, database.tables).also { runtime.runSync(it.list(prices)) }
    }
}

abstract class InventoryContract {
    abstract fun inventory(runtime: EffectRuntime, stock: Map<Sku, Quantity>): Inventory

    private val tea = Sku("tea")

    private fun line(quantity: Int) = PricedLine(tea, Quantity(quantity), Money(450))

    @Test
    fun `reserves what is on the shelf`() {
        val runtime = TestRuntime.create()
        val inventory = inventory(runtime, mapOf(tea to Quantity(5)))

        assertEquals(Success(Reservation(tea, Quantity(5))), runtime.runSync(inventory.reserve(line(5))))
    }

    @Test
    fun `refuses more than is left`() {
        val runtime = TestRuntime.create()
        val inventory = inventory(runtime, mapOf(tea to Quantity(5)))

        runtime.runSync(inventory.reserve(line(3)))

        assertEquals(Failure(CheckoutError.OutOfStock(tea)), runtime.runSync(inventory.reserve(line(3))))
    }

    @Test
    fun `puts released stock back on the shelf`() {
        val runtime = TestRuntime.create()
        val inventory = inventory(runtime, mapOf(tea to Quantity(5)))

        runtime.runSync(inventory.reserve(line(5)).flatMap { inventory.release(it) })

        assertEquals(Success(Reservation(tea, Quantity(5))), runtime.runSync(inventory.reserve(line(5))))
    }
}

class InMemoryInventoryContractTest : InventoryContract() {
    override fun inventory(runtime: EffectRuntime, stock: Map<Sku, Quantity>): Inventory = InMemoryInventory(stock.mapValues { it.value.value })
}

class ExposedInventoryContractTest : InventoryContract() {
    override fun inventory(runtime: EffectRuntime, stock: Map<Sku, Quantity>): Inventory {
        val database = ShopDatabase(runtime)
        return ExposedInventory(database.exposed, database.tables).also { runtime.runSync(it.restock(stock)) }
    }
}

abstract class FraudScreenContract {
    abstract fun screen(runtime: EffectRuntime): FraudScreen

    @Test
    fun `clears an ordinary customer buying an ordinary basket`() {
        val runtime = TestRuntime.create()

        assertEquals(Success(Unit), runtime.runSync(screen(runtime).clear(CustomerId("cus_ada"), Money(4_500))))
    }
}

class TrustingFraudScreenContractTest : FraudScreenContract() {
    override fun screen(runtime: EffectRuntime): FraudScreen = TrustingFraudScreen()
}

class ExposedFraudScreenContractTest : FraudScreenContract() {
    override fun screen(runtime: EffectRuntime): FraudScreen {
        val database = ShopDatabase(runtime)
        return ExposedFraudScreen(database.exposed, database.tables, Money(100_000))
    }
}

abstract class PaymentProviderContract {
    abstract fun approvingProvider(): PaymentProvider

    private val amount = Money(1_500)

    @Test
    fun `charges the amount asked for`() {
        val runtime = TestRuntime.create()

        val charge = runtime.runSync(approvingProvider().charge(OrderId("ord_1"), CustomerId("cus_ada"), amount))

        assertEquals(Success(amount), charge.map { it.amount })
    }

    @Test
    fun `refunds the whole charge`() {
        val runtime = TestRuntime.create()
        val provider = approvingProvider()
        val charge = expectSuccess(runtime.runSync(provider.charge(OrderId("ord_1"), CustomerId("cus_ada"), amount)))

        assertEquals(Success(Refund(charge.payment, charge.amount)), runtime.runSync(provider.refund(OrderId("ord_1"), charge)))
    }
}

class ScriptedProviderContractTest : PaymentProviderContract() {
    override fun approvingProvider(): PaymentProvider = ScriptedProvider { Effect.success(Charge(PaymentId("pay_1"), Money(1_500))) }
}

class GatewayPaymentProviderContractTest : PaymentProviderContract() {
    override fun approvingProvider(): PaymentProvider = GatewayPaymentProvider(SandboxCardGateway())
}

abstract class PaymentWebhooksContract {
    abstract fun webhooks(): PaymentWebhooks

    private data object NoWord

    @Test
    fun `keeps waiting while no webhook has arrived`() {
        val runtime = TestRuntime.create()

        val result = runtime.runSync(webhooks().settled(PaymentId("pay_1")).timeout(30.seconds) { NoWord })

        assertEquals(Failure(NoWord), result)
    }
}

class SilentWebhooksContractTest : PaymentWebhooksContract() {
    override fun webhooks(): PaymentWebhooks = SilentWebhooks()
}

class PaymentSettlementsContractTest : PaymentWebhooksContract() {
    override fun webhooks(): PaymentWebhooks = PaymentSettlements()
}

abstract class OrdersContract {
    abstract fun orders(runtime: EffectRuntime): Orders

    private val paid = Order.Paid(
        OrderId("ord_1"),
        CustomerId("cus_ada"),
        listOf(Reservation(Sku("tea"), Quantity(2)), Reservation(Sku("teapot"), Quantity(1))),
        Charge(PaymentId("pay_1"), Money(4_400)),
    )

    @Test
    fun `finds a paid order it saved`() {
        val runtime = TestRuntime.create()
        val orders = orders(runtime)

        runtime.runSync(orders.save(paid))

        assertEquals(Success(paid), runtime.runSync(orders.find(paid.id)))
    }

    @Test
    fun `finds the refunded state of an order saved twice`() {
        val runtime = TestRuntime.create()
        val orders = orders(runtime)
        val refunded = paid.refunded(Refund(PaymentId("pay_1"), Money(4_400)))

        runtime.runSync(orders.save(paid))
        runtime.runSync(orders.save(refunded))

        assertEquals(Success(refunded), runtime.runSync(orders.find(paid.id)))
    }

    @Test
    fun `reports an order it never saw as not found`() {
        val runtime = TestRuntime.create()

        assertEquals(Failure(CheckoutError.OrderNotFound(OrderId("ord_9"))), runtime.runSync(orders(runtime).find(OrderId("ord_9"))))
    }

    @Test
    fun `lists a paid order as awaiting refund`() {
        val runtime = TestRuntime.create()
        val orders = orders(runtime)

        runtime.runSync(orders.save(paid))

        assertEquals(Success(listOf(paid.id)), runtime.runSync(orders.awaitingRefund()))
    }
}

class InMemoryOrdersContractTest : OrdersContract() {
    override fun orders(runtime: EffectRuntime): Orders = InMemoryOrders()
}

class ExposedOrdersContractTest : OrdersContract() {
    override fun orders(runtime: EffectRuntime): Orders {
        val database = ShopDatabase(runtime)
        return ExposedOrders(database.exposed, database.tables)
    }
}
