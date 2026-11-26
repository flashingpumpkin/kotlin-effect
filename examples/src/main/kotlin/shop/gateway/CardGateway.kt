package shop.gateway

import shop.CustomerId
import shop.DeclineReason
import shop.Money
import shop.OrderId
import shop.PaymentId
import shop.PaymentStatus

interface CardGateway {
    fun charge(reference: OrderId, customer: CustomerId, amount: Money): PaymentId

    fun refund(payment: PaymentId, amount: Money)

    fun status(payment: PaymentId): PaymentStatus
}

sealed class CardGatewayException(message: String) : Exception(message) {
    class Declined(val reason: DeclineReason) : CardGatewayException("Card declined: $reason")

    class Unavailable : CardGatewayException("Card gateway unavailable")
}
