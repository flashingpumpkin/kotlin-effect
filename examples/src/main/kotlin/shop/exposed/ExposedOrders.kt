package shop.exposed

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.catch
import io.effectivelabs.effect.exposed.ExposedEffects
import io.effectivelabs.effect.flatMap
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import shop.Charge
import shop.CheckoutError
import shop.CustomerId
import shop.Money
import shop.Order
import shop.OrderId
import shop.Orders
import shop.PaymentId
import shop.Quantity
import shop.Refund
import shop.Reservation
import shop.Sku
import java.sql.SQLException

class ExposedOrders(private val exposed: ExposedEffects, private val tables: ShopTables) : Orders {
    private val orders = tables.orders
    private val reservations = tables.reservations
    private val refunds = tables.refunds
    private val events = tables.events

    override fun find(id: OrderId): Effect<Order, CheckoutError.OrderNotFound> =
        exposed.query { StoredOrder(orderRows(id), reservationRows(id)) }
            .flatMap { stored -> Effect.fromNullable(stored.toOrders().firstOrNull()) { CheckoutError.OrderNotFound(id) } }

    override fun <T : Order> save(order: T): Effect<T, Nothing> =
        exposed.transactional(write(order).andThen(announce(OrderEvent.of(order))))
            .orDie()
            .map { order }

    override fun awaitingRefund(): Effect<List<OrderId>, Nothing> = exposed.query {
        orders.selectAll().where { orders.state eq StoredState.Paid }.orderBy(orders.id).map { OrderId(it[orders.id]) }
    }

    private fun write(order: Order): Effect<Unit, Nothing> = when (order) {
        is Order.Paid -> upsertOrder(order.id, order.customer, StoredState.Paid, order.charge)
            .andThen(replaceReservations(order.id, order.reservations))
        is Order.Refunded -> upsertOrder(order.id, order.customer, StoredState.Refunded, order.charge)
            .andThen(replaceReservations(order.id, emptyList()))
            .andThen(recordRefund(order.id, order.refund))
    }

    private fun upsertOrder(id: OrderId, customer: CustomerId, state: StoredState, charge: Charge): Effect<Unit, Nothing> = exposed.query {
        orders.upsert {
            it[orders.id] = id.value
            it[orders.customer] = customer.value
            it[orders.state] = state
            it[orders.payment] = charge.payment.value
            it[orders.charged] = charge.amount.minorUnits
        }
    }.asUnit()

    private fun replaceReservations(id: OrderId, held: List<Reservation>): Effect<Unit, Nothing> = exposed.query {
        reservations.deleteWhere { reservations.order eq id.value }
        reservations.batchInsert(held.withIndex()) { (position, reservation) ->
            this[reservations.order] = id.value
            this[reservations.position] = position
            this[reservations.sku] = reservation.sku.value
            this[reservations.quantity] = reservation.quantity.value
        }
    }.asUnit()

    private fun recordRefund(id: OrderId, refund: Refund): Effect<Unit, Nothing> = exposed.query {
        refunds.upsert {
            it[refunds.order] = id.value
            it[refunds.payment] = refund.payment.value
            it[refunds.amount] = refund.amount.minorUnits
        }
    }.asUnit()

    private fun announce(event: OrderEvent): Effect<Unit, DuplicateOrderEvent> =
        exposed.attempt({ it }) {
            events.insert {
                it[events.id] = event.id.value
                it[events.order] = event.order.value
                it[events.kind] = event.kind
                it[events.amount] = event.amount.minorUnits
            }
        }.catch { thrown -> if (thrown.isUniqueViolation()) Effect.fail(DuplicateOrderEvent(event.id)) else Effect.die(thrown) }
            .asUnit()

    private fun Throwable.isUniqueViolation(): Boolean = this is SQLException && sqlState == UNIQUE_VIOLATION

    private fun orderRows(id: OrderId): List<OrderRow> =
        orders.join(refunds, JoinType.LEFT, orders.id, refunds.order)
            .selectAll()
            .where { orders.id eq id.value }
            .map(::orderRow)

    private fun reservationRows(id: OrderId): List<Reservation> =
        reservations.selectAll()
            .where { reservations.order eq id.value }
            .orderBy(reservations.position, SortOrder.ASC)
            .map { Reservation(Sku(it[reservations.sku]), Quantity(it[reservations.quantity])) }

    private fun orderRow(row: ResultRow): OrderRow = OrderRow(
        OrderId(row[orders.id]),
        CustomerId(row[orders.customer]),
        row[orders.state],
        Charge(PaymentId(row[orders.payment]), Money(row[orders.charged])),
        listOfNotNull(row.getOrNull(refunds.payment)?.let { payment -> Refund(PaymentId(payment), Money(row[refunds.amount])) }),
    )

    private data class OrderRow(val id: OrderId, val customer: CustomerId, val state: StoredState, val charge: Charge, val refund: List<Refund>)

    private data class StoredOrder(val rows: List<OrderRow>, val reservations: List<Reservation>) {
        fun toOrders(): List<Order> = rows.map { row ->
            when (row.state) {
                StoredState.Paid -> Order.Paid(row.id, row.customer, reservations, row.charge)
                StoredState.Refunded -> Order.Refunded(row.id, row.customer, row.charge, row.refund.single())
            }
        }
    }

    private companion object {
        const val UNIQUE_VIOLATION = "23505"
    }
}
