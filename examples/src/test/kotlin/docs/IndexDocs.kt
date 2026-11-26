package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import kotlin.test.Test
import kotlin.test.assertEquals

class IndexDocs {
    data class OrderId(val value: String)

    sealed interface Order {
        val id: OrderId

        data class Paid(override val id: OrderId, val pence: Int) : Order {
            fun refunded(): Refunded = Refunded(id, pence)
        }

        data class Refunded(override val id: OrderId, val pence: Int) : Order

        fun refundable(): Result<Paid, RefundError> = when (this) {
            is Paid -> Success(this)
            is Refunded -> Failure(RefundError.AlreadyRefunded(id))
        }
    }

    sealed interface RefundError {
        data class UnknownOrder(val id: OrderId) : RefundError
        data class AlreadyRefunded(val id: OrderId) : RefundError
    }

    interface Orders {
        fun find(id: OrderId): Effect<Order, RefundError>
        fun save(order: Order.Refunded): Effect<Order.Refunded, Nothing>
    }

    interface Payments {
        fun refund(id: OrderId, pence: Int): Effect<Unit, Nothing>
    }

    class RefundOrder(private val orders: Orders, private val payments: Payments) {
        fun handle(id: OrderId): Effect<Order.Refunded, RefundError> = effect {
            val order = orders.find(id).bind()
            val paid = order.refundable().bind()
            payments.refund(paid.id, paid.pence).bind()
            orders.save(paid.refunded()).bind()
        }
    }

    private val stored = mutableMapOf<OrderId, Order>(OrderId("o-1") to Order.Paid(OrderId("o-1"), 2_500))

    private val orders = object : Orders {
        override fun find(id: OrderId): Effect<Order, RefundError> =
            Effect.fromNullable(stored[id]) { RefundError.UnknownOrder(id) }

        override fun save(order: Order.Refunded): Effect<Order.Refunded, Nothing> = Effect.sync {
            stored[order.id] = order
            order
        }
    }

    private val payments = object : Payments {
        override fun refund(id: OrderId, pence: Int): Effect<Unit, Nothing> = Effect.unit
    }

    @Test
    fun `a refund at the edge of the program`() {
        val runtime = EffectRuntime.create()
        val refundOrder = RefundOrder(orders, payments)

        val first: Result<Order.Refunded, RefundError> = runtime.runSync(refundOrder.handle(OrderId("o-1")))
        val second = runtime.runSync(refundOrder.handle(OrderId("o-1")))

        assertEquals(Success(Order.Refunded(OrderId("o-1"), 2_500)), first)
        assertEquals(Failure(RefundError.AlreadyRefunded(OrderId("o-1"))), second)
    }
}
