package shop

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.NonEmptyList

@JvmInline value class OrderId(val value: String)
@JvmInline value class CustomerId(val value: String)
@JvmInline value class Sku(val value: String)
@JvmInline value class PaymentId(val value: String)
@JvmInline value class Quantity(val value: Int)
@JvmInline value class Money(val minorUnits: Long)

data class Line(val sku: Sku, val quantity: Quantity)
data class PricedLine(val sku: Sku, val quantity: Quantity, val unitPrice: Money)
data class Reservation(val sku: Sku, val quantity: Quantity)
data class Charge(val payment: PaymentId, val amount: Money)
data class Refund(val payment: PaymentId, val amount: Money)
enum class PaymentStatus { Pending, Settled, Declined }
enum class DeclineReason { InsufficientFunds, CardExpired }
data class UnknownSku(val sku: Sku)

fun List<PricedLine>.total(): Money = Money(sumOf { it.unitPrice.minorUnits * it.quantity.value })

sealed interface Order {
    val id: OrderId

    fun refundable(): Result<Paid, CheckoutError.NotRefundable> = when (this) {
        is Paid -> Success(this)
        is Refunded -> Failure(CheckoutError.NotRefundable(id))
    }

    data class Paid(
        override val id: OrderId,
        val customer: CustomerId,
        val reservations: List<Reservation>,
        val charge: Charge,
    ) : Order {
        fun refunded(refund: Refund): Refunded = Refunded(id, customer, charge, refund)
    }

    data class Refunded(override val id: OrderId, val customer: CustomerId, val charge: Charge, val refund: Refund) : Order
}

sealed interface CheckoutError {
    data class InvalidBasket(val problems: NonEmptyList<UnknownSku>) : CheckoutError
    data class OutOfStock(val sku: Sku) : CheckoutError
    data class FraudSuspected(val customer: CustomerId) : CheckoutError
    data class CardDeclined(val reason: DeclineReason) : CheckoutError
    data class ProviderUnavailable(val cause: Throwable) : CheckoutError
    data object ProviderTimedOut : CheckoutError
    data class OrderNotFound(val id: OrderId) : CheckoutError
    data class NotRefundable(val id: OrderId) : CheckoutError
}
