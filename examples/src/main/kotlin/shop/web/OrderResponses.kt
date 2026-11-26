package shop.web

import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import shop.CheckoutError
import shop.Order
import java.net.URI

enum class OrderState { Paid, Refunded }

data class OrderResponse(val id: String, val state: OrderState, val payment: String, val charged: Long, val refunded: Long) {
    companion object {
        fun from(order: Order): OrderResponse = when (order) {
            is Order.Paid -> OrderResponse(order.id.value, OrderState.Paid, order.charge.payment.value, order.charge.amount.minorUnits, 0)
            is Order.Refunded -> OrderResponse(
                order.id.value,
                OrderState.Refunded,
                order.charge.payment.value,
                order.charge.amount.minorUnits,
                order.refund.amount.minorUnits,
            )
        }
    }
}

fun placed(order: Order.Paid): ResponseEntity<OrderResponse> =
    ResponseEntity.created(URI.create("/orders/${order.id.value}")).body(OrderResponse.from(order))

fun refunded(order: Order.Refunded): ResponseEntity<OrderResponse> = ResponseEntity.ok(OrderResponse.from(order))

fun InvalidRequest.toResponse(): ResponseEntity<ProblemDetail> =
    problem(HttpStatus.BAD_REQUEST, "The request is malformed", "problems" to problems.map { it.name })

fun CheckoutError.toResponse(): ResponseEntity<ProblemDetail> = when (this) {
    is CheckoutError.InvalidBasket ->
        problem(HttpStatus.UNPROCESSABLE_CONTENT, "The basket names unknown products", "skus" to problems.map { it.sku.value })
    is CheckoutError.OutOfStock -> problem(HttpStatus.CONFLICT, "Not enough stock", "sku" to sku.value)
    is CheckoutError.FraudSuspected -> problem(HttpStatus.FORBIDDEN, "The order was refused")
    is CheckoutError.CardDeclined -> problem(HttpStatus.PAYMENT_REQUIRED, "The card was declined", "reason" to reason.name)
    is CheckoutError.ProviderUnavailable -> problem(HttpStatus.SERVICE_UNAVAILABLE, "The payment provider is unavailable")
    CheckoutError.ProviderTimedOut -> problem(HttpStatus.GATEWAY_TIMEOUT, "The payment provider did not answer in time")
    is CheckoutError.OrderNotFound -> problem(HttpStatus.NOT_FOUND, "No such order", "order" to id.value)
    is CheckoutError.NotRefundable -> problem(HttpStatus.CONFLICT, "The order cannot be refunded", "order" to id.value)
}

private fun problem(status: HttpStatus, detail: String, vararg properties: Pair<String, Any>): ResponseEntity<ProblemDetail> {
    val body = ProblemDetail.forStatusAndDetail(status, detail)
    properties.forEach { (name, value) -> body.setProperty(name, value) }
    return ResponseEntity.status(status).body(body)
}
