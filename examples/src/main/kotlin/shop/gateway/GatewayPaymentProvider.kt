package shop.gateway

import io.effectivelabs.effect.Effect
import shop.Charge
import shop.CheckoutError
import shop.CustomerId
import shop.Money
import shop.OrderId
import shop.PaymentId
import shop.PaymentProvider
import shop.PaymentStatus
import shop.Refund

class GatewayPaymentProvider(private val gateway: CardGateway) : PaymentProvider {
    override fun charge(order: OrderId, customer: CustomerId, amount: Money): Effect<Charge, CheckoutError> =
        Effect.attempt(::toCheckoutError) { Charge(gateway.charge(order, customer, amount), amount) }

    override fun refund(order: OrderId, charge: Charge): Effect<Refund, CheckoutError.ProviderUnavailable> =
        Effect.attempt(CheckoutError::ProviderUnavailable) {
            gateway.refund(charge.payment, charge.amount)
            Refund(charge.payment, charge.amount)
        }

    override fun status(payment: PaymentId): Effect<PaymentStatus, CheckoutError.ProviderUnavailable> =
        Effect.attempt(CheckoutError::ProviderUnavailable) { gateway.status(payment) }

    private fun toCheckoutError(thrown: Throwable): CheckoutError = when (thrown) {
        is CardGatewayException.Declined -> CheckoutError.CardDeclined(thrown.reason)
        else -> CheckoutError.ProviderUnavailable(thrown)
    }
}
