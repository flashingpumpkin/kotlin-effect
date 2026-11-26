package shop

import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.exposed.ExposedEffects
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import shop.exposed.ExposedCatalogue
import shop.exposed.ExposedFraudScreen
import shop.exposed.ExposedInventory
import shop.exposed.ExposedOrders
import shop.exposed.ShopTables
import shop.gateway.CardGateway
import shop.gateway.GatewayPaymentProvider
import shop.gateway.PaymentSettlements
import shop.gateway.SandboxCardGateway

@Configuration(proxyBeanMethods = false)
class CheckoutConfiguration {
    @Bean
    fun shopTables(exposed: ExposedEffects, runtime: EffectRuntime): ShopTables =
        ShopTables().also { runtime.runSync(it.create(exposed)) }

    @Bean
    fun catalogue(exposed: ExposedEffects, tables: ShopTables, runtime: EffectRuntime): ExposedCatalogue =
        ExposedCatalogue(exposed, tables).also { runtime.runSync(it.list(StarterRange.prices())) }

    @Bean
    fun inventory(exposed: ExposedEffects, tables: ShopTables, runtime: EffectRuntime): ExposedInventory =
        ExposedInventory(exposed, tables).also { runtime.runSync(it.restock(StarterRange.stock())) }

    @Bean
    fun fraudScreen(exposed: ExposedEffects, tables: ShopTables, runtime: EffectRuntime): ExposedFraudScreen =
        ExposedFraudScreen(exposed, tables, StarterRange.fraudCeiling).also { runtime.runSync(it.block(StarterRange.blockedCustomer)) }

    @Bean
    fun orders(exposed: ExposedEffects, tables: ShopTables): ExposedOrders = ExposedOrders(exposed, tables)

    @Bean
    fun cardGateway(): SandboxCardGateway = SandboxCardGateway()

    @Bean
    fun paymentProvider(gateway: CardGateway): PaymentProvider = GatewayPaymentProvider(gateway)

    @Bean
    fun paymentSettlements(): PaymentSettlements = PaymentSettlements()

    @Bean
    fun orderIds(): OrderIds = RandomOrderIds()

    @Bean
    fun payments(provider: PaymentProvider, webhooks: PaymentWebhooks): Payments = Payments(provider, webhooks)

    @Bean
    fun placeOrder(catalogue: Catalogue, inventory: Inventory, fraud: FraudScreen, payments: Payments, orders: Orders): PlaceOrder =
        PlaceOrder(catalogue, inventory, fraud, payments, orders)

    @Bean
    fun refundOrder(orders: Orders, payments: Payments): RefundOrder = RefundOrder(orders, payments)

    @Bean
    fun refundBacklog(orders: Orders, refundOrder: RefundOrder): RefundBacklog = RefundBacklog(orders, refundOrder)
}
