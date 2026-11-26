package shop

import io.effectivelabs.effect.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

interface Catalogue { fun price(line: Line): Effect<PricedLine, UnknownSku> }

interface Inventory {
    fun reserve(line: PricedLine): Effect<Reservation, CheckoutError.OutOfStock>
    fun release(reservation: Reservation): Effect<Unit, Nothing>
}

interface FraudScreen { fun clear(customer: CustomerId, amount: Money): Effect<Unit, CheckoutError.FraudSuspected> }

interface PaymentProvider {
    fun charge(order: OrderId, customer: CustomerId, amount: Money): Effect<Charge, CheckoutError>
    fun refund(order: OrderId, charge: Charge): Effect<Refund, CheckoutError.ProviderUnavailable>
    fun status(payment: PaymentId): Effect<PaymentStatus, CheckoutError.ProviderUnavailable>
}

interface PaymentWebhooks { fun settled(payment: PaymentId): Effect<PaymentStatus, Nothing> }

interface Orders {
    fun find(id: OrderId): Effect<Order, CheckoutError.OrderNotFound>
    fun <T : Order> save(order: T): Effect<T, Nothing>
    fun awaitingRefund(): Effect<List<OrderId>, Nothing>
}

data class PlaceOrderCommand(val order: OrderId, val customer: CustomerId, val lines: List<Line>)

class PlaceOrder(
    private val catalogue: Catalogue,
    private val inventory: Inventory,
    private val fraud: FraudScreen,
    private val payments: Payments,
    private val orders: Orders,
) {
    fun handle(command: PlaceOrderCommand): Effect<Order.Paid, CheckoutError> = Effect.scoped {
        val lines = Effect.validate(command.lines) { catalogue.price(it) }
            .mapError { CheckoutError.InvalidBasket(it) }
            .bind()
        val total = lines.total()

        val (reservations, _) = Effect.all(
            Effect.forEach(lines, Concurrency.bounded(4)) { hold(it) },
            fraud.clear(command.customer, total),
            concurrency = Concurrency.Unbounded,
        ).bind()

        val charge = payments.charge(command.order, command.customer, total).bind()
        orders.save(Order.Paid(command.order, command.customer, reservations, charge)).bind()
    }

    context(_: ResourceScope)
    private fun hold(line: PricedLine): Effect<Reservation, CheckoutError.OutOfStock> =
        Effect.acquireRelease(inventory.reserve(line)) { reservation, exit ->
            when (exit) {
                is Exit.Success -> Effect.unit
                is Exit.Failure -> inventory.release(reservation)
            }
        }
}

class Payments(private val provider: PaymentProvider, private val webhooks: PaymentWebhooks) {
    private val backoff = Schedule.exponential(200.milliseconds).jittered() and Schedule.recurs(3)

    fun charge(order: OrderId, customer: CustomerId, amount: Money): Effect<Charge, CheckoutError> =
        provider.charge(order, customer, amount)
            .retryWhile(backoff) { it is CheckoutError.ProviderUnavailable }
            .timeout(10.seconds) { CheckoutError.ProviderTimedOut }

    fun refund(order: OrderId, charge: Charge): Effect<Refund, CheckoutError> =
        provider.refund(order, charge)
            .retry(backoff)
            .timeout(10.seconds) { CheckoutError.ProviderTimedOut }

    fun settlement(payment: PaymentId): Effect<PaymentStatus, CheckoutError> =
        webhooks.settled(payment)
            .race(poll(payment))
            .timeout(1.minutes) { CheckoutError.ProviderTimedOut }

    private fun poll(payment: PaymentId): Effect<PaymentStatus, CheckoutError.ProviderUnavailable> =
        provider.status(payment).repeatUntil(Schedule.spaced(2.seconds)) { it != PaymentStatus.Pending }
}

class RefundOrder(private val orders: Orders, private val payments: Payments) {
    fun handle(id: OrderId): Effect<Order.Refunded, CheckoutError> = effect {
        val paid = paidOrder(id)
        val refund = payments.refund(paid.id, paid.charge).bind()
        orders.save(paid.refunded(refund)).bind()
    }

    context(_: Binder<CheckoutError>)
    private fun paidOrder(id: OrderId): Order.Paid {
        val order = orders.find(id).bind()
        return Effect.fromResult(order.refundable()).bind()
    }
}

data class BacklogReport(val refunded: List<Order.Refunded>, val failed: List<CheckoutError>)

class RefundBacklog(private val orders: Orders, private val refundOrder: RefundOrder) {
    fun drain(): Effect<BacklogReport, Nothing> = effect {
        val waiting = orders.awaitingRefund().bind()
        val (refunded, failed) = Effect.partition(waiting, Concurrency.bounded(8)) { refundOrder.handle(it) }.bind()
        BacklogReport(refunded, failed)
    }
}
