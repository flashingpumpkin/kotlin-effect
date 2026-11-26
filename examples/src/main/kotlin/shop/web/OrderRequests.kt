package shop.web

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.NonEmptyList
import shop.CustomerId
import shop.Line
import shop.OrderId
import shop.PaymentId
import shop.PaymentStatus
import shop.PlaceOrderCommand
import shop.Quantity
import shop.Sku

enum class RequestProblem { MalformedCustomer, EmptyBasket, MalformedSku, NonPositiveQuantity, MalformedOrderId, MalformedPayment, UnknownSettlement }

data class InvalidRequest(val problems: NonEmptyList<RequestProblem>)

data class LineRequest(val sku: String, val quantity: Int)

data class PlaceOrderRequest(val customer: String, val lines: List<LineRequest>) {
    fun toCommand(order: OrderId): Result<PlaceOrderCommand, InvalidRequest> {
        val problems = listOfNotNull(
            RequestProblem.MalformedCustomer.takeUnless { IDENTIFIER.matches(customer) },
            RequestProblem.EmptyBasket.takeIf { lines.isEmpty() },
            RequestProblem.MalformedSku.takeUnless { lines.all { IDENTIFIER.matches(it.sku) } },
            RequestProblem.NonPositiveQuantity.takeUnless { lines.all { it.quantity > 0 } },
        )
        return rejectOr(problems) {
            PlaceOrderCommand(order, CustomerId(customer), lines.map { Line(Sku(it.sku), Quantity(it.quantity)) })
        }
    }
}

data class PaymentSettled(val payment: PaymentId, val status: PaymentStatus)

data class PaymentWebhookRequest(val payment: String, val status: String) {
    fun toSettlement(): Result<PaymentSettled, InvalidRequest> {
        val outcome = SETTLEMENTS.filter { it.name == status }
        val problems = listOfNotNull(
            RequestProblem.MalformedPayment.takeUnless { IDENTIFIER.matches(payment) },
            RequestProblem.UnknownSettlement.takeIf { outcome.isEmpty() },
        )
        return rejectOr(problems) { PaymentSettled(PaymentId(payment), outcome.single()) }
    }

    private companion object {
        val SETTLEMENTS = listOf(PaymentStatus.Settled, PaymentStatus.Declined)
    }
}

fun parseOrderId(raw: String): Result<OrderId, InvalidRequest> =
    rejectOr(listOfNotNull(RequestProblem.MalformedOrderId.takeUnless { IDENTIFIER.matches(raw) })) { OrderId(raw) }

private val IDENTIFIER = Regex("[A-Za-z0-9_-]{1,64}")

private fun <T> rejectOr(problems: List<RequestProblem>, parsed: () -> T): Result<T, InvalidRequest> =
    when (val found = NonEmptyList.from(problems)) {
        is Success -> Failure(InvalidRequest(found.value))
        is Failure -> Success(parsed())
    }
