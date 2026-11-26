package shop.exposed

import shop.Money
import shop.Order
import shop.OrderId

@JvmInline value class OrderEventId(val value: String)

enum class OrderEventKind { Placed, Refunded }

data class DuplicateOrderEvent(val event: OrderEventId)

data class OrderEvent(val id: OrderEventId, val order: OrderId, val kind: OrderEventKind, val amount: Money) {
    companion object {
        fun of(order: Order): OrderEvent = when (order) {
            is Order.Paid -> announcing(order.id, OrderEventKind.Placed, order.charge.amount)
            is Order.Refunded -> announcing(order.id, OrderEventKind.Refunded, order.refund.amount)
        }

        private fun announcing(order: OrderId, kind: OrderEventKind, amount: Money): OrderEvent =
            OrderEvent(OrderEventId("${order.value}:$kind"), order, kind, amount)
    }
}
