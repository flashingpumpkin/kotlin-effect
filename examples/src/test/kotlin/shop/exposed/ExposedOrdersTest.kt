package shop.exposed

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Exit
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.junit.jupiter.api.Test
import shop.Charge
import shop.CheckoutError
import shop.CustomerId
import shop.Money
import shop.Order
import shop.OrderId
import shop.PaymentId
import shop.Quantity
import shop.Refund
import shop.Reservation
import shop.Sku
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ExposedOrdersTest {
    private val paid = Order.Paid(
        OrderId("ord_1"),
        CustomerId("cus_1"),
        listOf(Reservation(Sku("tea"), Quantity(2))),
        Charge(PaymentId("pay_1"), Money(900)),
    )

    @Test
    fun `leaves no order row when recording the placement event fails with a typed error`() {
        val database = ShopDatabase()
        val orders = ExposedOrders(database.exposed, database.tables)
        val events = database.tables.events
        database.runtime.runSync(database.exposed.query {
            events.insert {
                it[events.id] = "ord_1:Placed"
                it[events.order] = "ord_1"
                it[events.kind] = OrderEventKind.Placed
                it[events.amount] = 900
            }
        })

        val exit = database.runtime.runExit(orders.save(paid))

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.defects.single().message.orEmpty().contains("DuplicateOrderEvent"))
        assertEquals(Success(0L), database.runtime.runSync(database.exposed.query { database.tables.orders.selectAll().count() }))
        assertEquals(Success(0L), database.runtime.runSync(database.exposed.query { database.tables.reservations.selectAll().count() }))
        assertEquals(Failure(CheckoutError.OrderNotFound(paid.id)), database.runtime.runSync(orders.find(paid.id)))
    }

    @Test
    fun `records one event per state the order reaches`() {
        val database = ShopDatabase()
        val orders = ExposedOrders(database.exposed, database.tables)
        val events = database.tables.events

        database.runtime.runSync(orders.save(paid))
        database.runtime.runSync(orders.save(paid.refunded(Refund(PaymentId("pay_1"), Money(900)))))

        val kinds = database.runtime.runSync(database.exposed.query { events.selectAll().map { it[events.kind] }.toSet() })
        assertEquals(Success(setOf(OrderEventKind.Placed, OrderEventKind.Refunded)), kinds)
    }

    @Test
    fun `no longer lists a refunded order as awaiting refund`() {
        val database = ShopDatabase()
        val orders = ExposedOrders(database.exposed, database.tables)

        database.runtime.runSync(orders.save(paid))
        database.runtime.runSync(orders.save(paid.refunded(Refund(PaymentId("pay_1"), Money(900)))))

        assertEquals(Success(emptyList()), database.runtime.runSync(orders.awaitingRefund()))
    }
}
